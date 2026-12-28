package com.teyvat.companion.core.shizuku

import com.teyvat.companion.core.shizuku.WorkflowBrainRouter.RouteAction

/** Per workflow. A dropped capture also consumes a tick, so it breaks a clear streak. */
internal class CombatSession {
    var active = false
        private set
    var encounters = 0
        private set
    var foughtNearCamp = false
        private set
    private var calm = 0
    private var lastTick = -1

    fun observe(tick: Int, snap: ScreenStateSnapshot, route: RouteAction, nearCamp: Boolean): Boolean {
        if (tick != lastTick + 1) calm = 0
        lastTick = tick
        if (snap.state == GenshinScreenState.DEATH_REVIVE || snap.state == GenshinScreenState.REVIVE_FOOD ||
            (snap.isPlayable && snap.activeHpRatio <= 0f)) {
            foughtNearCamp = false
        }
        val fighting = route == RouteAction.ENGAGE_COMBAT || route == RouteAction.SURVIVAL_EVADE
        if (fighting) {
            calm = 0
            if (nearCamp && snap.isGamepadReady && snap.combatEngaged && snap.activeHpRatio > 0f) {
                foughtNearCamp = true
            }
            if (active) return false
            active = true
            encounters++
            return true
        }
        val quiet = (route == RouteAction.RUN_TRAVERSAL_STEP || route == RouteAction.IDLE_MONITOR) &&
            snap.isGamepadReady && snap.confidence >= .45f && snap.activeHpRatio > .05f &&
            !snap.combatEngaged && !snap.enemyIndicatorVisible
        calm = if (quiet) calm + 1 else 0
        if (calm >= if (route == RouteAction.IDLE_MONITOR) 4 else 6) active = false
        return false
    }

    fun canFinishCamp(distance: Float, grounded: Boolean): Boolean =
        foughtNearCamp && encounters >= 1 && !active && calm >= 6 && distance <= 45f && grounded
}
