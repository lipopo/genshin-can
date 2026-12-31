package com.teyvat.companion.core.shizuku

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

/**
 * Lightweight monotonic Dead Reckoning motion predictor (`GatherMotionPredictor`).
 *
 * - Integrates ONLY confirmed gamepad commands `(lx, ly, rx)` over real monotonic `dt`.
 * - Separates active stick thrust from zero-stick braking/coasting so `atan2(0, 0)` is never evaluated.
 * - Models startup velocity lag (`startupTauMs`), release deceleration, camera yaw rotation,
 *   and collision stagnation (`blockedRatio`), while maintaining a bounded command history ring
 *   for retroactive delayed-minimap-fix replay in [GatherPositionFilter].
 */
internal class GatherMotionPredictor(
    val calibration: GatherMotionCalibration = GatherMotionCalibration(),
    private val maxHistoryEntries: Int = 128
) {
    data class SentInputSlice(
        val startMonoMs: Long,
        val endMonoMs: Long,
        val lx: Float,
        val ly: Float,
        val rx: Float,
        val sprint: Boolean,
        val cameraYawStartRad: Double,
        val blockedRatio: Float = 0f
    )

    private val history = ArrayDeque<SentInputSlice>(maxHistoryEntries)

    fun clearHistory() {
        history.clear()
    }

    fun historySnapshot(): List<SentInputSlice> = history.toList()

    /**
     * Integrates one confirmed input slice `[startMonoMs, endMonoMs]` forward from [prev]
     * and records the slice for delayed minimap measurement alignment.
     */
    fun integrateConfirmedInput(
        prev: GatherMotionState,
        lx: Float,
        ly: Float,
        rx: Float = 0f,
        sprint: Boolean = false,
        startMonoMs: Long,
        endMonoMs: Long,
        blockedRatio: Float = 0f,
        recordHistory: Boolean = true
    ): GatherMotionState {
        if (endMonoMs <= startMonoMs) {
            return prev.copy(updatedAtMonoMs = max(prev.updatedAtMonoMs, endMonoMs))
        }
        val clampedDtMs = (endMonoMs - startMonoMs).coerceAtMost(MAX_INTEGRATION_STEP_MS)
        val dtSec = clampedDtMs / 1000f

        if (recordHistory) {
            if (history.size >= maxHistoryEntries) history.removeFirst()
            history.addLast(
                SentInputSlice(
                    startMonoMs = startMonoMs,
                    endMonoMs = startMonoMs + clampedDtMs,
                    lx = lx,
                    ly = ly,
                    rx = rx,
                    sprint = sprint,
                    cameraYawStartRad = prev.cameraYawRad,
                    blockedRatio = blockedRatio
                )
            )
        }

        // Camera yaw evolution when rx is non-zero
        val yawRateRadPerSec = if (kotlin.math.abs(rx) > 0.08f) {
            Math.toRadians((rx.coerceIn(-1f, 1f) * calibration.cameraYawDegPerSecAtFullRx).toDouble()).toFloat()
        } else 0f
        val midYawRad = GatherMotionState.wrapAngleRad(prev.cameraYawRad + yawRateRadPerSec * dtSec * 0.5)
        val endYawRad = GatherMotionState.wrapAngleRad(prev.cameraYawRad + yawRateRadPerSec * dtSec)

        val mag = hypot(lx, ly)
        val blockedScale = (1f - blockedRatio.coerceIn(0f, 1f)).coerceIn(0f, 1f)

        val newSpeed: Float
        val moveTheta: Double
        val mode: GatherMovementMode

        if (mag <= calibration.stickDeadzone) {
            // Zero-stick braking model: coast along existing velocity direction without atan2(0, 0)
            val decel = calibration.releaseDecelUnitsPerSec2.coerceAtLeast(4f)
            newSpeed = (prev.actualSpeed - decel * dtSec).coerceAtLeast(0f) * blockedScale
            moveTheta = prev.headingRad
            mode = if (newSpeed > 0.08f) GatherMovementMode.BRAKING
                else if (kotlin.math.abs(yawRateRadPerSec) > 0.1f) GatherMovementMode.TURNING
                else GatherMovementMode.IDLE
        } else {
            val targetSteady = calibration.steadySpeedUnitsPerSec(lx, ly, sprint) * blockedScale
            val tauSec = (calibration.startupTauMs / 1000f).coerceAtLeast(0.025f)
            val alpha = (1f - exp(-dtSec / tauSec)).coerceIn(0f, 1f)
            newSpeed = prev.actualSpeed + alpha * (targetSteady - prev.actualSpeed)
            // Exact project coordinate convention: theta = yaw + atan2(lx, -ly)
            val relStickAngle = atan2(lx.toDouble(), (-ly).toDouble())
            moveTheta = GatherMotionState.wrapAngleRad(midYawRad + relStickAngle)
            mode = when {
                sprint -> GatherMovementMode.SPRINT
                mag < 0.55f -> GatherMovementMode.WALK
                else -> GatherMovementMode.RUN
            }
        }

        val avgSpeed = 0.5f * (prev.actualSpeed + newSpeed)
        val dx = (avgSpeed * dtSec * cos(moveTheta)).toFloat()
        val dy = (avgSpeed * dtSec * sin(moveTheta)).toFloat()
        val nextX = prev.predictedX + dx
        val nextY = prev.predictedY + dy

        val turnDelta = kotlin.math.abs(GatherMotionState.shortestAngleDiffRad(prev.headingRad, moveTheta)).toFloat()
        val drift = calibration.driftBoundUnits(clampedDtMs, avgSpeed, turnDelta + kotlin.math.abs(yawRateRadPerSec * dtSec))
        val collisionPenaltyVar = if (blockedRatio > 0.4f) 1.2f * dtSec else 0f
        val nextVar = (prev.positionVariance + drift * drift + 0.18f * dtSec + collisionPenaltyVar).coerceIn(0.04f, 64f)
        val nextHeadingVar = (prev.headingVariance + 0.03f * dtSec + 0.12f * turnDelta * turnDelta).coerceIn(0.005f, 2.5f)
        val accel = (newSpeed - prev.actualSpeed) / dtSec.coerceAtLeast(1e-3f)
        val stopDist = calibration.stoppingDistanceUnits(newSpeed)
        val conf = (1f / (1f + 0.35f * kotlin.math.sqrt(nextVar))).coerceIn(0.05f, 0.98f)

        return prev.copy(
            velocityX = (newSpeed * cos(moveTheta)).toFloat(),
            velocityY = (newSpeed * sin(moveTheta)).toFloat(),
            headingRad = moveTheta,
            cameraYawRad = endYawRad,
            joystickX = if (mag <= calibration.stickDeadzone) 0f else lx,
            joystickY = if (mag <= calibration.stickDeadzone) 0f else ly,
            actualSpeed = newSpeed,
            acceleration = accel,
            angularVelocityRadPerSec = yawRateRadPerSec,
            movementMode = mode,
            predictedX = nextX,
            predictedY = nextY,
            positionVariance = nextVar,
            headingVariance = nextHeadingVar,
            movementStartMonoMs = if (prev.actualSpeed <= 0.05f && newSpeed > 0.05f) startMonoMs else prev.movementStartMonoMs,
            stoppingDistance = stopDist,
            movementConfidence = conf,
            updatedAtMonoMs = startMonoMs + clampedDtMs
        )
    }

    companion object {
        const val MAX_INTEGRATION_STEP_MS = 1_000L
    }
}
