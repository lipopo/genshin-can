package com.teyvat.companion.core.shizuku

import kotlin.math.abs

/** Limits consecutive camera-only turns even when optical flow reports movement. */
internal class PivotGuard {
    private var pivots = 0

    fun reset() { pivots = 0 }

    fun wouldRepeat(lx: Float, ly: Float, rx: Float) =
        pivots >= MAX_PIVOTS && isPivot(lx, ly, rx)

    // Count applied commands only. Allow translation even when the pivot budget is spent.
    fun record(lx: Float, ly: Float, rx: Float) {
        pivots = if (isPivot(lx, ly, rx)) pivots + 1 else 0
    }

    companion object {
        // UHID Xbox axes on farmer-pad report a flat range of 0.125.
        private const val DEAD_ZONE = 0.125f
        private const val MAX_PIVOTS = 8
        fun isPivot(lx: Float, ly: Float, rx: Float) =
            abs(lx) <= DEAD_ZONE && abs(ly) <= DEAD_ZONE && abs(rx) > DEAD_ZONE
    }
}
