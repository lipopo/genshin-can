package com.teyvat.companion.core.shizuku

import com.teyvat.companion.core.agent.ControlLease
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlin.math.abs
import kotlin.math.max

/**
 * High-frequency (~20–25 Hz, 40ms tick) monotonic smooth stick controller (`GatherSmoothController`).
 *
 * - Evaluates [GatherTrajectoryPlanner.PlannedTrajectory] along monotonic time (`monoClockMs()`)
 *   without triggering any extra screen captures inside the segment!
 * - Only writes to UHID when stick change exceeds `calibration.stickQuantizationStep` (`0.035`)
 *   or `keepAliveIntervalMs` (`120ms`) elapses.
 * - Integrates every confirmed stick slice into [GatherMotionPredictor] using actual elapsed `dt`.
 * - Immediately aborts and neutralizes sticks (`gamepadReset()`) on watchdog expiry, lease change,
 *   early-interrupt predicate, or coroutine cancellation.
 */
internal class GatherSmoothController(
    private val predictor: GatherMotionPredictor,
    private val watchdog: GatherMotionWatchdog = GatherMotionWatchdog(),
    private val tickIntervalMs: Long = 40L,
    private val monoClockMs: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    enum class ExecutionStatus {
        COMPLETED,
        INTERRUPTED_EARLY,
        WATCHDOG_CUTOFF,
        WRITE_REJECTED,
        CANCELLED
    }

    data class ExecutionReport(
        val status: ExecutionStatus,
        val finalMotionState: GatherMotionState,
        val gamepadWrites: Int,
        val cameraTurnIssued: Boolean,
        val elapsedMs: Long,
        val lastSentLx: Float,
        val lastSentLy: Float,
        val lastSentRx: Float
    )

    suspend fun executeTrajectory(
        pad: ShizukuExecutor,
        trajectory: GatherTrajectoryPlanner.PlannedTrajectory,
        initialState: GatherMotionState,
        frameObservedMonoMs: Long,
        lease: ControlLease? = null,
        blockedRatio: Float = 0f,
        shouldInterrupt: () -> Boolean = { false }
    ): ExecutionReport {
        val startMono = monoClockMs()
        val epoch = watchdog.armSegment(lease)
        if (epoch < 0L) {
            watchdog.safeNeutralize(pad)
            return ExecutionReport(ExecutionStatus.WATCHDOG_CUTOFF, initialState, 0, false, 0L, 0f, 0f, 0f)
        }

        var state = initialState.copy(
            currentTrajectoryId = trajectory.trajectoryId,
            trajectoryProgress = 0f
        )
        var lastWriteMono = -1L
        var lastSliceMono = startMono
        var activeLx = 0f
        var activeLy = 0f
        var activeRx = 0f
        var writes = 0
        var cameraTurned = false
        var status = ExecutionStatus.COMPLETED

        fun flushSlice(nowMono: Long) {
            if (nowMono > lastSliceMono) {
                state = predictor.integrateConfirmedInput(
                    prev = state,
                    lx = activeLx,
                    ly = activeLy,
                    rx = activeRx,
                    sprint = false,
                    startMonoMs = lastSliceMono,
                    endMonoMs = nowMono,
                    blockedRatio = blockedRatio
                ).copy(
                    currentTrajectoryId = trajectory.trajectoryId,
                    trajectoryProgress = trajectory.progressAt(nowMono)
                )
                lastSliceMono = nowMono
            }
        }

        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val now = monoClockMs()

                if (shouldInterrupt()) {
                    flushSlice(now)
                    status = ExecutionStatus.INTERRUPTED_EARLY
                    break
                }
                if (!watchdog.isSegmentLive(epoch, lease, startMono, frameObservedMonoMs, now)) {
                    flushSlice(now)
                    status = ExecutionStatus.WATCHDOG_CUTOFF
                    break
                }
                if (now >= trajectory.endMonoMs) {
                    flushSlice(trajectory.endMonoMs)
                    status = ExecutionStatus.COMPLETED
                    break
                }

                val sample = trajectory.sampleAt(now, state.cameraYawRad)
                val qStep = predictor.calibration.stickQuantizationStep
                val changedEnough = lastWriteMono < 0L ||
                    abs(sample.lx - activeLx) >= qStep ||
                    abs(sample.ly - activeLy) >= qStep ||
                    abs(sample.rx - activeRx) >= qStep ||
                    (now - lastWriteMono) >= predictor.calibration.keepAliveIntervalMs

                if (changedEnough) {
                    flushSlice(now)
                    val ok = runCatching {
                        pad.gamepadSetState(lx = sample.lx, ly = sample.ly, rx = sample.rx)
                    }.getOrDefault(false)
                    if (!ok) {
                        status = ExecutionStatus.WRITE_REJECTED
                        break
                    }
                    activeLx = sample.lx
                    activeLy = sample.ly
                    activeRx = sample.rx
                    if (abs(sample.rx) > 0.05f) cameraTurned = true
                    lastWriteMono = now
                    writes++
                }

                val remaining = trajectory.endMonoMs - monoClockMs()
                if (remaining <= 0L) {
                    flushSlice(trajectory.endMonoMs)
                    status = ExecutionStatus.COMPLETED
                    break
                }
                delay(minOf(tickIntervalMs, max(5L, remaining)))
            }
        } catch (ce: CancellationException) {
            flushSlice(monoClockMs())
            status = ExecutionStatus.CANCELLED
            watchdog.safeNeutralize(pad)
            throw ce
        } finally {
            // Always neutralize at segment boundary unless terminal handoff explicitly managed,
            // guaranteeing zero runaway stick input between frames or on any abort path!
            watchdog.safeNeutralize(pad)
            val endNow = monoClockMs()
            if (trajectory.terminalSpeed <= 0.10f && endNow > lastSliceMono) {
                state = predictor.integrateConfirmedInput(
                    prev = state,
                    lx = 0f,
                    ly = 0f,
                    rx = 0f,
                    sprint = false,
                    startMonoMs = lastSliceMono,
                    endMonoMs = endNow,
                    blockedRatio = blockedRatio
                )
            }
        }

        val totalElapsed = (monoClockMs() - startMono).coerceAtLeast(0L)
        return ExecutionReport(
            status = status,
            finalMotionState = state,
            gamepadWrites = writes,
            cameraTurnIssued = cameraTurned,
            elapsedMs = totalElapsed,
            lastSentLx = activeLx,
            lastSentLy = activeLy,
            lastSentRx = activeRx
        )
    }
}
