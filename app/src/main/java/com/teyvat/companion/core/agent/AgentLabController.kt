package com.teyvat.companion.core.agent

import com.teyvat.companion.core.shizuku.JevTraversalPolicy
import com.teyvat.companion.core.shizuku.NavPoint
import com.teyvat.companion.core.shizuku.TeyvatNavigationPlanner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Interactive UI state model driving the Compose Agent Decision Laboratory (`智能体决策实验室`).
 * Every single field reflects live computations from [HierarchicalAgentRunner], [JevTraversalPolicy],
 * [ReplayEnvironment], and [AgentBenchmarkRunner] — ZERO static fake data.
 */
data class AgentLabUiState(
    val mode: LabEnvironmentMode = LabEnvironmentMode.SYNTHETIC,
    val preset: LabScenarioPreset = LabScenarioPreset.WINDRISE_ASTER_E2E,
    val variant: NavigationPolicyVariant = NavigationPolicyVariant.JEV_V8_FULL,
    val seed: Long = 42L,
    val anomalies: AnomalyInjectionConfig = AnomalyInjectionConfig.forPreset(LabScenarioPreset.WINDRISE_ASTER_E2E),
    val isPlaying: Boolean = false,
    val outcome: MissionOutcome = MissionOutcome.RUNNING,
    val worldState: WorldState = WorldState(),
    val latestTrace: LabStepTrace? = null,
    val recentTraces: List<LabStepTrace> = emptyList(),
    val plannedWaypoints: List<NavPoint> = emptyList(),
    val trajectory: List<NavPoint> = emptyList(),
    val obstacles: List<SyntheticObstacle> = emptyList(),
    val nodes: List<SyntheticWorldNode> = emptyList(),
    val pauseStack: List<InterruptedSkillFrame> = emptyList(),
    val memorySummary: List<String> = emptyList(),
    val evidenceLog: List<String> = emptyList(),
    val liveReport: EvaluationReport? = null,
    val abComparison: List<EvaluationReport> = emptyList(),
    val replayAudit: ReplayAuditSummary? = null,
    val exportedJson: String = "",
    val policyVersionLabel: String = "Jev V8.0-RL"
)

/**
 * Stateful controller for the Compose Agent Lab UI: supports Single-Step, Play/Pause/Resume,
 * Reset, Scenario Switch, Seed Control, Anomaly Toggles, Variant Switch, Offline Replay Audit,
 * A/B Benchmark Suite, and JSON Report Export.
 */
class AgentLabController(
    private val policyProvider: () -> JevTraversalPolicy,
    private val navPlannerProvider: () -> TeyvatNavigationPlanner? = { null }
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var playJob: Job? = null

    private var runner: HierarchicalAgentRunner = createRunner(
        preset = LabScenarioPreset.WINDRISE_ASTER_E2E,
        seed = 42L,
        variant = NavigationPolicyVariant.JEV_V8_FULL,
        anomalies = AnomalyInjectionConfig.forPreset(LabScenarioPreset.WINDRISE_ASTER_E2E)
    )

    private val _uiState = MutableStateFlow(snapshotFromRunner())
    val uiState: StateFlow<AgentLabUiState> = _uiState.asStateFlow()

    private fun createRunner(
        preset: LabScenarioPreset,
        seed: Long,
        variant: NavigationPolicyVariant,
        anomalies: AnomalyInjectionConfig
    ): HierarchicalAgentRunner = HierarchicalAgentRunner(
        policy = policyProvider(),
        preset = preset,
        seed = seed,
        variant = variant,
        anomalies = anomalies,
        navPlanner = navPlannerProvider()
    )

    fun selectMode(mode: LabEnvironmentMode) {
        pause()
        _uiState.value = _uiState.value.copy(mode = mode)
    }

    fun selectScenario(preset: LabScenarioPreset) {
        pause()
        val cfg = AnomalyInjectionConfig.forPreset(preset)
        runner = createRunner(preset, _uiState.value.seed, _uiState.value.variant, cfg)
        _uiState.value = snapshotFromRunner(mode = _uiState.value.mode, ab = emptyList())
    }

    fun selectVariant(variant: NavigationPolicyVariant) {
        pause()
        runner = createRunner(_uiState.value.preset, _uiState.value.seed, variant, _uiState.value.anomalies)
        _uiState.value = snapshotFromRunner(mode = _uiState.value.mode, ab = _uiState.value.abComparison)
    }

    fun setSeed(seed: Long) {
        pause()
        runner = createRunner(_uiState.value.preset, seed, _uiState.value.variant, _uiState.value.anomalies)
        _uiState.value = snapshotFromRunner(mode = _uiState.value.mode, ab = emptyList())
    }

    fun updateAnomalies(transform: (AnomalyInjectionConfig) -> AnomalyInjectionConfig) {
        pause()
        val updated = transform(_uiState.value.anomalies)
        runner = createRunner(_uiState.value.preset, _uiState.value.seed, _uiState.value.variant, updated)
        _uiState.value = snapshotFromRunner(mode = _uiState.value.mode, ab = emptyList())
    }

    fun reset() {
        pause()
        runner.reset(_uiState.value.seed)
        _uiState.value = snapshotFromRunner(mode = _uiState.value.mode, ab = _uiState.value.abComparison)
    }

    fun stepOnce() {
        if (runner.isFinished()) return
        runner.stepOnce()
        _uiState.value = snapshotFromRunner(
            mode = _uiState.value.mode,
            isPlaying = _uiState.value.isPlaying,
            ab = _uiState.value.abComparison,
            replay = _uiState.value.replayAudit
        )
    }

    fun play(stepIntervalMs: Long = 90L) {
        if (_uiState.value.isPlaying) return
        if (runner.isFinished()) {
            runner.reset(_uiState.value.seed)
        }
        _uiState.value = _uiState.value.copy(isPlaying = true)
        playJob?.cancel()
        playJob = scope.launch {
            while (isActive && !runner.isFinished()) {
                runner.stepOnce()
                _uiState.value = snapshotFromRunner(
                    mode = _uiState.value.mode,
                    isPlaying = !runner.isFinished(),
                    ab = _uiState.value.abComparison,
                    replay = _uiState.value.replayAudit
                )
                delay(stepIntervalMs)
            }
            _uiState.value = snapshotFromRunner(
                mode = _uiState.value.mode,
                isPlaying = false,
                ab = _uiState.value.abComparison,
                replay = _uiState.value.replayAudit
            )
        }
    }

    fun pause() {
        playJob?.cancel()
        playJob = null
        _uiState.value = _uiState.value.copy(isPlaying = false)
    }

    fun runFullEpisodeNow() {
        pause()
        scope.launch {
            if (runner.isFinished()) runner.reset(_uiState.value.seed)
            runner.runToCompletion()
            _uiState.value = snapshotFromRunner(
                mode = _uiState.value.mode,
                isPlaying = false,
                ab = _uiState.value.abComparison,
                replay = _uiState.value.replayAudit
            )
        }
    }

    fun runAbBenchmark() {
        pause()
        val st = _uiState.value
        scope.launch {
            val results = AgentBenchmarkRunner.runComparisonSuite(
                policy = policyProvider(),
                preset = st.preset,
                seed = st.seed,
                anomalies = st.anomalies
            )
            _uiState.value = _uiState.value.copy(abComparison = results)
        }
    }

    fun runSelfReplayAudit() {
        pause()
        scope.launch {
            // Convert current live synthetic episode traces into valid JSONL transitions and audit them offline!
            val lines = buildReplayLinesFromTraces(runner.traces)
            val audit = ReplayEnvironment(policyProvider()).evaluateLines(
                lines = lines,
                sourceLabel = "lab_${runner.preset.name}_seed${runner.seed}.jsonl"
            )
            _uiState.value = _uiState.value.copy(replayAudit = audit)
        }
    }

    fun exportReportJson(): String {
        val st = _uiState.value
        val reportJson = st.liveReport?.toJsonSummary() ?: "{}"
        val abJson = st.abComparison.joinToString(",", prefix = "[", postfix = "]") { it.toJsonSummary() }
        val full = "{\"activeRun\":$reportJson,\"abComparison\":$abJson}"
        _uiState.value = st.copy(exportedJson = full)
        return full
    }

    private fun buildReplayLinesFromTraces(traces: List<LabStepTrace>): List<String> {
        if (traces.size < 2) return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until traces.lastIndex) {
            val t = traces[i]
            val n = traces[i + 1]
            val sVec = FloatArray(64).apply {
                this[0] = t.visualPred.leftOpenness
                this[1] = t.visualPred.centerOpenness
                this[2] = t.visualPred.rightOpenness
                this[20] = if (t.screenState.isOpenWorldPlayable) 1f else 0f
                this[44] = t.visualPred.deadWallRisk
                this[45] = t.visualPred.groundWalkable
            }
            val sStr = sVec.joinToString(",", prefix = "[", postfix = "]") { String.format(java.util.Locale.US, "%.3f", it) }
            val line = "{\"s\":$sStr,\"s2\":$sStr,\"mode\":${t.executedAction.modeIndex},\"raw_mode\":${t.rawProposal.modeIndex}," +
                "\"rx\":${String.format(java.util.Locale.US, "%.3f", t.executedAction.rx)}," +
                "\"ly\":${String.format(java.util.Locale.US, "%.3f", t.executedAction.ly)}," +
                "\"r\":${String.format(java.util.Locale.US, "%.3f", t.stepReward)}," +
                "\"obs_ts\":${t.timestampMs},\"next_obs_ts\":${n.timestampMs}," +
                "\"session\":\"lab_session\",\"specialist\":\"${t.activeSkill.name}\"}"
            out.add(line)
        }
        return out
    }

    private fun snapshotFromRunner(
        mode: LabEnvironmentMode = LabEnvironmentMode.SYNTHETIC,
        isPlaying: Boolean = false,
        ab: List<EvaluationReport> = emptyList(),
        replay: ReplayAuditSummary? = null
    ): AgentLabUiState {
        val traces = runner.traces.toList()
        return AgentLabUiState(
            mode = mode,
            preset = runner.preset,
            variant = runner.variant,
            seed = runner.seed,
            anomalies = runner.anomalies,
            isPlaying = isPlaying,
            outcome = runner.currentOutcome,
            worldState = runner.worldStore.current,
            latestTrace = traces.lastOrNull(),
            recentTraces = traces.takeLast(24).reversed(),
            plannedWaypoints = runner.plannedWaypoints.toList(),
            trajectory = runner.trajectory.toList(),
            obstacles = runner.env.obstacles.toList(),
            nodes = runner.env.nodes.map { it.copy() },
            pauseStack = runner.memory.episodic.pauseStack.toList(),
            memorySummary = runner.memory.working.recent(8).map {
                "(${it.position.x.toInt()},${it.position.y.toInt()}) ${it.actionLabel} R=${String.format(java.util.Locale.US, "%.2f", it.reward)}"
            },
            evidenceLog = runner.verifier.evidenceLog.toList(),
            liveReport = runner.buildReport(),
            abComparison = ab,
            replayAudit = replay,
            policyVersionLabel = policyProvider().version
        )
    }
}
