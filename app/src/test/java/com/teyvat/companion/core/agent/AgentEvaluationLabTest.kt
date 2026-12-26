package com.teyvat.companion.core.agent

import com.teyvat.companion.core.shizuku.JevTraversalPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale

/**
 * End-to-End Offline Evaluation Lab Test Suite (P3 & Section XII).
 *
 * Verifies:
 * 1. Signature E2E task: "从风起地出发，在规定时间内新增 3 份风车菊" with ALL 9 injected anomalies.
 * 2. Micro, Meso, Macro, and Stress scenario suites.
 * 3. Mode 2 Offline ReplayEnvironment audit & counterfactual disclosure.
 * 4. Identical-seed 6-variant A/B benchmark comparison & real P50/P95/P99 latency profiling.
 */
class AgentEvaluationLabTest {

    private fun loadProductionJevPolicy(): JevTraversalPolicy {
        val candidates = listOf(
            File("src/main/assets/models/jev_traversal_policy.json"),
            File("app/src/main/assets/models/jev_traversal_policy.json")
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("Could not find jev_traversal_policy.json")
        return JevTraversalPolicy.fromJson(file.readText())
    }

    @Test
    fun e2e_windriseThreeWindwheelAstersWithAllNineAnomalies() {
        val policy = loadProductionJevPolicy()
        val anomalies = AnomalyInjectionConfig.forPreset(LabScenarioPreset.WINDRISE_ASTER_E2E)
        val runner = HierarchicalAgentRunner(
            policy = policy,
            preset = LabScenarioPreset.WINDRISE_ASTER_E2E,
            seed = 42L,
            variant = NavigationPolicyVariant.JEV_V8_FULL,
            anomalies = anomalies
        )

        val report = runner.runToCompletion()
        println("=== WINDRISE +3 E2E REPORT ===")
        println(report.toJsonSummary())
        println("Evidence: ${report.evidenceLog}")

        assertEquals("Windrise +3 E2E must succeed with verified evidence", MissionOutcome.SUCCESS, report.outcome)
        assertEquals("Must verify exactly 3 Windwheel Asters", 3, report.verifiedCount)
        assertEquals("Zero false completions allowed", 0, report.falseCompletions)
        assertTrue("Duplicate receipt must be injected & blocked", report.duplicateReceiptsBlocked >= 1)
        assertTrue("Combat interruption must trigger & recover cleanly", runner.env.combatInterruptionsTriggered >= 1)
        assertTrue("Localization loss must trigger & recover cleanly", runner.env.locLossesTriggered >= 1)
        assertTrue("Delayed receipt must be injected & waited cleanly", runner.env.delayedReceiptCount >= 1)
        assertTrue("Real latency profiler must measure all steps", report.performance.totalMeasuredSteps > 0)
        assertTrue("Mock executor must record offline commands", runner.mockExecutor.commands.isNotEmpty())
    }

    @Test
    fun meso_unknownUiAndEmptyNodeRejection() {
        val policy = loadProductionJevPolicy()
        val runner = HierarchicalAgentRunner(
            policy = policy,
            preset = LabScenarioPreset.MESO_UNKNOWN_UI_AND_DELAY,
            seed = 42L,
            variant = NavigationPolicyVariant.JEV_V8_FULL
        )
        val report = runner.runToCompletion()
        assertEquals(MissionOutcome.SUCCESS, report.outcome)
        assertEquals(2, report.verifiedCount)
        assertEquals(0, report.falseCompletions)
        assertTrue("UNKNOWN UI popup must trigger ActionGate rejections", runner.env.unknownUiPopupsTriggered >= 1)
        assertTrue(report.invalidActionRate > 0f)
    }

    @Test
    fun stress_concurrentLeaseConflictStopsSafelyWithoutFalseSuccess() {
        val policy = loadProductionJevPolicy()
        val runner = HierarchicalAgentRunner(
            policy = policy,
            preset = LabScenarioPreset.STRESS_FULL_CHAOS,
            seed = 42L,
            variant = NavigationPolicyVariant.JEV_V8_FULL
        )
        val report = runner.runToCompletion()
        assertEquals("Lease revocation must cancel cleanly", MissionOutcome.CANCELLED, report.outcome)
        assertEquals(0, report.falseCompletions)
        assertTrue(report.humanInterventions >= 1)
    }

    @Test
    fun replayEnvironment_auditsOfflineTrajectoryAndDisclosesCounterfactualLimit() {
        val policy = loadProductionJevPolicy()
        val ctrl = AgentLabController(policyProvider = { policy })
        repeat(25) { ctrl.stepOnce() }
        val traces = ctrl.uiState.value.recentTraces
        assertTrue(traces.size >= 10)

        val sampleLines = (0 until 15).map { i ->
            val vec = FloatArray(64).apply { this[20] = 1f; this[5] = 0.85f; this[17] = 0.9f; this[45] = 0.85f }
            val sStr = vec.joinToString(",", prefix = "[", postfix = "]")
            """{"s":$sStr,"s2":$sStr,"mode":0,"raw_mode":0,"rx":0.02,"ly":-0.92,"r":0.45,"ts":${1000 + i * 350},"ts2":${1350 + i * 350},"session":"s1","specialist":"nav"}"""
        }
        val audit = ReplayEnvironment(policy).evaluateLines(sampleLines, "unit_test_replay.jsonl")
        assertTrue(audit.validation.isValid)
        assertEquals(15, audit.evaluatedFrames)
        assertTrue(audit.counterfactualNotice.contains("不能直接证明"))
    }

    @Test
    fun benchmark_sixVariantControlledAbComparisonAndRealLatencyTable() {
        val policy = loadProductionJevPolicy()
        val reports = AgentBenchmarkRunner.runComparisonSuite(
            policy = policy,
            preset = LabScenarioPreset.WINDRISE_ASTER_E2E,
            seed = 42L
        )
        assertEquals(6, reports.size)

        println("=== 6-VARIANT CONTROLLED A/B BENCHMARK (WINDRISE +3, SEED=42) ===")
        for (r in reports) {
            val e2e = r.performance.stages["EndToEnd"]
            val inf = r.performance.stages["Inference"]
            println(
                String.format(
                    Locale.US,
                    "%-20s | outcome=%-15s | verified=%d/%d | steps=%3d | return=%+6.2f | coll=%.1f%% | jitter=%.3f | override=%.0f%% | infP50=%5.1fus | e2eP50=%5.1fus | e2eP95=%5.1fus | hz=%.0f",
                    r.variant.name,
                    r.outcome.name,
                    r.verifiedCount,
                    r.requiredCount,
                    r.stepsExecuted,
                    r.episodeReturn,
                    r.collisionRate * 100f,
                    r.steeringJitterMean,
                    r.policyOverrideRate * 100f,
                    inf?.p50Us ?: 0.0,
                    e2e?.p50Us ?: 0.0,
                    e2e?.p95Us ?: 0.0,
                    r.performance.effectiveDecisionHz
                )
            )
        }

        val full = reports.first { it.variant == NavigationPolicyVariant.JEV_V8_FULL }
        assertEquals(MissionOutcome.SUCCESS, full.outcome)
        assertEquals(3, full.verifiedCount)
        assertEquals(0, full.falseCompletions)
        assertFalse("Zero variants may report false completion", reports.any { it.falseCompletions > 0 })
    }
}
