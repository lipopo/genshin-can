package com.teyvat.companion.core.shizuku

import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Minimum-jerk Quintic & Velocity-Continuous Quintic Hermite Trajectory Planner.
 *
 * Rest-to-rest (`v0 = 0, v1 = 0`) uses exact quintic interpolation:
 *   `s(u) = 10 u³ - 15 u⁴ + 6 u⁵`, `v(t) = (L / T) * 30 u² (1 - u)²`, `vMax = 1.875 * L / T`.
 *
 * Continuous mid-flight updates (`v0 > 0` or `v1 > 0`) use C² Quintic Hermite splines
 * (`x(0)=0, x(1)=L, x'(0)=v0*T, x'(1)=v1*T, x''(0)=0, x''(1)=0`) so minor localization
 * refinements preserve endpoint velocity without braking to zero!
 */
internal class GatherTrajectoryPlanner(
    private val calibration: GatherMotionCalibration = GatherMotionCalibration()
) {
    data class SamplePoint(
        val u: Float,
        val worldX: Float,
        val worldY: Float,
        val speedUnitsPerSec: Float,
        val travelDirectionRad: Double,
        val lx: Float,
        val ly: Float,
        val rx: Float
    )

    data class PlannedTrajectory(
        val trajectoryId: Long,
        val leaseId: String,
        val startMonoMs: Long,
        val durationMs: Long,
        val startX: Float,
        val startY: Float,
        val endX: Float,
        val endY: Float,
        val lengthUnits: Float,
        val initialSpeed: Float,
        val terminalSpeed: Float,
        val peakSpeed: Float,
        val cameraYawCommand: Float,
        private val c1: Float,
        private val c3: Float,
        private val c4: Float,
        private val c5: Float,
        private val planner: GatherTrajectoryPlanner
    ) {
        val endMonoMs: Long get() = startMonoMs + durationMs

        /** Normalized quintic position progress in `[0, 1]` at monotonic time `nowMonoMs`. */
        fun progressAt(nowMonoMs: Long): Float {
            if (durationMs <= 0L) return 1f
            val u = ((nowMonoMs - startMonoMs).toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
            if (lengthUnits <= 1e-4f) return 1f
            val u2 = u * u
            val u3 = u2 * u
            val dist = c1 * u + c3 * u3 + c4 * u3 * u + c5 * u3 * u2
            return (dist / lengthUnits).coerceIn(0f, 1f)
        }

        /** Evaluates desired world position, speed, and calibrated `(lx, ly, rx)` at `nowMonoMs`. */
        fun sampleAt(nowMonoMs: Long, currentCameraYawRad: Double): SamplePoint {
            if (durationMs <= 0L || lengthUnits <= 1e-4f || nowMonoMs >= endMonoMs) {
                val endDir = atan2((endY - startY).toDouble(), (endX - startX).toDouble())
                val endStick = if (terminalSpeed > 0.15f) {
                    planner.velocityToStick(terminalSpeed, endDir, currentCameraYawRad)
                } else 0f to 0f
                return SamplePoint(
                    u = 1f,
                    worldX = endX,
                    worldY = endY,
                    speedUnitsPerSec = terminalSpeed,
                    travelDirectionRad = endDir,
                    lx = endStick.first,
                    ly = endStick.second,
                    rx = 0f
                )
            }
            val u = ((nowMonoMs - startMonoMs).toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
            val tSec = durationMs / 1000f
            val u2 = u * u
            val u3 = u2 * u
            val sDist = (c1 * u + c3 * u3 + c4 * u3 * u + c5 * u3 * u2).coerceIn(0f, lengthUnits)
            val dsDu = c1 + 3f * c3 * u2 + 4f * c4 * u3 + 5f * c5 * u2 * u2
            val speed = (dsDu / tSec).coerceIn(0f, planner.calibration.maxWalkRunSpeed)

            val frac = (sDist / lengthUnits).coerceIn(0f, 1f)
            val wx = startX + (endX - startX) * frac
            val wy = startY + (endY - startY) * frac
            val dirRad = atan2((endY - startY).toDouble(), (endX - startX).toDouble())
            val (lx, ly) = planner.velocityToStick(speed, dirRad, currentCameraYawRad)
            val rx = if (u < 0.70f) cameraYawCommand else 0f
            return SamplePoint(
                u = u,
                worldX = wx,
                worldY = wy,
                speedUnitsPerSec = speed,
                travelDirectionRad = dirRad,
                lx = lx,
                ly = ly,
                rx = rx
            )
        }
    }

    private val idCounter = AtomicLong(1L)

    // Steering hysteresis & camera cooldown state (prioritizes left-stick omnidirectional move over camera turns!)
    private var lastCameraTurnMonoMs: Long = -10_000L
    private var prevRxCommand: Float = 0f
    private var cameraTurnLatched: Boolean = false
    private var cumulativeSpinRad: Double = 0.0
    private var spinAnchorPos: NavPoint? = null
    private var lastSpinYawRad: Double? = null

    fun resetSteeringState() {
        lastCameraTurnMonoMs = -10_000L
        prevRxCommand = 0f
        cameraTurnLatched = false
        cumulativeSpinRad = 0.0
        spinAnchorPos = null
        lastSpinYawRad = null
    }

    /**
     * Plans a bounded smooth trajectory segment of length `segmentLengthUnits` along the ray
     * from `(motion.predictedX, motion.predictedY)` toward `goalWorldPos`.
     */
    fun planSegment(
        leaseId: String,
        motion: GatherMotionState,
        goalWorldPos: NavPoint,
        segmentLengthUnits: Float,
        durationMs: Long,
        nowMonoMs: Long,
        continueAfterSegment: Boolean = false,
        forceCameraObserve: Boolean = false
    ): PlannedTrajectory? {
        val totalDist = hypot(goalWorldPos.x - motion.predictedX, goalWorldPos.y - motion.predictedY)
        val len = min(segmentLengthUnits, totalDist)
        if (!len.isFinite() || len < MIN_TRAJECTORY_LENGTH_UNITS || durationMs < 120L) {
            return null
        }

        val dirRad = atan2(
            (goalWorldPos.y - motion.predictedY).toDouble(),
            (goalWorldPos.x - motion.predictedX).toDouble()
        )
        val endX = motion.predictedX + (len * cos(dirRad)).toFloat()
        val endY = motion.predictedY + (len * sin(dirRad)).toFloat()

        val tSec = durationMs / 1000f
        // Project existing velocity onto new segment direction for seamless C² Hermite handoff
        val alongAlignment = cos(GatherMotionState.shortestAngleDiffRad(motion.headingRad, dirRad)).toFloat()
        val rawV0 = if (motion.actualSpeed > 0.25f && alongAlignment > 0.35f) {
            motion.actualSpeed * alongAlignment
        } else 0f
        // Clamp endpoint speeds so quintic polynomial stays strictly non-negative (no backward loops!)
        val maxEndpointV = min(calibration.maxWalkRunSpeed * 0.85f, (1.45f * len / tSec))
        val v0 = rawV0.coerceIn(0f, maxEndpointV)
        val remainingAfter = (totalDist - len).coerceAtLeast(0f)
        val v1 = if (continueAfterSegment && remainingAfter > 2.2f) {
            min(maxEndpointV * 0.75f, calibration.maxWalkRunSpeed * 0.55f)
        } else 0f

        // Quintic Hermite coefficients on u in [0, 1] with x(0)=0, x(1)=len, x'(0)=v0*T, x'(1)=v1*T, x''(0)=x''(1)=0
        val c1 = v0 * tSec
        val c3 = 10f * len - (6f * v0 + 4f * v1) * tSec
        val c4 = -15f * len + (8f * v0 + 7f * v1) * tSec
        val c5 = 6f * len - 3f * (v0 + v1) * tSec

        // Sample peak speed across segment
        var peak = max(v0, v1)
        for (k in 1..9) {
            val u = k * 0.1f
            val u2 = u * u
            val dsDu = c1 + 3f * c3 * u2 + 4f * c4 * u2 * u + 5f * c5 * u2 * u2
            peak = max(peak, dsDu / tSec)
        }

        val rxCmd = computeCameraSteeringRx(
            currentPos = NavPoint(motion.predictedX, motion.predictedY),
            cameraYawRad = motion.cameraYawRad,
            desiredWorldBearingRad = dirRad,
            nowMonoMs = nowMonoMs,
            forceObserveAlign = forceCameraObserve
        )

        return PlannedTrajectory(
            trajectoryId = idCounter.getAndIncrement(),
            leaseId = leaseId,
            startMonoMs = nowMonoMs,
            durationMs = durationMs,
            startX = motion.predictedX,
            startY = motion.predictedY,
            endX = endX,
            endY = endY,
            lengthUnits = len,
            initialSpeed = v0,
            terminalSpeed = v1,
            peakSpeed = peak,
            cameraYawCommand = rxCmd,
            c1 = c1,
            c3 = c3,
            c4 = c4,
            c5 = c5,
            planner = this
        )
    }

    /**
     * Left-stick-first camera policy:
     * - Returns `0f` whenever target lies within comfortable FOV (`<= 62°`, or `<= 72°` once unlatched)
     *   unless `forceObserveAlign` is explicitly requested to bring an unseen target into view.
     * - Enforces deadzone (`6°`), hysteresis, rate/acceleration clamping, cooldown (`650ms`),
     *   and automatic spin cutoff (`>= 300°` accumulated turn within `< 2.5u` XY displacement).
     */
    fun computeCameraSteeringRx(
        currentPos: NavPoint,
        cameraYawRad: Double,
        desiredWorldBearingRad: Double,
        nowMonoMs: Long,
        forceObserveAlign: Boolean = false
    ): Float {
        val anchor = spinAnchorPos
        if (anchor == null || anchor.distanceTo(currentPos) > 2.5f) {
            spinAnchorPos = currentPos
            cumulativeSpinRad = 0.0
            lastSpinYawRad = cameraYawRad
        } else {
            val prevYaw = lastSpinYawRad
            if (prevYaw != null) {
                cumulativeSpinRad += abs(GatherMotionState.shortestAngleDiffRad(prevYaw, cameraYawRad))
            }
            lastSpinYawRad = cameraYawRad
        }

        val angleErr = GatherMotionState.shortestAngleDiffRad(cameraYawRad, desiredWorldBearingRad)
        val absDeg = Math.toDegrees(abs(angleErr))

        // Deadzone & hysteresis thresholds
        val enterDeg = if (forceObserveAlign) 16.0 else 72.0
        val exitDeg = if (forceObserveAlign) 6.0 else 48.0
        if (cameraTurnLatched) {
            if (absDeg <= exitDeg) cameraTurnLatched = false
        } else {
            if (absDeg >= enterDeg) {
                if (nowMonoMs - lastCameraTurnMonoMs >= CAMERA_COOLDOWN_MS || forceObserveAlign) {
                    cameraTurnLatched = true
                }
            }
        }

        if (!cameraTurnLatched) {
            prevRxCommand = 0f
            return 0f
        }

        // Spin guard: refuse further camera rotation if >= 300 deg turned in place!
        if (cumulativeSpinRad >= Math.toRadians(300.0)) {
            cameraTurnLatched = false
            prevRxCommand = 0f
            return 0f
        }

        val sign = if (angleErr >= 0.0) 1f else -1f
        val rawMag = ((absDeg.toFloat() - 6f) / 85f).coerceIn(0.18f, MAX_CAMERA_RX)
        val targetRx = sign * rawMag
        // Slew-rate / angular acceleration limit
        val slewed = (prevRxCommand + (targetRx - prevRxCommand).coerceIn(-MAX_RX_DELTA_PER_SEGMENT, MAX_RX_DELTA_PER_SEGMENT))
            .coerceIn(-MAX_CAMERA_RX, MAX_CAMERA_RX)

        cumulativeSpinRad += abs(slewed) * Math.toRadians(calibration.cameraYawDegPerSecAtFullRx * 0.25)
        lastCameraTurnMonoMs = nowMonoMs
        prevRxCommand = slewed
        return slewed
    }

    fun isSpinningInPlace(): Boolean = cumulativeSpinRad >= Math.toRadians(300.0)

    internal fun velocityToStick(
        targetSpeedUnitsPerSec: Float,
        worldTravelDirRad: Double,
        cameraYawRad: Double
    ): Pair<Float, Float> {
        if (targetSpeedUnitsPerSec <= 0.15f) return 0f to 0f
        val rel = GatherMotionState.shortestAngleDiffRad(cameraYawRad, worldTravelDirRad)
        val unitLx = sin(rel).toFloat()
        val unitLy = -cos(rel).toFloat()
        val dirMult = calibration.directionalMultiplier(unitLx, unitLy)
        val mag = calibration.speedToStickMagnitude(targetSpeedUnitsPerSec, dirMult, sprint = false)
        if (mag <= calibration.stickDeadzone) return 0f to 0f
        return (mag * unitLx).coerceIn(-1f, 1f) to (mag * unitLy).coerceIn(-1f, 1f)
    }

    companion object {
        const val MIN_TRAJECTORY_LENGTH_UNITS = 0.40f
        const val CAMERA_COOLDOWN_MS = 650L
        const val MAX_CAMERA_RX = 0.46f
        const val MAX_RX_DELTA_PER_SEGMENT = 0.28f

        /** Pure rest-to-rest quintic position interpolation `s(u) = 10u³ - 15u⁴ + 6u⁵`. */
        fun quinticPositionScale(uRaw: Float): Float {
            val u = uRaw.coerceIn(0f, 1f)
            val u3 = u * u * u
            return u3 * (10f - 15f * u + 6f * u * u)
        }

        /** Pure rest-to-rest quintic velocity factor `ds/du = 30u²(1 - u)²` (peak `1.875` at `u = 0.5`). */
        fun quinticVelocityScale(uRaw: Float): Float {
            val u = uRaw.coerceIn(0f, 1f)
            val om = 1f - u
            return 30f * u * u * om * om
        }
    }
}
