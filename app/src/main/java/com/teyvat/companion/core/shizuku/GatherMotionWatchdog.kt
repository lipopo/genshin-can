package com.teyvat.companion.core.shizuku

import com.teyvat.companion.core.agent.ControlLease
import com.teyvat.companion.core.agent.ControlLeaseManager
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/**
 * Input safety watchdog and atomic trajectory generation guard (`GatherMotionWatchdog`).
 *
 * Guarantees:
 * - Max single trajectory segment duration (`<= 550ms`) and max observation age (`<= 1,100ms`);
 * - Instant atomic cancellation via `epoch` increment on combat, prompt appearance, foreground loss,
 *   task preemption, or user emergency stop;
 * - Mandatory `NonCancellable` `gamepadReset()` on every termination or error path so late callbacks
 *   can NEVER leave a non-zero stick state active.
 */
internal class GatherMotionWatchdog(
    private val leaseManager: ControlLeaseManager? = null,
    val maxSegmentDurationMs: Long = 550L,
    val maxFrameAgeMs: Long = 1_100L
) {
    private val epochCounter = AtomicLong(1L)

    @Volatile
    private var activeEpoch: Long = 0L

    fun armSegment(lease: ControlLease?): Long {
        if (leaseManager != null && lease != null && !leaseManager.isValid(lease)) {
            return -1L
        }
        val next = epochCounter.incrementAndGet()
        activeEpoch = next
        return next
    }

    /** Immediately invalidates any running smooth segment without waiting for its next sleep tick. */
    fun cancelActiveSegment(): Long {
        val next = epochCounter.incrementAndGet()
        activeEpoch = 0L
        return next
    }

    fun isSegmentLive(
        expectedEpoch: Long,
        lease: ControlLease?,
        segmentStartMonoMs: Long,
        frameObservedMonoMs: Long,
        nowMonoMs: Long
    ): Boolean {
        if (expectedEpoch <= 0L || activeEpoch != expectedEpoch) return false
        if (leaseManager != null && lease != null && !leaseManager.isValid(lease)) return false
        if (nowMonoMs - segmentStartMonoMs > maxSegmentDurationMs) return false
        if (frameObservedMonoMs <= 0L || nowMonoMs - frameObservedMonoMs > maxFrameAgeMs) return false
        return true
    }

    suspend fun safeNeutralize(pad: ShizukuExecutor) {
        cancelActiveSegment()
        withContext(NonCancellable) {
            runCatching { pad.gamepadReset() }
        }
    }
}
