package com.teyvat.companion.core.shizuku

import android.graphics.BitmapFactory
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipFile

/** Debug-only, bounded ADB field run. Requires an already foreground game in controller mode. */
object OverlandRun {
    private class FieldExecutor(private val dir: File?) : ShizukuExecutor {
        private val camp = dir != null
        private var capture = 0
        private val service = ShizukuShellUserService()
        override val status = MutableStateFlow(ShizukuStatus(ShizukuAvailability.READY_ADB))
        override fun refreshStatus() = status.value
        override fun requestPermission() = false
        override fun openShizukuApp() = false
        override suspend fun readTextFile(path: String, maxBytes: Int) = ""
        override suspend fun listDir(path: String) = emptyList<RemoteFileEntry>()
        override suspend fun copyFile(srcPath: String, dstPath: String) = false
        override suspend fun execShell(command: String, timeoutMs: Long): ShellResult {
            if (command != "wm size" && command !=
                "dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity'") return ShellResult(-1)
            val obj = JSONObject(service.execShell(command, timeoutMs))
            return ShellResult(obj.getInt("exitCode"), obj.getString("stdout"))
        }
        override suspend fun gamepadConnect() = service.gamepadConnect()
        override suspend fun gamepadIsConnected() = service.gamepadIsConnected()
        override suspend fun gamepadReset() = service.gamepadReset()
        override suspend fun gamepadSetState(lx: Float, ly: Float, rx: Float, ry: Float, lt: Float,
            rt: Float, dpad: Int, buttonsMask: Int): Boolean {
            if (!camp && (buttonsMask and (UhidVirtualGamepad.BTN_A or UhidVirtualGamepad.BTN_RB).inv() != 0 ||
                (dpad != 0 && dpad != UhidVirtualGamepad.DPAD_DOWN) || lt != 0f || rt != 0f)) return false
            return service.gamepadSetState(lx, ly, rx, ry, lt, rt, dpad, buttonsMask)
        }
        override suspend fun captureScreenBase64Jpeg(maxWidth: Int, quality: Int): String {
            val data = service.captureScreenBase64Jpeg(maxWidth, quality)
            if (dir != null && capture < 75 && data.isNotBlank()) {
                File(dir, "frame${1000 + capture++}.${maxWidth}.jpg").writeBytes(
                    android.util.Base64.decode(data, android.util.Base64.DEFAULT))
            }
            return data
        }
        fun close() = service.gamepadDisconnect()
    }

    @JvmStatic fun main(args: Array<String>) {
        require(args.size in 2..4)
        val mode = WaypointMode.valueOf(args.getOrElse(2) { "OFF" })
        val heatmap = args.getOrNull(3) == "heatmap"
        require(!heatmap || mode != WaypointMode.OFF)
        val budget = args[0].toInt().also { require(it in 1..2000) }
        val dir = File(args[1]).canonicalFile
        require(dir.parent == "/data/local/tmp" && dir.name.matches(Regex("jev_walk_[0-9]+")) && dir.isDirectory)
        runField(dir, budget, mode, heatmap, null)
    }

    internal fun runField(dir: File, budget: Int, mode: WaypointMode, heatmap: Boolean, camp: CampRun.Route?) {
        val io = FieldExecutor(if (camp != null) dir else null)
        try {
            val brain = ZipFile(System.getenv("CLASSPATH")!!).use { zip ->
                fun bytes(name: String) = zip.getInputStream(zip.getEntry("assets/$name")).use { it.readBytes() }
                val policy = JevTraversalPolicy.fromJson(String(bytes(JevTraversalPolicy.ASSET_PATH)))
                val vision = requireNotNull(TinyVisualTraversabilityNet.fromJson(String(bytes(TinyVisualTraversabilityNet.ASSET_PATH))))
                val grid = requireNotNull(TeyvatTerrainCostGrid.fromBytes(bytes("map/teyvat_nav_grid.bin")))
                val planner = TeyvatNavigationPlanner.fromJson(String(bytes("map/teyvat_world_meta.json")), grid)
                val atlas = bytes(MinimapLocalizer.ASSET_PATH)
                val bitmap = requireNotNull(BitmapFactory.decodeByteArray(atlas, 0, atlas.size))
                val gps = MinimapLocalizer.fromBitmap(bitmap)
                bitmap.recycle()
                val waypointNet = if (heatmap) {
                    TinyVisualTraversabilityV5Net.fromJson(String(bytes("models/jev_waypoint_v5.json")))
                        .also { require(it.hasWaypointHead) }
                } else null
                AgentWorkflowBrain(io, GenshinFrameFeatureExtractor(), { policy }, { vision }, { planner }, { gps },
                    waypointMode = mode, waypointModel = waypointNet, waypointLog = File(dir, "waypoints.jsonl"),
                    stallModel = StallModel.load(String(bytes(StallModel.ASSET))),
                    movementOnly = camp == null, replayPath = File(dir, "trace.jsonl").path)
            }
            val stop = File(dir, "stop")
            if (stop.exists()) return
            brain.setAutoLootEnabled(false)
            brain.setAutoCombatEnabled(camp != null)
            if (camp == null) {
                brain.startMission(AgentMissionType.SMART_NAVIGATE, noTeleportOverland = true, maxTicks = budget)
            } else {
                brain.startMission(AgentMissionType.CLEAR_CAMP, "鹰翔海滩", camp.x, camp.y,
                    noTeleportOverland = !camp.viaStatue, maxTicks = budget,
                    startStatueId = if (camp.viaStatue) 13 else null)
            }
            var last = ""
            val deadline = android.os.SystemClock.elapsedRealtime() + budget * 2600L + 20000L
            while (true) {
                val s = brain.snapshot.value
                val line = "${s.ticksExecuted} ${s.gpsText} ${s.statusLine} ${s.jevTelemetry}"
                if (line != last) {
                    println(line)
                    last = line
                }
                if (!s.running) break
                if (stop.exists() || android.os.SystemClock.elapsedRealtime() >= deadline) {
                    brain.stop("调试停止")
                    break
                }
                Thread.sleep(250)
            }
            Thread.sleep(400)
        } finally {
            io.close()
        }
    }
}
