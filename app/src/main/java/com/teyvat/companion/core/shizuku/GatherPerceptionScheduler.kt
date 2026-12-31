package com.teyvat.companion.core.shizuku

import kotlin.math.abs

/**
 * Event-driven 10-state perception & coordinate-prediction scheduler (`GatherPerceptionScheduler.kt`)
 * conforming to `docs/GATHER_3D_VISION.md`.
 *
 * Enforces:
 * - Single latest-frame acceptance (rejects stale/out-of-order observations).
 * - Skipping target-level 3D visual inference while a verified ground safety corridor remains valid
 *   and none of the 18 re-observation events fire.
 * - Mandatory re-observation (never blind push!) when arriving at predicted stand without a matching
 *   pickup prompt.
 */
internal class GatherPerceptionScheduler(
    private val corridorVerifier: GatherSafetyCorridor = GatherSafetyCorridor(),
    private val maxCameraTurnWithoutReobserveRad: Double = Math.toRadians(22.0),
    private val standArrivalCheckRadiusUnits: Float = 1.85f,
    private val minTrustedMinimapNcc: Float = 0.52f,
    private val maxDropoffRisk: Float = 0.18f,
    private val maxWaterRisk: Float = 0.35f,
    private val stallProgressThresholdUnits: Float = 0.35f
) {
    enum class State {
        EXPLORE,
        ACQUIRE,
        CONFIRM,
        PREDICT,
        CORRECT,
        FINE_ALIGN,
        INTERACT,
        VERIFY,
        RECOVER,
        ABORT
    }

    enum class ReobserveReason {
        NONE,
        INITIAL_ENTRY,
        TARGET_SWITCHED,
        TTL_EXPIRED,
        POSITION_RESIDUAL_HIGH,
        CAMERA_TURNED,
        POSTURE_CLIMB_CHANGED,
        COLLISION_OR_STALL,
        DISTANCE_NON_DECREASING,
        STAND_REACHED_NO_PROMPT,
        TARGET_UNCONFIRMED_OR_LOST,
        AMBIGUOUS_CLUSTER,
        NON_GROUND_OR_HEIGHT_DIFF,
        HAZARD_RISK,
        MINIMAP_JUMP_OR_WEAK,
        POST_COMBAT_RESET,
        POST_TELEPORT_RESET,
        CORRIDOR_UNSAFE
    }

    data class Decision(
        val state: State,
        val runVisualPerception: Boolean,
        val reason: ReobserveReason,
        val allowSmoothPrediction: Boolean,
        val corridorEval: GatherSafetyCorridor.CorridorEvaluation?
    ) {
        // Shadow computes exactly the same proposal as live mode, but never executes it.
        fun permitsPlan(mode: GatherControlMode, obs: GatherSpatialObservation,
                        target: GatherSpatialTarget, nowMs: Long): Boolean =
            mode != GatherControlMode.LEGACY && allowSmoothPrediction && !runVisualPerception &&
                state in setOf(State.PREDICT, State.FINE_ALIGN) &&
                reason == ReobserveReason.NONE && obs.headingObserved &&
                obs.posture.isGroundSafe && !obs.hasTerrainHazard &&
                !obs.promptMatchesTarget && obs.nearbySameMaterialCount == 1 &&
                nowMs - obs.observedAtMonoMs in 0L..749L &&
                target.canDriveGroundPrediction(nowMs, obs.leaseId)
    }

    var currentState: State = State.EXPLORE
        private set

    private var activeNodeId: Int? = null
    private var activeTrackId: Int = -1
    private var latestAcceptedFrameSeq: Long = -1L
    private var latestAcceptedMonoMs: Long = -1L
    private var targetObservedYawRad: Double = 0.0
    private var lastPosture: PlayerPosture = PlayerPosture.GROUNDED
    private var lastStandDist: Float = Float.POSITIVE_INFINITY
    private var nonDecreasingStreak: Int = 0
    private var pendingCombatReset: Boolean = false
    private var pendingTeleportReset: Boolean = false

    fun notifyCombatPreempted() {
        pendingCombatReset = true
        currentState = State.RECOVER
    }

    fun notifyTeleported() {
        pendingTeleportReset = true
        activeNodeId = null
        activeTrackId = -1
        lastStandDist = Float.POSITIVE_INFINITY
        nonDecreasingStreak = 0
        currentState = State.EXPLORE
    }

    fun reset() {
        currentState = State.EXPLORE
        activeNodeId = null
        activeTrackId = -1
        latestAcceptedFrameSeq = -1L
        latestAcceptedMonoMs = -1L
        lastPosture = PlayerPosture.GROUNDED
        lastStandDist = Float.POSITIVE_INFINITY
        nonDecreasingStreak = 0
        pendingCombatReset = false
        pendingTeleportReset = false
    }

    /**
     * Rejects out-of-order or stale visual inference results so late worker callbacks never
     * overwrite newer target state (`docs/GATHER_3D_VISION.md`).
     */
    fun acceptObservation(frameSeq: Long, observedMonoMs: Long, yawRad: Double): Boolean {
        if (frameSeq <= latestAcceptedFrameSeq || observedMonoMs < latestAcceptedMonoMs) {
            return false
        }
        latestAcceptedFrameSeq = frameSeq
        latestAcceptedMonoMs = observedMonoMs
        targetObservedYawRad = yawRad
        return true
    }

    fun recordConfirmedTarget(nodeId: Int?, trackId: Int, yawRad: Double, standDist: Float) {
        activeNodeId = nodeId
        activeTrackId = trackId
        targetObservedYawRad = yawRad
        lastStandDist = standDist
        nonDecreasingStreak = 0
        currentState = if (standDist <= 3.2f) State.FINE_ALIGN else State.PREDICT
    }

    fun decide(
        obs: GatherSpatialObservation,
        cachedTarget: GatherSpatialTarget?,
        motionState: GatherMotionState,
        candidateNodeId: Int,
        planarCatalogDist: Float,
        matchingPromptSelected: Boolean,
        pendingReceipt: Boolean,
        inRecoveryOrDetour: Boolean,
        fusionResidualHigh: Boolean,
        minimapJumpRejected: Boolean,
        recentStepStalled: Boolean,
        budgetExhausted: Boolean
    ): Decision {
        if (budgetExhausted) {
            currentState = State.ABORT
            return Decision(State.ABORT, false, ReobserveReason.NONE, false, null)
        }
        if (pendingReceipt) {
            currentState = State.VERIFY
            return Decision(State.VERIFY, false, ReobserveReason.NONE, false, null)
        }
        if (matchingPromptSelected) {
            currentState = State.INTERACT
            return Decision(State.INTERACT, false, ReobserveReason.NONE, false, null)
        }
        if (inRecoveryOrDetour) {
            currentState = State.RECOVER
            return Decision(State.RECOVER, false, ReobserveReason.COLLISION_OR_STALL, false, null)
        }
        if (planarCatalogDist > 19f) {
            currentState = State.EXPLORE
            return Decision(State.EXPLORE, false, ReobserveReason.NONE, false, null)
        }

        if (pendingTeleportReset) {
            pendingTeleportReset = false
            currentState = State.ACQUIRE
            return Decision(State.ACQUIRE, true, ReobserveReason.POST_TELEPORT_RESET, false, null)
        }
        if (pendingCombatReset) {
            pendingCombatReset = false
            currentState = State.ACQUIRE
            return Decision(State.ACQUIRE, true, ReobserveReason.POST_COMBAT_RESET, false, null)
        }
        if (activeNodeId != candidateNodeId) {
            val prevTrack = activeTrackId
            activeNodeId = candidateNodeId
            nonDecreasingStreak = 0
            lastStandDist = Float.POSITIVE_INFINITY
            currentState = State.ACQUIRE
            return Decision(
                State.ACQUIRE,
                true,
                if (prevTrack < 0) ReobserveReason.INITIAL_ENTRY else ReobserveReason.TARGET_SWITCHED,
                false,
                null
            )
        }

        val postureChanged = obs.posture != lastPosture
        lastPosture = obs.posture
        if (postureChanged || obs.posture != PlayerPosture.GROUNDED) {
            currentState = State.CORRECT
            return Decision(State.CORRECT, true, ReobserveReason.POSTURE_CLIMB_CHANGED, false, null)
        }
        if (obs.lowerDropoffRisk >= maxDropoffRisk || obs.cnnDropoffRisk >= 0.30f || obs.waterAheadRisk >= maxWaterRisk) {
            currentState = State.CORRECT
            return Decision(State.CORRECT, true, ReobserveReason.HAZARD_RISK, false, null)
        }
        if (minimapJumpRejected || obs.minimapNcc < minTrustedMinimapNcc) {
            currentState = State.CORRECT
            return Decision(State.CORRECT, true, ReobserveReason.MINIMAP_JUMP_OR_WEAK, false, null)
        }
        if (fusionResidualHigh) {
            currentState = State.CORRECT
            return Decision(State.CORRECT, true, ReobserveReason.POSITION_RESIDUAL_HIGH, false, null)
        }
        if (recentStepStalled) {
            currentState = State.CORRECT
            return Decision(State.CORRECT, true, ReobserveReason.COLLISION_OR_STALL, false, null)
        }

        if (cachedTarget == null) {
            currentState = State.ACQUIRE
            return Decision(State.ACQUIRE, true, ReobserveReason.INITIAL_ENTRY, false, null)
        }
        if (cachedTarget.ambiguousIdentity || obs.nearbySameMaterialCount > 1 || cachedTarget.nodeId == null) {
            currentState = State.CONFIRM
            return Decision(State.CONFIRM, true, ReobserveReason.AMBIGUOUS_CLUSTER, false, null)
        }
        if (obs.observedAtMonoMs >= cachedTarget.validUntilTimestampMs) {
            currentState = State.CORRECT
            return Decision(State.CORRECT, true, ReobserveReason.TTL_EXPIRED, false, null)
        }
        if (cachedTarget.visibility == GatherVisibility.NOT_VISIBLE || cachedTarget.confidence < 0.48f) {
            currentState = State.ACQUIRE
            return Decision(State.ACQUIRE, true, ReobserveReason.TARGET_UNCONFIRMED_OR_LOST, false, null)
        }
        if (cachedTarget.attachmentType != GatherAttachmentType.GROUND ||
            cachedTarget.heightRelation != GatherHeightRelation.SAME_LEVEL
        ) {
            currentState = State.CONFIRM
            return Decision(State.CONFIRM, true, ReobserveReason.NON_GROUND_OR_HEIGHT_DIFF, false, null)
        }

        val yawDelta = abs(GatherMotionState.shortestAngleDiffRad(targetObservedYawRad, obs.cameraYawRad))
        if (yawDelta > maxCameraTurnWithoutReobserveRad) {
            currentState = State.CORRECT
            return Decision(State.CORRECT, true, ReobserveReason.CAMERA_TURNED, false, null)
        }

        val standPos = cachedTarget.activeControlGoalWorldPos()
        if (standPos == null) {
            currentState = State.CONFIRM
            return Decision(State.CONFIRM, true, ReobserveReason.TARGET_UNCONFIRMED_OR_LOST, false, null)
        }

        val distToStand = motionState.predictedNavPoint(cachedTarget.mapId, cachedTarget.layerId).distanceTo(standPos)
        if (distToStand <= standArrivalCheckRadiusUnits) {
            // Arrived at predicted stand without matching pickup prompt -> MUST re-observe, NEVER blind-push!
            currentState = State.CONFIRM
            return Decision(State.CONFIRM, true, ReobserveReason.STAND_REACHED_NO_PROMPT, false, null)
        }

        if (lastStandDist.isFinite()) {
            if (distToStand >= lastStandDist - stallProgressThresholdUnits) {
                nonDecreasingStreak++
            } else {
                nonDecreasingStreak = 0
            }
            if (nonDecreasingStreak >= 2) {
                nonDecreasingStreak = 0
                lastStandDist = distToStand
                currentState = State.CORRECT
                return Decision(State.CORRECT, true, ReobserveReason.DISTANCE_NON_DECREASING, false, null)
            }
        }
        lastStandDist = distToStand

        val corridor = corridorVerifier.evaluate(
            motion = motionState,
            target = cachedTarget,
            leaseId = obs.leaseId,
            nowMonoMs = obs.observedAtMonoMs,
            dropoffRisk = maxOf(obs.lowerDropoffRisk, obs.cnnDropoffRisk * 0.75f),
            waterRisk = obs.waterAheadRisk
        )
        if (corridor.decision == GatherSafetyCorridor.DecisionType.AT_STAND_CHECK_PROMPT) {
            currentState = State.CONFIRM
            return Decision(State.CONFIRM, true, ReobserveReason.STAND_REACHED_NO_PROMPT, false, corridor)
        }
        if (corridor.decision != GatherSafetyCorridor.DecisionType.ALLOW_SEGMENT) {
            currentState = State.CORRECT
            return Decision(State.CORRECT, true, ReobserveReason.CORRIDOR_UNSAFE, false, corridor)
        }

        currentState = if (distToStand <= 3.2f) State.FINE_ALIGN else State.PREDICT
        return Decision(
            state = currentState,
            runVisualPerception = false,
            reason = ReobserveReason.NONE,
            allowSmoothPrediction = true,
            corridorEval = corridor
        )
    }
}
