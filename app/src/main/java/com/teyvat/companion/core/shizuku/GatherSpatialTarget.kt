package com.teyvat.companion.core.shizuku

import kotlin.math.atan2
import kotlin.math.hypot

/** Rollout gate for progressive deployment of 3D spatial perception and smooth motion control. */
enum class GatherControlMode {
    /** Original 2D coordinate + glint pulse gather controller (100% fallback baseline). */
    LEGACY,
    /** Runs spatial perception + smooth trajectory planner in shadow only; never writes gamepad. */
    SPATIAL_SHADOW,
    /** Enables calibrated smooth coordinate control only on verified safe SAME_LEVEL GROUND segments. */
    SPATIAL_ASSIST,
    /** Full event-driven spatial perception, spatial memory reuse, and smooth trajectory control. */
    SPATIAL_FULL;

    companion object {
        fun fromString(raw: String?): GatherControlMode =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: LEGACY
    }
}

/** How the player can physically reach the interaction volume of a gather target. */
enum class GatherAccessibility {
    DIRECT_WALK,
    SIDE_APPROACH,
    CLIMB_REQUIRED,
    HEIGHT_CHANGE_REQUIRED,
    OCCLUDED,
    BLOCKED,
    UNKNOWN
}

/** Instantaneous visibility state of a tracked material instance. */
enum class GatherVisibility {
    VISIBLE,
    PARTIAL_OCCLUDED,
    MEMORY_ONLY,
    AMBIGUOUS,
    NOT_VISIBLE
}

/** Evidence source providing metric world-unit scale for local target & stand offsets. */
enum class GatherScaleSource {
    /** Metric scale confirmed via calibrated motion displacement + multi-frame parallax or fix. */
    CALIBRATED_MOTION,
    /** Metric scale confirmed via high-NCC minimap displacement across frames. */
    MINIMAP_PARALLAX,
    /** Metric stand offset loaded from verified persistent spatial memory for an unambiguous node. */
    PRIOR_MEMORY,
    /** Single-frame monocular relative depth ordering only (MUST NOT drive coordinate prediction). */
    UNSCALED_RELATIVE,
    /** No spatial depth evidence available. */
    NONE;

    val isMetricReliable: Boolean
        get() = this == CALIBRATED_MOTION || this == MINIMAP_PARALLAX || this == PRIOR_MEMORY
}

/**
 * Unified 3D spatial target representation separating:
 * 1. Catalog / estimated material world position ([worldX], [worldY], [relativeZ])
 * 2. Visual attachment anchor on screen ([anchorU], [anchorV]) vs visual center ([screenX], [screenY])
 * 3. Fixed local reference origin at confirmation ([originX], [originY])
 * 4. Best interaction stand position ([standOffsetX], [standOffsetY]) — distinct from material center!
 * 5. Confirmed obstacle boundary and usable safe corridor ([safeCorridorLength], [safeCorridorHalfWidth])
 */
internal data class GatherSpatialTarget(
    val trackId: Int,
    val materialId: Int,
    val materialName: String,
    /** Null when multiple same-material catalog nodes overlap within ambiguity radius. */
    val nodeId: Int?,
    val mapId: Int = 2,
    val layerId: Int = 0,
    val worldX: Float,
    val worldY: Float,
    /** Metric vertical delta (targetZ - playerZ) only when calibrated; null when unknown. */
    val relativeZ: Float? = null,
    val heightRelation: GatherHeightRelation = GatherHeightRelation.UNKNOWN,
    val attachmentType: GatherAttachmentType = GatherAttachmentType.UNKNOWN,
    val screenX: Float? = null,
    val screenY: Float? = null,
    /** Normalized root / surface attachment point on screen [0..1], distinct from [screenX]/[screenY]. */
    val anchorU: Float? = null,
    val anchorV: Float? = null,
    /** Monocular relative depth ordering [0..1] (0=near, 1=far); NEVER treated as map units directly. */
    val relativeDepth: Float? = null,
    val estimatedDistance: Float = Float.MAX_VALUE,
    val targetBearingRad: Double = 0.0,
    val visibility: GatherVisibility = GatherVisibility.NOT_VISIBLE,
    val occlusionRatio: Float = 0f,
    val accessibility: GatherAccessibility = GatherAccessibility.UNKNOWN,
    val confidence: Float = 0f,
    /** 95th-percentile horizontal position error bound in map units (from calibration/validation). */
    val positionUncertainty: Float = Float.MAX_VALUE,
    val yawErrorRad: Float = Math.PI.toFloat(),
    val scaleSource: GatherScaleSource = GatherScaleSource.NONE,
    val ambiguousIdentity: Boolean = false,
    /** Monotonic observation timestamp in milliseconds. */
    val observationTimestampMs: Long = 0L,
    /** Monotonic expiration timestamp in milliseconds after which re-perception is mandatory. */
    val validUntilTimestampMs: Long = 0L,
    /** Fixed reference origin (player foot world X/Y at confirmation time). */
    val originX: Float = worldX,
    val originY: Float = worldY,
    /** Material offset relative to ([originX], [originY]) in map East/South units, if metric scale exists. */
    val targetOffsetX: Float? = null,
    val targetOffsetY: Float? = null,
    /** Recommended interaction stand offset relative to ([originX], [originY]) in map units. */
    val standOffsetX: Float? = null,
    val standOffsetY: Float? = null,
    /** Recommended local waypoint offset when side-approach / obstacle skirting is needed. */
    val localWaypointOffsetX: Float? = null,
    val localWaypointOffsetY: Float? = null,
    val recommendedApproachDirectionRad: Double? = null,
    /** Nearest detected obstacle distance along approach ray in map units. */
    val obstacleBoundaryUnits: Float = Float.MAX_VALUE,
    val safeCorridorLength: Float = 0f,
    val safeCorridorHalfWidth: Float = 0f,
    val interactionProbability: Float = 0f,
    val lastInteractionResult: GatherResult? = null,
    val failedApproaches: Int = 0,
    val leaseId: String = "",
    val frameSeq: Long = 0L
) {
    /** World-space position of the recommended pickup stand spot, or null if not metrically confirmed. */
    fun recommendedStandWorldPos(): NavPoint? {
        val sx = standOffsetX ?: return null
        val sy = standOffsetY ?: return null
        if (!scaleSource.isMetricReliable || !sx.isFinite() || !sy.isFinite()) return null
        return NavPoint(originX + sx, originY + sy, mapId = mapId, layer = layerId)
    }

    /** World-space position of the intermediate local approach waypoint, or stand position if direct. */
    fun activeControlGoalWorldPos(): NavPoint? {
        val wx = localWaypointOffsetX
        val wy = localWaypointOffsetY
        if (wx != null && wy != null && scaleSource.isMetricReliable && wx.isFinite() && wy.isFinite()) {
            return NavPoint(originX + wx, originY + wy, mapId = mapId, layer = layerId)
        }
        return recommendedStandWorldPos()
    }

    /** Material world position refined by metric local offset when available. */
    fun refinedMaterialWorldPos(): NavPoint {
        val tx = targetOffsetX
        val ty = targetOffsetY
        return if (tx != null && ty != null && scaleSource.isMetricReliable && tx.isFinite() && ty.isFinite()) {
            NavPoint(originX + tx, originY + ty, mapId = mapId, layer = layerId)
        } else {
            NavPoint(worldX, worldY, mapId = mapId, layer = layerId)
        }
    }

    fun distanceToStand(playerPos: NavPoint): Float {
        val stand = recommendedStandWorldPos() ?: return Float.MAX_VALUE
        return hypot(stand.x - playerPos.x, stand.y - playerPos.y)
    }

    fun bearingToStandRad(playerPos: NavPoint): Double? {
        val stand = activeControlGoalWorldPos() ?: return null
        return atan2((stand.y - playerPos.y).toDouble(), (stand.x - playerPos.x).toDouble())
    }

    fun isFresh(nowMonoMs: Long): Boolean =
        observationTimestampMs > 0L && nowMonoMs in observationTimestampMs..validUntilTimestampMs

    /**
     * Strict gate from GATHER_3D_VISION.md:
     * Only unambiguous, metrically scaled, unexpired, same-level ground targets with a verified
     * corridor and bounded error95 may hand off to lightweight coordinate prediction.
     */
    fun canDriveGroundPrediction(
        nowMonoMs: Long,
        expectedLeaseId: String,
        minConfidence: Float = 0.55f,
        maxError95Units: Float = 2.4f
    ): Boolean {
        if (expectedLeaseId.isNotEmpty() && leaseId.isNotEmpty() && leaseId != expectedLeaseId) return false
        if (!isFresh(nowMonoMs)) return false
        if (ambiguousIdentity || nodeId == null) return false
        if (!scaleSource.isMetricReliable) return false
        if (heightRelation != GatherHeightRelation.SAME_LEVEL) return false
        if (attachmentType != GatherAttachmentType.GROUND) return false
        if (accessibility != GatherAccessibility.DIRECT_WALK && accessibility != GatherAccessibility.SIDE_APPROACH) return false
        if (visibility == GatherVisibility.NOT_VISIBLE || visibility == GatherVisibility.AMBIGUOUS) return false
        if (confidence < minConfidence || !confidence.isFinite()) return false
        if (!positionUncertainty.isFinite() || positionUncertainty > maxError95Units) return false
        if (safeCorridorLength <= 0.4f || safeCorridorHalfWidth <= 0.45f) return false
        return recommendedStandWorldPos() != null
    }
}
