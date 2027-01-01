package com.teyvat.companion.core.shizuku

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.Base64
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

data class MapTeleportResult(
    val success: Boolean,
    val landedPos: NavPoint,
    val detail: String
)

/** Xbox map actions with measured crosshair feedback and a separate HUD landing fix. */
class ScriptedMapTeleporter(
    private val executor: ShizukuExecutor,
    private val extractor: GenshinFrameFeatureExtractor,
    private val localizer: MinimapLocalizer? = null
) {
    suspend fun teleportToAnchor(
        currentPos: NavPoint,
        targetAnchor: TeyvatNavAnchor,
        verifyOpenMap: ((Bitmap) -> Boolean)? = null,
        onStatus: (String) -> Unit = {}
    ): MapTeleportResult {
        if (localizer == null || currentPos.mapId != 2 || currentPos.layer != 0 ||
            targetAnchor.mapId != 2 || targetAnchor.layer != 0) {
            return MapTeleportResult(false, currentPos, "当前图层无可用的地图定位底图")
        }
        onStatus("打开大地图准备传送至「${targetAnchor.displayName}」...")
        if (!openWorldMap()) {
            return MapTeleportResult(false, currentPos, "未能通过手柄打开提瓦特大地图")
        }
        if (verifyOpenMap != null) {
            val frame = captureBitmap() ?: return MapTeleportResult(false, currentPos, "地图复核无画面")
            val verified = try { verifyOpenMap(frame) && !isTeleportDrawerVisible(frame) }
                finally { frame.recycle() }
            if (!verified) return MapTeleportResult(false, currentPos, "未确认无抽屉大地图，停止跨区输入")
        }
        return teleportFromMap(currentPos, targetAnchor, onStatus, true)
    }

    internal suspend fun teleportFromMap(
        currentPos: NavPoint, targetAnchor: TeyvatNavAnchor, onStatus: (String) -> Unit, allowRegionJump: Boolean = false,
        landmarks: List<TeyvatNavAnchor> = emptyList(),
        confirmWaypoint: ((Bitmap) -> Boolean)? = null,
        waypointFirst: ((Bitmap) -> Boolean)? = null
    ): MapTeleportResult {
        val localizer = requireNotNull(localizer)
        if (!moveCursor(currentPos, targetAnchor.point, onStatus, smallWaypoint = targetAnchor.kind == "waypoint",
                allowRegionJump = allowRegionJump, landmarks = landmarks)) {
            if (allowRegionJump) closeMapToOpenWorld()
            return MapTeleportResult(false, currentPos, "地图定位或准星对齐未通过")
        }
        tapButton(UhidVirtualGamepad.BTN_B, 130L)
        delay(700L)
        val selected = captureBitmap() ?: return MapTeleportResult(false, currentPos, "无法复核选择")
        val list = (targetAnchor.kind == "statue" && isStatueFirstChoice(selected)) ||
            (targetAnchor.kind == "waypoint" && !isTeleportDrawerVisible(selected) && waypointFirst?.invoke(selected) == true)
        val drawer = if (list) {
            selected.recycle()
            onStatus("已核验候选列表首行${targetAnchor.kindLabel}，选择后检查传送详情")
            tapButton(UhidVirtualGamepad.BTN_B, 130L)
            delay(750)
            captureBitmap()
        } else selected
        val drawerOpened = drawer != null && try {
            isTeleportDrawerVisible(drawer) && (isTeleportHeaderIconPresent(drawer) || confirmWaypoint?.invoke(drawer) == true)
        } finally {
            drawer.recycle()
        }
        if (!drawerOpened) {
            if (landmarks.isNotEmpty()) return MapTeleportResult(false,currentPos,"委托锚点详情未核实，暂停输入")
            // Safely close map back to open world
            closeMapToOpenWorld()
            return MapTeleportResult(false, currentPos, "地图准星附近未吸附到已解锁传送锚点，已安全退出地图")
        }

        onStatus("已核验「${targetAnchor.displayName}」传送详情，等待落地定位")
        tapButton(UhidVirtualGamepad.BTN_B, 140L)
        delay(2200)
        for (poll in 1..28) {
            val bmp = captureBitmap()
            if (bmp != null) {
                try {
                    val feat = extractor.extract(bmp)
                    if (feat.isOpenWorld) {
                        val heading = kotlin.math.atan2(feat.headingSin.toDouble(), feat.headingCos.toDouble())
                        val fix = localizer.localize(bmp, targetAnchor.point, heading)
                        if (fix != null && fix.ncc >= .65f && fix.pos.distanceTo(targetAnchor.point) <= 40f) {
                            return MapTeleportResult(true, fix.pos,
                                "传送落地已定位 (${fix.pos.x}, ${fix.pos.y}) NCC=${fix.ncc}")
                        }
                    }
                } finally {
                    bmp.recycle()
                }
            }
            delay(500)
        }
        return MapTeleportResult(false, currentPos, "未在目标锚点附近确认落地位置")
    }

    /**
     * Opens the World Map (which Genshin automatically centers on the player's exact live `(x, y)`),
     * detects all visible cyan Waypoint/Statue icons around screen center, matches their relative
     * constellation against official map anchors near [priorPos], and returns an absolute GPS fix
     * (`±12` map units) before closing the map cleanly.
     */
    suspend fun relocalizeViaWorldMap(
        priorPos: NavPoint,
        anchors: List<TeyvatNavAnchor>,
        searchRadiusUnits: Float = 950f,
        onStatus: (String) -> Unit = {}
    ): NavPoint? {
        onStatus("打开大地图执行锚点星座全局 GPS 定位...")
        if (!openWorldMap()) return null
        delay(250)
        val bmp = captureBitmap()
        // Close World Map AND Paimon Menu cleanly back to Open World (from Paimon Menu, World Map takes 2x A!)
        closeMapToOpenWorld()
        if (bmp == null) return null
        return try {
            val detectedPx = findAllAnchorIconOffsetsPx(bmp)
            val estimate = if (detectedPx.size >= 3)
                matchConstellationToPosition(detectedPx, priorPos, anchors, searchRadiusUnits)
                else null
            val w = bmp.width
            val h = bmp.height
            val pixels = IntArray(w * h)
            bmp.getPixels(pixels, 0, w, 0, 0, w, h)
            // A crosshair is only a prior. Always require a new minimap fix after closing.
            val registration = localizer?.region(estimate ?: priorPos)?.worldMap?.locate(pixels, w, h, estimate ?: priorPos,
                radius = if (estimate != null) 220f else searchRadiusUnits.coerceAtMost(1400f))
            when {
                registration != null && registration.score >= .69f -> registration.center
                localizer != null && searchRadiusUnits >= 1400f ->
                    localizer.extraTiles?.recover(localizer, pixels, w, h)?.center
                else -> null
            }
        } finally {
            bmp.recycle()
        }
    }

    /**
     * Places a custom Map Pin directly at `(targetPos.x, targetPos.y)` using Native Xbox Controller
     * inputs (`Start → 地图 → Pan → B 标记 → B 确认 → A 离开`), giving a persistent visual marker on
     * both the World Map and Minimap.
     */
    suspend fun placeCustomMapPin(
        currentPos: NavPoint,
        targetPos: NavPoint,
        onStatus: (String) -> Unit = {}
    ): Boolean {
        if (localizer == null || currentPos.mapId != 2 || currentPos.layer != 0 ||
            targetPos.mapId != 2 || targetPos.layer != 0) return false
        onStatus("打开大地图并在目标点 (${targetPos.x.toInt()}, ${targetPos.y.toInt()}) 放置自定义标记...")
        if (!openWorldMap()) return false

        if (!moveCursor(currentPos, targetPos, onStatus)) {
            tapButton(UhidVirtualGamepad.BTN_A, 120L)
            return false
        }

        // Press B (标记) -> verify parchment Pin Picker drawer opens AND is NOT a Teleport Drawer!
        tapButton(UhidVirtualGamepad.BTN_B, 140L)
        delay(700)
        val bmp = captureBitmap()
        var pinConfirmed = false
        if (bmp != null) {
            val (drawerOpen, isTeleportHeader) = try {
                isTeleportDrawerVisible(bmp) to isTeleportHeaderIconPresent(bmp)
            } finally {
                bmp.recycle()
            }
            if (drawerOpen && !isTeleportHeader) {
                tapButton(UhidVirtualGamepad.BTN_B, 140L)
                delay(500)
                pinConfirmed = true
            } else if (drawerOpen && isTeleportHeader) {
                // Safety guard: never accidentally teleport during Pin placement! Cancel with A.
                tapButton(UhidVirtualGamepad.BTN_A, 140L)
                delay(450)
            }
        }
        // Close map cleanly back to open world
        tapButton(UhidVirtualGamepad.BTN_A, 140L)
        delay(700)
        return pinConfirmed
    }

    private suspend fun openWorldMap(): Boolean {
        for (attempt in 1..2) {
            // Wait until Genshin finishes reconnecting and open world is truly interactive
            waitForCleanOpenWorld(timeoutMs = 7_000L)
            // Deterministic Native Xbox sequence: START -> Paimon Menu -> 2x DOWN, 2x RIGHT (地图) -> B
            tapButton(UhidVirtualGamepad.BTN_START, 140L)
            delay(950)
            val navSteps = listOf(0f to 1f, 0f to 1f, 1f to 0f, 1f to 0f)
            for ((lx, ly) in navSteps) {
                executor.gamepadSetState(lx = lx, ly = ly)
                delay(130)
                executor.gamepadReset()
                delay(180)
            }
            tapButton(UhidVirtualGamepad.BTN_B, 140L)
            delay(1300)

            val bmp = captureBitmap() ?: return true
            val opened = try {
                !extractor.extract(bmp).isOpenWorld
            } finally {
                bmp.recycle()
            }
            if (opened) return true
            // Dismiss any partial menu before retry
            tapButton(UhidVirtualGamepad.BTN_A, 130L)
            delay(600)
        }
        return false
    }

    private suspend fun waitForCleanOpenWorld(timeoutMs: Long) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val bmp = captureBitmap()
            if (bmp != null) {
                val ready = try {
                    extractor.extract(bmp).isOpenWorld && !isCenterReconnectDialogVisible(bmp)
                } finally {
                    bmp.recycle()
                }
                if (ready) {
                    delay(400)
                    return
                }
            }
            delay(450)
        }
    }

    private suspend fun moveCursor(start: NavPoint, goal: NavPoint, onStatus: (String) -> Unit,
                                   smallWaypoint: Boolean = false, allowRegionJump: Boolean = true,
                                   landmarks: List<TeyvatNavAnchor> = emptyList()): Boolean {
        val atlas = localizer ?: return false
        if (start.mapId != 2 || goal.mapId != 2 || start.layer != 0 || goal.layer != 0) return false
        val controller = WorldMapController(goal, smallWaypoint)
        var prior = start
        var scale: Float? = null
        var misses = 0
        var aligned = 0
        var radius = 240f
        var jumpedToMondstadt = false
        for (tick in 1..32) {
            val bmp = captureBitmap() ?: return false
            val fix = try {
                val pixels = IntArray(bmp.width * bmp.height)
                bmp.getPixels(pixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)
                if (landmarks.isEmpty()) atlas.region(prior).worldMap.locate(pixels, bmp.width, bmp.height, prior, scale, radius)
                else CommissionMap.locate(bmp,landmarks,prior)
            } finally {
                bmp.recycle()
            }
            // A direct pan from western Natlan to Mondstadt crosses an uncharted
            // section with no atlas texture. Use the existing region selector once,
            // only from a measured far-away origin. Re-register before further input.
            val distantMondstadt = tick == 1 && fix != null && fix.score >= .68f &&
                fix.center.distanceTo(goal) > 6000f && goal.distanceTo(NavPoint(250f,150f)) < 1200f &&
                allowRegionJump && landmarks.isEmpty()
            if (fix == null || distantMondstadt) {
                aligned = 0
                executor.gamepadReset()
                if (allowRegionJump && !jumpedToMondstadt && tick <= 2) {
                    // Opened on a region outside the surface atlas (e.g. Snezhnaya / Nod-Krai / Fontaine / Natlan):
                    // press Y (Region Selector), clamp Left Stick to top-left cell (6x UP, 2x LEFT = 蒙德), then press B!
                    jumpedToMondstadt = true
                    onStatus("跨区定位，尝试切换至蒙德后重新匹配地图...")
                    tapButton(UhidVirtualGamepad.BTN_Y, 140L)
                    delay(750L)
                    val toTopLeft = listOf(
                        0f to -1f, 0f to -1f, 0f to -1f, 0f to -1f, 0f to -1f, 0f to -1f,
                        -1f to 0f, -1f to 0f
                    )
                    for ((lx, ly) in toTopLeft) {
                        executor.gamepadSetState(lx = lx, ly = ly)
                        delay(110L)
                        executor.gamepadReset()
                        delay(140L)
                    }
                    tapButton(UhidVirtualGamepad.BTN_B, 140L)
                    delay(1100L)
                    prior = NavPoint(250f, 150f)
                    scale = null
                    radius = 900f
                    continue
                }
                onStatus("地图定位丢失，停止摇杆等待重定位")
                if (++misses >= 3) return false
                scale = null
                delay(420)
                continue
            }
            misses = 0
            prior = fix.center
            scale = fix.pxPerUnit
            val remaining = prior.distanceTo(goal)
            val pulse = controller.next(fix)
            onStatus("准星=(${prior.x},${prior.y}) 目标=(${goal.x},${goal.y}) 距离=${remaining.toInt()} " +
                "缩放=$scale 匹配=${fix.score} 指令=$pulse")
            if (controller.blocked) return false
            // After reaching <=6px once (aligned == 1), Genshin's Xbox World Map magnetically snaps
            // the crosshair onto the waypoint icon center (~5-9px from raw catalog coords).
            // Accept the settled snap within 11px and let isTeleportDrawerVisible verify selection.
            if (pulse == null || (aligned >= 1 && remaining * fix.pxPerUnit <= 11f && fix.score >= 0.70f)) {
                if (++aligned >= 2) return true
                radius = 60f
                delay(260)
                continue
            }
            aligned = 0
            radius = (pulse.ms * 1.1f / scale + 96f).coerceAtMost(1400f)
            try {
                executor.gamepadSetState(lx = pulse.lx, ly = pulse.ly)
                delay(pulse.ms)
            } finally {
                executor.gamepadReset()
            }
            delay(360L)
        }
        return false
    }

    private suspend fun closeMapToOpenWorld() {
        for (exitTry in 1..4) {
            tapButton(UhidVirtualGamepad.BTN_A, 140L)
            delay(650L)
            val check = captureBitmap() ?: break
            val inWorld = try {
                extractor.extract(check).isOpenWorld
            } finally {
                check.recycle()
            }
            if (inWorld) return
        }
    }

    private suspend fun tapButton(mask: Int, holdMs: Long) {
        executor.gamepadSetState(buttonsMask = mask)
        delay(holdMs)
        executor.gamepadReset()
    }

    private suspend fun captureBitmap(): Bitmap? {
        val b64 = executor.captureScreenBase64Jpeg(1280, 82)
        if (b64.isBlank()) return null
        val bytes = Base64.decode(b64, Base64.DEFAULT)
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }

    companion object {
        // Legacy constellation estimator only. Panning measures scale from the current frame.
        const val DEFAULT_MAP_PX_PER_UNIT_AT_1280 = 0.493f

        internal fun isStatueFirstChoice(bmp: Bitmap): Boolean {
            val w = bmp.width
            val h = bmp.height
            fun count(x: Int, y: Int, dx: Int, dy: Int, match: (Int,Int,Int) -> Boolean): Int {
                var n = 0
                for (v in y-dy..y+dy) for (u in x-dx..x+dx) {
                    val c = bmp.getPixel(u*w/1280,v*h/800)
                    if (match(Color.red(c),Color.green(c),Color.blue(c))) n++
                }
                return n
            }
            val disc = count(824,478,10,10) { r,g,b -> b > 180 && g > 165 && b-r > 38 }
            val text = count(909,478,64,11) { r,g,b -> minOf(r,g,b) > 178 }
            val panel = count(1030,478,45,12) { r,g,b -> r < 95 && b < 130 && b > r }
            val marker = count(824,541,12,12) { r,g,b -> minOf(r,g,b) > 175 }
            return disc > 160 && text > 170 && panel > 950 && marker > 85
        }



        /**
         * Finds ALL visible bright cyan Waypoint/Statue/Domain cores across the central World Map viewport,
         * returning `(dxPx, dyPx)` offsets from screen center normalized to a 1280px reference width.
         */
        internal fun findAllAnchorIconOffsetsPx(bmp: Bitmap): List<Pair<Float, Float>> {
            val w = bmp.width
            val h = bmp.height
            val cx = w / 2f
            val cy = h / 2f
            val scaleTo1280 = 1280f / w.coerceAtLeast(1)
            val cellSize = (w * 0.016f).toInt().coerceAtLeast(14)
            val xMin = (w * 0.14f).toInt()
            val xMax = (w * 0.86f).toInt()
            val yMin = (h * 0.12f).toInt()
            val yMax = (h * 0.86f).toInt()
            val gridW = (xMax - xMin) / cellSize + 1
            val gridH = (yMax - yMin) / cellSize + 1
            val counts = IntArray(gridW * gridH)
            val sumX = LongArray(gridW * gridH)
            val sumY = LongArray(gridW * gridH)

            var y = yMin
            while (y < yMax) {
                var x = xMin
                while (x < xMax) {
                    val c = bmp.getPixel(x, y)
                    val r = Color.red(c)
                    val g = Color.green(c)
                    val b = Color.blue(c)
                    if (b > 205 && g > 195 && r < 150 && (b - r) > 75) {
                        val gx = ((x - xMin) / cellSize).coerceIn(0, gridW - 1)
                        val gy = ((y - yMin) / cellSize).coerceIn(0, gridH - 1)
                        val idx = gy * gridW + gx
                        counts[idx]++
                        sumX[idx] += x
                        sumY[idx] += y
                    }
                    x += 2
                }
                y += 2
            }

            // Extract raw centroids and merge adjacent cells belonging to the same icon (< 26px apart)
            val rawPts = ArrayList<Triple<Float, Float, Int>>()
            for (idx in counts.indices) {
                val n = counts[idx]
                if (n < 7) continue
                val px = sumX[idx].toFloat() / n
                val py = sumY[idx].toFloat() / n
                // Skip exact center blue player arrow (within 24px of center)
                if (hypot(px - cx, py - cy) * scaleTo1280 < 24f) continue
                rawPts.add(Triple((px - cx) * scaleTo1280, (py - cy) * scaleTo1280, n))
            }
            rawPts.sortByDescending { it.third }
            val merged = ArrayList<Pair<Float, Float>>()
            for (pt in rawPts) {
                if (merged.none { hypot(it.first - pt.first, it.second - pt.second) < 28f }) {
                    merged.add(pt.first to pt.second)
                }
            }
            return merged
        }

        /**
         * Pure-geometry RANSAC constellation matcher: given observed `(dxPx, dyPx)` offsets of nearby
         * cyan anchor icons on the player-centered World Map, votes over candidate anchor correspondences
         * near [priorPos] to recover the player's true absolute Teyvat `(x, y)` coordinate!
         */
        internal fun matchConstellationToPosition(
            observedOffsetsPx1280: List<Pair<Float, Float>>,
            priorPos: NavPoint,
            anchors: List<TeyvatNavAnchor>,
            searchRadiusUnits: Float = 950f
        ): NavPoint? {
            if (observedOffsetsPx1280.isEmpty()) return null
            val obsUnits = observedOffsetsPx1280.map { (dxPx, dyPx) ->
                (dxPx / DEFAULT_MAP_PX_PER_UNIT_AT_1280) to (dyPx / DEFAULT_MAP_PX_PER_UNIT_AT_1280)
            }
            val nearby = anchors.filter {
                it.isTeleportable && it.mapId == priorPos.mapId &&
                    hypot(it.x - priorPos.x, it.y - priorPos.y) <= searchRadiusUnits + 850f
            }
            if (nearby.isEmpty()) return null

            var bestInliers = 0
            var bestScore = Float.POSITIVE_INFINITY
            var bestPos: NavPoint? = null

            for ((odx, ody) in obsUnits) {
                for (anchor in nearby) {
                    // Hypothesis: if this observed cyan icon IS `anchor`, player is at `(anchor.x - odx, anchor.y - ody)`
                    val hx = anchor.x - odx
                    val hy = anchor.y - ody
                    val priorErr = hypot(hx - priorPos.x, hy - priorPos.y)
                    if (priorErr > searchRadiusUnits) continue

                    var inliers = 0
                    var sumX = 0f
                    var sumY = 0f
                    var errSum = 0f
                    for ((qdx, qdy) in obsUnits) {
                        val predAx = hx + qdx
                        val predAy = hy + qdy
                        var minD = Float.POSITIVE_INFINITY
                        var bestMatch: TeyvatNavAnchor? = null
                        for (cand in nearby) {
                            val d = hypot(cand.x - predAx, cand.y - predAy)
                            if (d < minD) {
                                minD = d
                                bestMatch = cand
                            }
                        }
                        if (bestMatch != null && minD <= 45f) {
                            inliers++
                            sumX += (bestMatch.x - qdx)
                            sumY += (bestMatch.y - qdy)
                            errSum += minD
                        }
                    }

                    if (inliers >= 2 || (obsUnits.size == 1 && inliers == 1)) {
                        val avgErr = errSum / inliers
                        val rankScore = avgErr + priorErr * 0.04f - inliers * 35f
                        if (inliers > bestInliers || (inliers == bestInliers && rankScore < bestScore)) {
                            bestInliers = inliers
                            bestScore = rankScore
                            bestPos = NavPoint(
                                x = sumX / inliers,
                                y = sumY / inliers,
                                mapId = priorPos.mapId,
                                layer = priorPos.layer,
                                z = priorPos.z
                            )
                        }
                    }
                }
            }
            return bestPos
        }

        /**
         * Detects the warm beige Teleport Drawer panel on the right side (`x: 0.72..0.96, y: 0.16..0.82`)
         * that appears when pressing B on an unlocked Waypoint / Statue / Domain.
         */
        internal fun isTeleportDrawerVisible(bmp: Bitmap): Boolean {
            val w = bmp.width
            val h = bmp.height
            var parchment = 0
            var total = 0
            var y = (h * 0.16f).toInt()
            val y1 = (h * 0.82f).toInt()
            val x0 = (w * 0.72f).toInt()
            val x1 = (w * 0.96f).toInt()
            while (y < y1) {
                var x = x0
                while (x < x1) {
                    val c = bmp.getPixel(x, y)
                    val r = Color.red(c)
                    val g = Color.green(c)
                    val b = Color.blue(c)
                    total++
                    // Warm Genshin parchment panel (daytime #E5DEC9~#F0EAD8 and dimmed semi-transparent #B5B2A5+)
                    if (r in 165..248 && g in 160..242 && b in 135..228 && (r - b) in 4..55) {
                        parchment++
                    }
                    x += 8
                }
                y += 8
            }
            return total > 0 && (parchment.toFloat() / total) > 0.26f
        }

        /**
         * Distinguishes a Teleport/Boss Drawer (which renders a bright cyan/blue icon badge at top-left
         * of the right drawer header `x: 0.68..0.73, y: 0.015..0.065`) from the Custom Pin Picker Drawer
         * (`添加标记`, which has a neutral brown/white header without a glowing cyan anchor icon).
         */
        internal fun isTeleportHeaderIconPresent(bmp: Bitmap): Boolean =
            hasTeleportHeaderIcon(bmp.width, bmp.height) { x, y -> bmp.getPixel(x, y) }

        internal inline fun hasTeleportHeaderIcon(w: Int, h: Int, pixel: (Int, Int) -> Int): Boolean {
            var cyan = 0
            var y = (h * 0.015f).toInt()
            val y0 = y
            val y1 = (h * 0.068f).toInt()
            val x0 = (w * 0.68f).toInt()
            val x1 = (w * 0.73f).toInt()
            while (y < y1) {
                var x = x0
                while (x < x1) {
                    val c = pixel(x, y)
                    val r = c shr 16 and 255
                    val g = c shr 8 and 255
                    val b = c and 255
                    if (b > 175 && g > 145 && r < 145 && (b - r) > 45) cyan++
                    x++
                }
                y++
            }
            // The old 16/672 samples at 1280x800 became only 14 hits at
            // 960x600. Preserve the area ratio and avoid subsampling aliasing.
            val area = (x1 - x0) * (y1 - y0)
            return cyan >= 8 && cyan * 42 >= area
        }

        /**
         * Finds the closest unlocked Teleport Waypoint / Statue of the Seven cyan-core icon
         * within a ±150px window around the map center crosshair `(w/2, h/2)`.
         */
        internal fun isCenterReconnectDialogVisible(bmp: Bitmap): Boolean {
            // Genshin's dark slate-blue reconnect dialog ("重新连接服务器") occupies x: 0.34..0.66, y: 0.46..0.54
            val w = bmp.width
            val h = bmp.height
            var slate = 0
            var total = 0
            var y = (h * 0.46f).toInt()
            val y1 = (h * 0.54f).toInt()
            val x0 = (w * 0.34f).toInt()
            val x1 = (w * 0.66f).toInt()
            while (y < y1) {
                var x = x0
                while (x < x1) {
                    val c = bmp.getPixel(x, y)
                    val r = Color.red(c)
                    val g = Color.green(c)
                    val b = Color.blue(c)
                    total++
                    if (r in 38..78 && g in 44..88 && b in 56..106 && b >= r + 6) {
                        slate++
                    }
                    x += 8
                }
                y += 8
            }
            return total > 0 && (slate.toFloat() / total) > 0.55f
        }

        internal fun findNearestAnchorIconOffsetPx(bmp: Bitmap): Pair<Int, Int>? {
            val cx = bmp.width / 2
            val cy = bmp.height / 2
            val radius = (min(bmp.width, bmp.height) * 0.28f).toInt().coerceIn(130, 230)

            // Cluster bright cyan waypoint/statue cores (skip exact white crosshair ring)
            val cellSize = 14
            val gridW = (radius * 2) / cellSize + 1
            val counts = IntArray(gridW * gridW)
            val sumX = IntArray(gridW * gridW)
            val sumY = IntArray(gridW * gridW)

            var y = (cy - radius).coerceAtLeast(0)
            val yMax = (cy + radius).coerceAtMost(bmp.height - 1)
            val xMin = (cx - radius).coerceAtLeast(0)
            val xMax = (cx + radius).coerceAtMost(bmp.width - 1)

            while (y <= yMax) {
                var x = xMin
                while (x <= xMax) {
                    val c = bmp.getPixel(x, y)
                    val r = Color.red(c)
                    val g = Color.green(c)
                    val b = Color.blue(c)
                    // Bright glowing cyan diamond/orb of unlocked Waypoint, Statue, or Domain
                    if (b > 205 && g > 195 && r < 150 && (b - r) > 75) {
                        val gx = ((x - xMin) / cellSize).coerceIn(0, gridW - 1)
                        val gy = ((y - (cy - radius)) / cellSize).coerceIn(0, gridW - 1)
                        val idx = gy * gridW + gx
                        counts[idx]++
                        sumX[idx] += x
                        sumY[idx] += y
                    }
                    x += 2
                }
                y += 2
            }

            var bestOffset: Pair<Int, Int>? = null
            var bestScore = Float.MAX_VALUE
            for (idx in counts.indices) {
                val n = counts[idx]
                if (n < 6) continue
                val ax = sumX[idx] / n
                val ay = sumY[idx] / n
                val dx = ax - cx
                val dy = ay - cy
                val d = hypot(dx.toFloat(), dy.toFloat())
                // Prefer clusters closest to center with solid cyan core
                val score = d - min(n, 30) * 0.6f
                if (score < bestScore) {
                    bestScore = score
                    bestOffset = dx to dy
                }
            }
            return bestOffset
        }
    }
}
