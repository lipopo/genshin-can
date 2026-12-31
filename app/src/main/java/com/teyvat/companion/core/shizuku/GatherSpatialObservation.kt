package com.teyvat.companion.core.shizuku

/** Posture classification separated cleanly from target spatial height. */
enum class PlayerPosture {
    GROUNDED,
    CLIMBING,
    SWIMMING,
    DIVING,
    AIRBORNE,
    GLIDING;

    val isGroundSafe: Boolean get() = this == GROUNDED

    companion object {
        fun fromFeatures(f: GenshinFrameFeatures): PlayerPosture = when {
            f.isDiving -> DIVING
            f.isSwimming -> SWIMMING
            f.isGliding -> GLIDING
            f.isAirborne -> AIRBORNE
            f.isClimbing -> CLIMBING
            else -> GROUNDED
        }
    }
}

/**
 * Immutable per-frame perception & localization bundle shared across safety monitor,
 * spatial target tracker, perception scheduler, trajectory planner, and replay logger
 * so the same frame is never decoded or feature-extracted twice.
 */
internal data class GatherSpatialObservation(
    val leaseId: String,
    val frameSeq: Long,
    /** Monotonic timestamp (System.nanoTime() / 1_000_000L) when capture completed. */
    val observedAtMonoMs: Long,
    /** Wall-clock timestamp for persistent logs only (never used for motion dt!). */
    val wallTimeMs: Long,
    val playerPos: NavPoint,
    val minimapNcc: Float,
    val headingObserved: Boolean,
    val playerHeadingRad: Double,
    val cameraYawRad: Double,
    val cameraPitchEst: Float,
    val posture: PlayerPosture,
    val hpRatio: Float,
    val staminaRatio: Float,
    val motionFlow: Float,
    val clearCenter: Float,
    val upperWallRatio: Float,
    val lowerDropoffRisk: Float,
    val waterAheadRisk: Float,
    val cnnDropoffRisk: Float,
    val cnnGroundWalkable: Float,
    val promptRowY: Float?,
    val promptLabel: String,
    val promptMatchesTarget: Boolean,
    val activeTarget: GatherSpatialTarget?,
    val candidates: List<GatherSpatialTarget> = emptyList(),
    /** Number of same-material pending catalog nodes within ambiguity radius (6u). */
    val nearbySameMaterialCount: Int = 0,
    val modelInferMs: Long = 0L,
    val usedSpatialModel: Boolean = false
) {
    val hasTerrainHazard: Boolean
        get() = lowerDropoffRisk >= 0.28f || waterAheadRisk >= 0.42f || cnnDropoffRisk >= 0.36f
}
