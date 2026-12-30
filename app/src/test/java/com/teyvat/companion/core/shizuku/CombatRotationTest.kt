package com.teyvat.companion.core.shizuku

import com.teyvat.companion.core.shizuku.CombatActionType.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class CombatRotationTest {
    private val members = combatKeys.map { k ->
        CombatMember(k, "slot$k", 6000, 12000, if (k == 3) 680 else 0, if (k == 3) 4800 else 0)
    }
    private val team = CombatTeam(members, listOf(
        ComboStep(1, ComboMove.E), ComboStep(1, ComboMove.Q),
        ComboStep(3, ComboMove.HOLD_E), ComboStep(5, ComboMove.ATTACK)))
    private val target = ScreenStateSnapshot(GenshinScreenState.OPEN_WORLD_GAMEPAD, .96f,
        GenshinControlMode.XBOX_GAMEPAD, combatEngaged = true, enemyIndicatorVisible = true,
        targetBarX = .02f, skillEReady = true, burstQReady = true, partySlotKeys = intArrayOf(3,5,7),
        partySlotHpRatios = floatArrayOf(.93f,.7f,.6f))

    @Test fun alignmentThenShortSkillThenBurstThenVerifiedSwapAndLongShield() {
        val p = JevCombatSpecialist(team)
        fun step(ms: Long, snap: ScreenStateSnapshot = target) =
            p.decide(snap, nowMs = ms).also { p.applied(it, ms) }
        assertEquals(FACE_TARGET, step(100, target.copy(targetBarX = .6f)).action)
        val tap = step(350)
        assertEquals(CAST_SKILL_E, tap.action)
        assertEquals(100L, tap.holdMs)
        assertEquals(WAIT_OBSERVE, step(600).action)
        assertEquals(CAST_BURST_Q, step(850, target.copy(skillEReady = false)).action)
        assertEquals(WAIT_OBSERVE, step(1000, target.copy(burstQReady = false)).action)
        val swap = step(1200, target.copy(burstQReady = false))
        assertEquals(ROTATE_TEAMMATE, swap.action)
        assertEquals(3, swap.dpad)
        assertEquals(WAIT_OBSERVE, step(1400).action)
        val slot3 = target.copy(partySlotKeys = intArrayOf(1,5,7), activeHpRatio = .71f)
        val shield = step(1700, slot3)
        assertEquals(0f, p.observation.hpDelta, .001f)
        assertEquals(SHIELD_OR_HEAL_SKILL, shield.action)
        assertEquals(680L, shield.holdMs)
        assertEquals(5, step(2600, slot3.copy(skillEReady = false)).dpad)
        assertTrue(p.features[36] > 0f)
        assertEquals(WAIT_OBSERVE, step(3000, slot3).action)
    }

    @Test fun burstFlickerAndTimeoutDoNotCreateAFullCooldown() {
        val events = mutableListOf<String>()
        val p = JevCombatSpecialist(team.copy(rotation = listOf(ComboStep(1, ComboMove.Q),
            ComboStep(1, ComboMove.ATTACK)))) { events.add(it) }
        val dark = target.copy(burstQReady = false)
        p.applied(p.decide(target, nowMs = 100), 100)
        assertEquals(WAIT_OBSERVE, p.decide(dark, nowMs = 500).action)
        assertEquals(WAIT_OBSERVE, p.decide(target, nowMs = 850).action)
        assertEquals(WAIT_OBSERVE, p.decide(dark, nowMs = 1100).action)
        assertTrue(events.isEmpty())
        val filler = p.decide(target, nowMs = 2800)
        assertEquals(ATTACK_COMBO, filler.action)
        assertTrue(events.single().startsWith("cast_check=timeout"))
        p.applied(filler, 2800)
        assertEquals(CAST_BURST_Q, p.decide(target, nowMs = 3300).action)
    }

    @Test fun lateShieldCooldownRequiresHudEvidenceAndHasABoundedWait() {
        val shieldTeam = team.copy(members = members.map { it.copy(holdMs = 0) },
            rotation = listOf(ComboStep(3, ComboMove.E), ComboStep(1, ComboMove.E)))
        val slot3 = target.copy(partySlotKeys = intArrayOf(1, 5, 7))
        for (confirmed in listOf(true, false)) {
            val p = JevCombatSpecialist(shieldTeam)
            val cast = p.decide(slot3, nowMs = 100)
            assertEquals(SHIELD_OR_HEAL_SKILL, cast.action)
            p.applied(cast, 100)
            assertEquals(WAIT_OBSERVE, p.decide(slot3, nowMs = 881).action)
            assertEquals(0f, p.features[36], .001f)
            val after = p.decide(slot3.copy(skillEReady = !confirmed), nowMs = if (confirmed) 1210 else 1540)
            assertEquals(ROTATE_TEAMMATE, after.action)
            assertEquals(confirmed, p.features[36] > 0f)
        }
    }

    @Test fun singleMissOnShieldPortraitDoesNotSkipOpenerOrSwapBlindly() {
        val p = JevCombatSpecialist(team.copy(rotation = listOf(ComboStep(3, ComboMove.HOLD_E),
            ComboStep(1, ComboMove.E))))
        val missing = target.copy(partySlotHpRatios = floatArrayOf(0f, 1f, 1f))
        val filler = p.decide(missing, nowMs = 100)
        assertEquals(ATTACK_COMBO, filler.action)
        p.applied(filler, 100)
        assertEquals(3, p.decide(target, nowMs = 1200).dpad)
    }

    @Test fun defensiveSwapPreservesReasonEvenWhenNewCharacterHealthy() {
        val p = JevCombatSpecialist(team)
        val low = target.copy(activeHpRatio = .48f, targetBarX = .6f)
        val swap = p.decide(low, nowMs = 300)
        assertEquals(3, swap.dpad)
        p.applied(swap, 300)
        val next = target.copy(partySlotKeys = intArrayOf(1,5,7), targetBarX = .6f)
        assertEquals(SHIELD_OR_HEAL_SKILL, p.decide(next, nowMs = 600).action)
    }

    @Test fun noBlindCastOnMissingSlotsLostTargetCooldownOrFailedSwap() {
        val p = JevCombatSpecialist(team)
        val ambiguous = target.copy(partySlotKeys = intArrayOf(3,3,7))
        repeat(4) { assertEquals(0f, p.decide(ambiguous, nowMs = it * 200L).rt, .001f) }
        assertEquals(ATTACK_COMBO, p.decide(target.copy(skillEReady = false), nowMs = 1200).action)
        val low = target.copy(activeHpRatio = .21f)
        val swap = p.decide(low, nowMs = 1500)
        p.applied(swap, 1500)
        assertEquals(WAIT_OBSERVE, p.decide(target, nowMs = 1900).action)
        // Still waiting before 1100ms swapDeadline expires
        assertEquals(0f, p.decide(target, nowMs = 2400).rt, .001f)
        val lost = target.copy(combatEngaged = false, enemyIndicatorVisible = false, targetBarX = null)
        repeat(6) {
            val d = p.decide(lost, nowMs = 4000L + it * 200)
            assertEquals(WAIT_OBSERVE, d.action)
            assertEquals(0f, d.rx, .001f)
            assertEquals(0, d.buttonsMask)
        }
    }

    @Test fun nonShieldHoldAndInterruptedLock() {
        val p = JevCombatSpecialist(CombatTeam(members.map { it.copy(shieldMs = 0) },
            listOf(ComboStep(3, ComboMove.HOLD_E))))
        val s = target.copy(partySlotKeys = intArrayOf(1,5,7))
        p.decide(s)
        p.cancelPendingSwap()
        val d = p.decide(s)
        assertEquals(HOLD_SKILL_E, d.action)
        assertEquals(680L, d.holdMs)
        assertEquals(1f, d.rt, .001f)
    }

    @Test fun optionalApproachStopsOnHazardOrNoProgressAndRechecksBeforeCast() {
        val p = JevCombatSpecialist(team.copy(rotation = listOf(ComboStep(1, ComboMove.E, minBarY = .40f))))
        val safe = CombatTerrainContext(verifiedGround = true)
        val far = target.copy(targetBarY = .34f)
        p.decide(far, safe)
        assertEquals(WAIT_OBSERVE, p.decide(far, safe.copy(waterAheadRisk = .75f)).action)
        assertEquals(WAIT_OBSERVE, p.decide(far, safe.copy(verifiedGround = false)).action)
        val move = p.decide(far, safe)
        assertEquals(APPROACH_TARGET, move.action)
        p.applied(move, System.nanoTime() / 1_000_000L)
        assertEquals(WAIT_OBSERVE, p.decide(far, safe).action)
        assertEquals(CAST_SKILL_E, p.decide(far.copy(targetBarY = .405f), safe).action)
    }

    private val followTeam = CombatTeam(
        members.map { if (it.key == 1) it.copy(recastWindowMs = 6000, maxRecasts = 1) else it },
        listOf(ComboStep(1, ComboMove.E, recoveryMs = 450), ComboStep(1, ComboMove.E, recast = true),
            ComboStep(1, ComboMove.Q, optional = true), ComboStep(5, ComboMove.ATTACK)),
        cycleMs = 18000
    )

    @Test fun confirmedGlyphChangeAllowsOneFollowUpInsideBaseCooldown() {
        val p = JevCombatSpecialist(followTeam)
        val base = target.copy(skillIcon = 65535L)
        val transformed = base.copy(skillIcon = 65535L shl 24)
        val e = p.decide(base, nowMs = 200)
        assertEquals(CAST_SKILL_E, e.action)
        p.applied(e, 200)
        assertEquals(WAIT_OBSERVE, p.decide(transformed, nowMs = 400).action)
        val follow = p.decide(transformed, nowMs = 700)
        assertEquals(CAST_SKILL_E, follow.action)
        assertTrue(follow.detail.contains("派生"))
        p.applied(follow, 700)
        val cold = transformed.copy(skillEReady = false, burstQReady = false)
        assertEquals(ATTACK_COMBO, p.decide(cold, nowMs = 950).action)
        assertEquals(5, p.decide(cold, nowMs = 1200).dpad)
    }

    @Test fun noUnconfirmedOrExpiredFollowUpOrUnboundedLoop() {
        val p = JevCombatSpecialist(followTeam)
        p.applied(p.decide(target, nowMs = 100), 100)
        assertEquals(WAIT_OBSERVE, p.decide(target, nowMs = 500).action)
        // After pendingCast times out without icon change, recast is rejected (no blind RT cast)
        assertEquals(0f, p.decide(target, nowMs = 1300).rt, .001f)
        assertTrue(runCatching { followTeam.copy(rotation = listOf(ComboStep(1, ComboMove.E, recast = true))) }.isFailure)
        val short = JevCombatSpecialist(followTeam.copy(members = followTeam.members.map {
            if (it.key == 1) it.copy(recastWindowMs = 800) else it
        }))
        short.applied(short.decide(target, nowMs = 100), 100)
        short.decide(target.copy(skillEReady = false), nowMs = 250)
        assertEquals(0f, short.decide(target, nowMs = 950).rt, .001f)
    }

    @Test fun bossBarDoesNotGiveTargetDirection() {
        val p = JevCombatSpecialist(team)
        val boss = target.copy(bossBarVisible = true, targetBarX = null)
        repeat(4) { assertEquals(WAIT_OBSERVE, p.decide(boss).action) }
        val classifier = GenshinScreenStateClassifier()
        val frame = IntArray(1280*800)
        for (y in 70..76) for (x in 443..835) frame[y * 1280 + x] = 0xfffb5656.toInt()
        assertTrue(classifier.hasBossBar(frame, 1280, 800))
        frame.fill(0xfffb5656.toInt())
        assertFalse(classifier.hasBossBar(frame, 1280, 800))
    }

    @Test fun starSwirlProfileExecutesInOrderWithoutResettingBaseCooldownOnRecast() {
        val name = "docs/combat_team.star_swirl.json"
        val file = listOf(File(name), File("..", name)).first { it.isFile }
        val profile = Json.decodeFromString<CombatTeam>(file.readText())
        val p = JevCombatSpecialist(profile)
        val casts = mutableListOf<String>()
        var active = 1
        var now = 100L
        var icon = 0xffffL
        var qUsed = false
        var attacks = 0
        for (tick in 1..100) {
            val snap = target.copy(partySlotKeys = combatKeys.filterNot { it == active }.toIntArray(),
                skillIcon = icon, burstQReady = !qUsed)
            val d = p.decide(snap, nowMs = now)
            p.applied(d, now)
            when (d.action) {
                ROTATE_TEAMMATE -> { active = d.dpad; qUsed = false }
                CAST_BURST_Q -> { casts.add("$active-Q"); qUsed = true }
                CAST_SKILL_E, SHIELD_OR_HEAL_SKILL -> {
                    casts.add("$active-E")
                    icon = icon xor 0xffffffffL
                }
                ATTACK_COMBO -> attacks++
                WAIT_OBSERVE -> Unit
                else -> fail("Unexpected $d")
            }
            if (casts.size == 13) break
            now += 400
        }
        assertEquals(listOf("3-E", "7-E", "7-Q", "5-E", "5-E", "5-Q",
            "1-E", "1-E", "1-E", "1-Q", "1-E", "1-E", "1-E"), casts)
        assertTrue("Expected normal attack filler weaves", attacks >= 5)
    }

    @Test fun burstCinematicUnknownFramePreservesPendingCastAndReplay() {
        val dir = java.nio.file.Files.createTempDirectory("combat-burst").toFile()
        try {
            File(dir, "combat_team.json").writeText(Json.encodeToString(CombatTeam.serializer(), team))
            val runtime = CombatRuntime(File(dir, "nav.jsonl").path, "s-burst", "camp") {}
            runtime.observe(true, target, 100)
            val d1 = runtime.specialist.decide(target, nowMs = 100)
            assertEquals(CAST_SKILL_E, d1.action)
            runtime.specialist.applied(d1, 100)
            runtime.record(100, target, d1)
            // E consumed -> now Q fires
            val afterE = target.copy(skillEReady = false)
            val d3 = runtime.specialist.decide(afterE, nowMs = 450)
            assertEquals(CAST_BURST_Q, d3.action)
            runtime.specialist.applied(d3, 450)
            runtime.record(450, afterE, d3)
            // 5-star Burst animation hides HUD -> UNKNOWN frame at +900ms must NOT interrupt or discard!
            val cinematic = ScreenStateSnapshot(GenshinScreenState.UNKNOWN, 0.2f, GenshinControlMode.UNKNOWN)
            assertTrue(runtime.specialist.isInBurstCinematic(1350))
            assertTrue(runtime.deferBurstUi(cinematic, 1350))
            val falseMap = cinematic.copy(state = GenshinScreenState.WORLD_MAP)
            assertTrue(runtime.deferBurstUi(falseMap, 1650))
            assertTrue(runtime.deferBurstUi(cinematic.copy(state = GenshinScreenState.TITLE_OR_DOOR), 1680))
            assertFalse(runtime.deferBurstUi(cinematic.copy(state = GenshinScreenState.DEATH_REVIVE), 1700))
            assertFalse(runtime.deferBurstUi(falseMap, 3000))
            runtime.observe(true, cinematic, 1350)
            assertEquals(WAIT_OBSERVE, runtime.specialist.decide(cinematic, nowMs = 1350).action)
            // Open world returns at +1800ms with burstQReady=false -> cleanly advances to slot 3 swap!
            val afterQ = afterE.copy(burstQReady = false)
            runtime.observe(true, afterQ, 2250)
            val d4 = runtime.specialist.decide(afterQ, nowMs = 2250)
            assertFalse(runtime.deferBurstUi(falseMap, 2300))
            assertEquals(ROTATE_TEAMMATE, d4.action)
            assertEquals(3, d4.dpad)
            runtime.record(2250, afterQ, d4)
            runtime.close()
            val rows = File(dir, "jev_combat_replay.jsonl").readLines()
            assertTrue("CAST_BURST_Q transition must be preserved across cinematic", rows.any { it.contains("CAST_BURST_Q") })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun undamagedEnemyProbeBreaksNoBarDeadlockWithoutFiringOnBossOrEdge() {
        val p = JevCombatSpecialist(team)
        // Undamaged open-world enemy (combatEngaged, score>=0.45, targetBarX=null, !bossBarVisible) probes immediately
        val noBar = target.copy(targetBarX = null, targetBarY = null, combatScore = 0.55f, bossBarVisible = false)
        val probe = p.decide(noBar, nowMs = 500)
        assertEquals(ATTACK_COMBO, probe.action)
        assertTrue(probe.detail.contains("试探"))
        // Rate-limited immediately after probing
        assertEquals(WAIT_OBSERVE, p.decide(noBar, nowMs = 800).action)
        // Never probes at high water edge
        assertEquals(WAIT_OBSERVE, p.decide(noBar, CombatTerrainContext(waterAheadRisk = 0.80f), nowMs = 3000).action)

        // 1-frame bar flicker right after aligned target holds camera steady instead of whipping toward a rear chevron
        val p2 = JevCombatSpecialist(team)
        p2.decide(target, nowMs = 100)
        val flicker = target.copy(targetBarX = null, targetBarY = null, threatChevron = true, enemyDirectionHint = 1f)
        val held = p2.decide(flicker, nowMs = 450)
        assertEquals(WAIT_OBSERVE, held.action)
        assertTrue(held.detail.contains("防闪烁"))
        // On the next consecutive missing-bar frame, resume turning toward the chevron
        assertEquals(FACE_TARGET, p2.decide(flicker, nowMs = 800).action)
    }

    @Test fun freezeOverridesActionsAndDoesNotAdvanceSwap() {
        val p = JevCombatSpecialist(team.copy(rotation = listOf(ComboStep(3, ComboMove.HOLD_E))))
        fun step(ms: Long, s: ScreenStateSnapshot = target) =
            p.decide(s, nowMs = ms).also { p.applied(it, ms) }
        assertEquals(3, step(0).dpad)
        val frozen = target.copy(breakFreePrompt = true, activeHpRatio = .1f)
        for (ms in listOf(250L, 500L, 750L)) {
            val d = step(ms, frozen)
            assertEquals(BREAK_FREE, d.action)
            assertEquals(UhidVirtualGamepad.BTN_A, d.buttonsMask)
            assertEquals(0, d.dpad)
        }
        assertEquals(ATTACK_COMBO, step(1100, target.copy(partyDimmed = true)).action)
        assertEquals(0f, p.observation.slot0Swappable, 0f)
        assertEquals(.93f, p.observation.slot0Hp, .001f)
        assertEquals(3, step(1400).dpad)
        assertEquals(WAIT_OBSERVE, step(1650, frozen.copy(state = GenshinScreenState.UNKNOWN)).action)
    }

    @Test fun failedPlannedSwitchRetriesOnceBeforeLeavingItsGroup() {
        val p = JevCombatSpecialist(team.copy(rotation = listOf(
            ComboStep(3, ComboMove.HOLD_E), ComboStep(3, ComboMove.Q), ComboStep(5, ComboMove.E))))
        fun step(ms: Long) = p.decide(target, nowMs = ms).also { p.applied(it, ms) }
        assertEquals(3, step(0).dpad)
        // Swap times out at 1100ms, retry cooldown 350ms -> retries once at 1500ms
        assertEquals(0, step(1200).dpad)
        assertEquals(3, step(1600).dpad)
        // Second failure skips slot 3 group and swaps straight to slot 5
        assertEquals(5, step(2800).dpad)
    }

    @Test fun weakChevronDoesNotReverseCameraWhileDirectBarsStillWork() {
        val p = JevCombatSpecialist(team)
        val hint = target.copy(targetBarX = null, threatChevron = true, enemyDirectionHint = .7f)
        val turn = p.decide(hint, nowMs = 100)
        p.applied(turn, 210)
        assertEquals(FACE_TARGET, turn.action)
        assertEquals(0f, p.decide(hint.copy(enemyDirectionHint = -.6f), nowMs = 410).rx, .001f)
        assertTrue(p.decide(target.copy(targetBarX = -.6f), nowMs = 590).rx < 0)
    }

    @Test fun oppositeLevelAfterBarLossDoesNotWhipCameraOrProbeAttack() {
        // Falcon Coast, ticks 75–76: the left enemy's bar blinked out.
        val level = target.copy(targetBarX = null, enemyLevelX = .4208f, combatScore = .8f)
        val p = JevCombatSpecialist(team)
        val turn = p.decide(target.copy(targetBarX = -.4917f), nowMs = 100)
        assertTrue(turn.rx < 0)
        p.applied(turn, 210)
        assertEquals(WAIT_OBSERVE, p.decide(level, nowMs = 430).action)
        assertEquals(WAIT_OBSERVE, p.decide(level, nowMs = 680).action)
        assertTrue(p.decide(target.copy(targetBarX = .42f), nowMs = 710).rx > 0)
        assertTrue(p.decide(level, nowMs = 810).rx > 0)
    }

    @Test fun repeatedNonConvergingTurnsApproachOnlyOnClearGround() {
        val safe = CombatTerrainContext(verifiedGround = true)
        fun replay(terrain: CombatTerrainContext): CombatDecision {
            val p = JevCombatSpecialist(team)
            for ((index, x) in listOf(.43f, .41f, .44f).withIndex()) {
                val now = 100L + index * 400L
                val turn = p.decide(target.copy(targetBarX = x), terrain, now)
                assertEquals(FACE_TARGET, turn.action)
                p.applied(turn, now)
            }
            return p.decide(target.copy(targetBarX = .43f), terrain, 1300L)
        }
        val move = replay(safe)
        assertEquals(APPROACH_TARGET, move.action)
        assertTrue(move.lx > 0f && move.ly < 0f && move.rx == 0f)
        for (unsafe in listOf(CombatTerrainContext(), safe.copy(blockedAhead = .8f),
            safe.copy(dropoffRisk = .35f), safe.copy(waterAheadRisk = .55f))) {
            assertEquals(WAIT_OBSERVE, replay(unsafe).action)
        }
    }

    @Test fun levelCueApproachesOnlyOnVerifiedGroundAndNeverSpendsSkill() {
        val p = JevCombatSpecialist(team)
        val s = target.copy(targetBarX = null, enemyLevelX = .06f)
        val ground = CombatTerrainContext(verifiedGround = true)
        assertEquals(APPROACH_TARGET, p.decide(s, ground, 100).action)
        assertEquals(WAIT_OBSERVE, p.decide(s, ground.copy(dropoffRisk = .7f), 500).action)
        assertEquals(ATTACK_COMBO, p.decide(s, ground.copy(verifiedGround = false), 900).action)
    }

    private fun fixedModel(action: CombatActionType): String {
        val names = JevCombatPolicyNet.ACTION_ORDER
        val bias = names.map { if (it == action) 12 else 0 }
        val zeros = List(64) { 0 }
        return """{"schema":"jev_combat_policy_v2","arch":"mlp","hidden_dim":1,"input_dim":64,
            "num_actions":${names.size},"action_names":[${names.joinToString { "\"${it.name}\"" }}],
            "mean":$zeros,"std":${List(64) { 1 }},"weights":{
            "fc1_w":[$zeros],"fc1_b":[0],"fc2_w":[[0]],"fc2_b":[0],
            "act_w":${List(names.size) { listOf(0) }},"act_b":$bias,
            "stick_w":[[0],[0],[0]],"stick_b":[0,0,0]}}"""
    }

    @Test fun activeModelCanDeferButCannotBypassOrderAndShadowDoesNotAct() {
        val json = fixedModel(WAIT_OBSERVE)
        val active = JevCombatSpecialist(team.copy(mode = CombatMode.ACTIVE), JevCombatPolicyNet.fromJson(json))
        repeat(2) {
            assertEquals(WAIT_OBSERVE, active.decide(target).action)
            assertEquals("model", active.source)
        }
        assertEquals(CAST_SKILL_E, active.decide(target).action)
        val shadow = JevCombatSpecialist(team.copy(mode = CombatMode.SHADOW), JevCombatPolicyNet.fromJson(json))
        assertEquals(CAST_SKILL_E, shadow.decide(target).action)
        assertEquals(JevCombatPolicyNet.actionToIndex(WAIT_OBSERVE), shadow.prediction)
        val unsafe = JevCombatSpecialist(team.copy(mode = CombatMode.ACTIVE),
            JevCombatPolicyNet.fromJson(fixedModel(CAST_BURST_Q)))
        assertEquals(CAST_SKILL_E, unsafe.decide(target).action)
        assertEquals(FACE_TARGET, unsafe.decide(target.copy(targetBarX = .5f)).action)
        assertTrue(runCatching { JevCombatPolicyNet.fromJson(json.replace("FACE_TARGET", "UNKNOWN")) }.isFailure)
    }

    @Test fun encounterTerminalAndReplaySchema() {
        val dir = java.nio.file.Files.createTempDirectory("combat").toFile()
        try {
            File(dir, "combat_team.json").writeText(Json.encodeToString(CombatTeam.serializer(), team))
            val runtime = CombatRuntime(File(dir, "nav.jsonl").path, "s", "camp") {}
            runtime.observe(true, target, 1)
            for (ms in listOf(1L, 300L)) {
                val d = runtime.specialist.decide(target, nowMs = ms)
                runtime.record(ms, target, d)
            }
            runtime.observe(false, target.copy(combatEngaged = false), 1800)
            runtime.close()
            val rows = File(dir, "jev_combat_replay.jsonl").readLines().map { Json.parseToJsonElement(it).jsonObject }
            assertEquals(2, rows.size)
            assertEquals("combat_v2", rows.last()["schema"]!!.jsonPrimitive.content)
            assertEquals(64, rows.last()["obs"]!!.jsonArray.size)
            assertTrue(rows.last()["terminated"]!!.jsonPrimitive.boolean)
            assertEquals("CAST_SKILL_E", rows.last()["action"]!!.jsonPrimitive.content)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun zeroParalysisFastTurnThreeHitComboAndThreeTapBreakFree() = kotlinx.coroutines.runBlocking {
        // 1. Fast camera snap: off-center barX=0.69 turns decisively; rear chevron turns 0.85/250ms
        val p = JevCombatSpecialist(team)
        val snapBar = p.decide(target.copy(targetBarX = .69f), nowMs = 100)
        assertEquals(FACE_TARGET, snapBar.action)
        assertTrue("Expected fast rx >= 0.70, got ${snapBar.rx}", snapBar.rx >= .70f)
        assertTrue("Expected holdMs >= 180, got ${snapBar.holdMs}", snapBar.holdMs >= 180L)

        val rear = p.decide(target.copy(targetBarX = null, threatChevron = true, enemyDirectionHint = 1f), nowMs = 400)
        assertEquals(FACE_TARGET, rear.action)
        assertEquals(.85f, rear.rx, .001f)
        assertEquals(250L, rear.holdMs)

        // 2. Forward close-in 3-hit ATTACK_COMBO on verified safe ground, zero lunge on water edge
        val melee = JevCombatSpecialist(team.copy(rotation = listOf(ComboStep(1, ComboMove.ATTACK))))
        val safeGround = CombatTerrainContext(verifiedGround = true, waterAheadRisk = .05f, dropoffRisk = .02f)
        val closeIn = melee.decide(target, safeGround, nowMs = 100)
        assertEquals(ATTACK_COMBO, closeIn.action)
        assertEquals(-.55f, closeIn.ly, .001f)
        val waterEdge = melee.decide(target, safeGround.copy(waterAheadRisk = .60f), nowMs = 400)
        assertEquals(ATTACK_COMBO, waterEdge.action)
        assertEquals(0f, waterEdge.ly, .001f)

        // 3. executeDecision fires 3 BTN_B hits for ATTACK_COMBO and 3 BTN_A taps for BREAK_FREE
        val mock = com.teyvat.companion.core.agent.MockAgentExecutor()
        melee.executeDecision(mock, closeIn)
        assertEquals(3, mock.commands.count { it.buttonsMask == UhidVirtualGamepad.BTN_B })
        mock.commands.clear()
        val bf = melee.decide(target.copy(breakFreePrompt = true), safeGround, nowMs = 700)
        assertEquals(BREAK_FREE, bf.action)
        melee.executeDecision(mock, bf)
        assertEquals(3, mock.commands.count { it.buttonsMask == UhidVirtualGamepad.BTN_A })

        // 4. Repeated blind chevron oscillation (enemy under stone ledge / behind wall) repositions instead of spinning forever
        val ledge = JevCombatSpecialist(team)
        var t = 100L
        var repositioned = false
        for (i in 0..8) {
            val dir = if (i % 2 == 0) -1f else 1f
            val d = ledge.decide(target.copy(targetBarX = null, threatChevron = true, enemyDirectionHint = dir), safeGround, nowMs = t)
            ledge.applied(d, t)
            if (d.action == APPROACH_TARGET && d.ly <= -.8f) {
                repositioned = true
                break
            }
            t += 300L
        }
        assertTrue("Expected blind-chevron oscillation to reposition off ledge/cover", repositioned)
    }
}
