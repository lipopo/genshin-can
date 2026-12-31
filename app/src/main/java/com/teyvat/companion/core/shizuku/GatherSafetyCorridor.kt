package com.teyvat.companion.core.shizuku

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Verifies local safety corridor constraints for predicted trajectory segments
 * exactly as specified in `docs/GATHER_3D_VISION.md`:
 *
 * ```
 * margin = error95 + driftBound(T) + stopDistance(speed)
 * L <= min(distanceToStand, clearLength) - margin
 * L * sin(min(abs(yawErrorRad), pi/2)) + error95 + driftBound(T) < usableHalfWidth
 * now + T + stopTime <= validUntil
 * ```
 */
internal class GatherSafetyCorridor(
    private val calibration: GatherMotionCalibration = GatherMotionCalibration()
) {
    enum class DecisionType {
        ALLOW_SEGMENT,
        AT_STAND_CHECK_PROMPT,
        STOP_REOBSERVE,
        REJECT_UNSAFE
    }

    data class CorridorEvaluation(
        val decision: DecisionType,
        val executableLengthUnits: Float,
        val plannedDurationMs: Long,
        val peakSpeedUnitsPerSec: Float,
        val safetyMarginUnits: Float,
        val lateralErrorBoundUnits: Float,
        val usableHalfWidthUnits: Float,
        val reason: String
    )

    fun evaluate(
        motion: GatherMotionState,
        target: GatherSpatialTarget,
        leaseId: String,
        nowMonoMs: Long,
        dropoffRisk: Float = 0f,
        waterRisk: Float = 0f,
        standArrivalToleranceUnits: Float = 1.35f
    ): CorridorEvaluation {
        if (dropoffRisk >= 0.26f || waterRisk >= 0.40f) {
            return reject(DecisionType.REJECT_UNSAFE, "terrain_hazard(drop=$dropoffRisk,water=$waterRisk)")
        }
        if (!target.canDriveGroundPrediction(nowMonoMs, leaseId)) {
            return reject(DecisionType.STOP_REOBSERVE, "target_not_eligible_for_prediction")
        }

        val stand = target.activeControlGoalWorldPos()
            ?: return reject(DecisionType.STOP_REOBSERVE, "missing_stand_pos")
        val distToStand = hypot(stand.x - motion.predictedX, stand.y - motion.predictedY)

        val motionErr95 = 1.96f * sqrt(motion.positionVariance.coerceAtLeast(0.04f))
        val error95 = maxOf(target.positionUncertainty, motionErr95 * 0.65f)

        // Already inside interaction stand tolerance -> brake and inspect prompt rather than creeping blindly!
        if (distToStand <= maxOf(standArrivalToleranceUnits, error95 * 0.85f)) {
            return CorridorEvaluation(
                decision = DecisionType.AT_STAND_CHECK_PROMPT,
                executableLengthUnits = 0f,
                plannedDurationMs = 0L,
                peakSpeedUnitsPerSec = 0f,
                safetyMarginUnits = error95,
                lateralErrorBoundUnits = error95,
                usableHalfWidthUnits = (target.safeCorridorHalfWidth - calibration.playerCollisionRadiusUnits).coerceAtLeast(0f),
                reason = "at_stand_tolerance"
            )
        }

        val desiredBearing = kotlin.math.atan2(
            (stand.y - motion.predictedY).toDouble(),
            (stand.x - motion.predictedX).toDouble()
        )
        val headingDiff = abs(GatherMotionState.shortestAngleDiffRad(motion.cameraYawRad, desiredBearing)).toFloat()
        val totalYawErr = target.yawErrorRad + sqrt(motion.headingVariance.coerceAtLeast(0.001f))

        // If direction error reaches >= 90 deg relative to confirmed corridor or uncertainty is orthogonal, stop & re-observe.
        if (totalYawErr >= (PI / 2.0).toFloat() || headingDiff > Math.toRadians(115.0).toFloat()) {
            return reject(DecisionType.STOP_REOBSERVE, "yaw_error_too_large")
        }

        val usableHalfWidth = target.safeCorridorHalfWidth - calibration.playerCollisionRadiusUnits
        if (usableHalfWidth <= error95 + 0.10f) {
            return reject(DecisionType.STOP_REOBSERVE, "corridor_too_narrow")
        }

        val remainingTtlMs = target.validUntilTimestampMs - nowMonoMs
        if (remainingTtlMs <= MIN_SEGMENT_DURATION_MS + calibration.inputResponseDelayMs) {
            return reject(DecisionType.STOP_REOBSERVE, "ttl_insufficient")
        }

        // Choose safe segment duration T in [180ms, 520ms] respecting TTL and peak quintic speed (1.875 * L / T)
        val currentStopDist = calibration.stoppingDistanceUnits(motion.actualSpeed)
        val rawCap = min(distToStand, min(target.safeCorridorLength, target.obstacleBoundaryUnits))
        val prelimMargin = error95 + currentStopDist + 0.18f
        val maxCandidateLen = (rawCap - prelimMargin).coerceAtMost(MAX_SINGLE_SEGMENT_UNITS)
        if (maxCandidateLen < MIN_EXECUTABLE_LENGTH_UNITS) {
            return reject(DecisionType.STOP_REOBSERVE, "insufficient_longitudinal_margin")
        }

        // Target comfortable approach speed (slower near stand so quintic peak never overshoots)
        val desiredPeakSpeed = when {
            distToStand <= 3.5f -> min(5.4f, calibration.maxWalkRunSpeed * 0.55f)
            distToStand <= 7.5f -> min(8.2f, calibration.maxWalkRunSpeed * 0.78f)
            else -> calibration.maxWalkRunSpeed * 0.92f
        }

        // Quintic peak speed: vMax = 1.875 * L / T  =>  T >= 1.875 * L / desiredPeakSpeed
        val maxAllowedDurationMs = (remainingTtlMs - calibration.stoppingDurationMs(desiredPeakSpeed * 0.5f) - 20L)
            .coerceAtMost(MAX_SEGMENT_DURATION_MS)
        if (maxAllowedDurationMs < MIN_SEGMENT_DURATION_MS) {
            return reject(DecisionType.STOP_REOBSERVE, "ttl_budget_after_brake_too_short")
        }

        // Shrink L if needed so T fits inside maxAllowedDurationMs and lateral bound holds
        var segLen = min(maxCandidateLen, desiredPeakSpeed * (maxAllowedDurationMs / 1000f) / QUINTIC_PEAK_FACTOR)
        val sinYaw = sin(min(abs(totalYawErr).toDouble(), PI / 2.0)).toFloat()
        if (sinYaw > 1e-3f) {
            val maxLateralLen = (usableHalfWidth - error95 - 0.12f) / (sinYaw + calibration.driftRatePerUnit)
            segLen = min(segLen, maxLateralLen)
        }
        if (segLen < MIN_EXECUTABLE_LENGTH_UNITS) {
            return reject(DecisionType.STOP_REOBSERVE, "lateral_or_ttl_clamped_below_min")
        }

        val durationMs = ((QUINTIC_PEAK_FACTOR * segLen / desiredPeakSpeed) * 1000f).toLong()
            .coerceIn(MIN_SEGMENT_DURATION_MS, maxAllowedDurationMs)
        val peakSpeed = QUINTIC_PEAK_FACTOR * segLen / (durationMs / 1000f)
        val meanSpeed = segLen / (durationMs / 1000f)
        val drift = calibration.driftBoundUnits(durationMs, meanSpeed, headingDiff * 0.25f)
        val stopDist = calibration.stoppingDistanceUnits(meanSpeed * 0.6f)
        val margin = error95 + drift + stopDist
        val finalAllowedLen = min(rawCap - margin, segLen)

        if (finalAllowedLen < MIN_EXECUTABLE_LENGTH_UNITS) {
            return reject(DecisionType.STOP_REOBSERVE, "final_margin_exceeded")
        }

        val finalPeak = QUINTIC_PEAK_FACTOR * finalAllowedLen / (durationMs / 1000f)
        if (calibration.speedToStickMagnitude(finalPeak) <= calibration.stickDeadzone) {
            return reject(DecisionType.STOP_REOBSERVE, "speed_inside_deadzone")
        }
        val lateralBound = finalAllowedLen * sinYaw + error95 + drift
        if (lateralBound >= usableHalfWidth) {
            return reject(DecisionType.STOP_REOBSERVE, "lateral_bound_exceeded")
        }
        val stopTimeMs = calibration.stoppingDurationMs(meanSpeed * 0.5f)
        if (nowMonoMs + durationMs + stopTimeMs > target.validUntilTimestampMs) {
            return reject(DecisionType.STOP_REOBSERVE, "valid_until_exceeded")
        }

        return CorridorEvaluation(
            decision = DecisionType.ALLOW_SEGMENT,
            executableLengthUnits = finalAllowedLen,
            plannedDurationMs = durationMs,
            peakSpeedUnitsPerSec = finalPeak,
            safetyMarginUnits = margin,
            lateralErrorBoundUnits = lateralBound,
            usableHalfWidthUnits = usableHalfWidth,
            reason = "ok"
        )
    }

    private fun reject(type: DecisionType, reason: String) = CorridorEvaluation(
        decision = type,
        executableLengthUnits = 0f,
        plannedDurationMs = 0L,
        peakSpeedUnitsPerSec = 0f,
        safetyMarginUnits = 0f,
        lateralErrorBoundUnits = 0f,
        usableHalfWidthUnits = 0f,
        reason = reason
    )

    companion object {
        const val QUINTIC_PEAK_FACTOR = 1.875f
        const val MIN_EXECUTABLE_LENGTH_UNITS = 0.45f
        const val MAX_SINGLE_SEGMENT_UNITS = 5.2f
        const val MIN_SEGMENT_DURATION_MS = 180L
        const val MAX_SEGMENT_DURATION_MS = 520L
    }
}
