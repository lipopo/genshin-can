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

/**
 * Scripted closed-loop World Map teleporter driven 100% by Native Xbox Controller inputs
 * over Shizuku `/dev/uhid`:
 * 1. Opens Map deterministically (`Start` -> `2x Down, 2x Right` -> `B`).
 * 2. Pans quantitatively along `(dx, dy)` using calibrated pan velocity (`1500 map_units/stick-sec`).
 * 3. Visually detects nearest Teleport Waypoint / Statue of the Seven near screen center `(640, 400)`
 *    and micro-nudges Left Stick so Genshin's magnetic cursor locks cleanly onto it.
 * 4. Presses `B`, verifies the warm parchment Teleport Drawer opened on the right panel,
 *    presses `B` again to confirm teleport, and waits for loading screen -> safe landing (`open_world == 1`).
 */
class ScriptedMapTeleporter(
    private val executor: ShizukuExecutor,
    private val extractor: GenshinFrameFeatureExtractor
) {
    suspend fun teleportToAnchor(
        currentPos: NavPoint,
        targetAnchor: TeyvatNavAnchor,
        onStatus: (String) -> Unit = {}
    ): MapTeleportResult {
        val layerTag = if (targetAnchor.isUnderground) " [${targetAnchor.layerEnum.zhLabel}]" else ""
        onStatus("打开大地图准备传送至「${targetAnchor.displayName}」$layerTag...")
        if (!openWorldMap()) {
            return MapTeleportResult(false, currentPos, "未能通过手柄打开提瓦特大地图")
        }

        // Cross-SubMap switch (e.g. Teyvat <-> Chasm Underground / Enkanomiya / Sea of Bygone Eras)
        val switchedSubMap = if (currentPos.mapId != targetAnchor.mapId) {
            onStatus("检测到跨子图目标，按 Y 打开地图切换菜单前往 mapId=${targetAnchor.mapId}...")
            switchSubMapOnOpenMap(targetAnchor.mapId)
        } else {
            false
        }

        val effectiveStart = if (switchedSubMap) NavPoint(0f, 0f, mapId = targetAnchor.mapId) else currentPos
        val dx = targetAnchor.x - effectiveStart.x
        val dy = targetAnchor.y - effectiveStart.y
        val totalDist = hypot(dx, dy)

        // Zoom out briefly for very long cross-region jumps (> 2400 map units), then zoom back in
        val zoomedOut = totalDist > 2400f
        if (zoomedOut) {
            onStatus("跨区远距传送（${totalDist.toInt()} 单位），先缩小地图加速平移...")
            holdTrigger(rt = 1f, durationMs = 700L)
            delay(250)
        }

        val panSpeed = if (zoomedOut) PAN_SPEED_ZOOMED_OUT_UNITS_PER_SEC else PAN_SPEED_DEFAULT_UNITS_PER_SEC
        onStatus("平移大地图至目标锚点 (Δx=${dx.toInt()}, Δy=${dy.toInt()})...")
        panByDeltaUnits(dx, dy, panSpeed)
        delay(300)

        if (zoomedOut) {
            holdTrigger(lt = 1f, durationMs = 700L)
            delay(300)
        }

        // Visual magnetic snap: find nearest bright waypoint/statue icon near screen center and nudge onto it
        for (attempt in 1..4) {
            val bmp = captureBitmap() ?: break
            val snapOffset = try {
                findNearestAnchorIconOffsetPx(bmp)
            } finally {
                bmp.recycle()
            }
            if (snapOffset == null) break
            val (errX, errY) = snapOffset
            val errDist = hypot(errX.toFloat(), errY.toFloat())
            if (errDist <= 18f) break
            onStatus("视觉微调准星吸附锚点（偏差 ${errDist.toInt()}px）...")
            nudgeByPixels(errX.toFloat(), errY.toFloat())
            delay(250)
        }

        // Try selecting anchor (B) and visually confirming the right-hand Teleport Drawer opened
        var drawerOpened = false
        val microSpiral = arrayOf(0f to 0f, 22f to 0f, -44f to 0f, 22f to 22f, 0f to -44f)
        for ((nx, ny) in microSpiral) {
            if (nx != 0f || ny != 0f) {
                nudgeByPixels(nx, ny)
                delay(220)
            }
            tapButton(UhidVirtualGamepad.BTN_B, 130L)
            delay(650)
            val bmp = captureBitmap()
            if (bmp != null) {
                val isDrawer = try {
                    isTeleportDrawerVisible(bmp)
                } finally {
                    bmp.recycle()
                }
                if (isDrawer) {
                    drawerOpened = true
                    break
                }
            }
        }

        if (!drawerOpened) {
            // Safely close map back to open world
            tapButton(UhidVirtualGamepad.BTN_A, 130L)
            delay(400)
            tapButton(UhidVirtualGamepad.BTN_A, 130L)
            return MapTeleportResult(false, currentPos, "地图准星附近未吸附到已解锁传送锚点，已安全退出地图")
        }

        // Confirm Teleport (press B while Teleport Drawer is open; for multi-layer underground clusters
        // where a layered sub-list opens, press B once to pick the underground anchor, then B again to teleport)
        if (targetAnchor.isUnderground) {
            onStatus("已锁定地下/分层目标「${targetAnchor.displayName}」，展开分层抽屉并按 B 确认传送...")
            tapButton(UhidVirtualGamepad.BTN_B, 140L)
            delay(550)
            val checkAfterB = captureBitmap()
            if (checkAfterB != null) {
                val stillDrawer = try {
                    isTeleportDrawerVisible(checkAfterB)
                } finally {
                    checkAfterB.recycle()
                }
                if (stillDrawer) {
                    tapButton(UhidVirtualGamepad.BTN_B, 140L)
                }
            }
        } else {
            onStatus("已锁定「${targetAnchor.displayName}」，按下 B 确认传送并等待加载落地...")
            tapButton(UhidVirtualGamepad.BTN_B, 140L)
        }

        // Wait for loading screen to finish and open world to become active (up to 16s)
        delay(2200)
        var landed = false
        for (poll in 1..28) {
            val bmp = captureBitmap()
            if (bmp != null) {
                val feat = try {
                    extractor.extract(bmp)
                } finally {
                    bmp.recycle()
                }
                if (feat.isOpenWorld) {
                    landed = true
                    break
                }
            }
            delay(500)
        }

        return if (landed) {
            MapTeleportResult(
                success = true,
                landedPos = targetAnchor.point,
                detail = "已成功传送并落地至「${targetAnchor.displayName}」(${targetAnchor.x.toInt()}, ${targetAnchor.y.toInt()})"
            )
        } else {
            MapTeleportResult(false, currentPos, "传送后等待大世界加载超时")
        }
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
        for (exitTry in 1..3) {
            tapButton(UhidVirtualGamepad.BTN_A, 140L)
            delay(650)
            val check = captureBitmap() ?: break
            val inWorld = try {
                extractor.extract(check).isOpenWorld
            } finally {
                check.recycle()
            }
            if (inWorld) break
        }
        if (bmp == null) return null
        return try {
            val detectedPx = findAllAnchorIconOffsetsPx(bmp)
            matchConstellationToPosition(detectedPx, priorPos, anchors, searchRadiusUnits)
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
        onStatus("打开大地图并在目标点 (${targetPos.x.toInt()}, ${targetPos.y.toInt()}) 放置自定义标记...")
        if (!openWorldMap()) return false

        val dx = targetPos.x - currentPos.x
        val dy = targetPos.y - currentPos.y
        val totalDist = hypot(dx, dy)
        val zoomedOut = totalDist > 2400f
        if (zoomedOut) {
            holdTrigger(rt = 1f, durationMs = 700L)
            delay(250)
        }
        val panSpeed = if (zoomedOut) PAN_SPEED_ZOOMED_OUT_UNITS_PER_SEC else PAN_SPEED_DEFAULT_UNITS_PER_SEC
        panByDeltaUnits(dx, dy, panSpeed)
        delay(320)
        if (zoomedOut) {
            holdTrigger(lt = 1f, durationMs = 700L)
            delay(250)
        }

        // Guard against magnetic snap onto an existing Waypoint/Statue/Domain icon (68px clearance!)
        // so pressing B deterministically opens Custom Pin Picker ("添加标记") instead of Teleport Drawer!
        for (clearTry in 1..3) {
            val checkBmp = captureBitmap() ?: break
            val nearAnchor = try {
                findNearestAnchorIconOffsetPx(checkBmp)
            } finally {
                checkBmp.recycle()
            }
            if (nearAnchor == null) break
            val anchorDist = hypot(nearAnchor.first.toFloat(), nearAnchor.second.toFloat())
            if (anchorDist >= 68f) break
            val awayX = if (abs(dx) > 5f || abs(dy) > 5f) dx else -nearAnchor.first.toFloat()
            val awayY = if (abs(dx) > 5f || abs(dy) > 5f) dy else -nearAnchor.second.toFloat()
            val awayLen = hypot(awayX, awayY).coerceAtLeast(1f)
            nudgeByPixels((awayX / awayLen) * 74f, (awayY / awayLen) * 74f)
            delay(280)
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

    /**
     * Switches between independent Genshin sub-maps (e.g., 提瓦特 ↔ 渊下宫 / 层岩巨渊·地下矿区 / 旧日之海 / 远古圣山)
     * via the Native Xbox World Map `Y` (选区切换) drawer.
     */
    private suspend fun switchSubMapOnOpenMap(targetMapId: Int): Boolean {
        tapButton(UhidVirtualGamepad.BTN_Y, 140L)
        delay(750)
        // Map list order in Genshin's Y-menu puts independent sub-maps at the bottom of the region selector
        val downSteps = when (targetMapId) {
            7 -> 8   // 渊下宫
            9 -> 9   // 层岩巨渊·地下矿区
            34 -> 10 // 旧日之海
            36 -> 11 // 远古圣山
            else -> 0 // 提瓦特主图 (蒙德/璃月)
        }
        repeat(downSteps) {
            executor.gamepadSetState(dpad = UhidVirtualGamepad.DPAD_DOWN)
            delay(90)
            executor.gamepadReset()
            delay(110)
        }
        tapButton(UhidVirtualGamepad.BTN_B, 140L)
        delay(1200)
        return true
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

    private suspend fun panByDeltaUnits(dx: Float, dy: Float, unitsPerSec: Float) {
        val dist = hypot(dx, dy)
        if (dist < 15f) return
        val totalSec = dist / unitsPerSec
        val ux = (dx / dist).coerceIn(-1f, 1f)
        val uy = (dy / dist).coerceIn(-1f, 1f)

        var remainMs = (totalSec * 1000f).toLong().coerceIn(40L, 12_000L)
        while (remainMs > 0L) {
            val chunk = min(remainMs, 750L)
            executor.gamepadSetState(lx = ux, ly = uy)
            delay(chunk)
            executor.gamepadReset()
            remainMs -= chunk
            if (remainMs > 0L) delay(80)
        }
    }

    private suspend fun nudgeByPixels(dxPx: Float, dyPx: Float) {
        val distPx = hypot(dxPx, dyPx)
        if (distPx < 5f) return
        val ux = (dxPx / distPx).coerceIn(-1f, 1f)
        val uy = (dyPx / distPx).coerceIn(-1f, 1f)
        val mag = if (distPx < 45f) 0.45f else 0.75f
        val durationMs = ((distPx / (PAN_SPEED_DEFAULT_PX_PER_SEC * mag)) * 1000f)
            .toLong()
            .coerceIn(35L, 450L)
        executor.gamepadSetState(lx = ux * mag, ly = uy * mag)
        delay(durationMs)
        executor.gamepadReset()
    }

    private suspend fun holdTrigger(lt: Float = 0f, rt: Float = 0f, durationMs: Long) {
        executor.gamepadSetState(lt = lt, rt = rt)
        delay(durationMs)
        executor.gamepadReset()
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
        // Real-device calibrated on HA1XTDAB (Genshin 7.3.0 Native Xbox Controller World Map):
        // At default zoom (1280x800): lx=1.0 pans ~760 px/sec ≈ ~1500 official map_units/sec!
        const val PAN_SPEED_DEFAULT_UNITS_PER_SEC = 1500f
        const val PAN_SPEED_ZOOMED_OUT_UNITS_PER_SEC = 3400f
        const val PAN_SPEED_DEFAULT_PX_PER_SEC = 760f
        // Calibrated on HA1XTDAB 1280x800 default-zoom World Map: Dawn Winery -> Windrise (690 units = 340px)
        const val DEFAULT_MAP_PX_PER_UNIT_AT_1280 = 0.493f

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
                    // Warm Genshin parchment panel (#E5DEC9 ~ #F0EAD8)
                    if (r in 195..248 && g in 185..242 && b in 160..228 && (r - b) in 5..45) {
                        parchment++
                    }
                    x += 8
                }
                y += 8
            }
            return total > 0 && (parchment.toFloat() / total) > 0.42f
        }

        /**
         * Distinguishes a Teleport/Boss Drawer (which renders a bright cyan/blue icon badge at top-left
         * of the right drawer header `x: 0.68..0.73, y: 0.015..0.065`) from the Custom Pin Picker Drawer
         * (`添加标记`, which has a neutral brown/white header without a glowing cyan anchor icon).
         */
        internal fun isTeleportHeaderIconPresent(bmp: Bitmap): Boolean {
            val w = bmp.width
            val h = bmp.height
            var cyan = 0
            var y = (h * 0.015f).toInt()
            val y1 = (h * 0.068f).toInt()
            val x0 = (w * 0.68f).toInt()
            val x1 = (w * 0.73f).toInt()
            while (y < y1) {
                var x = x0
                while (x < x1) {
                    val c = bmp.getPixel(x, y)
                    val r = Color.red(c)
                    val g = Color.green(c)
                    val b = Color.blue(c)
                    if (b > 175 && g > 145 && r < 145 && (b - r) > 45) cyan++
                    x += 2
                }
                y += 2
            }
            return cyan >= 16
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
