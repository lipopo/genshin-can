package com.teyvat.companion.core.shizuku

import com.teyvat.companion.core.agent.ActionGate
import com.teyvat.companion.core.agent.ActionGateContext
import com.teyvat.companion.core.agent.AgentActionProposal
import com.teyvat.companion.core.agent.ControlLeaseManager
import org.junit.Assert.*
import org.junit.Test

class CombatSafetyTest {
    private val world = ScreenStateSnapshot(GenshinScreenState.OPEN_WORLD_GAMEPAD, .94f, GenshinControlMode.XBOX_GAMEPAD)
    private val danger = world.copy(combatEngaged = true, activeHpRatio = .22f)
    private fun CombatSession.frame(tick: Int, s: ScreenStateSnapshot, local: Boolean = true) =
        observe(tick, s, WorkflowBrainRouter.decideRoute(s, AgentMissionType.CLEAR_CAMP, false, false), local)

    @Test fun survivalAndEngageShareOneSessionAndNeedSixClearFrames() {
        val session = CombatSession()
        assertTrue(session.frame(1, danger))
        assertTrue(session.active)
        assertFalse(session.frame(2, danger.copy(activeHpRatio = .8f)))
        assertEquals(1, session.encounters)
        for (i in 3..7) session.frame(i, world)
        assertFalse(session.canFinishCamp(10f, true))
        session.frame(8, world)
        assertTrue(session.canFinishCamp(10f, true))
        assertFalse(session.canFinishCamp(46f, true))
        assertFalse(session.canFinishCamp(10f, false))
        assertTrue(session.frame(9, danger))
        assertEquals(2, session.encounters)
        assertFalse(session.canFinishCamp(10f, true))
    }

    @Test fun streakBreaksOnMissedFrameUiWeakIndicatorOrLowHealth() {
        for (interruption in listOf(null, world.copy(activeHpRatio = .05f),
            world.copy(enemyIndicatorVisible = true), world.copy(state = GenshinScreenState.LOADING_SCREEN),
            world.copy(confidence = .25f), danger)) {
            val session = CombatSession()
            session.frame(1, danger)
            for (i in 2..6) session.frame(i, world)
            if (interruption != null) session.frame(7, interruption)
            for (i in 8..12) session.frame(i, world)
            assertFalse(session.canFinishCamp(5f, true))
            session.frame(13, world)
            assertTrue(session.canFinishCamp(5f, true))
        }
    }

    @Test fun emptyCampRemoteCombatDeathOrReviveCannotGrantSuccess() {
        for (invalid in listOf(null, world.copy(activeHpRatio = 0f),
            world.copy(state = GenshinScreenState.REVIVE_FOOD), world.copy(state = GenshinScreenState.DEATH_REVIVE))) {
            val session = CombatSession()
            if (invalid != null) {
                session.frame(1, danger)
                session.frame(2, invalid)
            }
            for (i in 3..10) session.frame(i, world)
            assertFalse(session.canFinishCamp(5f, true))
            session.frame(11, danger, local = false)
            for (i in 12..18) session.frame(i, world)
            assertFalse(session.canFinishCamp(5f, true))
        }
    }

    private val pixels = IntArray(1280 * 800) { 0x373737 }
    private fun rect(x: Int, y: Int, w: Int, h: Int, color: Int) {
        for (row in y until y + h) pixels.fill(color, row * 1280 + x, row * 1280 + x + w)
    }

    @Test fun avatarAndGreenStripAndKeyMustAgreeBeforeSwapping() {
        fun read() = PartyHudReader.read(pixels, 1280, 800)
        rect(1125, 239, 58, 4, 0x87d739)
        rect(1244, 223, 7, 7, 0xffffff)
        assertEquals(0f, read().hp[0], .001f)
        rect(1206, 211, 31, 31, 0xb5805a)
        rect(1125, 239, 58, 4, 0xdd4938)
        assertEquals(0f, read().hp[0], .001f)
        rect(1125, 220, 58, 36, 0x87d739)
        assertEquals(0f, read().hp[0], .001f)
        rect(1125, 220, 58, 36, 0x373737)
        rect(1125, 239, 58, 4, 0x87d739)
        val slots = read()
        assertTrue(slots.hp[0] > .9f)
        assertEquals(UhidVirtualGamepad.DPAD_LEFT, slots.keys[0])
        val low = danger.copy(partySlotHpRatios = slots.hp, partySlotKeys = slots.keys)
        val decision = JevCombatSpecialist().decide(low)
        assertEquals(CombatActionType.EMERGENCY_SWAP, decision.action)
        assertEquals(UhidVirtualGamepad.DPAD_LEFT, decision.dpad)
        rect(1260, 223, 7, 7, 0xffffff)
        assertEquals(0, read().keys[0])
        val ambiguous = low.copy(partySlotKeys = read().keys, partyAliveCount = 2)
        val policy = JevCombatSpecialist()
        repeat(24) { assertEquals(0, policy.decide(ambiguous).dpad) }
    }

    @Test fun foodDialogNeedsPanelDishAndBothXboxHints() {
        fun state() = GenshinScreenStateClassifier().classifyPixels(pixels, 1280, 800).state
        rect(420, 220, 440, 350, 0xe8dfca)
        rect(580, 320, 86, 62, 0xe4972c)
        rect(525, 540, 9, 12, 0x76db57)
        assertEquals(GenshinScreenState.UNKNOWN, state())
        rect(725, 540, 9, 12, 0xf25a44)
        assertEquals(GenshinScreenState.REVIVE_FOOD, state())
        rect(580, 320, 86, 62, 0xe8dfca)
        assertNotEquals(GenshinScreenState.REVIVE_FOOD, state())
    }

    @Test fun statueRecoveryRequiresFreshHealthAfterApproachAndStopsOnUnknownHealth() {
        val healthy = world.copy(partySlotHpRatios = floatArrayOf(1f, .97f, .99f))
        val base = NavPoint(0f, 0f)
        val recovery = StatueRecovery(base)
        assertEquals(StatueRecovery.Step.APPROACH, recovery.step(world, 9f, .8f, true))
        assertEquals(StatueRecovery.Step.WAIT, recovery.step(healthy, 3f, .8f, true))
        assertEquals(StatueRecovery.Step.READY, recovery.step(healthy, 3f, .8f, true))
        assertEquals(StatueRecovery.Step.READY, StatueRecovery(base).step(healthy, 6f, .8f, true))
        val uncertain = StatueRecovery(base)
        assertEquals(StatueRecovery.Step.WAIT, uncertain.step(world, 10f, .4f, true))
        repeat(6) { assertEquals(StatueRecovery.Step.WAIT, uncertain.step(world, 10f, .8f, false)) }
        assertEquals(StatueRecovery.Step.BLOCKED, uncertain.step(world, 10f, .8f, true))
        assertEquals(StatueRecovery.Step.BLOCKED, StatueRecovery(base).step(world, 60f, .8f, true))
    }

    @Test fun foodDialogOnlyAllowsCancel() {
        val manager = ControlLeaseManager()
        val gate = ActionGate(manager)
        val ctx = ActionGateContext(lease = manager.acquire("Brain", "camp", 1000L),
            isAppForeground = true, screenState = GenshinScreenState.REVIVE_FOOD,
            screenConfidence = .91f, controlMode = GenshinControlMode.XBOX_GAMEPAD, gamepadConnected = true,
            observationTimestampMs = 1100L, nowMs = 1200L, allowUiActionsOnNonPlayable = true)
        val a = AgentActionProposal("ui", 0, "cancel", buttonsMask = UhidVirtualGamepad.BTN_A)
        assertTrue(gate.evaluate(a, a, ctx).allowed)
        assertFalse(gate.evaluate(a, a.copy(buttonsMask = UhidVirtualGamepad.BTN_B), ctx).allowed)
        assertFalse(gate.evaluate(a, a.copy(lx = .5f), ctx).allowed)
        assertFalse(gate.evaluate(a, a, ctx.copy(gamepadConnected = false)).allowed)
    }
}
