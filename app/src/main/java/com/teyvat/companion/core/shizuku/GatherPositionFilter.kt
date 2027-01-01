package com.teyvat.companion.core.shizuku

import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Variance-weighted Kalman / Complementary position filter fusing delayed minimap measurements
 * with monotonic Dead Reckoning predictions (`GatherPositionFilter`).
 *
 * Implements the exact retroactive-fusion + forward-replay algorithm from `docs/GATHER_3D_VISION.md`:
 * 1. Looks up predicted state at `captureMonoMs` (avoiding double-counting capture/localize latency);
 * 2. Checks innovation residual against calibrated gate (`outlierRejected` if jump is physically implausible
 *    or NCC is weak);
 * 3. Applies `gain = predVar / (predVar + mapVar)` at `captureMonoMs`;
 * 4. Replays confirmed sent inputs in `(captureMonoMs, nowMonoMs]` to obtain the up-to-date position.
 *
 * Pure predicted coordinates are NEVER marked as verified map fixes.
 */
internal class GatherPositionFilter(
    private val predictor: GatherMotionPredictor,
    private val maxSnapshots: Int = 96
) {
    data class FusionResult(
        val state: GatherMotionState,
        val accepted: Boolean,
        val outlierRejected: Boolean,
        val residualUnits: Float,
        val kalmanGain: Float,
        val reason: String,
        val peakResidual: Float? = null
    )

    private data class TimedState(val monoMs: Long, val state: GatherMotionState)
    private val stateRing = ArrayDeque<TimedState>(maxSnapshots)

    fun reset(initialPos: NavPoint, yawRad: Double, nowMonoMs: Long, ncc: Float = 0.85f): GatherMotionState {
        stateRing.clear()
        predictor.clearHistory()
        val initVar = mapMeasurementVariance(ncc)
        val s = GatherMotionState(
            positionX = initialPos.x,
            positionY = initialPos.y,
            headingRad = yawRad,
            cameraYawRad = yawRad,
            predictedX = initialPos.x,
            predictedY = initialPos.y,
            positionVariance = initVar,
            lastReliableFixMonoMs = nowMonoMs,
            movementConfidence = (1f / (1f + 0.35f * sqrt(initVar))).coerceIn(0.1f, 0.98f),
            updatedAtMonoMs = nowMonoMs
        )
        pushSnapshot(nowMonoMs, s)
        return s
    }

    fun recordPredictedState(state: GatherMotionState) {
        pushSnapshot(state.updatedAtMonoMs, state)
    }

    private fun pushSnapshot(monoMs: Long, state: GatherMotionState) {
        if (stateRing.size >= maxSnapshots) stateRing.removeFirst()
        stateRing.addLast(TimedState(monoMs, state))
    }

    fun mapMeasurementVariance(ncc: Float): Float {
        val base = predictor.calibration.minimapBaseError95Units / 1.96f
        val qualityScale = when {
            ncc >= 0.85f -> 1.0f
            ncc >= 0.70f -> 1.45f
            ncc >= 0.55f -> 2.30f
            else -> 4.50f
        }
        val sigma = base * qualityScale
        return (sigma * sigma).coerceIn(0.35f, 36f)
    }

    /**
     * Fuses a minimap measurement (`measuredPos`, `ncc`) captured at `captureMonoMs`,
     * then replays confirmed inputs up to `nowMonoMs`.
     */
    fun fuseMinimapFix(
        current: GatherMotionState,
        measuredPos: NavPoint,
        ncc: Float,
        headingObserved: Boolean,
        measuredYawRad: Double,
        captureMonoMs: Long,
        nowMonoMs: Long,
        shadowPeak: NavPoint? = null
    ): FusionResult {
        if (!measuredPos.x.isFinite() || !measuredPos.y.isFinite() ||
            kotlin.math.abs(measuredPos.x) > MAX_WORLD_COORD || kotlin.math.abs(measuredPos.y) > MAX_WORLD_COORD
        ) {
            return FusionResult(current, accepted = false, outlierRejected = true,
                residualUnits = Float.MAX_VALUE, kalmanGain = 0f, reason = "out_of_bounds")
        }
        if (ncc < MIN_FUSION_NCC) {
            return FusionResult(current, accepted = false, outlierRejected = false,
                residualUnits = hypot(measuredPos.x - current.predictedX, measuredPos.y - current.predictedY),
                kalmanGain = 0f, reason = "low_ncc")
        }
        if (captureMonoMs <= 0L || nowMonoMs < captureMonoMs || nowMonoMs - captureMonoMs > MAX_RETRO_DELAY_MS) {
            return FusionResult(current, accepted = false, outlierRejected = false,
                residualUnits = Float.MAX_VALUE, kalmanGain = 0f, reason = "invalid_timestamp")
        }

        // 1. Lookup predicted state closest to captureMonoMs
        val anchor = stateRing.lastOrNull { it.monoMs <= captureMonoMs }?.state ?: current
        val residualX = measuredPos.x - anchor.predictedX
        val residualY = measuredPos.y - anchor.predictedY
        val residual = hypot(residualX, residualY)
        // Compare both fixes to the same pre-update state. Never feed the
        // alternative back into the filter, control policy or training labels.
        val peakResidual = shadowPeak?.let { hypot(it.x - anchor.predictedX, it.y - anchor.predictedY) }

        val mapVar = mapMeasurementVariance(ncc)
        val predVar = anchor.positionVariance.coerceAtLeast(0.15f)
        val gateThreshold = max(MIN_OUTLIER_GATE_UNITS, 3.5f * sqrt(predVar + mapVar) + 4.0f)

        // 2. Outlier rejection: sudden minimap jump inconsistent with kinematic uncertainty
        if (residual > gateThreshold) {
            val inflated = current.copy(
                positionVariance = (current.positionVariance + 4.0f).coerceAtMost(64f),
                movementConfidence = (current.movementConfidence * 0.6f).coerceAtLeast(0.05f)
            )
            return FusionResult(
                state = inflated,
                accepted = false,
                outlierRejected = true,
                residualUnits = residual,
                kalmanGain = 0f,
                reason = "jump_outlier(${String.format(java.util.Locale.US, "%.1f>%.1f", residual, gateThreshold)})",
                peakResidual = peakResidual
            )
        }

        // 3. Variance-weighted update at captureMonoMs
        val gain = (predVar / (predVar + mapVar)).coerceIn(0.08f, 0.95f)
        val corrX = anchor.predictedX + gain * residualX
        val corrY = anchor.predictedY + gain * residualY
        val corrVar = ((1f - gain) * predVar).coerceIn(0.20f, 36f)
        val fusedYaw = if (headingObserved) measuredYawRad else anchor.cameraYawRad

        var replayed = anchor.copy(
            positionX = measuredPos.x,
            positionY = measuredPos.y,
            predictedX = corrX,
            predictedY = corrY,
            cameraYawRad = fusedYaw,
            headingRad = if (anchor.actualSpeed <= 0.1f) fusedYaw else anchor.headingRad,
            positionVariance = corrVar,
            headingVariance = if (headingObserved) 0.02f else anchor.headingVariance,
            lastReliableFixMonoMs = captureMonoMs,
            movementConfidence = (1f / (1f + 0.35f * sqrt(corrVar))).coerceIn(0.1f, 0.99f),
            updatedAtMonoMs = captureMonoMs
        )

        // 4. Replay confirmed inputs sent after captureMonoMs up to nowMonoMs
        val slices = predictor.historySnapshot()
        for (slice in slices) {
            if (slice.endMonoMs <= captureMonoMs) continue
            val s0 = max(slice.startMonoMs, captureMonoMs)
            val s1 = minOf(slice.endMonoMs, nowMonoMs)
            if (s1 > s0) {
                replayed = predictor.integrateConfirmedInput(
                    prev = replayed,
                    lx = slice.lx,
                    ly = slice.ly,
                    rx = slice.rx,
                    sprint = slice.sprint,
                    startMonoMs = s0,
                    endMonoMs = s1,
                    blockedRatio = slice.blockedRatio,
                    recordHistory = false
                )
            }
        }
        if (replayed.updatedAtMonoMs < nowMonoMs) {
            replayed = replayed.copy(updatedAtMonoMs = nowMonoMs)
        }
        pushSnapshot(replayed.updatedAtMonoMs, replayed)

        return FusionResult(
            state = replayed,
            accepted = true,
            outlierRejected = false,
            residualUnits = residual,
            kalmanGain = gain,
            reason = "fused",
            peakResidual = peakResidual
        )
    }

    companion object {
        const val MIN_FUSION_NCC = 0.48f
        const val MIN_OUTLIER_GATE_UNITS = 14.0f
        const val MAX_RETRO_DELAY_MS = 2_200L
        const val MAX_WORLD_COORD = 25_000f
    }
}
