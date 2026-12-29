package com.teyvat.companion.core.shizuku

/** Only armed by a successful statue teleport. All decisions consume a new trusted fix. */
internal class StatueRecovery(val base: NavPoint) {
    enum class Step { APPROACH, WAIT, READY, BLOCKED }
    private var attempts = 0
    private var moves = 0
    private var resting = false

    fun step(snap: ScreenStateSnapshot, distance: Float, ncc: Float, safeApproach: Boolean): Step {
        if (++attempts > 7 || !snap.isGamepadReady || distance !in 0f..24f) return Step.BLOCKED
        if (ncc < .60f || snap.combatEngaged || snap.enemyIndicatorVisible) return Step.WAIT
        val healthy = !snap.partyDimmed && snap.activeHpRatio >= .95f && snap.partySlotHpRatios.size == 3 &&
            snap.partySlotHpRatios.all { it >= .90f }
        if (healthy && (moves == 0 || resting)) return Step.READY
        if (healthy) {
            resting = true
            return Step.WAIT
        }
        if (!resting && distance > 4f && moves < 3 && safeApproach) {
            moves++
            return Step.APPROACH
        }
        resting = true
        return Step.WAIT
    }
}
