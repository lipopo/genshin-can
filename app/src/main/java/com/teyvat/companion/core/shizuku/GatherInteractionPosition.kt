package com.teyvat.companion.core.shizuku

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * Computes the optimal interaction stand position, intermediate local skirt waypoint,
 * and confirmed safe corridor for a [GatherSpatialTarget] (`GatherInteractionPosition`).
 *
 * Key principle (`docs/GATHER_3D_VISION.md` & Section 7.1):
 * - NEVER drive the character into the geometric center of the material!
 * - Ground plants: stand `1.55u` short of the plant along an unobstructed approach ray so
 *   Genshin's `[X]` pickup prompt triggers cleanly without trampling past or hitting rocks/statues behind it.
 * - Wall/cliff plants: stage `2.15u` in front of wall base (`CLIMB_REQUIRED`).
 * - Tree items: stage `1.95u` from trunk base without climbing the trunk.
 * - Reuses verified stand offsets from [GatherSpatialMemory] when unambiguous and high-confidence.
 */
internal class GatherInteractionPosition(
    private val groundStandBackoffUnits: Float = 1.55f,
    private val wallStagingBackoffUnits: Float = 2.15f,
    private val treeStagingBackoffUnits: Float = 1.95f
) {
    data class StandPlan(
        val accessibility: GatherAccessibility,
        val standOffsetFromOriginX: Float?,
        val standOffsetFromOriginY: Float?,
        val localWaypointOffsetX: Float?,
        val localWaypointOffsetY: Float?,
        val approachBearingRad: Double?,
        val corridorLengthUnits: Float,
        val corridorHalfWidthUnits: Float,
        val obstacleBoundaryUnits: Float,
        val scaleSource: GatherScaleSource,
        val error95Units: Float
    )

    fun compute(
        node: GatherNode,
        playerOriginPos: NavPoint,
        depthEst: GatherDepthEstimator.SpatialEstimate,
        memoryRecord: GatherSpatialMemory.SpatialNodeRecord?,
        memoryVersionOk: Boolean,
        obstacles: LocalObstacleMemory,
        traversability: VisualTraversabilityPrediction?,
        clearCenter: Float,
        ambiguousIdentity: Boolean,
        modelStandOffsetXY: Pair<Float, Float>? = null,
        modelCorridorLen: Float? = null,
        modelHalfWidth: Float? = null,
        nowWallMs: Long = System.currentTimeMillis()
    ): StandPlan {
        if (depthEst.intermediateObstacleClimbed) {
            return StandPlan(
                accessibility = GatherAccessibility.BLOCKED,
                standOffsetFromOriginX = null,
                standOffsetFromOriginY = null,
                localWaypointOffsetX = null,
                localWaypointOffsetY = null,
                approachBearingRad = null,
                corridorLengthUnits = 0f,
                corridorHalfWidthUnits = 0f,
                obstacleBoundaryUnits = 0f,
                scaleSource = GatherScaleSource.NONE,
                error95Units = Float.MAX_VALUE
            )
        }

        // 1. Check verified persistent spatial memory first (only when unambiguous & not downgraded!)
        if (!ambiguousIdentity && memoryRecord != null && memoryVersionOk) {
            val remembered = memoryRecord.bestStandWorldPos(playerOriginPos, node.pos)
            if (remembered != null) {
                val (standWorld, bearing) = remembered
                val pen = obstacles.routePenalty(playerOriginPos, standWorld, nowWallMs)
                if (pen < 25f) {
                    val sx = standWorld.x - playerOriginPos.x
                    val sy = standWorld.y - playerOriginPos.y
                    val dist = hypot(sx, sy)
                    val openScore = traversability?.groundWalkable ?: clearCenter
                    val clearLen = estimateClearCorridorLength(dist + 1.2f, openScore, traversability?.deadWallRisk ?: 0f)
                    val halfW = estimateHalfWidth(openScore, traversability)
                    val access = when (memoryRecord.attachmentType) {
                        GatherAttachmentType.WALL, GatherAttachmentType.CLIFF ->
                            if (memoryRecord.heightRelation == GatherHeightRelation.ABOVE) GatherAccessibility.CLIMB_REQUIRED
                            else GatherAccessibility.DIRECT_WALK
                        GatherAttachmentType.ROOF -> GatherAccessibility.HEIGHT_CHANGE_REQUIRED
                        else -> GatherAccessibility.DIRECT_WALK
                    }
                    return StandPlan(
                        accessibility = access,
                        standOffsetFromOriginX = sx,
                        standOffsetFromOriginY = sy,
                        localWaypointOffsetX = null,
                        localWaypointOffsetY = null,
                        approachBearingRad = bearing,
                        corridorLengthUnits = clearLen,
                        corridorHalfWidthUnits = halfW,
                        obstacleBoundaryUnits = clearLen + 0.8f,
                        scaleSource = GatherScaleSource.PRIOR_MEMORY,
                        error95Units = memoryRecord.error95Units
                    )
                }
            }
        }

        // 2. Determine accessibility from spatial surface + height relation
        val accessibility = when {
            depthEst.attachmentType == GatherAttachmentType.WALL ||
                depthEst.attachmentType == GatherAttachmentType.CLIFF -> {
                if (depthEst.heightRelation == GatherHeightRelation.BELOW) GatherAccessibility.HEIGHT_CHANGE_REQUIRED
                else GatherAccessibility.CLIMB_REQUIRED
            }
            depthEst.attachmentType == GatherAttachmentType.ROOF -> GatherAccessibility.HEIGHT_CHANGE_REQUIRED
            depthEst.attachmentType == GatherAttachmentType.TREE &&
                depthEst.heightRelation == GatherHeightRelation.ABOVE -> GatherAccessibility.HEIGHT_CHANGE_REQUIRED
            depthEst.heightRelation == GatherHeightRelation.ABOVE ||
                depthEst.heightRelation == GatherHeightRelation.BELOW -> GatherAccessibility.HEIGHT_CHANGE_REQUIRED
            depthEst.heightRelation == GatherHeightRelation.SAME_LEVEL &&
                (depthEst.attachmentType == GatherAttachmentType.GROUND ||
                    depthEst.attachmentType == GatherAttachmentType.TREE ||
                    depthEst.attachmentType == GatherAttachmentType.WATER_EDGE) -> {
                if (clearCenter < 0.32f || (traversability?.deadWallRisk ?: 0f) > 0.62f) {
                    GatherAccessibility.SIDE_APPROACH
                } else {
                    GatherAccessibility.DIRECT_WALK
                }
            }
            else -> GatherAccessibility.UNKNOWN
        }

        // Without reliable metric scale, never output world-unit stand coordinates!
        val tx = depthEst.targetOffsetFromPlayerX
        val ty = depthEst.targetOffsetFromPlayerY
        if (!depthEst.scaleSource.isMetricReliable || tx == null || ty == null || ambiguousIdentity) {
            return StandPlan(
                accessibility = accessibility,
                standOffsetFromOriginX = null,
                standOffsetFromOriginY = null,
                localWaypointOffsetX = null,
                localWaypointOffsetY = null,
                approachBearingRad = depthEst.worldBearingRad,
                corridorLengthUnits = 0f,
                corridorHalfWidthUnits = 0f,
                obstacleBoundaryUnits = Float.MAX_VALUE,
                scaleSource = depthEst.scaleSource,
                error95Units = Float.MAX_VALUE
            )
        }

        val targetDist = hypot(tx, ty)
        val directRay = atan2(ty.toDouble(), tx.toDouble())
        val backoff = when (depthEst.attachmentType) {
            GatherAttachmentType.WALL, GatherAttachmentType.CLIFF -> wallStagingBackoffUnits
            GatherAttachmentType.TREE -> treeStagingBackoffUnits
            else -> groundStandBackoffUnits
        }

        // Choose approach ray: rotate laterally by +-38 deg if direct ray was previously blocked
        var chosenBearing = directRay
        var sideSkirt = accessibility == GatherAccessibility.SIDE_APPROACH
        val failedAngles = memoryRecord?.failedApproachBearingsRad.orEmpty()
        if (sideSkirt || failedAngles.any { abs(GatherMotionState.shortestAngleDiffRad(it, directRay)) < Math.toRadians(25.0) }) {
            val leftCandidate = GatherMotionState.wrapAngleRad(directRay - Math.toRadians(38.0))
            val rightCandidate = GatherMotionState.wrapAngleRad(directRay + Math.toRadians(38.0))
            val leftOpen = traversability?.sectorOpenness?.getOrNull(2) ?: 0.5f
            val rightOpen = traversability?.sectorOpenness?.getOrNull(4) ?: 0.5f
            chosenBearing = if (leftOpen >= rightOpen) leftCandidate else rightCandidate
            sideSkirt = true
        }

        // Stand position sits `backoff` units short of the target along `chosenBearing`
        val standX: Float
        val standY: Float
        if (modelStandOffsetXY != null && hypot(modelStandOffsetXY.first - tx, modelStandOffsetXY.second - ty) <= 3.5f) {
            standX = modelStandOffsetXY.first
            standY = modelStandOffsetXY.second
        } else if (targetDist <= backoff) {
            // Already within pickup ring distance -> stand right where we are or slightly aligned
            standX = tx * 0.25f
            standY = ty * 0.25f
        } else {
            standX = tx - (backoff * cos(chosenBearing)).toFloat()
            standY = ty - (backoff * sin(chosenBearing)).toFloat()
        }

        var wpX: Float? = null
        var wpY: Float? = null
        if (sideSkirt && targetDist > 3.2f) {
            val midDist = min(targetDist * 0.65f, 4.5f)
            wpX = (midDist * cos(chosenBearing)).toFloat()
            wpY = (midDist * sin(chosenBearing)).toFloat()
        }

        val standDist = hypot(standX, standY)
        val openScore = traversability?.groundWalkable ?: clearCenter
        val deadWall = traversability?.deadWallRisk ?: (1f - clearCenter)
        val clearLen = modelCorridorLen?.takeIf { it > 0.5f }
            ?: estimateClearCorridorLength(standDist + 1.4f, openScore, deadWall)
        val halfWidth = modelHalfWidth?.takeIf { it > 0.5f }
            ?: estimateHalfWidth(openScore, traversability)

        return StandPlan(
            accessibility = if (sideSkirt && accessibility == GatherAccessibility.DIRECT_WALK) {
                GatherAccessibility.SIDE_APPROACH
            } else accessibility,
            standOffsetFromOriginX = standX,
            standOffsetFromOriginY = standY,
            localWaypointOffsetX = wpX,
            localWaypointOffsetY = wpY,
            approachBearingRad = chosenBearing,
            corridorLengthUnits = clearLen,
            corridorHalfWidthUnits = halfWidth,
            obstacleBoundaryUnits = clearLen + 0.6f,
            scaleSource = depthEst.scaleSource,
            error95Units = depthEst.error95Units
        )
    }

    private fun estimateClearCorridorLength(desiredDist: Float, groundWalkable: Float, deadWallRisk: Float): Float {
        if (deadWallRisk >= 0.72f || groundWalkable < 0.22f) return 0f
        val safetyScale = (0.45f + 0.65f * groundWalkable - 0.40f * deadWallRisk).coerceIn(0.30f, 1.05f)
        return (desiredDist * safetyScale).coerceIn(0.8f, 12.0f)
    }

    private fun estimateHalfWidth(groundWalkable: Float, pred: VisualTraversabilityPrediction?): Float {
        val center = pred?.sectorOpenness?.getOrNull(3) ?: groundWalkable
        val left = pred?.sectorOpenness?.getOrNull(2) ?: groundWalkable
        val right = pred?.sectorOpenness?.getOrNull(4) ?: groundWalkable
        val meanOpen = ((center + left + right) / 3f).coerceIn(0.15f, 1.0f)
        return (1.15f + 1.85f * meanOpen).coerceIn(1.10f, 3.00f)
    }
}
