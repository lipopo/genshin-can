package com.teyvat.companion.core.shizuku

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** Read the full HUD band. A single scan line misses the left edge at critical HP. */
internal fun readActiveHpRatio(pixels: IntArray, w: Int, h: Int): Float {
    // Compression spreads the first few red pixels into the dark bar. Require a
    // contiguous run at the HUD origin, so distant red scenery cannot inflate it.
    var redRows = 0
    var width = 0
    for (y in (h * .922f).toInt() until (h * .933f).toInt()) {
        var start = -1
        for (x in (w * .40f).toInt() until (w * .448f).toInt()) {
            val c = pixels[y * w + x]
            val r = c shr 16 and 255
            if (r > 157 && r - (c shr 8 and 255) > 85 && r - (c and 255) > 50) {
                if (start < 0) start = x
                if (start > w * .406f) break
                if (x - start == 2) redRows++
                width = maxOf(width, x - start + 1)
            } else if (start >= 0) break
        }
    }
    if (redRows >= 2) return (width / (w * .20f)).coerceIn(.02f, .26f)

    // Calibrated core-row HP bar reader (stride=1 strictly inside the 6px bar band y=0.923..0.932):
    // Excludes bright sunlit grass immediately above (y<0.922) and below (y>0.932) the HP track,
    // bridges center white "7029/20082" digits, and takes the true median across core bar rows.
    val maxTextGap = maxOf(10, (24f * w / 960f).toInt())
    val rowWidths = IntArray(32)
    var rowCount = 0
    var coreRedRows = 0
    val yStart = (h * .923f).toInt().coerceIn(0, h - 1)
    val yEnd = (h * .932f).toInt().coerceIn(yStart + 1, h)
    val xStart = (w * .392f).toInt().coerceIn(0, w - 1)
    val xEnd = (w * .612f).toInt().coerceIn(xStart + 1, w)
    for (y in yStart until yEnd) {
        val rowOff = y * w
        var firstX = -1
        var lastX = -1
        var greenCnt = 0
        var redCnt = 0
        for (x in xStart until xEnd) {
            val pixel = pixels[rowOff + x]
            val r = pixel shr 16 and 255
            val g = pixel shr 8 and 255
            val b = pixel and 255
            val isBarGreen = g >= 180 && r in 88..208 && b <= 105 && (g - b) >= 92 && (g - r) >= 14
            val isBarRed = r >= 175 && g <= 98 && b <= 98 && (r - g) >= 72 && (r - b) >= 60
            if (isBarGreen || isBarRed) {
                if (firstX < 0) {
                    // Reject stray bright grass far to the right of the HP bar origin
                    if (x > (w * .425f).toInt()) break
                    firstX = x
                    lastX = x
                } else if (x - lastX <= maxTextGap) {
                    lastX = x
                } else {
                    break
                }
                if (isBarGreen) greenCnt++ else redCnt++
            }
        }
        val minPix = if (w < 640) 4 else 10
        if (firstX >= 0 && (greenCnt + redCnt) >= minPix && rowCount < rowWidths.size) {
            rowWidths[rowCount++] = lastX - firstX + 1
            if (redCnt > greenCnt * 2) coreRedRows++
        }
    }
    if (rowCount >= 2) {
        // Use the median across all core HP bar rows (rejects 1-2 grass-touched border rows cleanly)
        java.util.Arrays.sort(rowWidths, 0, rowCount)
        val coreWidth = rowWidths[rowCount / 2]
        // Calibrated on real 16:10 frames: 100% HP (19467/19467) = 188px @ 960x600 (0.1958*w, 0.3133*h)
        val fullBarWidth = maxOf(h * .313f, w * .196f)
        val ratio = (coreWidth / fullBarWidth).coerceIn(.03f, 1f)
        return if (coreRedRows * 2 > rowCount) ratio.coerceAtMost(.26f) else ratio
    }

    // Fallback for low-res synthetic frames where bar is dimmer/wider
    val stride = if (w < 640) 1 else 2
    var green = 0
    var red = 0
    var first = w
    var last = -1
    for (y in (h * .915f).toInt() until (h * .940f).toInt() step stride) {
        for (x in (w * .395f).toInt() until (w * .605f).toInt() step stride) {
            val pixel = pixels[y * w + x]
            val r = pixel shr 16 and 255
            val g = pixel shr 8 and 255
            val b = pixel and 255
            when {
                (g > 170 && r > 90 && b < 110 && g > r) -> green++
                (r > 180 && g < 105 && b < 105) -> red++
                else -> continue
            }
            first = minOf(first, x)
            last = maxOf(last, x)
        }
    }
    if (green + red < if (stride == 1) 4 else 6) return 0f
    val fullBarWidth = maxOf(h * .313f, w * .196f)
    val widthRatio = ((last - first + stride) / fullBarWidth).coerceIn(.03f, 1f)
    return if (red > green * 2) widthRatio.coerceAtMost(.26f) else widthRatio
}

/**
 * Compact 28-dimensional 3D/2.5D structured state extracted from a single Genshin Impact frame
 * in Native Xbox Controller mode (`设置 → 控制 → 控制设备 → 手柄`).
 *
 * v3 additions over v2 (24D -> 28D):
 * - [postureSwimming]: deep-water swimming detection (prevents drowning when RB/RT hidden!)
 * - [combatDangerScore]: enemy red HP bar / player HP sudden drop aggro detector
 * - [glintOrResourceScore]: close-range collectible sparkle/glint & interact booster
 * - [layerUndergroundVisual]: enclosed cave/underground ceiling & indoor darkness cue
 */
/**
 * v7.0 motion inertia, Pure-Pursuit road geometry, directional grid water/land lookahead,
 * and Tiny-CNN v2 hazard features (12D -> extends [GenshinFrameFeatures] from 32D to 44D).
 */
data class JevV7MotionContext(
    val prevRx: Float = 0f,
    val prevLy: Float = 0f,
    val yawRateNorm: Float = 0f,
    val cruiseLockRatio: Float = 0f,
    val distToLookaheadNorm: Float = 0f,
    val nextTurnAngleNorm: Float = 0f,
    val crossTrackErrorNorm: Float = 0f,
    val gridAheadWater: Float = 0f,
    val gridLeftSafe: Float = 0f,
    val gridRightSafe: Float = 0f,
    val cnnWaterAheadRisk: Float = 0f,
    val cnnClimbableLedgeScore: Float = 0f
)

/**
 * v8.0 rich tactical decision features (20D -> extends [GenshinFrameFeatures] from 44D to 64D).
 * Directly addresses close-up wall/door/window collision blindness, stamina-vs-hazard feasibility
 * (swim & climb), local revisit/loop detection, and full 3D-CNN geometric telemetry.
 */
data class JevV8TacticalContext(
    val cnnDeadWallRisk: Float = 0f,
    val cnnGroundWalkable: Float = 0.7f,
    val cnnCenterOpenness: Float = 0.7f,
    val cnnDropoffRisk: Float = 0f,
    val cnnLeftMinusRightOpen: Float = 0f,
    val closeWallLeft: Float = 0f,
    val closeWallCenter: Float = 0f,
    val closeWallRight: Float = 0f,
    val torsoObstacleScore: Float = 0f,
    val flowBlockedWhileFwd: Float = 0f,
    val consecutiveBlockedNorm: Float = 0f,
    val localRevisitDensity: Float = 0f,
    val netProgress10sNorm: Float = 0f,
    val staminaTrend: Float = 0f,
    val staminaSwimFeasible: Float = 1f,
    val staminaClimbFeasible: Float = 1f,
    val wallAheadImmediate: Float = 0f,
    val waterEntryRisk: Float = 0f,
    val gridForwardSafe: Float = 0.75f,
    val criticalLowHpFlag: Float = 0f
)

data class GenshinFrameFeatures(
    val headingSin: Float,
    val headingCos: Float,
    val targetBearingNorm: Float,
    val clearFarLeft: Float,
    val clearLeft: Float,
    val clearCenter: Float,
    val clearRight: Float,
    val clearFarRight: Float,
    val upperWallRatio: Float,
    val lowerDropoffRisk: Float,
    val windCurrentScore: Float,
    val minimapRoad: Float,
    val minimapWater: Float,
    val motionFlow: Float,
    val verticalFlow: Float,
    val stuckScore: Float,
    val interactScore: Float,
    val staminaRatio: Float,
    val skillEReady: Float,
    val hpRatio: Float,
    val openWorld: Float,
    val postureAirborne: Float,
    val postureGliding: Float,
    val postureClimbing: Float,
    val postureSwimming: Float = 0f,
    val combatDangerScore: Float = 0f,
    val glintOrResourceScore: Float = 0f,
    val layerUndergroundVisual: Float = 0f,
    val roadAheadLeft: Float = 0f,
    val roadAheadCenter: Float = 0f,
    val roadAheadRight: Float = 0f,
    val postureDiving: Float = 0f,
    val v7: JevV7MotionContext = JevV7MotionContext(),
    val v8: JevV8TacticalContext = JevV8TacticalContext(),
    val extractMs: Long = 0L,
    // Runtime metadata only. The V8/V9 state ABI remains 64 floats.
    val headingObserved: Boolean = false
) {
    val isOpenWorld: Boolean get() = openWorld >= 0.5f
    val isAirborne: Boolean get() = postureAirborne >= 0.5f
    val isGliding: Boolean get() = postureGliding >= 0.5f
    val isClimbing: Boolean get() = postureClimbing >= 0.5f
    val isSwimming: Boolean get() = postureSwimming >= 0.5f
    val isDiving: Boolean get() = postureDiving >= 0.5f
    val isInCombatDanger: Boolean get() = combatDangerScore >= 0.45f
    val isUndergroundVisual: Boolean get() = layerUndergroundVisual >= 0.55f

    val postureLabel: String
        get() = when {
            isDiving -> "潜水"
            isSwimming -> "游泳"
            isGliding -> "滑翔"
            isClimbing -> "攀爬"
            isAirborne -> "腾空"
            else -> "地面"
        }

    fun toFloatArray(): FloatArray = floatArrayOf(
        headingSin, headingCos, targetBearingNorm,
        clearFarLeft, clearLeft, clearCenter, clearRight, clearFarRight,
        upperWallRatio, lowerDropoffRisk, windCurrentScore,
        minimapRoad, minimapWater,
        motionFlow, verticalFlow, stuckScore,
        interactScore, staminaRatio,
        skillEReady, hpRatio,
        openWorld, postureAirborne, postureGliding, postureClimbing,
        postureSwimming, combatDangerScore, glintOrResourceScore, layerUndergroundVisual,
        roadAheadLeft, roadAheadCenter, roadAheadRight, postureDiving,
        v7.prevRx, v7.prevLy, v7.yawRateNorm, v7.cruiseLockRatio,
        v7.distToLookaheadNorm, v7.nextTurnAngleNorm, v7.crossTrackErrorNorm,
        v7.gridAheadWater, v7.gridLeftSafe, v7.gridRightSafe,
        v7.cnnWaterAheadRisk, v7.cnnClimbableLedgeScore,
        v8.cnnDeadWallRisk, v8.cnnGroundWalkable, v8.cnnCenterOpenness, v8.cnnDropoffRisk,
        v8.cnnLeftMinusRightOpen, v8.closeWallLeft, v8.closeWallCenter, v8.closeWallRight,
        v8.torsoObstacleScore, v8.flowBlockedWhileFwd, v8.consecutiveBlockedNorm,
        v8.localRevisitDensity, v8.netProgress10sNorm, v8.staminaTrend,
        v8.staminaSwimFeasible, v8.staminaClimbFeasible, v8.wallAheadImmediate,
        v8.waterEntryRisk, v8.gridForwardSafe, v8.criticalLowHpFlag
    )

    fun summary(): String {
        return String.format(
            java.util.Locale.US,
            "姿态=%s clearC=%.2f wallU=%.2f drop=%.2f stam=%.2f combat=%.2f ug=%.2f",
            postureLabel, clearCenter, upperWallRatio, lowerDropoffRisk, staminaRatio, combatDangerScore, layerUndergroundVisual
        )
    }
}

/**
 * Pure-Kotlin on-device 24D feature extractor (< 18ms on 1280px frames) matching the exact
 * schema used to train [JevTraversalPolicy] v2 on Colab Tesla T4 GPU.
 */
class GenshinFrameFeatureExtractor {

    private val headingFilter = StraightHeadingFilter()
    private var prevCenterLuma: IntArray? = null
    private var prevCenterRows: Int = 0
    private var prevCenterCols: Int = 0
    private var prevWasGliding: Boolean = false
    private var prevWasClimbing: Boolean = false
    private var prevHpRatio: Float = -1f
    private var lastKnownStamina: Float = 1f
    private var missingStaminaFrames: Int = 0

    fun reset() {
        headingFilter.reset()
        prevCenterLuma = null
        prevCenterRows = 0
        prevCenterCols = 0
        prevWasGliding = false
        prevWasClimbing = false
        prevHpRatio = -1f
        lastKnownStamina = 1f
        missingStaminaFrames = 0
    }

    /**
     * Detects accidental NPC dialogue / investigation banner / cooking overlay when out of open-world
     * so the navigator can tap `A` safely to exit without stalling.
     */
    fun isDialogueOrPopupVisible(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        var darkBanner = 0
        var whiteText = 0
        var total = 0
        var y = (h * 0.78f).toInt()
        val y1 = (h * 0.92f).toInt()
        val x0 = (w * 0.22f).toInt()
        val x1 = (w * 0.78f).toInt()
        while (y < y1) {
            var x = x0
            while (x < x1) {
                val c = bitmap.getPixel(x, y)
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                total++
                val lum = (299 * r + 587 * g + 114 * b) / 1000
                if (lum in 12..78) darkBanner++
                if (lum > 210 && abs(r - b) < 30) whiteText++
                x += 8
            }
            y += 8
        }
        return total > 0 && (darkBanner.toFloat() / total) > 0.45f && whiteText >= 6
    }

    fun extractFromJpeg(
        jpegBytes: ByteArray,
        targetBearingNorm: Float = 0f,
        prevLy: Float = 0f,
        prevRx: Float = 0f
    ): GenshinFrameFeatures? {
        if (jpegBytes.isEmpty()) return null
        val bmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size) ?: return null
        return try {
            extract(bmp, targetBearingNorm, prevLy, prevRx)
        } finally {
            bmp.recycle()
        }
    }

    fun extract(
        bitmap: Bitmap,
        targetBearingNorm: Float = 0f,
        prevLy: Float = 0f,
        prevRx: Float = 0f
    ): GenshinFrameFeatures {
        val t0 = System.currentTimeMillis()
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        // 1. Minimap center cyan player arrow presence + camera view cone heading
        var cyanCount = 0
        val arrY0 = (h * 0.112f).toInt()
        val arrY1 = (h * 0.148f).toInt()
        val arrX0 = (w * 0.096f).toInt()
        val arrX1 = (w * 0.122f).toInt()
        var ay = arrY0
        while (ay < arrY1) {
            val rowOff = ay * w
            var ax = arrX0
            while (ax < arrX1) {
                val c = pixels[rowOff + ax]
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                if (b > 195 && g > 180 && r < 115 && (b - r) > 90) cyanCount++
                ax++
            }
            ay++
        }

        val measuredCone = if (cyanCount >= 10) MinimapViewCone.estimate(pixels, w, h) else null
        val cone = headingFilter.update(measuredCone, prevLy, prevRx)
        val (hSin, hCos) = if (cone != null) {
            val angle = Math.toRadians(cone.toDouble())
            sin(angle).toFloat() to cos(angle).toFloat()
        } else if (cyanCount >= 10) {
            // Compatibility fallback for other HUD layouts and weak cone edges.
            val mcx = w * 0.1087f
            val mcy = h * 0.1302f
            val rMin = h * 0.025f
            val rMax = h * 0.068f
            val sectorScores = FloatArray(36)
            for (i in 0 until 36) {
                val rad = Math.toRadians((i * 10).toDouble())
                val cosA = cos(rad).toFloat()
                val sinA = sin(rad).toFloat()
                var sum = 0f
                var cnt = 0
                for (st in 0 until 8) {
                    val rr = rMin + (rMax - rMin) * st / 7f
                    val sx = (mcx + cosA * rr).toInt().coerceIn(0, w - 1)
                    val sy = (mcy + sinA * rr).toInt().coerceIn(0, h - 1)
                    val c = pixels[sy * w + sx]
                    val r = Color.red(c)
                    val g = Color.green(c)
                    val b = Color.blue(c)
                    if ((b > 195 && g > 180 && r < 130) || (r > 235 && g > 235 && b > 235)) continue
                    val lum = 0.299f * r + 0.587f * g + 0.114f * b
                    val sat = (maxOf(r, maxOf(g, b)) - minOf(r, minOf(g, b))).toFloat()
                    sum += lum - 0.35f * sat
                    cnt++
                }
                sectorScores[i] = if (cnt > 0) sum / cnt else 0f
            }
            var bestIdx = 0
            var bestVal = Float.NEGATIVE_INFINITY
            for (i in 0 until 36) {
                var win = 0f
                for (k in -2..3) win += sectorScores[(i + k + 36) % 36]
                if (win > bestVal) {
                    bestVal = win
                    bestIdx = i
                }
            }
            val ang = Math.toRadians((bestIdx * 10 + 5).toDouble())
            sin(ang).toFloat() to cos(ang).toFloat()
        } else {
            0f to 1f
        }

        var roadCount = 0
        var waterCount = 0
        var mmTotal = 0
        val mmY0 = (h * 0.02f).toInt()
        val mmY1 = (h * 0.24f).toInt()
        val mmX0 = (w * 0.04f).toInt()
        val mmX1 = (w * 0.18f).toInt()
        var y = mmY0
        while (y < mmY1) {
            val rowOff = y * w
            var x = mmX0
            while (x < mmX1) {
                val c = pixels[rowOff + x]
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                mmTotal++
                if (r > 125 && g > 105 && b < 110 && abs(r - g) < 35) roadCount++
                else if (b > 120 && b > r + 25 && g < 155) waterCount++
                x += 2
            }
            y += 2
        }
        val mmRoad = ((roadCount.toFloat() / mmTotal.coerceAtLeast(1)) * 4f).coerceIn(0f, 1f)
        val mmWater = ((waterCount.toFloat() / mmTotal.coerceAtLeast(1)) * 4f).coerceIn(0f, 1f)

        // 2. Five Forward Horizon Clearance Sectors (day/sunset/night + Liyue blue-cliff invariant!)
        val clear = FloatArray(5)
        val sY0 = (h * 0.28f).toInt()
        val sY1 = (h * 0.62f).toInt()
        for (k in 0 until 5) {
            val sX0 = (w * (0.10f + k * 0.16f)).toInt()
            val sX1 = (w * (0.10f + (k + 1) * 0.16f)).toInt()
            var grass = 0
            var sky = 0
            var rock = 0
            var tot = 0
            var sy = sY0
            while (sy < sY1) {
                val rowOff = sy * w
                var sx = sX0
                while (sx < sX1) {
                    val c = pixels[rowOff + sx]
                    val r = Color.red(c)
                    val g = Color.green(c)
                    val b = Color.blue(c)
                    val lum = (299 * r + 587 * g + 114 * b) / 1000
                    tot++
                    val isGrass = (g > r + 10 && g > b + 5 && g > 65) || (g > b + 22 && r > 85 && g > 80 && r < 215)
                    val isBrightSky = (lum >= 176 && b >= r && b > 155 && g > 145) || (lum >= 165 && r > 175 && g > 115 && r > b + 25)
                    val isBlueOrGrayRock = (b >= r + 14 && lum < 174 && !(g > r + 14 && g > b)) ||
                        (abs(r - g) < 24 && abs(g - b) < 28 && lum < 168)
                    if (isGrass) {
                        grass++
                    } else if (isBrightSky) {
                        sky++
                    } else if (isBlueOrGrayRock) {
                        rock++
                    }
                    sx += 6
                }
                sy += 6
            }
            val denom = tot.coerceAtLeast(1).toFloat()
            clear[k] = (0.5f + 0.6f * (grass + sky) / denom - 0.95f * rock / denom).coerceIn(0f, 1f)
        }

        // 3. Upper-Center Rock Wall Ratio (y: 0.08..0.34, x: 0.34..0.66) + 3-Sector Close Wall & Torso Obstacle (door/window/cliff!)
        var uRock = 0
        var uTot = 0
        var uy = (h * 0.08f).toInt()
        val uy1 = (h * 0.34f).toInt()
        val ux0 = (w * 0.34f).toInt()
        val ux1 = (w * 0.66f).toInt()
        while (uy < uy1) {
            val rowOff = uy * w
            var ux = ux0
            while (ux < ux1) {
                val c = pixels[rowOff + ux]
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                val lum = (299 * r + 587 * g + 114 * b) / 1000
                uTot++
                val isBlueCliff = b >= r + 14 && lum < 176 && !(g > r + 14 && g > b)
                val isStoneWall = abs(r - g) < 28 && abs(g - b) < 32 && lum < 170
                if (isBlueCliff || isStoneWall) uRock++
                ux += 6
            }
            uy += 6
        }
        val upperWallRatio = (uRock.toFloat() / uTot.coerceAtLeast(1)).coerceIn(0f, 1f)

        // Close-range 3-sector wall/cliff/door/pillar detector (y: 0.20..0.62)
        val closeWall = FloatArray(3)
        val cwBounds = arrayOf(0.16f to 0.38f, 0.38f to 0.62f, 0.62f to 0.84f)
        val cwY0 = (h * 0.20f).toInt()
        val cwY1 = (h * 0.62f).toInt()
        for (sec in 0 until 3) {
            val cx0 = (w * cwBounds[sec].first).toInt()
            val cx1 = (w * cwBounds[sec].second).toInt()
            var solidRock = 0
            var brightSky = 0
            var detailEdges = 0
            var totC = 0
            var cy = cwY0
            while (cy < cwY1) {
                val rowOff = cy * w
                val rowNext = minOf(h - 1, cy + 4) * w
                var cx = cx0
                while (cx < cx1) {
                    val c = pixels[rowOff + cx]
                    val r = Color.red(c)
                    val g = Color.green(c)
                    val b = Color.blue(c)
                    val lum = (299 * r + 587 * g + 114 * b) / 1000
                    val cR = pixels[rowOff + minOf(w - 1, cx + 4)]
                    val cD = pixels[rowNext + cx]
                    val grad = abs(r - Color.red(cR)) + abs(g - Color.green(cR)) + abs(b - Color.blue(cR)) +
                        abs(r - Color.red(cD)) + abs(g - Color.green(cD)) + abs(b - Color.blue(cD))
                    totC++
                    if (grad > 38) detailEdges++
                    val isBlueOrStone = (b >= r + 14 && lum < 176 && !(g > r + 14 && g > b)) ||
                        (abs(r - g) < 25 && abs(g - b) < 28 && lum < 168)
                    val isWoodOrDoor = (r > g && g > b && (r - b) in 18..90 && lum in 38..140)
                    if (isBlueOrStone || isWoodOrDoor) solidRock++
                    else if (lum >= 176 && b >= r) brightSky++
                    cx += 6
                }
                cy += 6
            }
            val denom = totC.coerceAtLeast(1).toFloat()
            val rockFrac = solidRock / denom
            val skyFrac = brightSky / denom
            val edgeFrac = detailEdges / denom
            // Close-up cliff/wall/door fills viewport with rock/wood (high rockFrac), hides sky (low skyFrac),
            // and has low distant horizon texture (low edgeFrac) -> sharp, clean [0,1] close-wall score!
            closeWall[sec] = ((rockFrac - 0.50f) * 2.2f - skyFrac * 1.4f + (0.28f - edgeFrac).coerceAtLeast(0f) * 0.9f)
                .coerceIn(0f, 1f)
        }
        val torsoObstacleScore = (0.65f * closeWall[1] + 0.35f * upperWallRatio - 0.30f * clear[2]).coerceIn(0f, 1f)

        // 4. Lower-Center Cliff Drop-off Risk (y: 0.65..0.84, x: 0.35..0.65) -> distant valley haze/sky beneath feet!
        var dPx = 0
        var dTot = 0
        var dy = (h * 0.65f).toInt()
        val dy1 = (h * 0.84f).toInt()
        while (dy < dy1) {
            val rowOff = dy * w
            var dx = ux0
            while (dx < ux1) {
                val c = pixels[rowOff + dx]
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                val lum = (299 * r + 587 * g + 114 * b) / 1000
                dTot++
                // Only bright sunlit sky/distant valley haze counts as cliff drop-off (ignore dark nighttime blue rocks!)
                if (lum > 142 && ((b > g + 18 && b > 155 && r > 90) || (b > r + 35 && g > 140 && b > 165))) dPx++
                dx += 6
            }
            dy += 6
        }
        val lowerDropoffRisk = (dPx.toFloat() / dTot.coerceAtLeast(1)).coerceIn(0f, 1f)

        // 5. Wind Current Updraft Score (bright swirling Anemo teal/white streaks in x: 0.30..0.70, y: 0.25..0.68)
        var windPx = 0
        var windTot = 0
        var wy = (h * 0.25f).toInt()
        val wy1 = (h * 0.68f).toInt()
        val wx0 = (w * 0.30f).toInt()
        val wx1 = (w * 0.70f).toInt()
        while (wy < wy1) {
            val rowOff = wy * w
            var wx = wx0
            while (wx < wx1) {
                val c = pixels[rowOff + wx]
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                windTot++
                if (g > 210 && b > 195 && r in 115..205 && (g - r) > 35 && g >= b - 12) windPx++
                wx += 8
            }
            wy += 8
        }
        val windCurrentScore = ((windPx.toFloat() / windTot.coerceAtLeast(1)) * 12f).coerceIn(0f, 1f)

        // 6. Central Motion Flow + Signed Vertical Optical Shift
        val fY0 = (h * 0.25f).toInt()
        val fY1 = (h * 0.70f).toInt()
        val fX0 = (w * 0.25f).toInt()
        val fX1 = (w * 0.75f).toInt()
        val cols = ((fX1 - fX0 + 11) / 12).coerceAtLeast(1)
        val rows = ((fY1 - fY0 + 11) / 12).coerceAtLeast(1)
        val curLuma = IntArray(rows * cols)
        var idx = 0
        var fy = fY0
        while (fy < fY1 && idx < curLuma.size) {
            val rowOff = fy * w
            var fx = fX0
            while (fx < fX1 && idx < curLuma.size) {
                val c = pixels[rowOff + fx]
                curLuma[idx++] = (Color.red(c) + Color.green(c) + Color.blue(c)) / 3
                fx += 12
            }
            fy += 12
        }
        val prev = prevCenterLuma
        var motionFlow = 0.5f
        var verticalFlow = 0f
        if (prev != null && prev.size == curLuma.size && rows == prevCenterRows && cols == prevCenterCols && idx > 0) {
            var diffSum = 0L
            for (i in 0 until idx) diffSum += abs(curLuma[i] - prev[i])
            motionFlow = ((diffSum.toFloat() / idx) / 45f).coerceIn(0f, 1f)

            // Compare shift-up (falling) vs shift-down (rising) error
            if (rows > 4) {
                var errUp = 0L
                var errDown = 0L
                var cnt = 0
                for (r in 1 until rows - 1) {
                    val rowCur = r * cols
                    val rowAbove = (r - 1) * cols
                    val rowBelow = (r + 1) * cols
                    for (c in 0 until cols) {
                        errUp += abs(curLuma[rowAbove + c] - prev[rowCur + c])
                        errDown += abs(curLuma[rowBelow + c] - prev[rowCur + c])
                        cnt++
                    }
                }
                if (cnt > 0) {
                    val normDiff = (errDown - errUp).toFloat() / (cnt * 18f)
                    verticalFlow = normDiff.coerceIn(-1f, 1f)
                }
            }
        }
        prevCenterLuma = curLuma
        prevCenterRows = rows
        prevCenterCols = cols

        val stuckScore = if (prevLy < -0.3f) {
            ((0.14f - motionFlow) / 0.14f).coerceIn(0f, 1f)
        } else {
            0f
        }

        // 7. Native Controller Interact prompt ([X] pill on middle-right)
        var xBadge = 0
        var darkPill = 0
        var brightTxt = 0
        var iTot = 0
        val iY0 = (h * 0.46f).toInt()
        val iY1 = (h * 0.56f).toInt()
        val iX0 = (w * 0.57f).toInt()
        val iX1 = (w * 0.78f).toInt()
        var iy = iY0
        while (iy < iY1) {
            val rowOff = iy * w
            var ix = iX0
            while (ix < iX1) {
                val c = pixels[rowOff + ix]
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                iTot++
                val lum = (299 * r + 587 * g + 114 * b) / 1000
                if (b > 175 && g > 130 && r < 95) xBadge++
                if (lum in 46..114 && abs(r - g) < 15 && abs(g - b) < 16) darkPill++
                if (lum > 210 && abs(r - b) < 25) brightTxt++
                ix += 2
            }
            iy += 2
        }
        val interactScore = if (
            (xBadge >= 8 && brightTxt >= 8) ||
            (darkPill.toFloat() / iTot.coerceAtLeast(1) > 0.24f && brightTxt >= 14)
        ) 1f else 0f

        // 8. Native Controller HUD Status + Resolution-Independent Calibrated HP & Stamina Detection!
        val hpRatio = readActiveHpRatio(pixels, w, h)
        val aWhite = whiteRatio(pixels, w, h, 0.87f, 0.93f, 0.88f, 0.96f)
        val rbWhiteEarly = whiteRatio(pixels, w, h, 0.93f, 0.99f, 0.59f, 0.66f)
        // Keep openWorld=1 even at 1% HP while swimming (when A is hidden and only RB + cyan minimap arrow show!)
        val openWorld = if (cyanCount >= 15 && (hpRatio > 0f || aWhite > 0.03f || rbWhiteEarly > 0.035f)) 1f else 0f

        // Dense row-by-row thin curved stamina arc detector (rejects wide golden grass/foliage!)
        var filledArcRows = 0
        var crimsonArcRows = 0
        var stMinY = h
        var stMaxY = -1
        var stRedMinY = h
        var stRedMaxY = -1
        val stY0 = (h * 0.36f).toInt().coerceIn(0, h - 1)
        val stY1 = (h * 0.64f).toInt().coerceIn(stY0 + 1, h)
        val stX0 = (w * 0.540f).toInt().coerceIn(0, w - 1)
        val stX1 = (w * 0.620f).toInt().coerceIn(stX0 + 1, w)
        val maxStrokeW = maxOf(14, (w * 0.018f).toInt())
        for (sty in stY0 until stY1) {
            val rowOff = sty * w
            var yCnt = 0
            var yMinX = stX1
            var yMaxX = -1
            var rCnt = 0
            var rMinX = stX1
            var rMaxX = -1
            for (stx in stX0 until stX1) {
                val c = pixels[rowOff + stx]
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                if ((r > 205 && g > 145 && b < 74 && (r - b) > 132) ||
                    (r > 185 && g in 65..145 && b < 68 && (r - g) > 38)
                ) {
                    yCnt++
                    if (stx < yMinX) yMinX = stx
                    if (stx > yMaxX) yMaxX = stx
                } else if (r > 170 && g < 72 && b < 72 && (r - g) > 95) {
                    rCnt++
                    if (stx < rMinX) rMinX = stx
                    if (stx > rMaxX) rMaxX = stx
                }
            }
            // Genuine stamina arc is a crisp thin vertical stroke (2..maxStrokeW px wide per row)
            if (yCnt in 2..maxStrokeW && (yMaxX - yMinX) <= maxStrokeW + 3) {
                filledArcRows++
                if (sty < stMinY) stMinY = sty
                if (sty > stMaxY) stMaxY = sty
            } else if (rCnt in 2..maxStrokeW && (rMaxX - rMinX) <= maxStrokeW + 3) {
                crimsonArcRows++
                if (sty < stRedMinY) stRedMinY = sty
                if (sty > stRedMaxY) stRedMaxY = sty
            }
        }
        val fullArcHeight = (0.160f * h).coerceAtLeast(24f)
        val rawStaminaRatio = when {
            crimsonArcRows >= 5 && filledArcRows < 5 && stRedMaxY >= stRedMinY -> {
                val rSpan = (stRedMaxY - stRedMinY + 1).toFloat()
                if (crimsonArcRows >= rSpan * 0.35f) (rSpan / fullArcHeight).coerceIn(0.04f, 0.20f) else -1f
            }
            filledArcRows >= 6 && stMaxY >= stMinY -> {
                val ySpan = (stMaxY - stMinY + 1).toFloat()
                if (filledArcRows >= ySpan * 0.42f) (ySpan / fullArcHeight).coerceIn(0.14f, 1.0f) else -1f
            }
            else -> -1f
        }

        var eCyan = 0
        val eY0 = (h * 0.67f).toInt()
        val eY1 = (h * 0.72f).toInt()
        val eX0 = (w * 0.92f).toInt()
        val eX1 = (w * 0.97f).toInt()
        var ey = eY0
        while (ey < eY1) {
            val rowOff = ey * w
            var ex = eX0
            while (ex < eX1) {
                val c = pixels[rowOff + ex]
                if (Color.blue(c) > 195 && Color.green(c) > 185 && Color.red(c) < 110) eCyan++
                ex += 2
            }
            ey += 2
        }
        val skillEReady = if (eCyan >= 4) 1f else 0f

        // Real-device calibrated Native Xbox HUD white-pixel ratios for RB / RT / B buttons:
        // - GROUND:   rb > 0.08, rt > 0.05, b > 0.05
        // - CLIMBING: rb < 0.02, rt < 0.02 (both icons hidden!) AND close rock wall ahead (clearCenter < 0.62 or upperWall > 0.30)
        // - GLIDING:  rb < 0.02, rt < 0.02 (both icons hidden!) AND NOT climbing (open air/valley ahead)
        // - AIRBORNE: openWorld == 1 AND rb >= 0.02 AND (b < 0.025 OR lowerDropoffRisk >= 0.16)
        val rbWhite = whiteRatio(pixels, w, h, 0.93f, 0.99f, 0.59f, 0.66f)
        val rtWhite = whiteRatio(pixels, w, h, 0.93f, 0.99f, 0.68f, 0.75f)
        val bWhite = whiteRatio(pixels, w, h, 0.93f, 0.98f, 0.81f, 0.88f)

        // 9. v3 Extra 4D Features: Water-Surface Swimming, Combat Aggro, Resource Glint, Underground Cave Cue
        var waterSurfPx = 0
        var waterSurfTot = 0
        var wy2 = (h * 0.54f).toInt()
        val wy2End = (h * 0.86f).toInt()
        val wx2Start = (w * 0.18f).toInt()
        val wx2End = (w * 0.82f).toInt()
        while (wy2 < wy2End) {
            val rowOff = wy2 * w
            var wx2 = wx2Start
            while (wx2 < wx2End) {
                val c = pixels[rowOff + wx2]
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                waterSurfTot++
                if (b > r + 26 && g > r + 6 && b > 88 && r < 145) waterSurfPx++
                wx2 += 8
            }
            wy2 += 8
        }
        val lowerWaterRatio = (waterSurfPx.toFloat() / waterSurfTot.coerceAtLeast(1)).coerceIn(0f, 1f)

        var enemyRedPx = 0
        var enemyTot = 0
        var ey2 = (h * 0.08f).toInt()
        val ey2End = (h * 0.34f).toInt()
        val ex2Start = (w * 0.32f).toInt()
        val ex2End = (w * 0.68f).toInt()
        while (ey2 < ey2End) {
            val rowOff = ey2 * w
            var ex2 = ex2Start
            while (ex2 < ex2End) {
                val c = pixels[rowOff + ex2]
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                enemyTot++
                if (r > 210 && g < 68 && b < 68 && (r - g) > 145) enemyRedPx++
                ex2 += 6
            }
            ey2 += 6
        }
        val hpDropShock = if (prevHpRatio > 0.1f && (prevHpRatio - hpRatio) > 0.055f) 0.75f else 0f
        if (openWorld >= 0.5f && hpRatio > 0.01f) prevHpRatio = hpRatio
        val enemyBarScore = ((enemyRedPx.toFloat() / enemyTot.coerceAtLeast(1)) * 95f).coerceIn(0f, 1f)
        val combatDangerScore = maxOf(if (enemyBarScore >= 0.42f) enemyBarScore else 0f, hpDropShock).coerceIn(0f, 1f)

        var glintPx = 0
        var glintTot = 0
        var gy2 = (h * 0.44f).toInt()
        val gy2End = (h * 0.76f).toInt()
        val gx2Start = (w * 0.32f).toInt()
        val gx2End = (w * 0.68f).toInt()
        while (gy2 < gy2End) {
            val rowOff = gy2 * w
            var gx2 = gx2Start
            while (gx2 < gx2End) {
                val c = pixels[rowOff + gx2]
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                glintTot++
                if (r > 235 && g > 228 && b > 195) glintPx++
                gx2 += 6
            }
            gy2 += 6
        }
        val glintOrResourceScore = maxOf(
            interactScore,
            ((glintPx.toFloat() / glintTot.coerceAtLeast(1)) * 28f).coerceIn(0f, 1f)
        )

        var darkCeilingPx = 0
        var ceilingTot = 0
        var cy2 = (h * 0.04f).toInt()
        val cy2End = (h * 0.24f).toInt()
        val cx2Start = (w * 0.25f).toInt()
        val cx2End = (w * 0.75f).toInt()
        while (cy2 < cy2End) {
            val rowOff = cy2 * w
            var cx2 = cx2Start
            while (cx2 < cx2End) {
                val c = pixels[rowOff + cx2]
                val lum = (299 * Color.red(c) + 587 * Color.green(c) + 114 * Color.blue(c)) / 1000
                ceilingTot++
                if (lum < 78) darkCeilingPx++
                cx2 += 8
            }
            cy2 += 8
        }
        val layerUndergroundVisual = (darkCeilingPx.toFloat() / ceilingTot.coerceAtLeast(1)).coerceIn(0f, 1f)

        // 10. v4 Forward 3-sector Road Alignment (y: 0.58..0.84 -> warm dirt/stone road vs grass!)
        val roadSec = FloatArray(3)
        val rY0 = (h * 0.58f).toInt()
        val rY1 = (h * 0.84f).toInt()
        for (k in 0 until 3) {
            val rX0 = (w * (0.14f + k * 0.24f)).toInt()
            val rX1 = (w * (0.14f + (k + 1) * 0.24f)).toInt()
            var rPx = 0
            var rTot = 0
            var ry = rY0
            while (ry < rY1) {
                val rowOff = ry * w
                var rx = rX0
                while (rx < rX1) {
                    val c = pixels[rowOff + rx]
                    val r = Color.red(c)
                    val g = Color.green(c)
                    val b = Color.blue(c)
                    rTot++
                    // Warm sunlit/moonlit dirt & stone road pixels (R >= G > B, low green dominance vs grass)
                    if (r in 105..225 && g in 92..205 && b in 62..165 && r >= g - 4 && (g - b) in 8..65 && (r - b) in 16..75) {
                        rPx++
                    }
                    rx += 8
                }
                ry += 8
            }
            roadSec[k] = ((rPx.toFloat() / rTot.coerceAtLeast(1)) * 2.4f).coerceIn(0f, 1f)
        }

        // Exact HA1XTDAB real-device calibrated Native Xbox HUD Posture State Machine:
        // - SWIMMING (surface): RB VISIBLE (>0.045), RT HIDDEN (<0.022), B HIDDEN (<0.022) — 100% unique!
        // - DIVING (Fontaine underwater): RB VISIBLE (>0.045), RT HIDDEN (<0.022), B VISIBLE (>=0.035) + blue underwater!
        // - AIRBORNE (jumping/falling): RB VISIBLE (>0.045), RT VISIBLE (>=0.040), B HIDDEN (<0.025)
        // - CLIMBING: RB HIDDEN (<0.022), RT HIDDEN (<0.022) AND close wall/tree trunk ahead!
        // - GLIDING:  RB HIDDEN (<0.022), RT HIDDEN (<0.022) AND open horizon ahead (NEVER confused with swimming!)
        var postureClimbing = 0f
        var postureGliding = 0f
        var postureAirborne = 0f
        var postureSwimming = 0f
        var postureDiving = 0f
        if (openWorld >= 0.5f) {
            when {
                rbWhite >= 0.045f && rtWhite < 0.022f -> {
                    prevWasGliding = false
                    prevWasClimbing = false
                    if (bWhite >= 0.035f && lowerWaterRatio > 0.42f) {
                        postureDiving = 1f
                    } else {
                        postureSwimming = 1f
                    }
                }
                rbWhite < 0.022f && rtWhite < 0.022f -> {
                    val isClimb = classifyHiddenRbRtAsClimbing(
                        upperWallRatio = upperWallRatio,
                        clearCenter = clear[2],
                        closeWallCenter = closeWall[1],
                        lowerDropoffRisk = lowerDropoffRisk,
                        prevWasClimbing = prevWasClimbing,
                        prevWasGliding = prevWasGliding
                    )
                    if (isClimb) {
                        postureClimbing = 1f
                        prevWasClimbing = true
                        prevWasGliding = false
                    } else if (!prevWasGliding && (verticalFlow >= 0.14f || bWhite >= 0.032f)) {
                        // Accidental fall off a cliff hides RB/RT while keeping the Plunge-Attack [B] icon
                        // and fast upward terrain optical flow (verticalFlow > 0). Mark AIRBORNE so the
                        // controller pulses [A] once to deploy the wind glider before transitioning to GLIDING!
                        postureAirborne = 1f
                        prevWasClimbing = false
                        prevWasGliding = true
                    } else {
                        postureGliding = 1f
                        prevWasGliding = true
                        prevWasClimbing = false
                    }
                }
                else -> {
                    prevWasGliding = false
                    prevWasClimbing = false
                    // Real-device Xbox HUD truth: B disappears when airborne, OR strong freefall optical flow
                    if (bWhite < 0.025f || (verticalFlow >= 0.22f && lowerDropoffRisk >= 0.12f)) {
                        postureAirborne = 1f
                    }
                }
            }
        } else {
            prevWasGliding = false
            prevWasClimbing = false
        }

        // Smooth stamina memory: never jump instantaneously from 0.15 -> 1.00 when the bar fades out,
        // and decay conservatively when occluded by water splashes while swimming/climbing!
        val prevStam = lastKnownStamina
        val staminaRatio = if (rawStaminaRatio >= 0f) {
            lastKnownStamina = rawStaminaRatio
            missingStaminaFrames = 0
            rawStaminaRatio
        } else if (postureSwimming >= 0.5f || postureClimbing >= 0.5f || postureGliding >= 0.5f) {
            missingStaminaFrames++
            val decayed = (lastKnownStamina - 0.035f).coerceAtLeast(0f)
            lastKnownStamina = decayed
            decayed
        } else {
            missingStaminaFrames++
            // On ground: Genshin regens ~25/240 stamina/sec (~0.075 per 340ms tick after brief pause)
            val recovered = if (missingStaminaFrames >= 2) {
                (lastKnownStamina + 0.085f).coerceAtMost(1.0f)
            } else lastKnownStamina
            lastKnownStamina = recovered
            recovered
        }
        val staminaTrend = ((staminaRatio - prevStam) * 5f).coerceIn(-1f, 1f)
        val flowBlockedWhileFwd = if (prevLy < -0.45f && motionFlow < 0.085f && postureSwimming < 0.5f && postureGliding < 0.5f) {
            ((0.085f - motionFlow) / 0.085f).coerceIn(0f, 1f)
        } else 0f
        val staminaSwimFeasible = ((staminaRatio - 0.35f) / 0.45f).coerceIn(0f, 1f)
        val staminaClimbFeasible = (((staminaRatio - 0.30f) / 0.45f).coerceIn(0f, 1f) * (1f - 0.65f * upperWallRatio)).coerceIn(0f, 1f)
        val wallAheadImmediate = maxOf(
            closeWall[1],
            torsoObstacleScore,
            if (postureClimbing >= 0.5f) 0.90f else 0f
        ).coerceIn(0f, 1f)
        val waterEntryRisk = maxOf(lowerWaterRatio * 0.9f, mmWater * 0.85f).coerceIn(0f, 1f)
        val criticalLowHpFlag = if (openWorld >= 0.5f && hpRatio < 0.30f) 1f else 0f

        return GenshinFrameFeatures(
            headingSin = hSin,
            headingCos = hCos,
            targetBearingNorm = targetBearingNorm.coerceIn(-1f, 1f),
            clearFarLeft = clear[0],
            clearLeft = clear[1],
            clearCenter = clear[2],
            clearRight = clear[3],
            clearFarRight = clear[4],
            upperWallRatio = upperWallRatio,
            lowerDropoffRisk = lowerDropoffRisk,
            windCurrentScore = windCurrentScore,
            minimapRoad = mmRoad,
            minimapWater = mmWater,
            motionFlow = motionFlow,
            verticalFlow = verticalFlow,
            stuckScore = stuckScore,
            interactScore = interactScore,
            staminaRatio = staminaRatio,
            skillEReady = skillEReady,
            hpRatio = hpRatio,
            openWorld = openWorld,
            postureAirborne = postureAirborne,
            postureGliding = postureGliding,
            postureClimbing = postureClimbing,
            postureSwimming = postureSwimming,
            combatDangerScore = combatDangerScore,
            glintOrResourceScore = glintOrResourceScore,
            layerUndergroundVisual = layerUndergroundVisual,
            roadAheadLeft = roadSec[0],
            roadAheadCenter = roadSec[1],
            roadAheadRight = roadSec[2],
            postureDiving = postureDiving,
            v8 = JevV8TacticalContext(
                closeWallLeft = closeWall[0],
                closeWallCenter = closeWall[1],
                closeWallRight = closeWall[2],
                torsoObstacleScore = torsoObstacleScore,
                flowBlockedWhileFwd = flowBlockedWhileFwd,
                staminaTrend = staminaTrend,
                staminaSwimFeasible = staminaSwimFeasible,
                staminaClimbFeasible = staminaClimbFeasible,
                wallAheadImmediate = wallAheadImmediate,
                waterEntryRisk = waterEntryRisk,
                criticalLowHpFlag = criticalLowHpFlag
            ),
            extractMs = System.currentTimeMillis() - t0,
            headingObserved = cyanCount >= 10
        )
    }

    private fun whiteRatio(
        pixels: IntArray,
        w: Int,
        h: Int,
        x0f: Float,
        x1f: Float,
        y0f: Float,
        y1f: Float
    ): Float {
        var white = 0
        var tot = 0
        var y = (h * y0f).toInt().coerceIn(0, h - 1)
        val y1 = (h * y1f).toInt().coerceIn(0, h)
        val x0 = (w * x0f).toInt().coerceIn(0, w - 1)
        val x1 = (w * x1f).toInt().coerceIn(0, w)
        while (y < y1) {
            val rowOff = y * w
            var x = x0
            while (x < x1) {
                val c = pixels[rowOff + x]
                if (Color.red(c) > 205 && Color.green(c) > 205 && Color.blue(c) > 205) white++
                tot++
                x += 2
            }
            y += 2
        }
        return white.toFloat() / tot.coerceAtLeast(1)
    }
}

/**
 * Classifies Xbox-HUD hidden-(RB, RT) posture into CLIMBING vs GLIDING with symmetric hysteresis.
 * Prevents green/mossy cliff faces (high green ratio -> elevated clearCenter) from oscillating
 * back and forth between climbing and gliding while still letting genuine open-air gliding stick.
 */
internal fun classifyHiddenRbRtAsClimbing(
    upperWallRatio: Float,
    clearCenter: Float,
    closeWallCenter: Float,
    lowerDropoffRisk: Float,
    prevWasClimbing: Boolean,
    prevWasGliding: Boolean
): Boolean {
    val solidWallAhead = upperWallRatio > 0.42f ||
        (clearCenter < 0.48f && upperWallRatio > 0.25f) ||
        (closeWallCenter > 0.55f && lowerDropoffRisk < 0.12f)
    if (solidWallAhead) return true
    if (prevWasClimbing) {
        // Stay in CLIMBING until clear open air / drop-off appears (prevents mossy-cliff flicker)
        val clearlyOpenAir = lowerDropoffRisk >= 0.14f ||
            (clearCenter >= 0.68f && upperWallRatio < 0.18f && closeWallCenter < 0.30f)
        return !clearlyOpenAir
    }
    if (prevWasGliding) {
        return false
    }
    return clearCenter < 0.58f || upperWallRatio > 0.30f || (closeWallCenter > 0.48f && lowerDropoffRisk < 0.10f)
}
