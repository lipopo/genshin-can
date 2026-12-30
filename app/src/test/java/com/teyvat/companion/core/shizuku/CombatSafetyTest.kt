package com.teyvat.companion.core.shizuku

import com.teyvat.companion.core.agent.ActionGate
import com.teyvat.companion.core.agent.ActionGateContext
import com.teyvat.companion.core.agent.AgentActionProposal
import com.teyvat.companion.core.agent.ControlLeaseManager
import org.junit.Assert.*
import org.junit.Test

class CombatSafetyTest {
    private val world = ScreenStateSnapshot(GenshinScreenState.OPEN_WORLD_GAMEPAD, .94f, GenshinControlMode.XBOX_GAMEPAD)
    private val danger = world.copy(combatEngaged = true, activeHpRatio = .22f, targetBarX = .1f)
    private fun CombatSession.frame(tick: Int, s: ScreenStateSnapshot, local: Boolean = true) =
        observe(tick, s, WorkflowBrainRouter.decideRoute(s, AgentMissionType.CLEAR_CAMP, false, false), local)

    @Test fun survivalAndEngageShareOneSessionAndNeedSixClearFrames() {
        val session = CombatSession()
        assertTrue(session.frame(1, danger))
        assertTrue(session.active)
        assertFalse(session.frame(2, danger.copy(activeHpRatio = .8f)))
        assertEquals(1, session.encounters)
        session.applied(danger, CombatActionType.ATTACK_COMBO)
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
            world.copy(enemyIndicatorVisible = true), world.copy(combatScore = .35f),
            world.copy(state = GenshinScreenState.LOADING_SCREEN),
            world.copy(confidence = .25f), danger)) {
            val session = CombatSession()
            session.frame(1, danger)
            session.applied(danger, CombatActionType.CAST_SKILL_E)
            for (i in 2..6) session.frame(i, world)
            if (interruption != null) session.frame(7, interruption)
            for (i in 8..12) session.frame(i, world)
            assertFalse(session.canFinishCamp(5f, true))
            session.frame(13, world)
            assertTrue(session.canFinishCamp(5f, true))
        }
    }

    @Test fun facingAndFreezeOnlyCannotClearEvenAfterSixQuietFrames() {
        val session = CombatSession()
        session.frame(1, danger)
        session.applied(danger, CombatActionType.FACE_TARGET)
        session.applied(danger, CombatActionType.BREAK_FREE)
        session.applied(danger.copy(targetBarX = null), CombatActionType.ATTACK_COMBO)
        for (i in 2..10) session.frame(i, world)
        assertFalse(session.canFinishCamp(8f, true))
    }

    @Test fun emptyCampRemoteCombatDeathOrReviveCannotGrantSuccess() {
        for (invalid in listOf(null, world.copy(activeHpRatio = 0f),
            world.copy(state = GenshinScreenState.REVIVE_FOOD), world.copy(state = GenshinScreenState.DEATH_REVIVE))) {
            val session = CombatSession()
            if (invalid != null) {
                session.frame(1, danger)
                session.applied(danger, CombatActionType.ATTACK_COMBO)
                session.frame(2, invalid)
            }
            for (i in 3..10) session.frame(i, world)
            assertFalse(session.canFinishCamp(5f, true))
            session.frame(11, danger, local = false)
            session.applied(danger, CombatActionType.ATTACK_COMBO)
            for (i in 12..18) session.frame(i, world)
            assertFalse(session.canFinishCamp(5f, true))
        }
    }

    private val pixels = IntArray(1280 * 800) { 0x373737 }
    private fun rect(x: Int, y: Int, w: Int, h: Int, color: Int) {
        for (row in y until y + h) pixels.fill(color, row * 1280 + x, row * 1280 + x + w)
    }

    @Test fun almostEmptyEnemyBarPreventsClearButCannotAcquireTarget() {
        val c = GenshinScreenStateClassifier()
        val p = IntArray(960*600) { 0x547fa1 }
        fun signals() = c.detectCombatSignals(p,960,600,1f)
        for (y in 372..374) p.fill(0xea6662, y*960+517, y*960+522)
        assertFalse(signals().indicator)
        // Red scenery next to sunlit grass also produces a short red run.
        for (y in 372..374) p.fill(0x926742, y*960+522, y*960+561)
        assertFalse(signals().indicator)
        for (y in 372..374) p.fill(0x393f60, y*960+522, y*960+561)
        val weak = signals()
        assertTrue(weak.indicator)
        assertFalse(weak.engaged)
        assertNull(weak.x)
    }

    @Test fun thinCompressedOddRowCountsButThickParticleDoesNot() {
        val c = GenshinScreenStateClassifier()
        // Real JPEG bar centres often fall between the former even scanlines.
        val p = IntArray(960 * 600)
        fun row(y: Int) = p.fill(0xe2666c, y*960+435, y*960+469)
        row(225)
        assertNotNull(c.detectCombatSignals(p,960,600,1f).x)
        for (y in 220..231) row(y)
        assertNull(c.detectCombatSignals(p,960,600,1f).x)
    }

    @Test fun breakFreeRequiresChainRingAndLetterTogether() {
        val p = IntArray(960 * 600)
        val c = GenshinScreenStateClassifier()
        for (y in -33..33) for (x in -33..33) {
            p[(304+y)*960+690+x] = when (x*x+y*y) {
                in 0..144 -> 0xf16b54
                in 800..940 -> 0xf0f0f0
                else -> 0
            }
        }
        assertFalse(c.hasBreakFreePrompt(p,960,600))
        for (y in 331..336) for (x in 688..692) p[y*960+x] = 0x9acc42
        assertTrue(c.hasBreakFreePrompt(p,960,600))
        for (y in 290..318) for (x in 676..704) p[y*960+x] = 0
        assertFalse(c.hasBreakFreePrompt(p,960,600))
    }

    @Test fun dimBarsNeedTwoKeyedStripsAndMustNotOverrideBrightCores() {
        rect(1244, 223, 7, 7, 0xffffff)
        rect(1252, 291, 7, 7, 0xffffff)
        rect(1125, 239, 58, 4, 0x63864e)
        assertFalse(PartyHudReader.read(pixels, 1280, 800).dimmed)
        rect(1125, 315, 58, 4, 0x63864e)
        val muted = PartyHudReader.read(pixels, 1280, 800)
        assertTrue(muted.dimmed)
        assertTrue(muted.hp[0] > .9f && muted.hp[1] > .9f)
        for (i in 0..1) {
            rect(1206, 211 + i*76, 31, 31, 0xb5805a)
            rect(1125, 240 + i*76, 58, 2, 0x87d739)
        }
        assertFalse(PartyHudReader.read(pixels, 1280, 800).dimmed)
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

    @Test fun brightGrassRequiresAThinKeyedChromaPeak() {
        rect(1206, 211, 31, 31, 0xb5805a)
        rect(1125, 220, 58, 36, 0x91c861)
        rect(1125, 239, 58, 4, 0x96d530)
        fun hp() = PartyHudReader.read(pixels, 1280, 800).hp[0]
        assertEquals(0f, hp(), .001f)
        rect(1244, 223, 7, 7, 0xffffff)
        assertTrue(hp() > .9f)
        rect(1125, 220, 58, 36, 0x96d530)
        assertEquals(0f, hp(), .001f)
    }

    @Test fun nightClimbRequiresMinimapAndThreeKeysToOverrideSlateLoading() {
        fun state() = GenshinScreenStateClassifier().classifyPixels(pixels, 1280, 800).state
        pixels.fill(0x20242a)
        rect(550, 376, 110, 40, 0x969696)
        assertEquals(GenshinScreenState.LOADING_SCREEN, state())
        rect(118, 85, 35, 35, 0x20faff)
        rect(24, 15, 52, 55, 0xffffff)
        assertEquals(GenshinScreenState.LOADING_SCREEN, state())
        rect(1244, 223, 7, 7, 0xffffff)
        rect(1252, 291, 7, 7, 0xffffff)
        rect(1260, 375, 7, 7, 0xffffff)
        assertTrue(GenshinScreenStateClassifier().classifyPixels(pixels, 1280, 800).minimapPresent)
        pixels.fill(0)
        assertEquals(GenshinScreenState.LOADING_SCREEN, state())
        pixels.fill(0xffffff)
        assertEquals(GenshinScreenState.LOADING_SCREEN, state())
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

    @Test fun darkSlateRealReviveFoodDialogRequiresSlateFoodCardsAndBothXboxButtons() {
        fun state() = GenshinScreenStateClassifier().classifyPixels(pixels, 1280, 800).state
        pixels.fill(0x161a22) // dimmed outer backdrop
        rect(220, 120, 840, 540, 0x3d4555) // real Android/Xbox dark slate modal body
        rect(270, 208, 120, 110, 0xe8dec8) // food slot card background
        rect(290, 226, 80, 64, 0xf2a82e) // warm fried egg food icon
        rect(420, 208, 120, 110, 0xe8dec8)
        rect(440, 226, 80, 64, 0xe08a24)
        // Missing Xbox badges -> must stay UNKNOWN, never guess
        assertEquals(GenshinScreenState.UNKNOWN, state())
        // Add both (B) red confirm and (A) green cancel badges at real bottom row (y=0.73..0.81)
        rect(544, 608, 16, 16, 0xd84438)
        rect(662, 608, 16, 16, 0x4db848)
        assertEquals(GenshinScreenState.REVIVE_FOOD, state())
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

    @Test fun shorelineHazardPreventsForwardLungeAndLoggerEmitsValidCombatV1Schema() {
        val specialist = JevCombatSpecialist()
        val engaged = world.copy(combatEngaged = true, enemyIndicatorVisible = true, targetBarX = 0f, activeHpRatio = .85f)
        val waterEdge = CombatTerrainContext(waterAheadRisk = 0.72f, dropoffRisk = 0.05f, staminaRatio = 0.8f)
        // Confirm target, then stay stationary at the water edge.
        specialist.decide(engaged, waterEdge)
        var checkedPullback = 0
        repeat(6) {
            val d = specialist.decide(engaged, waterEdge)
            if (d.action == CombatActionType.ATTACK_COMBO || d.action == CombatActionType.DODGE_IFRAME) {
                assertEquals(0f, d.ly, .001f)
                assertEquals(0f, d.lx, .001f)
                checkedPullback++
            }
        }
        assertTrue("Expected at least 3 restrained water-edge combat ticks", checkedPullback >= 3)

        // Verify independent combat JSONL replay logger emits valid 20D combat_v1 schema
        val tmp = java.io.File.createTempFile("combat_replay", ".jsonl")
        try {
            val logger = JevCombatReplayLogger(tmp.absolutePath)
            logger.open()
            val obs1 = CombatObservation.fromSnapshot(engaged, waterEdge, -1f, 1)
            val obs2 = CombatObservation.fromSnapshot(engaged.copy(activeHpRatio = .80f), waterEdge, .85f, 2)
            logger.recordStep("sess_1", "windrise", 1000L, obs1, specialist.decide(engaged, waterEdge))
            logger.recordStep("sess_1", "windrise", 1600L, obs2, specialist.decide(engaged, waterEdge))
            val obsClear = CombatObservation.fromSnapshot(world, waterEdge, .80f, 3)
            logger.finishEncounter(obsClear, cleared = true)
            logger.close()
            val lines = tmp.readLines().filter { it.isNotBlank() }
            assertEquals(2, lines.size)
            assertTrue(lines[0].contains("\"schema\":\"combat_v1\""))
            assertTrue(lines[1].contains("\"terminated\":true"))
        } finally {
            tmp.delete()
        }
    }

    @Test fun optionalExportedCombatPolicyMatchesPythonParity() {
        val dir = System.getProperty("combatPolicyDir")?.let { java.io.File(it) }
            ?: java.io.File("../ml/artifacts/combat_policy")
        val jsonFile = java.io.File(dir, "jev_combat_policy.json")
        val probeFile = java.io.File(dir, "combat_parity.txt")
        if (!jsonFile.isFile || !probeFile.isFile) return
        val net = JevCombatPolicyNet.fromJson(jsonFile.readText())
        net.reset()
        var maxDiff = 0f
        var count = 0
        probeFile.readLines().filter { it.isNotBlank() }.forEach { line ->
            val parts = line.split('|')
            val obs = parts[0].split(',').map { it.toFloat() }.toFloatArray()
            val expProbs = parts[1].split(',').map { it.toFloat() }.toFloatArray()
            val expStick = parts[2].split(',').map { it.toFloat() }.toFloatArray()
            val pred = net.predict(obs)
            for (i in expProbs.indices) maxDiff = maxOf(maxDiff, kotlin.math.abs(pred.actionProbs[i] - expProbs[i]))
            maxDiff = maxOf(maxDiff, kotlin.math.abs(pred.lx - expStick[0]))
            maxDiff = maxOf(maxDiff, kotlin.math.abs(pred.ly - expStick[1]))
            maxDiff = maxOf(maxDiff, kotlin.math.abs(pred.rx - expStick[2]))
            count++
        }
        assertTrue("Expected parity rows", count >= 1)
        assertTrue("Combat policy Python<->Kotlin maxDiff=$maxDiff exceeded 1e-4", maxDiff < 1e-4f)
        println("COMBAT_PARITY arch=${net.arch} rows=$count maxAbsDiff=$maxDiff")
    }
}
