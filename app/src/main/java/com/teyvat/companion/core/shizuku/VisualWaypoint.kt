package com.teyvat.companion.core.shizuku

import kotlin.math.*

enum class WaypointMode { OFF, SHADOW, ACTIVE }

internal enum class WaypointState { TRACK, TURN, REJECT }

internal data class WaypointCandidate(
    val angleDeg: Double,
    val score: Double,
    val u: Float? = null,
    val v: Float? = null
)

internal data class VisualWaypoint(
    val state: WaypointState,
    val reason: String,
    val routeRad: Double,
    val controlRad: Double,
    val candidates: List<WaypointCandidate> = emptyList()
)

/** One instance per mission. Only a world bearing survives between consecutive observations. */
internal class VisualWaypointPlanner {
    private var lockedRad: Double? = null
    private var lastHeading: Double? = null
    private var lastTick = -1
    private var lastTime = 0L

    fun reset() {
        lockedRad = null
        lastHeading = null
        lastTick = -1
    }

    private fun degrees(rad: Double) = Math.toDegrees(atan2(sin(rad), cos(rad)))

    fun select(
        tick: Int, timeMs: Long, heading: Double, route: Double,
        vision: VisualTraversabilityPrediction?, lowerDrop: Float,
        heatmap: FloatArray? = null, lowVisibility: Boolean = false, headingObserved: Boolean = true,
        onRoad: Boolean = false, gridAheadWater: Float = -1f
    ): VisualWaypoint {
        fun reject(reason: String): VisualWaypoint {
            reset()
            return VisualWaypoint(WaypointState.REJECT, reason, route, route)
        }
        if (!heading.isFinite() || !route.isFinite() || vision == null ||
            vision.sectorOpenness.size != 7 || vision.sectorOpenness.any { it !in 0f..1f } ||
            listOf(lowerDrop, vision.groundWalkable, vision.deadWallRisk, vision.waterAheadRisk,
                vision.dropoffRisk).any { it !in 0f..1f }) return reject("invalid")
        if (!headingObserved) return reject("missing_heading")
        if (lowVisibility) return reject("low_visibility")
        val error = degrees(route - heading)
        // Small hysteresis when already tracking prevents oscillation right at the +/-55 deg FOV edge.
        val offscreenLimit = if (lockedRad != null) 60.0 else 55.0
        if (abs(error) > offscreenLimit) {
            reset()
            return VisualWaypoint(WaypointState.TURN, "offscreen", route, route)
        }
        if (lowerDrop >= .15f || vision.dropoffRisk >= .48f) return reject("edge")
        // When V5 heatmap is active and the official terrain grid confirms dry road/land ahead,
        // prevent legacy V4 from mistaking nighttime moonlit blue cobblestone for water while
        // preserving strict refusal for genuine water (gridAheadWater >= 0.30 or extreme V4 risk).
        val dryConfirmedForV5 = heatmap != null && (onRoad || (gridAheadWater in 0f..0.15f))
        val waterVetoThreshold = if (dryConfirmedForV5) .80f else .55f
        if (vision.waterAheadRisk >= waterVetoThreshold || (heatmap != null && gridAheadWater >= .45f && vision.waterAheadRisk >= .45f)) {
            return reject("water")
        }
        if (vision.deadWallRisk >= .60f || vision.groundWalkable < .30f) return reject("blocked")
        if (tick != lastTick + 1 || timeMs - lastTime !in 1L..2000L ||
            lastHeading?.let { abs(degrees(heading - it)) > 35 } == true) reset()
        lastTime = timeMs
        lastTick = tick
        lastHeading = heading

        // A small bonus within one sector prevents jitter without locking to a stale screen pixel.
        fun stability(angle: Double) = if (lockedRad?.let {
            abs(degrees(it - heading) - angle) < 13 && abs(degrees(it - route)) < 38
        } == true) .065 else 0.0

        val candidates = mutableListOf<WaypointCandidate>()
        if (heatmap == null) {
            // V4 measures angular openness only. Do not invent vertical coordinates or distances.
            val sectors = vision.sectorOpenness
            for (i in sectors.indices) {
                val angle = (i - 3) * (55.0 / 3)
                val adjacent = max(sectors.getOrElse(i - 1) { 0f }, sectors.getOrElse(i + 1) { 0f })
                if (sectors[i] < .42f || adjacent < .32f || abs(angle - error) > 80) continue
                val score = .75 * sectors[i] + .25 * adjacent - abs(angle - error) / 135 + stability(angle)
                candidates += WaypointCandidate(angle, score)
            }
        } else {
            // Categorical V5 output: 7 rows x 12 columns, plus "no visible waypoint".
            if (heatmap.size != 85 || heatmap.any { it !in 0f..1f } ||
                abs(heatmap.sum() - 1f) > .001f) return reject("invalid_heatmap")
            val noPointProb = heatmap.last()
            if (noPointProb >= .35f) return reject("no_point")
            for (i in 0 until 84) {
                val col = i % 12
                val u = (col + .5f) / 12
                val v = (i / 12 + .5f) / 7
                if (v !in 0.40f..0.87f || u !in 0.10f..0.90f || heatmap[i] <= noPointProb) continue
                val corridorMass = heatmap[i] +
                    (if (col > 1) heatmap[i - 1] else 0f) +
                    (if (col < 10) heatmap[i + 1] else 0f)
                val strongPeak = heatmap[i] >= .15f
                val spreadRoadCorridor = noPointProb < .22f && heatmap[i] >= .11f && corridorMass >= .28f
                if (!strongPeak && !spreadRoadCorridor) continue
                // Approximate camera model using V4's +/-55 degree span. Verify on each device.
                val angle = Math.toDegrees(atan((2 * u - 1) * tan(Math.toRadians(55.0))))
                if (abs(angle - error) > 80) continue
                // Gentle route-alignment term prevents a stale wrong-side cell (50+ deg off route)
                // from outranking a valid bridge/road corridor while preserving strong visual detours.
                val score = heatmap[i] - abs(angle - error) / 260.0 + stability(angle)
                candidates += WaypointCandidate(angle, score, u, v)
            }
            // Wide-open lighting-shift fallback (e.g. orange sunset cobblestone): when V5 is highly
            // confident the road is safe (no_point < 0.18 and visible ground mass >= 0.65) yet mass
            // spreads across 5+ open road columns, pick the strongest 3-cell horizontal corridor peak.
            if (candidates.isEmpty() && noPointProb < .18f) {
                var groundMass = 0f
                for (r in 3..5) for (c in 2..9) groundMass += heatmap[r * 12 + c]
                if (groundMass >= .65f) {
                    for (r in 3..5) for (c in 2..9) {
                        val idx = r * 12 + c
                        val corridorMass = heatmap[idx] + heatmap[idx - 1] + heatmap[idx + 1]
                        if (corridorMass < .22f || heatmap[idx] <= noPointProb * 0.6f) continue
                        val u = (c + .5f) / 12f
                        val v = (r + .5f) / 7f
                        val angle = Math.toDegrees(atan((2 * u - 1) * tan(Math.toRadians(55.0))))
                        if (abs(angle - error) > 80) continue
                        candidates += WaypointCandidate(angle, corridorMass - abs(angle - error) / 260.0 + stability(angle), u, v)
                    }
                }
            }
        }
        val best = candidates.maxByOrNull { it.score } ?: return reject("uncertain")
        val rawBearing = heading + Math.toRadians(best.angleDeg)
        val prevLocked = lockedRad
        // Smooth consecutive 2D heatmap bearings within 45 deg so adjacent grid cells do not yank steering.
        val bearing = if (heatmap != null && prevLocked != null && abs(degrees(rawBearing - prevLocked)) <= 45.0) {
            prevLocked + Math.toRadians(0.65 * degrees(rawBearing - prevLocked))
        } else {
            rawBearing
        }
        lockedRad = bearing
        return VisualWaypoint(WaypointState.TRACK, if (heatmap == null) "sector" else "heatmap",
            route, bearing, candidates.sortedByDescending { it.score }.take(3))
    }
}
