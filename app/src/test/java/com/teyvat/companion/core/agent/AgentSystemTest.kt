package com.teyvat.companion.core.agent

import com.teyvat.companion.core.shizuku.AgentMissionType
import com.teyvat.companion.core.shizuku.InputSession
import com.teyvat.companion.core.shizuku.SessionGamepad
import com.teyvat.companion.core.shizuku.ShellResult
import com.teyvat.companion.core.shizuku.ShizukuExecutor
import com.teyvat.companion.core.shizuku.UhidVirtualGamepad
import com.teyvat.companion.core.shizuku.EpisodeTerminationReason
import com.teyvat.companion.core.shizuku.ExecutedStepAction
import com.teyvat.companion.core.shizuku.GenshinControlMode
import com.teyvat.companion.core.shizuku.GenshinFrameFeatures
import com.teyvat.companion.core.shizuku.GenshinScreenState
import com.teyvat.companion.core.shizuku.JevActionDecision
import com.teyvat.companion.core.shizuku.JevCombatSpecialist
import com.teyvat.companion.core.shizuku.JevRlReplayLogger
import com.teyvat.companion.core.shizuku.JevTraversalPolicy
import com.teyvat.companion.core.shizuku.NavPoint
import com.teyvat.companion.core.shizuku.ScreenStateSnapshot
import com.teyvat.companion.core.shizuku.TacticalMode
import com.teyvat.companion.core.shizuku.TeyvatNavAnchor
import com.teyvat.companion.core.shizuku.TeyvatNavigationPlanner
import com.teyvat.companion.core.shizuku.WorkflowBrainRouter
import com.teyvat.companion.data.api.DailyNoteData
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

/**
 * Comprehensive JVM verification suite covering P0 fixes, P1 WorldState/Memory/Verifier,
 * P2 SkillManager preemption/resume, P4 Python<->Kotlin weight parity, and P5 MacroPlanner.
 */
class AgentSystemTest {

    @Test
    fun guardedWriteRechecksOwnershipAfterIoAndIgnoresStaleCleanup() = runBlocking {
        val manager = ControlLeaseManager()
        val mock = MockAgentExecutor()
        var preempt = false
        val delegate = object : ShizukuExecutor by mock {
            override suspend fun execShell(command: String, timeoutMs: Long): ShellResult {
                if (preempt) manager.acquire("replacement", "next")
                return ShellResult(0, "topResumedActivity=ActivityRecord{abc u0 demo.app/.Main t45}")
            }
        }
        val session = InputSession(manager.acquire("old", "nav"), "demo.app")
        val guarded = SessionGamepad(delegate, manager, session)
        session.beginFrame()
        session.snapshot = ScreenStateSnapshot(GenshinScreenState.OPEN_WORLD_GAMEPAD, .95f, GenshinControlMode.XBOX_GAMEPAD)
        assertTrue(guarded.gamepadSetState(ly = -1f))
        assertEquals(1, mock.commands.size)
        preempt = true
        assertTrue(runCatching { guarded.gamepadSetState(rx = .5f) }.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        guarded.finish(session.lease)
        assertFalse(guarded.gamepadReset())
        assertEquals(1, mock.commands.size)
        assertEquals("replacement", manager.currentLease()?.owner)
    }

    @Test
    fun groundWaterBrakeNeverCancelsAirborneGliderAndBadInputsStop() {
        val policy = loadProductionJevPolicy()
        val core = UnifiedNavigationCore(policy)
        val sample = sampleFeatures(stamina = .15f)
        val risk = sample.copy(v8 = sample.v8.copy(waterEntryRisk = .9f))
        fun decide(f: GenshinFrameFeatures) = core.decide(NavigationCoreInput(
            f, null, NavPoint(0f, 0f), NavPoint(60f, 0f), emptyList(), 0, null, 0.0, 0f, 0, 0f, 0, 0
        )).arbitratedProposal
        assertEquals(0f, decide(risk).ly, 0f)
        assertEquals(UhidVirtualGamepad.BTN_A, decide(risk.copy(postureAirborne = 1f)).buttonsMask)
        assertEquals(0, decide(risk.copy(postureGliding = 1f)).buttonsMask)
        assertEquals(0f, decide(sample.copy(openWorld = 0f)).ly, 0f)
        assertEquals(0f, decide(sample.copy(staminaRatio = Float.NaN)).ly, 0f)
        assertTrue(runCatching { policy.decide(FloatArray(18)) }.isFailure)
    }

    @Test
    fun selfReplayUsesObservedStatesAndRawMode() {
        val policy = loadProductionJevPolicy()
        val runner = HierarchicalAgentRunner(policy)
        repeat(12) { runner.stepOnce() }
        val controller = AgentLabController({ policy })
        val lines = controller.buildReplayLinesFromTraces(runner.traces)
        assertEquals(11, lines.size)
        assertTrue(lines[0].contains("\"s2\":" + runner.traces[1].policyInput.joinToString(",", "[", "]")))
        val result = ReplayEnvironment(policy).evaluateLines(lines)
        assertEquals(lines.size, result.evaluatedFrames)
        assertEquals(1f, result.modeAgreementRate, 1e-6f)
        assertEquals(0f, result.rxMae, 1e-6f)
        assertFalse(JevRlReplayLogger.validateReplayLines(listOf("""{"s":{},"s2":null}""")).isValid)
    }

    private fun loadProductionJevPolicy(): JevTraversalPolicy {
        val candidates = listOf(
            File("src/main/assets/models/jev_traversal_policy.json"),
            File("app/src/main/assets/models/jev_traversal_policy.json")
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("Could not find jev_traversal_policy.json from ${File(".").absolutePath}")
        return JevTraversalPolicy.fromJson(file.readText())
    }

    private fun sampleFeatures(
        hp: Float = 0.9f,
        stamina: Float = 0.85f,
        stuck: Float = 0f,
        openWorld: Float = 1f
    ) = GenshinFrameFeatures(
        headingSin = 0f, headingCos = 1f, targetBearingNorm = 0f,
        clearFarLeft = 0.8f, clearLeft = 0.8f, clearCenter = 0.85f, clearRight = 0.8f, clearFarRight = 0.8f,
        upperWallRatio = 0.1f, lowerDropoffRisk = 0.05f, windCurrentScore = 0f,
        minimapRoad = 0.5f, minimapWater = 0f, motionFlow = 0.6f, verticalFlow = 0f,
        stuckScore = stuck, interactScore = 0f, staminaRatio = stamina, skillEReady = 1f,
        hpRatio = hp, openWorld = openWorld, postureAirborne = 0f, postureGliding = 0f, postureClimbing = 0f
    )

    // =========================================================================
    // P0-1: Control Lease Exclusivity & ActionGate Safety Boundary
    // =========================================================================
    @Test
    fun p0_controlLeaseExclusivityAndActionGateRejections() {
        val mgr = ControlLeaseManager()
        val bus = UnifiedEventBus()
        val gate = ActionGate(mgr, bus)

        val leaseA = mgr.acquire("Brain", "m1", 1000L)
        assertTrue(mgr.isValid(leaseA))

        val leaseB = mgr.acquire("GuidedNav", "m2", 1100L)
        assertFalse("Old lease must be revoked when new job acquires control", mgr.isValid(leaseA))
        assertTrue(mgr.isValid(leaseB))

        val proposal = AgentActionProposal("test", 0, "直行", ly = -1f, holdMs = 200L)
        val baseCtx = ActionGateContext(
            lease = leaseB,
            isAppForeground = true,
            screenState = GenshinScreenState.OPEN_WORLD_GAMEPAD,
            screenConfidence = 0.92f,
            controlMode = GenshinControlMode.XBOX_GAMEPAD,
            gamepadConnected = true,
            observationTimestampMs = 2000L,
            nowMs = 2200L
        )
        assertTrue(gate.evaluate(proposal, proposal, baseCtx).allowed)
        assertFalse(gate.evaluate(proposal, proposal.copy(source = "arbiter"), baseCtx).overriddenByRules)
        assertFalse(gate.evaluate(proposal, proposal.copy(rx = Float.NaN), baseCtx).allowed)
        assertFalse(gate.evaluate(proposal, proposal, baseCtx.copy(observationTimestampMs = 2300)).allowed)

        // 1. Stolen/old lease rejected
        assertFalse(gate.evaluate(proposal, proposal, baseCtx.copy(lease = leaseA)).allowed)
        // 2. Non-foreground rejected
        assertFalse(gate.evaluate(proposal, proposal, baseCtx.copy(isAppForeground = false)).allowed)
        // 3. Stale observation rejected (> 1500ms)
        assertFalse(gate.evaluate(proposal, proposal, baseCtx.copy(nowMs = 4500L)).allowed)
        // 4. Low confidence rejected
        assertFalse(gate.evaluate(proposal, proposal, baseCtx.copy(screenConfidence = 0.25f)).allowed)
        // 5. UNKNOWN screen strictly rejected
        val unkDec = gate.evaluate(proposal, proposal, baseCtx.copy(screenState = GenshinScreenState.UNKNOWN))
        assertFalse(unkDec.allowed)
        assertEquals(0f, unkDec.executedAction.ly, 1e-5f)
        // 6. Gamepad mode without connected gamepad rejected
        assertFalse(gate.evaluate(proposal, proposal, baseCtx.copy(gamepadConnected = false)).allowed)
        // 7. Unauthorized resource spend rejected
        val spendProp = proposal.copy(requiresResourceSpend = true)
        assertFalse(gate.evaluate(spendProp, spendProp, baseCtx.copy(allowResourceSpend = false)).allowed)
        assertTrue(gate.evaluate(spendProp, spendProp, baseCtx.copy(allowResourceSpend = true)).allowed)
    }

    // =========================================================================
    // P0-2: RL Temporal Attribution Invariance, Terminal Flush & Validator
    // =========================================================================
    @Test
    fun p0_rlRewardTemporalAttributionImmuneToFutureActionMutation() {
        val f0 = sampleFeatures(hp = 0.90f, stamina = 0.80f)
        val f1 = sampleFeatures(hp = 0.90f, stamina = 0.78f)
        val dec0 = JevActionDecision(
            mode = TacticalMode.CRUISE_RUN, modeConfidence = 0.9f,
            lx = 0f, ly = -0.9f, rx = 0.1f,
            sprintProb = 0.8f, jumpOrGlideProb = 0f, interactProb = 0f,
            skillProb = 0f, dropOrAttackProb = 0f, climbDashProb = 0f,
            inferMicros = 100L
        )

        // Run A: future action at t=1 is straight forward (rx=0.0, ly=-1.0)
        val tmpA = File.createTempFile("replay_a_", ".jsonl").apply { deleteOnExit() }
        val logA = JevRlReplayLogger(tmpA.absolutePath).apply { open() }
        logA.recordStep(
            stateVec = f0.toFloatArray(), decision = dec0, outRx = 0.1f, outLy = -0.9f, outMask = 0,
            estPos = NavPoint(0f, 0f), distToGoal = 100f, features = f0, terrainGrid = null,
            obsTimestampMs = 1000L, sessionId = "s1", specialistId = "nav"
        )
        val rA = logA.recordStep(
            stateVec = f1.toFloatArray(), decision = dec0, outRx = 0.0f, outLy = -1.0f, outMask = 0,
            estPos = NavPoint(5f, 0f), distToGoal = 95f, features = f1, terrainGrid = null,
            obsTimestampMs = 1350L, sessionId = "s1", specialistId = "nav"
        )
        logA.finishEpisode(
            terminalStateVec = f1.toFloatArray(), terminalPos = NavPoint(10f, 0f), terminalDistToGoal = 90f,
            terminalFeatures = f1, terrainGrid = null, terminated = false, truncated = true,
            reason = EpisodeTerminationReason.TIMEOUT_TRUNCATED, obsTimestampMs = 1700L
        )
        logA.close()

        // Run B: IDENTICAL (s_0, a_0, s_1), ONLY future action a_1 is radically mutated (rx=-0.95, ly=+0.95, mask=32)!
        val tmpB = File.createTempFile("replay_b_", ".jsonl").apply { deleteOnExit() }
        val logB = JevRlReplayLogger(tmpB.absolutePath).apply { open() }
        logB.recordStep(
            stateVec = f0.toFloatArray(), decision = dec0, outRx = 0.1f, outLy = -0.9f, outMask = 0,
            estPos = NavPoint(0f, 0f), distToGoal = 100f, features = f0, terrainGrid = null,
            obsTimestampMs = 1000L, sessionId = "s1", specialistId = "nav"
        )
        val rB = logB.recordStep(
            stateVec = f1.toFloatArray(), decision = dec0, outRx = -0.95f, outLy = 0.95f, outMask = 32,
            estPos = NavPoint(5f, 0f), distToGoal = 95f, features = f1, terrainGrid = null,
            obsTimestampMs = 1350L, sessionId = "s1", specialistId = "nav"
        )
        logB.close()

        assertEquals("Mutating future action a_{t+1} MUST NOT alter reward r_t!", rA, rB, 1e-6f)
        assertEquals("finishEpisode must flush the final pending transition", 2, logA.loggedTransitions)

        val reportA = JevRlReplayLogger.validateReplayFile(tmpA)
        assertTrue("Clean replay file must pass validation", reportA.isValid)
        assertEquals(2, reportA.validTransitions)

        // Cross-session switch must NEVER stitch s_t from session A to s_{t+1} from session B
        val tmpC = File.createTempFile("replay_c_", ".jsonl").apply { deleteOnExit() }
        val logC = JevRlReplayLogger(tmpC.absolutePath).apply { open() }
        logC.recordStep(f0.toFloatArray(), dec0, 0f, -1f, 0, NavPoint(0f, 0f), 100f, f0, null, obsTimestampMs = 1000L, sessionId = "sessA", specialistId = "nav")
        logC.recordStep(f1.toFloatArray(), dec0, 0f, -1f, 0, NavPoint(5f, 0f), 95f, f1, null, obsTimestampMs = 1350L, sessionId = "sessB", specialistId = "nav")
        logC.close()
        assertEquals("Cross-session boundary must NOT emit stitched transition", 0, logC.loggedTransitions)

        // Validator catches malformed & contradictory lines
        val badReport = JevRlReplayLogger.validateReplayLines(
            listOf(
                "{broken json",
                """{"s":[1,2],"s2":[1,2],"r":0.5,"rx":0.1,"ly":-0.5,"terminated":true,"truncated":true,"ts":200,"ts2":100}"""
            )
        )
        assertFalse(badReport.isValid)
        assertEquals(1, badReport.malformedLines)
        assertEquals(1, badReport.timestampOrderErrors)
        assertEquals(1, badReport.crossSessionStitchErrors)
    }

    // =========================================================================
    // P0-4: Low HP Survival Priority Overrides Loot Across ALL Mission Types
    // =========================================================================
    @Test
    fun p0_lowHpCombatOverridesLootAcrossAllMissions() {
        val snap = ScreenStateSnapshot(
            state = GenshinScreenState.OPEN_WORLD_GAMEPAD,
            controlMode = GenshinControlMode.XBOX_GAMEPAD,
            combatScore = 0.85f,
            combatEngaged = true,
            lootInteractPrompt = true,
            activeHpRatio = 0.18f,
            confidence = 0.92f
        )
        for (mission in AgentMissionType.entries) {
            val route = WorkflowBrainRouter.decideRoute(
                snapshot = snap,
                mission = mission,
                autoCombatEnabled = true,
                autoLootEnabled = true
            )
            assertEquals(
                "Mission $mission with 18% HP + combat + loot MUST choose SURVIVAL_EVADE, NOT COLLECT_LOOT!",
                WorkflowBrainRouter.RouteAction.SURVIVAL_EVADE,
                route
            )
        }
    }

    // =========================================================================
    // P0-3 & P0-5: 7-Stage Evidence Verifier, Adjacent Nodes, Empty/Distractor/Dup
    // =========================================================================
    @Test
    fun p0_outcomeVerifierEnforcesSevenStagesAndDeduplicatesReceipts() {
        val verifier = OutcomeVerifier(targetItemName = "风车菊", requiredDelta = 2)
        val region = NavPoint(565f, 420f)
        val emptyNode = VisibleWorldObject("n_empty", "风车菊", "RESOURCE", NavPoint(560f, 418f), interactable = false, depleted = true)
        val distractor = VisibleWorldObject("n_mint", "薄荷", "DISTRACTOR", NavPoint(563f, 419f), interactable = true)
        val target1 = VisibleWorldObject("n_aster_1", "风车菊", "RESOURCE", NavPoint(566f, 420f), interactable = true)
        val target2 = VisibleWorldObject("n_aster_2", "风车菊", "RESOURCE", NavPoint(574f, 423f), interactable = false)

        // Arriving within 18u MUST NOT mark mission complete — only enters SEARCH/IDENTIFY!
        val r1 = verifier.evaluateStep(
            playerPos = NavPoint(555f, 418f),
            regionTargetPos = region,
            visibleObjects = listOf(emptyNode, distractor, target1, target2),
            receipts = emptyList(),
            inventoryCountNow = 10,
            nowMs = 1000L
        )
        assertFalse(verifier.isMissionVerifiedComplete())
        assertTrue(r1.stage != TargetAcquisitionStage.COMPLETE)

        // Distractor receipt is strictly rejected
        val r2 = verifier.evaluateStep(
            playerPos = NavPoint(565.5f, 420f),
            regionTargetPos = region,
            visibleObjects = listOf(emptyNode, distractor, target1, target2),
            receipts = listOf(InteractionReceipt("rc_mint", "薄荷", 1, "n_mint", 1350L)),
            inventoryCountNow = 10,
            nowMs = 1350L
        )
        assertTrue(r2.wrongTargetRejected)
        assertEquals(0, verifier.verifiedCount)

        // First real receipt + duplicate receipt echo must count ONLY ONCE!
        val rc1 = InteractionReceipt("rc_aster_1", "风车菊", 1, "n_aster_1", 1700L)
        verifier.evaluateStep(NavPoint(566f, 420f), region, listOf(target1, target2), listOf(rc1), 11, 1700L)
        assertEquals(1, verifier.verifiedCount)
        val rDup = verifier.evaluateStep(NavPoint(566f, 420f), region, listOf(target2), listOf(rc1), 11, 2050L)
        assertTrue(rDup.duplicateIgnored)
        assertEquals(1, verifier.verifiedCount)

        // Second distinct target receipt completes mission strictly on evidence
        val rc2 = InteractionReceipt("rc_aster_2", "风车菊", 1, "n_aster_2", 2500L)
        val rFinal = verifier.evaluateStep(NavPoint(574f, 423f), region, listOf(target2), listOf(rc2), 12, 2500L)
        assertEquals(TargetAcquisitionStage.COMPLETE, rFinal.stage)
        assertTrue(verifier.isMissionVerifiedComplete())
        assertEquals(2, verifier.verifiedCount)
    }

    // =========================================================================
    // P0-6: Cross-Submap No-Teleport Infeasibility & Floor Cell Consistency
    // =========================================================================
    @Test
    fun p0_navigationPlannerHonorsNoTeleportCrossSubmap() {
        val anchorSub = TeyvatNavAnchor(
            id = 1, kind = "waypoint", x = 200f, y = 200f,
            areaId = 700, region = "渊下宫", mapId = 7, layer = 0
        )
        val planner = TeyvatNavigationPlanner(anchors = listOf(anchorSub))
        val plan = planner.planRoute(
            currentPos = NavPoint(516f, 404f, mapId = 2, layer = 0),
            targetPos = NavPoint(210f, 210f, mapId = 7, layer = 0),
            targetLabel = "跨图目标",
            allowTeleport = false
        )
        assertFalse("Cross-submap route with allowTeleport=false MUST NOT teleport", plan.shouldTeleport)
        assertFalse("Cross-submap route with allowTeleport=false MUST be marked infeasible", plan.isFeasible)
        assertNotNull(plan.infeasibleReason)
    }

    // =========================================================================
    // P1: WorldStateStore, 3-Tier Memory (TTL + Account/Map Isolation) & FailureReflection
    // =========================================================================
    @Test
    fun p1_memoryIsolationPersistenceAndFailureReflection() {
        val tmpMem = File.createTempFile("ltm_", ".json").apply { deleteOnExit() }
        val ltmA = LongTermMemoryStore(tmpMem, mapVersion = "v5.4", accountId = "uid_1001")
        ltmA.put("zone_windrise", "RESOURCE_ZONE", "windwheel_aster_x3", "verifier", 0.95f, ttlMs = 5_000L, nowMs = 1_000L)
        assertEquals(1, ltmA.queryByKind("RESOURCE_ZONE", nowMs = 2_000L).size)
        // Expired after TTL
        assertEquals(0, ltmA.queryByKind("RESOURCE_ZONE", nowMs = 9_000L).size)

        // Account isolation check
        ltmA.put("zone_2", "RESOURCE_ZONE", "mint", "verifier", 0.9f, ttlMs = 60_000L, nowMs = 10_000L)
        val ltmOther = LongTermMemoryStore(tmpMem, mapVersion = "v5.4", accountId = "uid_9999")
        assertEquals(0, ltmOther.queryByKind("RESOURCE_ZONE", nowMs = 11_000L).size)

        // FailureReflection covers all core root causes
        val baseWorld = WorldState(
            spatial = SpatialState(position = ObservedValue(NavPoint(0f, 0f), 1000L, 0.2f, "sim", 1500L, VerificationStatus.PREDICTED)),
            environment = EnvironmentState(screenState = ObservedValue(GenshinScreenState.OPEN_WORLD_GAMEPAD, 1000L, 0.9f, "sim", 1500L, VerificationStatus.VERIFIED))
        )
        val diagLoc = FailureReflection.diagnose(baseWorld, nowMs = 1200L)
        assertEquals(FailureCategory.LOCALIZATION_ERROR, diagLoc.category)
        assertEquals(ReflectionRemedy.RELOCALIZE, diagLoc.remedy)

        val diagUi = FailureReflection.diagnose(
            baseWorld.copy(
                spatial = baseWorld.spatial.copy(position = ObservedValue(NavPoint(0f, 0f), 1000L, 0.95f, "sim", 1500L, VerificationStatus.VERIFIED)),
                environment = baseWorld.environment.copy(screenState = ObservedValue(GenshinScreenState.UNKNOWN, 1000L, 0.3f, "sim", 1500L, VerificationStatus.VERIFIED))
            ),
            nowMs = 1200L
        )
        assertEquals(FailureCategory.UI_CLASSIFICATION_ERROR, diagUi.category)

        val diagStam = FailureReflection.diagnose(
            baseWorld.copy(
                spatial = baseWorld.spatial.copy(position = ObservedValue(NavPoint(0f, 0f), 1000L, 0.95f, "sim", 1500L, VerificationStatus.VERIFIED)),
                player = PlayerState(staminaRatio = ObservedValue(0.12f, 1000L, 0.95f, "sim", 1500L, VerificationStatus.VERIFIED))
            ),
            nowMs = 1200L
        )
        assertEquals(FailureCategory.INSUFFICIENT_STAMINA, diagStam.category)
    }

    // =========================================================================
    // P2: SkillManager Combat Preemption -> Pause Stack -> Resume
    // =========================================================================
    @Test
    fun p2_skillManagerPreemptsTargetSearchForSurvivalAndResumes() {
        val policy = loadProductionJevPolicy()
        val navCore = UnifiedNavigationCore(policy)
        val memory = AgentMemorySystem()
        val mgr = SkillManager()
        val combat = JevCombatSpecialist()

        val trustedPos = ObservedValue(NavPoint(564f, 419f), 1000L, 0.95f, "ncc", 2000L, VerificationStatus.VERIFIED)
        val baseWorld = WorldState(
            player = PlayerState(hpRatio = ObservedValue(0.9f, 1000L, 0.95f, "hud", 2000L, VerificationStatus.VERIFIED)),
            spatial = SpatialState(position = trustedPos),
            environment = EnvironmentState(
                screenState = ObservedValue(GenshinScreenState.OPEN_WORLD_GAMEPAD, 1000L, 0.95f, "cls", 2000L, VerificationStatus.VERIFIED),
                combatEngaged = ObservedValue(false, 1000L, 0.95f, "cls", 2000L, VerificationStatus.VERIFIED)
            ),
            mission = MissionState(targetStage = TargetAcquisitionStage.SEARCH_TARGET)
        )

        // Step 1: Enter TARGET_SEARCH
        val out1 = mgr.dispatchTick(SkillExecutionContext(baseWorld, memory = memory, navCore = navCore, combatSpecialist = combat, nowMs = 1000L))
        assertEquals(SkillId.TARGET_SEARCH, out1.skillId)
        assertTrue(memory.episodic.pauseStack.isEmpty())

        // Step 2: Sudden low-HP combat -> preempts TARGET_SEARCH and pushes it onto pause stack!
        val dangerWorld = baseWorld.copy(
            player = baseWorld.player.copy(hpRatio = ObservedValue(0.20f, 1300L, 0.95f, "hud", 2000L, VerificationStatus.VERIFIED)),
            environment = baseWorld.environment.copy(combatEngaged = ObservedValue(true, 1300L, 0.95f, "cls", 2000L, VerificationStatus.VERIFIED))
        )
        val out2 = mgr.dispatchTick(SkillExecutionContext(dangerWorld, memory = memory, navCore = navCore, combatSpecialist = combat, nowMs = 1300L))
        assertEquals(SkillId.SURVIVAL, out2.skillId)
        assertEquals(1, memory.episodic.pauseStack.size)
        assertEquals(SkillId.TARGET_SEARCH.name, memory.episodic.pauseStack.last().skillId)

        // Step 3: Danger clears & HP recovers -> Survival succeeds and pops/resumes TARGET_SEARCH!
        val safeWorld = baseWorld.copy(
            player = baseWorld.player.copy(hpRatio = ObservedValue(0.75f, 1600L, 0.95f, "hud", 2000L, VerificationStatus.VERIFIED)),
            environment = baseWorld.environment.copy(combatEngaged = ObservedValue(false, 1600L, 0.95f, "cls", 2000L, VerificationStatus.VERIFIED))
        )
        mgr.dispatchTick(SkillExecutionContext(safeWorld, memory = memory, navCore = navCore, combatSpecialist = combat, nowMs = 1600L))
        assertEquals(SkillId.TARGET_SEARCH, mgr.activeSkillId)
        assertTrue(memory.episodic.pauseStack.isEmpty())
    }

    // =========================================================================
    // P4: Exact Python (ml/eval_parity.py) <-> Android Kotlin Model Parity!
    // =========================================================================
    @Test
    fun p4_pythonToKotlinJevV8InferenceParity() {
        val policy = loadProductionJevPolicy()

        val vRoad = FloatArray(64).apply {
            this[1] = 1f; this[2] = 0f; this[3] = 0.9f; this[4] = 0.9f; this[5] = 0.95f; this[6] = 0.9f; this[7] = 0.9f
            this[11] = 0.8f; this[13] = 0.7f; this[17] = 0.9f; this[19] = 0.95f; this[20] = 1.0f
            this[45] = 0.92f; this[46] = 0.92f; this[62] = 0.95f
        }
        val dRoad = policy.decide(vRoad)
        // Golden values verified by `python3 ml/eval_parity.py`
        assertEquals(0, dRoad.mode.ordinal)
        assertTrue(abs(dRoad.rx - 0.03575f) < 1e-4f)
        assertTrue(abs(dRoad.ly - (-0.938865f)) < 1e-4f)
        assertTrue(abs(dRoad.stateValue - 9.785416f) < 1e-3f)

        val vWall = vRoad.copyOf().apply {
            this[5] = 0.15f; this[8] = 0.75f; this[13] = 0.04f; this[15] = 0.85f
            this[44] = 0.95f; this[45] = 0.10f; this[46] = 0.12f; this[53] = 1.0f; this[60] = 0.92f
        }
        val dWall = policy.decide(vWall)
        assertEquals(1, dWall.mode.ordinal)
        assertTrue(abs(dWall.rx - 0.209929f) < 1e-4f)
        assertTrue(abs(dWall.ly - 0.628246f) < 1e-4f)

        val vWater = vRoad.copyOf().apply {
            this[12] = 0.85f; this[17] = 0.25f; this[39] = 0.90f; this[42] = 0.88f; this[61] = 0.92f
        }
        val dWater = policy.decide(vWater)
        assertTrue(abs(dWater.stateValue - (-6.819189f)) < 1e-3f)
        assertTrue(dWater.sprintProb < 0.01f)
    }

    // =========================================================================
    // P5: MacroPlanner NL Parsing, DailyNoteData, DAG Cycle & CapabilityValidator
    // =========================================================================
    @Test
    fun p5_macroPlannerDagValidationAndLlmSafetyGate() = runBlocking {
        val gm = GoalManager()
        val goal = gm.parseNaturalLanguageGoal("在10分钟内优先处理未完成的日常任务，并收集3份风车菊")
        assertEquals("风车菊", goal.targetMaterial)
        assertEquals(3, goal.requiredDelta)
        assertTrue(goal.prioritizeDailyCommissions)
        assertEquals(10L * 60_000L, goal.maxTimeBudgetMs)
        assertEquals(0, goal.maxResinSpend)

        val dailyNote = DailyNoteData(currentResin = 140, finishedTaskNum = 2, totalTaskNum = 4)
        val planner = MissionPlanner()
        val graph = planner.buildDeterministicGraph(goal, dailyNote)
        assertFalse(graph.hasCycle())
        assertTrue(graph.allNodes().any { it.id == "daily_commissions" })
        assertTrue(graph.readyNodes().first().id == "daily_commissions")

        // CapabilityValidator strictly blocks unsupported skills and unauthorized resin spending
        val validator = CapabilityValidator(SkillId.entries.toSet())
        val badLlmProposal = StructuredLlmPlanProposal(
            rationale = "Spend resin & invent fake skill",
            proposedTasks = listOf(
                ProposedLlmTask("t1", "非法技能", "TELEPORT_HACK_SKILL", resinCost = 0),
                ProposedLlmTask("t2", "私自消耗树脂", "COMBAT", resinCost = 40)
            )
        )
        val valRes = validator.validate(badLlmProposal, goal)
        assertFalse("CapabilityValidator MUST reject unknown skills & resin escalation", valRes.valid)
        assertTrue(valRes.rejectedReasons.size >= 2)
    }
}
