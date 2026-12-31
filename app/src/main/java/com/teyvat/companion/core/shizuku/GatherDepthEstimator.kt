package com.teyvat.companion.core.shizuku

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Multi-frame metric spatial depth & height relation estimator (`GatherDepthEstimator`).
 *
 * Enforces strict geometric & embodied rules from `docs/GATHER_3D_VISION.md`:
 * 1. Single-frame monocular relative depth NEVER fabricates world coordinates (`UNSCALED_RELATIVE`).
 * 2. Pure camera rotation (`translation < 1.15u`) updates bearing ONLY — never metric depth!
 * 3. Multi-frame bearing triangulation across verified translation (`>= 1.15u`, parallax `>= 5.7°`)
 *    produces metric world offset `(dx, dy)` with `CALIBRATED_MOTION` or `MINIMAP_PARALLAX`.
 * 4. Character climbing posture (`PlayerPosture.CLIMBING`) is separated from target height:
 *    accidentally climbing a statue base (`#17944`) without high-target evidence flags an
 *    intermediate obstacle instead of falsely classifying the plant as `ABOVE`!
 */
internal class GatherDepthEstimator(
    private val horizontalFovRad: Double = Math.toRadians(68.0)
) {
    data class RayObservation(
        val trackId: Int,
        val monoMs: Long,
        val playerX: Float,
        val playerY: Float,
        val cameraYawRad: Double,
        val anchorU: Float,
        val anchorV: Float,
        val worldBearingRad: Double,
        val minimapNcc: Float,
        val fromMinimapFix: Boolean
    )

    data class SpatialEstimate(
        val worldBearingRad: Double,
        val relativeDepth01: Float?,
        val metricDistanceUnits: Float?,
        val targetOffsetFromPlayerX: Float?,
        val targetOffsetFromPlayerY: Float?,
        val scaleSource: GatherScaleSource,
        val heightRelation: GatherHeightRelation,
        val attachmentType: GatherAttachmentType,
        val intermediateObstacleClimbed: Boolean,
        val error95Units: Float
    )

    private val rayHistory = ArrayDeque<RayObservation>(12)

    fun reset() {
        rayHistory.clear()
    }

    /** Converts normalized screen horizontal coordinate `u in [0, 1]` to world bearing in radians. */
    fun screenUToWorldBearingRad(u: Float, cameraYawRad: Double): Double {
        val centered = (u.coerceIn(0f, 1f) - 0.5f).toDouble()
        // Linear tangent approximation across standard 16:10 horizontal FOV
        val angleOffset = atan2(2.0 * centered * kotlin.math.tan(horizontalFovRad * 0.5), 1.0)
        return GatherMotionState.wrapAngleRad(cameraYawRad + angleOffset)
    }

    fun estimate(
        trackId: Int,
        node: GatherNode,
        playerPos: NavPoint,
        cameraYawRad: Double,
        posture: PlayerPosture,
        minimapNcc: Float,
        anchorU: Float?,
        anchorV: Float?,
        modelRelDepth01: Float?,
        modelHeight: GatherHeightRelation,
        modelHeightConf: Float,
        modelAttachment: GatherAttachmentType,
        modelAttachmentConf: Float,
        promptMatchesTarget: Boolean,
        upperWallRatio: Float,
        waterRisk: Float,
        ambiguousCluster: Boolean,
        nowMonoMs: Long
    ): SpatialEstimate {
        // Clear stale rays or rays from a different track
        if (rayHistory.isNotEmpty() && (rayHistory.last().trackId != trackId ||
                nowMonoMs - rayHistory.last().monoMs > 4_500L)) {
            rayHistory.clear()
        }

        val catalogDist = playerPos.distanceTo(node.pos)
        val catalogBearing = atan2(
            (node.pos.y - playerPos.y).toDouble(),
            (node.pos.x - playerPos.x).toDouble()
        )

        // Separate player climbing posture from target height!
        // E.g. Windrise #17944: character climbed Statue base while target was a ground Windwheel Aster.
        val wallCapable = VisualTargetTracker.isWallCapableMaterial(node.material)
        val targetVisuallyHigh = (anchorV != null && anchorV < 0.34f && upperWallRatio >= 0.48f) ||
            (modelHeight == GatherHeightRelation.ABOVE && modelHeightConf >= 0.68f)
        val intermediateObstacleClimbed = posture == PlayerPosture.CLIMBING &&
            !promptMatchesTarget && !wallCapable && !targetVisuallyHigh

        val resolvedHeight = when {
            promptMatchesTarget && posture == PlayerPosture.GROUNDED -> GatherHeightRelation.SAME_LEVEL
            promptMatchesTarget && posture == PlayerPosture.CLIMBING && wallCapable -> GatherHeightRelation.SAME_LEVEL
            intermediateObstacleClimbed -> GatherHeightRelation.UNKNOWN
            modelHeight != GatherHeightRelation.UNKNOWN && modelHeightConf >= 0.62f -> modelHeight
            anchorV != null && anchorV >= 0.54f && posture == PlayerPosture.GROUNDED && upperWallRatio < 0.38f ->
                GatherHeightRelation.SAME_LEVEL
            anchorV != null && anchorV < 0.30f && upperWallRatio >= 0.55f && wallCapable ->
                GatherHeightRelation.ABOVE
            else -> GatherHeightRelation.UNKNOWN
        }

        val resolvedAttachment = when {
            promptMatchesTarget && posture == PlayerPosture.GROUNDED ->
                if (waterRisk >= 0.45f) GatherAttachmentType.WATER_EDGE else GatherAttachmentType.GROUND
            promptMatchesTarget && posture == PlayerPosture.CLIMBING && wallCapable ->
                GatherAttachmentType.WALL
            intermediateObstacleClimbed -> GatherAttachmentType.UNKNOWN
            modelAttachment != GatherAttachmentType.UNKNOWN && modelAttachmentConf >= 0.62f -> modelAttachment
            waterRisk >= 0.48f && catalogDist <= 14f -> GatherAttachmentType.WATER_EDGE
            resolvedHeight == GatherHeightRelation.SAME_LEVEL && !wallCapable && node.material != "鸟蛋" ->
                GatherAttachmentType.GROUND
            else -> GatherAttachmentType.UNKNOWN
        }

        // If target is not visually anchored on screen, do NOT fabricate metric visual coordinates
        if (anchorU == null || anchorV == null) {
            return SpatialEstimate(
                worldBearingRad = catalogBearing,
                relativeDepth01 = modelRelDepth01,
                metricDistanceUnits = null,
                targetOffsetFromPlayerX = null,
                targetOffsetFromPlayerY = null,
                scaleSource = if (modelRelDepth01 != null) GatherScaleSource.UNSCALED_RELATIVE else GatherScaleSource.NONE,
                heightRelation = resolvedHeight,
                attachmentType = resolvedAttachment,
                intermediateObstacleClimbed = intermediateObstacleClimbed,
                error95Units = Float.MAX_VALUE
            )
        }

        val visualBearing = screenUToWorldBearingRad(anchorU, cameraYawRad)
        val curRay = RayObservation(
            trackId = trackId,
            monoMs = nowMonoMs,
            playerX = playerPos.x,
            playerY = playerPos.y,
            cameraYawRad = cameraYawRad,
            anchorU = anchorU,
            anchorV = anchorV,
            worldBearingRad = visualBearing,
            minimapNcc = minimapNcc,
            fromMinimapFix = minimapNcc >= 0.62f
        )

        // Attempt multi-frame triangulation against earliest well-separated ray in this track
        var triangulatedDist: Float? = null
        var triangulatedSource = GatherScaleSource.UNSCALED_RELATIVE
        var triangulatedErr95 = Float.MAX_VALUE

        for (prior in rayHistory) {
            val baseDx = curRay.playerX - prior.playerX
            val baseDy = curRay.playerY - prior.playerY
            val baseline = hypot(baseDx, baseDy)
            val yawDelta = abs(GatherMotionState.shortestAngleDiffRad(prior.cameraYawRad, curRay.cameraYawRad))
            // Reject pure camera rotation or tiny translation baselines!
            if (baseline < MIN_TRANSLATION_BASELINE_UNITS) continue
            if (yawDelta > 0.40 && baseline < 1.85f) continue

            val sinParallax = sin(curRay.worldBearingRad - prior.worldBearingRad)
            if (abs(sinParallax) < MIN_PARALLAX_SIN) continue

            // Ray intersection: priorPos + d1 * u1 = curPos + d2 * u2
            // d2 = (baseDx * sin(b1) - baseDy * cos(b1)) / sin(b2 - b1)
            val num = baseDx * sin(prior.worldBearingRad) - baseDy * cos(prior.worldBearingRad)
            val d2 = (num / sinParallax).toFloat()
            if (d2.isFinite() && d2 in 0.6f..24.0f) {
                triangulatedDist = d2
                triangulatedSource = if (curRay.fromMinimapFix && prior.fromMinimapFix) {
                    GatherScaleSource.MINIMAP_PARALLAX
                } else {
                    GatherScaleSource.CALIBRATED_MOTION
                }
                val parallaxQuality = abs(sinParallax).toFloat().coerceIn(0.10f, 0.75f)
                triangulatedErr95 = (0.55f + 0.35f / parallaxQuality).coerceIn(0.75f, 2.35f)
                break
            }
        }

        if (rayHistory.size >= 12) rayHistory.removeFirst()
        rayHistory.addLast(curRay)

        // Fallback metric confirmation ONLY when unambiguous high-NCC minimap catalog position
        // corroborates a grounded same-level visual contact point (never from monocular depth alone!).
        if (triangulatedDist == null && !ambiguousCluster && minimapNcc >= 0.72f &&
            resolvedHeight == GatherHeightRelation.SAME_LEVEL &&
            resolvedAttachment == GatherAttachmentType.GROUND &&
            anchorV in 0.50f..0.88f && catalogDist in 1.2f..15.5f
        ) {
            val bearingDiscrepancy = abs(GatherMotionState.shortestAngleDiffRad(visualBearing, catalogBearing))
            if (bearingDiscrepancy <= Math.toRadians(22.0)) {
                triangulatedDist = catalogDist
                triangulatedSource = GatherScaleSource.MINIMAP_PARALLAX
                triangulatedErr95 = (1.10f + 0.08f * catalogDist).coerceIn(1.15f, 2.25f)
            }
        }

        val monoDepth = modelRelDepth01 ?: (1f - anchorV.coerceIn(0.15f, 0.92f)).coerceIn(0.05f, 0.95f)
        if (triangulatedDist == null || ambiguousCluster) {
            return SpatialEstimate(
                worldBearingRad = visualBearing,
                relativeDepth01 = monoDepth,
                metricDistanceUnits = null,
                targetOffsetFromPlayerX = null,
                targetOffsetFromPlayerY = null,
                scaleSource = GatherScaleSource.UNSCALED_RELATIVE,
                heightRelation = resolvedHeight,
                attachmentType = resolvedAttachment,
                intermediateObstacleClimbed = intermediateObstacleClimbed,
                error95Units = Float.MAX_VALUE
            )
        }

        val offX = (triangulatedDist * cos(visualBearing)).toFloat()
        val offY = (triangulatedDist * sin(visualBearing)).toFloat()
        return SpatialEstimate(
            worldBearingRad = visualBearing,
            relativeDepth01 = monoDepth,
            metricDistanceUnits = triangulatedDist,
            targetOffsetFromPlayerX = offX,
            targetOffsetFromPlayerY = offY,
            scaleSource = triangulatedSource,
            heightRelation = resolvedHeight,
            attachmentType = resolvedAttachment,
            intermediateObstacleClimbed = intermediateObstacleClimbed,
            error95Units = triangulatedErr95
        )
    }

    companion object {
        const val MIN_TRANSLATION_BASELINE_UNITS = 1.15f
        const val MIN_PARALLAX_SIN = 0.10 // ~5.7 degrees
    }
}
