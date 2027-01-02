package com.teyvat.companion.core.shizuku

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Responsive HUD layout tier selected automatically from the external display's physical size & aspect ratio.
 */
enum class HudLayoutTier {
    /** Landscape monitor / wide secondary screen (`widthDp >= 820 && aspect >= 1.30`): 3-column tactical cockpit. */
    WIDE_COCKPIT,
    /** Medium / portrait secondary display (`minSideDp >= 420`): 2-tier stacked Map + Telemetry HUD. */
    STACKED_MEDIUM,
    /** Small desk monitor / narrow strip (`minSideDp < 420`): ultra-clean core map + gauges + sticks. */
    COMPACT_MINI;

    companion object {
        fun classify(widthPx: Int, heightPx: Int, density: Float): HudLayoutTier {
            val safeDensity = density.coerceAtLeast(0.75f)
            val wDp = widthPx / safeDensity
            val hDp = heightPx / safeDensity
            val minDp = min(wDp, hDp)
            val minPx = min(widthPx, heightPx)
            val aspect = if (heightPx > 1) widthPx.toFloat() / heightPx.toFloat() else 1f
            return when {
                minPx < 540 && minDp < 420f -> COMPACT_MINI
                (widthPx >= 1200 && heightPx >= 640 && aspect >= 1.30f) -> WIDE_COCKPIT
                minDp < 420f -> COMPACT_MINI
                wDp >= 820f && aspect >= 1.30f -> WIDE_COCKPIT
                else -> STACKED_MEDIUM
            }
        }
    }
}

/**
 * Pure resolution-driven UI scale metrics so the HUD fills 100% of any external monitor
 * cleanly (720p, 1080p, 1440p, 4K, ultrawide, portrait, or compact) regardless of quirky HDMI DPI.
 */
data class HudScaleMetrics(
    val uiScale: Float,
    val outerPadPx: Float,
    val headerHeightPx: Float,
    val cardRadiusPx: Float,
    val strokePx: Float
) {
    companion object {
        fun forViewport(widthPx: Int, heightPx: Int): HudScaleMetrics {
            val w = widthPx.coerceAtLeast(240).toFloat()
            val h = heightPx.coerceAtLeast(240).toFloat()
            val isPortrait = h > w * 1.05f
            val baseScale = if (isPortrait) {
                min(w / 720f, h / 1280f)
            } else {
                min(w / 1280f, h / 720f)
            }
            val uiScale = baseScale.coerceIn(0.62f, 3.60f)
            val outerPad = (min(w, h) * 0.010f).coerceIn(4f, 22f)
            val headerH = (h * (if (isPortrait) 0.045f else 0.056f)).coerceIn(28f * uiScale, 52f * uiScale)
            return HudScaleMetrics(
                uiScale = uiScale,
                outerPadPx = outerPad,
                headerHeightPx = headerH,
                cardRadiusPx = (8f * uiScale).coerceIn(4f, 24f),
                strokePx = (1.1f * uiScale).coerceIn(1f, 3.5f)
            )
        }
    }
}

/**
 * Pure check detecting whether an OEM ROM (e.g. Lenovo ZUI PC Mode / Freeform Desktop)
 * trapped [ExternalHudActivity] inside a shrunk floating window instead of filling the monitor.
 */
object ExternalWindowFitCheck {
    fun isShrunk(
        windowW: Int,
        windowH: Int,
        displayW: Int,
        displayH: Int,
        offsetX: Int = 0,
        offsetY: Int = 0
    ): Boolean {
        if (windowW <= 0 || windowH <= 0 || displayW <= 0 || displayH <= 0) return false
        if (abs(offsetX) > 4 || abs(offsetY) > 4) return true
        val expectedW = if ((windowW >= windowH) == (displayW >= displayH)) displayW else displayH
        val expectedH = if ((windowW >= windowH) == (displayW >= displayH)) displayH else displayW
        return windowW < expectedW * 0.94f || windowH < expectedH * 0.94f
    }
}

/**
 * Adaptive HUD scene mode selected automatically from the live game screen state.
 */
enum class HudSceneMode(val labelZh: String) {
    OVERLAND_TACTICAL("大世界/采集"),
    COMBAT_TACTICAL("战斗态势"),
    STORY_DIALOG("剧情/交互")
}

/**
 * Compact spatial-memory cell descriptor rendered directly onto the tactical big map.
 */
data class HudSpatialCell(
    val worldX: Float,
    val worldY: Float,
    val corridorCos: Float,
    val corridorSin: Float,
    val corridorConfidence: Float,
    val maxObstacleRisk: Float,
    val visits: Int
)

/**
 * Immutable real-time telemetry snapshot pushed at 10-15 Hz from [AgentWorkflowBrain] to
 * [JevTacticalHudView] on the external display (zero coupling to main UI thread or game focus).
 */
data class JevHudTelemetry(
    val updatedEpochMs: Long = 0L,
    val running: Boolean = false,
    val tick: Int = 0,
    val sceneMode: HudSceneMode = HudSceneMode.OVERLAND_TACTICAL,
    val screenStateLabel: String = "待命",
    val controlModeLabel: String = "未知",
    val missionLabel: String = "待机监控",
    val specialistLabel: String = "待命中",
    val statusLine: String = "等待外接屏 HUD 遥测数据",
    // World coordinates, GPS, trail, A* waypoints, macro (long-range) & short-term targets
    val hasGps: Boolean = false,
    val worldX: Float = -173.5f,
    val worldY: Float = 475.5f,
    val mapId: Int = 2,
    val layer: Int = 0,
    val headingRad: Double = 0.0,
    val gpsNcc: Float = 0f,
    val hasMacroTarget: Boolean = false,
    val macroTargetName: String = "--",
    val macroTargetX: Float = 0f,
    val macroTargetY: Float = 0f,
    val macroDistUnits: Float = 0f,
    val targetName: String = "--",
    val targetX: Float = 0f,
    val targetY: Float = 0f,
    val hasTarget: Boolean = false,
    val remainingDistUnits: Float = 0f,
    val trail: List<Pair<Float, Float>> = emptyList(),
    val waypoints: List<Pair<Float, Float>> = emptyList(),
    val waypointIndex: Int = 0,
    val spatialCells: List<HudSpatialCell> = emptyList(),
    // Live JEV 64D + 16D + V3D numeric input feature values
    val clearSectors5: FloatArray = floatArrayOf(0.75f, 0.75f, 0.75f, 0.75f, 0.75f),
    val targetBearingNorm: Float = 0f,
    val upperWallRatio: Float = 0f,
    val lowerDropoffRisk: Float = 0f,
    val waterAheadRatio: Float = 0f,
    val roadAheadCenter: Float = 0f,
    val speedNorm: Float = 0f,
    val vis3dWallProb: Float = 0f,
    val vis3dDropProb: Float = 0f,
    val vis3dGroundProb: Float = 0f,
    val hpRatio: Float = 1f,
    val partyHpRatios: FloatArray = FloatArray(3),
    val skillEReady: Boolean = false,
    val burstQReady: Boolean = false,
    val enemyBearingHint: Float = 0f,
    val staminaRatio: Float = 1f,
    val staminaSwimFeasible: Float = 1f,
    val staminaClimbFeasible: Float = 1f,
    val postureLabel: String = "地面",
    val motionFlow: Float = 0f,
    val stuckScore: Float = 0f,
    val localRevisitDensity: Float = 0f,
    val netProgress10s: Float = 0f,
    val combatDangerScore: Float = 0f,
    val visGate: Float = 0f,
    val kinMemCorridorConf: Float = 0f,
    val kinMemObstacleAhead: Float = 0f,
    // MoE routing & control outputs (raw model vs rule-arbitrated executed)
    val moeMode: UnifiedMoEMode = UnifiedMoEMode.OFF,
    val moeDomain: String = "NAV",
    val moeExpertWeights: FloatArray = FloatArray(6),
    val moeBanditBiases: FloatArray = FloatArray(6),
    val moeTopExperts: IntArray = IntArray(0),
    val moeLatencyUs: Long = 0L,
    val trav12Probs: FloatArray = FloatArray(0),
    val rawLx: Float = 0f,
    val rawLy: Float = 0f,
    val rawRx: Float = 0f,
    val execLx: Float = 0f,
    val execLy: Float = 0f,
    val execRx: Float = 0f,
    val execButtonsMask: Int = 0,
    val execRt: Float = 0f,
    val overriddenByRules: Boolean = false,
    // Self-evolution & UI route verifier telemetry
    val gatherReceipts: Int = 0,
    val spatialCellCount: Int = 0,
    val experienceCount: Int = 0,
    val recentRewards: List<Float> = emptyList(),
    val uiRouteSummary: String = "ui_routes=0",
    val recentLogs: List<String> = emptyList()
)

/**
 * Pure coordinate-to-viewport camera & projection math for the Tactical Teyvat Big Map
 * (100% JVM unit-testable, calibrated to [MinimapLocalizer] atlas coordinates).
 */
data class TeyvatMapViewport(
    val centerWorldX: Float,
    val centerWorldY: Float,
    val unitsPerScreenPx: Float,
    val viewWidthPx: Float,
    val viewHeightPx: Float
) {
    fun worldToScreenX(wx: Float): Float =
        viewWidthPx * 0.5f + (wx - centerWorldX) / unitsPerScreenPx

    fun worldToScreenY(wy: Float): Float =
        viewHeightPx * 0.5f + (wy - centerWorldY) / unitsPerScreenPx

    fun worldToAtlasPxX(wx: Float): Float =
        (wx - MinimapLocalizer.DEFAULT_MIN_X) / MinimapLocalizer.DEFAULT_UNITS_PER_ATLAS_PX

    fun worldToAtlasPxY(wy: Float): Float =
        (wy - MinimapLocalizer.DEFAULT_MIN_Y) / MinimapLocalizer.DEFAULT_UNITS_PER_ATLAS_PX

    companion object {
        /**
         * Computes an auto-zooming tactical camera that smoothly keeps the player centered while
         * pulling back just enough to show nearby targets/waypoints (clamped to readable zoom range).
         */
        fun fitPlayerAndTarget(
            playerX: Float,
            playerY: Float,
            targetX: Float?,
            targetY: Float?,
            viewWidthPx: Float,
            viewHeightPx: Float,
            minSpanUnits: Float = 180f,
            maxSpanUnits: Float = 1600f
        ): TeyvatMapViewport {
            val safeW = viewWidthPx.coerceAtLeast(100f)
            val safeH = viewHeightPx.coerceAtLeast(100f)
            val minSide = min(safeW, safeH)

            val cx: Float
            val cy: Float
            val spanUnits: Float
            if (targetX != null && targetY != null) {
                val dist = hypot((targetX - playerX).toDouble(), (targetY - playerY).toDouble()).toFloat()
                if (dist <= maxSpanUnits * 0.48f) {
                    // Bias camera 70% toward player, 30% toward target so both stay comfortably in frame
                    cx = playerX * 0.70f + targetX * 0.30f
                    cy = playerY * 0.70f + targetY * 0.30f
                    spanUnits = max(minSpanUnits, dist * 2.4f).coerceIn(minSpanUnits, maxSpanUnits)
                } else {
                    // Very distant target: keep player centered with wide regional context
                    cx = playerX
                    cy = playerY
                    spanUnits = 560f.coerceIn(minSpanUnits, maxSpanUnits)
                }
            } else {
                cx = playerX
                cy = playerY
                spanUnits = 320f.coerceIn(minSpanUnits, maxSpanUnits)
            }
            return TeyvatMapViewport(
                centerWorldX = cx,
                centerWorldY = cy,
                unitsPerScreenPx = spanUnits / minSide,
                viewWidthPx = safeW,
                viewHeightPx = safeH
            )
        }

        /** Picks a clean round world-unit grid spacing (20 / 50 / 100 / 200 / 500) for ~70-130px cells. */
        fun gridStepUnits(unitsPerScreenPx: Float): Float {
            val raw = unitsPerScreenPx * 95f
            return when {
                raw <= 25f -> 20f
                raw <= 65f -> 50f
                raw <= 140f -> 100f
                raw <= 300f -> 200f
                else -> 500f
            }
        }
    }
}

/**
 * Pure display selection rule for choosing the best non-primary external display (JVM unit-testable).
 */
data class DisplayDescriptor(
    val displayId: Int,
    val name: String,
    val widthPx: Int,
    val heightPx: Int,
    val isPresentation: Boolean,
    val isValid: Boolean
)

object ExternalDisplaySelector {
    const val DEFAULT_DISPLAY_ID = 0

    fun pickBestExternal(displays: List<DisplayDescriptor>): DisplayDescriptor? {
        val candidates = displays.filter {
            it.isValid && it.displayId != DEFAULT_DISPLAY_ID && it.widthPx >= 240 && it.heightPx >= 240
        }
        if (candidates.isEmpty()) return null
        return candidates.sortedWith(
            compareByDescending<DisplayDescriptor> { it.isPresentation }
                .thenByDescending { it.widthPx.toLong() * it.heightPx.toLong() }
                .thenBy { it.displayId }
        ).first()
    }
}
