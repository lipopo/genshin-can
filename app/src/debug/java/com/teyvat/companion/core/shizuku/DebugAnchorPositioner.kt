package com.teyvat.companion.core.shizuku

import android.graphics.BitmapFactory
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.util.zip.ZipFile

/**
 * Debug-only route-start positioning helper for multi-route field data collection.
 * Runs strictly BEFORE a separate `OverlandRun` (`noTeleportOverland = true`) session so that
 * test routes (e.g. Wangshu Inn bridge, Dihua Marsh, Windrise) start from reproducible anchors
 * without weakening OverlandRun's movement-only gate.
 */
object DebugAnchorPositioner {
    private class PositionExecutor : ShizukuExecutor {
        private val service = ShizukuShellUserService()
        override val status = MutableStateFlow(ShizukuStatus(ShizukuAvailability.READY_ADB))
        override fun refreshStatus() = status.value
        override fun requestPermission() = false
        override fun openShizukuApp() = false
        override suspend fun readTextFile(path: String, maxBytes: Int) = ""
        override suspend fun listDir(path: String) = emptyList<RemoteFileEntry>()
        override suspend fun copyFile(srcPath: String, dstPath: String) = false
        override suspend fun execShell(command: String, timeoutMs: Long): ShellResult {
            val obj = JSONObject(service.execShell(command, timeoutMs))
            return ShellResult(obj.getInt("exitCode"), obj.getString("stdout"))
        }
        override suspend fun gamepadConnect() = service.gamepadConnect()
        override suspend fun gamepadIsConnected() = service.gamepadIsConnected()
        override suspend fun gamepadReset() = service.gamepadReset()
        override suspend fun gamepadSetState(
            lx: Float, ly: Float, rx: Float, ry: Float,
            lt: Float, rt: Float, dpad: Int, buttonsMask: Int
        ): Boolean = service.gamepadSetState(lx, ly, rx, ry, lt, rt, dpad, buttonsMask)
        override suspend fun captureScreenBase64Jpeg(maxWidth: Int, quality: Int) =
            service.captureScreenBase64Jpeg(maxWidth, quality)
        fun close() = service.gamepadDisconnect()
    }

    @JvmStatic
    fun main(args: Array<String>) {
        require(args.isNotEmpty()) { "Usage: DebugAnchorPositioner <anchorId>" }
        val anchorId = args[0].toInt()
        val io = PositionExecutor()
        try {
            runBlocking {
                val (planner, gps) = ZipFile(System.getenv("CLASSPATH")!!).use { zip ->
                    fun bytes(name: String) = zip.getInputStream(zip.getEntry("assets/$name")).use { it.readBytes() }
                    val grid = requireNotNull(TeyvatTerrainCostGrid.fromBytes(bytes("map/teyvat_nav_grid.bin")))
                    val p = TeyvatNavigationPlanner.fromJson(String(bytes("map/teyvat_world_meta.json")), grid)
                    val atlas = bytes(MinimapLocalizer.ASSET_PATH)
                    val bmp = requireNotNull(BitmapFactory.decodeByteArray(atlas, 0, atlas.size))
                    val g = MinimapLocalizer.fromBitmap(bmp)
                    bmp.recycle()
                    p to g
                }
                val target = if (anchorId == 0) null else (planner.anchors.firstOrNull { it.id == anchorId }
                    ?: error("Anchor id=$anchorId not found in teyvat_world_meta.json"))
                require(io.gamepadConnect()) { "Failed to connect virtual UHID gamepad" }
                val extractor = GenshinFrameFeatureExtractor()
                suspend fun snapBmp(): android.graphics.Bitmap {
                    val b64 = io.captureScreenBase64Jpeg(960, 82)
                    require(b64.isNotBlank()) { "Failed to capture screen" }
                    val raw = Base64.decode(b64, Base64.DEFAULT)
                    return requireNotNull(BitmapFactory.decodeByteArray(raw, 0, raw.size))
                }
                // Dismiss any leftover map/drawer/menu cleanly before localizing
                for (cleanTry in 1..5) {
                    val b = snapBmp()
                    val ow = try { extractor.extract(b).isOpenWorld } finally { b.recycle() }
                    if (ow) break
                    io.gamepadSetState(buttonsMask = UhidVirtualGamepad.BTN_B)
                    kotlinx.coroutines.delay(130L)
                    io.gamepadReset()
                    kotlinx.coroutines.delay(550L)
                    val bCheck = snapBmp()
                    val ow2 = try { extractor.extract(bCheck).isOpenWorld } finally { bCheck.recycle() }
                    if (ow2) break
                    io.gamepadSetState(buttonsMask = UhidVirtualGamepad.BTN_A)
                    kotlinx.coroutines.delay(130L)
                    io.gamepadReset()
                    kotlinx.coroutines.delay(550L)
                }
                val hintX = args.getOrNull(1)?.toFloatOrNull()
                val hintY = args.getOrNull(2)?.toFloatOrNull()
                val bmp = snapBmp()
                val (feat, fix) = try {
                    val f = extractor.extract(bmp)
                    val h = kotlin.math.atan2(f.headingSin.toDouble(), f.headingCos.toDouble())
                    val prior = if (hintX != null && hintY != null) NavPoint(hintX, hintY) else NavPoint(0f, 0f)
                    f to gps.localize(bmp, prior, h, forceGlobal = (hintX == null || hintY == null))
                } finally {
                    bmp.recycle()
                }
                val startPos = fix?.pos ?: if (hintX != null && hintY != null) NavPoint(hintX, hintY) else NavPoint(0f, 0f)
                println("START_GPS x=${startPos.x} y=${startPos.y} ncc=${fix?.ncc ?: 0f} openWorld=${feat.isOpenWorld}")
                if (target == null) return@runBlocking
                println("TARGET_ANCHOR id=${target.id} name=${target.displayName} x=${target.x} y=${target.y}")
                val teleporter = ScriptedMapTeleporter(io, extractor, gps)
                val res = teleporter.teleportToAnchor(startPos, target) { msg -> println("TELEPORT: $msg") }
                println("RESULT success=${res.success} landed=(${res.landedPos.x},${res.landedPos.y}) detail=${res.detail}")
                if (!res.success) {
                    for (cleanTry in 1..4) {
                        val b = snapBmp()
                        val ow = try { extractor.extract(b).isOpenWorld } finally { b.recycle() }
                        if (ow) break
                        io.gamepadSetState(buttonsMask = UhidVirtualGamepad.BTN_A)
                        kotlinx.coroutines.delay(130L)
                        io.gamepadReset()
                        kotlinx.coroutines.delay(550L)
                    }
                }
                if (res.success) {
                    val b2 = io.captureScreenBase64Jpeg(960, 82)
                    if (b2.isNotBlank()) {
                        val r2 = Base64.decode(b2, Base64.DEFAULT)
                        val bmp2 = BitmapFactory.decodeByteArray(r2, 0, r2.size)
                        if (bmp2 != null) {
                            val fix2 = try {
                                val f2 = extractor.extract(bmp2)
                                val h2 = kotlin.math.atan2(f2.headingSin.toDouble(), f2.headingCos.toDouble())
                                gps.localize(bmp2, NavPoint(target.x, target.y), h2, searchRadiusUnits = 180f)
                            } finally {
                                bmp2.recycle()
                            }
                            println("POST_GPS x=${fix2?.pos?.x} y=${fix2?.pos?.y} ncc=${fix2?.ncc}")
                        }
                    }
                }
            }
        } finally {
            io.close()
        }
    }
}
