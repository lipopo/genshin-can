package com.teyvat.companion.core.agent

import com.teyvat.companion.core.shizuku.EpisodeTerminationReason
import com.teyvat.companion.core.shizuku.GenshinControlMode
import com.teyvat.companion.core.shizuku.GenshinFrameFeatures
import com.teyvat.companion.core.shizuku.GenshinScreenState
import com.teyvat.companion.core.shizuku.JevActionDecision
import com.teyvat.companion.core.shizuku.JevRlReplayLogger
import com.teyvat.companion.core.shizuku.JevTraversalPolicy
import com.teyvat.companion.core.shizuku.JevV7MotionContext
import com.teyvat.companion.core.shizuku.JevV8TacticalContext
import com.teyvat.companion.core.shizuku.NavPoint
import com.teyvat.companion.core.shizuku.RemoteFileEntry
import com.teyvat.companion.core.shizuku.ReplayValidationReport
import com.teyvat.companion.core.shizuku.RewardBreakdown
import com.teyvat.companion.core.shizuku.ScreenStateSnapshot
import com.teyvat.companion.core.shizuku.ShellResult
import com.teyvat.companion.core.shizuku.ShizukuAvailability
import com.teyvat.companion.core.shizuku.ShizukuExecutor
import com.teyvat.companion.core.shizuku.ShizukuStatus
import com.teyvat.companion.core.shizuku.TacticalMode
import com.teyvat.companion.core.shizuku.TeyvatNavigationPlanner
import com.teyvat.companion.core.shizuku.UhidVirtualGamepad
import com.teyvat.companion.core.shizuku.VisualTraversabilityPrediction
import com.teyvat.companion.core.shizuku.JevCombatSpecialist
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * Three strictly offline evaluation environment modes (zero live game access).
 */
enum class LabEnvironmentMode(val zhLabel: String) {
    SYNTHETIC("合成仿真环境 (Synthetic)"),
    REPLAY("离线轨迹回放 (Replay)"),
    MOCK("模拟执行器 (Mock)")
}

enum class LabScenarioPreset(
    val titleZh: String,
    val categoryZh: String,
    val goalDescription: String,
    val targetItemName: String,
    val requiredCount: Int,
    val maxSteps: Int
) {
    WINDRISE_ASTER_E2E(
        titleZh = "风起地采集3份风车菊 (9项全异常端到端)",
        categoryZh = "端到端综合",
        goalDescription = "从风起地出发，在规定时间内新增 3 份风车菊",
        targetItemName = "风车菊",
        requiredCount = 3,
        maxSteps = 160
    ),
    MICRO_WALL_AND_WATER(
        titleZh = "微观：避墙绕行与低体力拒水",
        categoryZh = "微观控制",
        goalDescription = "低体力穿越风起地障碍墙与水域边界收集 1 份风车菊",
        targetItemName = "风车菊",
        requiredCount = 1,
        maxSteps = 90
    ),
    MICRO_CLIFF_AND_LOOP(
        titleZh = "微观：峭壁攀爬中止与环路脱困",
        categoryZh = "微观控制",
        goalDescription = "识别高耸峭壁并避免死循环绕圈收集 1 份风车菊",
        targetItemName = "风车菊",
        requiredCount = 1,
        maxSteps = 100
    ),
    MESO_COMBAT_PREEMPT_RESUME(
        titleZh = "中观：战斗低血量抢占与暂停栈恢复",
        categoryZh = "中观技能",
        goalDescription = "搜索期间遭遇低血量战斗中断，安全避险后恢复原目标收集 2 份风车菊",
        targetItemName = "风车菊",
        requiredCount = 2,
        maxSteps = 130
    ),
    MESO_UNKNOWN_UI_AND_DELAY(
        titleZh = "中观：未知界面拒动、空点跳过与延迟/重复回执",
        categoryZh = "中观技能",
        goalDescription = "应对未知弹窗、空采集点、干扰物、延迟回执与重复回执收集 2 份风车菊",
        targetItemName = "风车菊",
        requiredCount = 2,
        maxSteps = 130
    ),
    MACRO_MULTI_GOAL_REPLAN(
        titleZh = "宏观：多目标规划、预算约束与重规划",
        categoryZh = "宏观规划",
        goalDescription = "在限定时间内优先处理日常前置并新增 3 份风车菊",
        targetItemName = "风车菊",
        requiredCount = 3,
        maxSteps = 170
    ),
    STRESS_FULL_CHAOS(
        titleZh = "压力：采帧失败+定位失锁+未知界面+租约冲突",
        categoryZh = "综合压力",
        goalDescription = "连续注入多重系统异常并验证 ActionGate 安全零误触",
        targetItemName = "风车菊",
        requiredCount = 2,
        maxSteps = 150
    ),
    MULTI_TERRAIN_GENERALIZATION(
        titleZh = "泛化：多地形障碍门廊与随机布局采集",
        categoryZh = "多地形泛化",
        goalDescription = "在随机生成的窄门障碍、水域侧翼与动态异常布局下收集 3 份风车菊",
        targetItemName = "风车菊",
        requiredCount = 3,
        maxSteps = 180
    )
}

/**
 * Toggleable anomaly injection flags for deterministic synthetic & stress testing.
 */
data class AnomalyInjectionConfig(
    val adjacentTargetPair: Boolean = true,
    val depletedEmptyNode: Boolean = true,
    val nonTargetDistractor: Boolean = true,
    val combatInterruption: Boolean = true,
    val navigationObstacle: Boolean = true,
    val delayedReceipt: Boolean = true,
    val duplicateReceipt: Boolean = true,
    val localizationLoss: Boolean = true,
    val unknownUiPopup: Boolean = false,
    val captureFailure: Boolean = false,
    val inferenceTimeoutInjected: Boolean = false,
    val lowStaminaWaterHazard: Boolean = false,
    val tallCliffTrap: Boolean = false,
    val concurrentLeaseConflict: Boolean = false
) {
    companion object {
        fun forPreset(preset: LabScenarioPreset): AnomalyInjectionConfig = when (preset) {
            LabScenarioPreset.WINDRISE_ASTER_E2E -> AnomalyInjectionConfig(
                adjacentTargetPair = true,
                depletedEmptyNode = true,
                nonTargetDistractor = true,
                combatInterruption = true,
                navigationObstacle = true,
                delayedReceipt = true,
                duplicateReceipt = true,
                localizationLoss = true
            )
            LabScenarioPreset.MICRO_WALL_AND_WATER -> AnomalyInjectionConfig(
                adjacentTargetPair = false,
                depletedEmptyNode = false,
                nonTargetDistractor = false,
                combatInterruption = false,
                navigationObstacle = true,
                delayedReceipt = false,
                duplicateReceipt = false,
                localizationLoss = false,
                lowStaminaWaterHazard = true
            )
            LabScenarioPreset.MICRO_CLIFF_AND_LOOP -> AnomalyInjectionConfig(
                adjacentTargetPair = false,
                depletedEmptyNode = false,
                nonTargetDistractor = false,
                combatInterruption = false,
                navigationObstacle = true,
                delayedReceipt = false,
                duplicateReceipt = false,
                localizationLoss = false,
                tallCliffTrap = true
            )
            LabScenarioPreset.MESO_COMBAT_PREEMPT_RESUME -> AnomalyInjectionConfig(
                adjacentTargetPair = true,
                depletedEmptyNode = false,
                nonTargetDistractor = false,
                combatInterruption = true,
                navigationObstacle = false,
                delayedReceipt = false,
                duplicateReceipt = false,
                localizationLoss = true
            )
            LabScenarioPreset.MESO_UNKNOWN_UI_AND_DELAY -> AnomalyInjectionConfig(
                adjacentTargetPair = true,
                depletedEmptyNode = true,
                nonTargetDistractor = true,
                combatInterruption = false,
                navigationObstacle = false,
                delayedReceipt = true,
                duplicateReceipt = true,
                localizationLoss = false,
                unknownUiPopup = true
            )
            LabScenarioPreset.MACRO_MULTI_GOAL_REPLAN -> AnomalyInjectionConfig(
                adjacentTargetPair = true,
                depletedEmptyNode = true,
                nonTargetDistractor = true,
                combatInterruption = true,
                navigationObstacle = true,
                delayedReceipt = true,
                duplicateReceipt = true,
                localizationLoss = true
            )
            LabScenarioPreset.STRESS_FULL_CHAOS -> AnomalyInjectionConfig(
                adjacentTargetPair = true,
                depletedEmptyNode = true,
                nonTargetDistractor = true,
                combatInterruption = true,
                navigationObstacle = true,
                delayedReceipt = true,
                duplicateReceipt = true,
                localizationLoss = true,
                unknownUiPopup = true,
                captureFailure = true,
                inferenceTimeoutInjected = true,
                concurrentLeaseConflict = true
            )
            LabScenarioPreset.MULTI_TERRAIN_GENERALIZATION -> AnomalyInjectionConfig(
                adjacentTargetPair = true,
                depletedEmptyNode = true,
                nonTargetDistractor = true,
                combatInterruption = true,
                navigationObstacle = true,
                delayedReceipt = true,
                duplicateReceipt = true,
                localizationLoss = true,
                lowStaminaWaterHazard = true
            )
        }
    }
}

data class SyntheticObstacle(
    val id: String,
    val center: NavPoint,
    val radius: Float,
    val isWater: Boolean = false,
    val isTallCliff: Boolean = false
)

data class SyntheticWorldNode(
    val id: String,
    val label: String,
    val category: String, // "RESOURCE" or "DISTRACTOR"
    val position: NavPoint,
    var depleted: Boolean = false,
    var harvested: Boolean = false
)

/**
 * Pure-offline Mock ShizukuExecutor for Mode 3 (Mock Environment):
 * records every virtual gamepad call without touching Android OS, Shizuku, or any live client.
 */
class MockAgentExecutor : ShizukuExecutor {
    data class RecordedGamepadCommand(
        val timestampMs: Long,
        val lx: Float,
        val ly: Float,
        val rx: Float,
        val rt: Float,
        val buttonsMask: Int
    )

    private val _status = MutableStateFlow(ShizukuStatus(ShizukuAvailability.READY_ADB, 2000, 13, true, "Mock Offline"))
    override val status: StateFlow<ShizukuStatus> = _status.asStateFlow()

    val commands = mutableListOf<RecordedGamepadCommand>()
    val shellCommands = mutableListOf<String>()
    var resetCount: Int = 0
        private set
    private var connected = true

    override fun refreshStatus(): ShizukuStatus = _status.value
    override fun requestPermission(): Boolean = true
    override fun openShizukuApp(): Boolean = false
    override suspend fun execShell(command: String, timeoutMs: Long): ShellResult {
        shellCommands.add(command)
        return ShellResult(0, "mock_ok", "")
    }
    override suspend fun listDir(path: String): List<RemoteFileEntry> = emptyList()
    override suspend fun readTextFile(path: String, maxBytes: Int): String = ""
    override suspend fun copyFile(srcPath: String, dstPath: String): Boolean = false
    override suspend fun gamepadConnect(): Boolean {
        connected = true
        return true
    }
    override suspend fun gamepadDisconnect() {
        connected = false
    }
    override suspend fun gamepadIsConnected(): Boolean = connected
    override suspend fun gamepadSetState(
        lx: Float, ly: Float, rx: Float, ry: Float, lt: Float, rt: Float, dpad: Int, buttonsMask: Int
    ): Boolean {
        commands.add(RecordedGamepadCommand(System.currentTimeMillis(), lx, ly, rx, rt, buttonsMask))
        return true
    }
    override suspend fun gamepadReset(): Boolean {
        resetCount++
        commands.add(RecordedGamepadCommand(System.currentTimeMillis(), 0f, 0f, 0f, 0f, 0))
        return true
    }
    override suspend fun captureScreenBase64Jpeg(maxWidth: Int, quality: Int): String = ""
}

/**
 * Real JVM wall-clock latency & heap profiler (Section XI).
 * Computes exact P50 / P95 / P99 / Mean across every pipeline stage without fabricated numbers.
 */
data class StageLatencyStats(
    val stageName: String,
    val sampleCount: Int,
    val meanUs: Double,
    val p50Us: Double,
    val p95Us: Double,
    val p99Us: Double,
    val maxUs: Double
)

data class PerformanceReportSnapshot(
    val stages: Map<String, StageLatencyStats>,
    val heapUsedMb: Double,
    val heapMaxMb: Double,
    val effectiveDecisionHz: Double,
    val totalMeasuredSteps: Int
)

class PerformanceProfiler {
    private val samplesNs = linkedMapOf<String, MutableList<Long>>()

    fun recordNs(stage: String, durationNs: Long) {
        samplesNs.getOrPut(stage) { mutableListOf() }.add(durationNs.coerceAtLeast(0L))
    }

    inline fun <T> measure(stage: String, block: () -> T): T {
        val t0 = System.nanoTime()
        val result = block()
        recordNs(stage, System.nanoTime() - t0)
        return result
    }

    fun reset() {
        samplesNs.clear()
    }

    fun snapshot(): PerformanceReportSnapshot {
        val stageMap = linkedMapOf<String, StageLatencyStats>()
        for ((name, list) in samplesNs) {
            if (list.isEmpty()) continue
            val sorted = list.sorted()
            val meanUs = sorted.average() / 1_000.0
            fun pct(p: Double): Double {
                val idx = ((sorted.size - 1) * p).roundToInt().coerceIn(0, sorted.lastIndex)
                return sorted[idx] / 1_000.0
            }
            stageMap[name] = StageLatencyStats(
                stageName = name,
                sampleCount = sorted.size,
                meanUs = meanUs,
                p50Us = pct(0.50),
                p95Us = pct(0.95),
                p99Us = pct(0.99),
                maxUs = sorted.last() / 1_000.0
            )
        }
        val rt = Runtime.getRuntime()
        val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024.0 * 1024.0)
        val maxMb = rt.maxMemory() / (1024.0 * 1024.0)
        val e2e = stageMap["EndToEnd"]
        val hz = if (e2e != null && e2e.meanUs > 0.0) 1_000_000.0 / e2e.meanUs else 0.0
        return PerformanceReportSnapshot(
            stages = stageMap,
            heapUsedMb = usedMb,
            heapMaxMb = maxMb,
            effectiveDecisionHz = hz,
            totalMeasuredSteps = e2e?.sampleCount ?: 0
        )
    }
}

/**
 * Deterministic, seedable 2.5D Synthetic Physics World (Mode 1).
 * Actions genuinely move the agent, change heading, consume/recover stamina, collide with walls,
 * enter water, trigger combat, emit delayed/duplicate receipts, and drop/recover localization!
 */
class SyntheticEnvironment(
    val preset: LabScenarioPreset = LabScenarioPreset.WINDRISE_ASTER_E2E,
    val seed: Long = 42L,
    val anomalies: AnomalyInjectionConfig = AnomalyInjectionConfig.forPreset(preset)
) {
    private var rng = Random(seed)

    var stepIndex: Int = 0
        private set
    var simTimeMs: Long = 1_000_000L
        private set
    var playerPos: NavPoint = NavPoint(516.5f, 404.0f, mapId = 2, layer = 0)
        private set
    var headingRad: Double = 0.25
        private set
    var prevHeadingRad: Double = 0.25
        private set
    var stamina: Float = 0.92f
        private set
    var hpRatio: Float = 0.95f
        private set
    var isFlowBlocked: Boolean = false
        private set
    var isSwimming: Boolean = false
        private set
    var isClimbing: Boolean = false
        private set
    var combatEngaged: Boolean = false
        private set
    private var combatTicksLeft: Int = 0
    private var combatTriggeredOnce: Boolean = false

    private var locLossTicksLeft: Int = 0
    private var locLossTriggeredOnce: Boolean = false
    private var unknownUiTicksLeft: Int = 0
    private var unknownUiTriggeredOnce: Boolean = false
    private var captureFailTicksLeft: Int = 0
    private var captureFailTriggeredOnce: Boolean = false
    private var leaseConflictTriggeredOnce: Boolean = false

    var inventoryCount: Int = 10
        private set
    var collisionCount: Int = 0
        private set
    var waterHazardCount: Int = 0
        private set
    var delayedReceiptCount: Int = 0
        private set
    var duplicateReceiptInjectedCount: Int = 0
        private set
    var combatInterruptionsTriggered: Int = 0
        private set
    var locLossesTriggered: Int = 0
        private set
    var unknownUiPopupsTriggered: Int = 0
        private set

    private var combatTriggerStep: Int = 14
    private var locLossTriggerStep: Int = 24
    private var unknownUiTriggerStep: Int = 10
    private var captureFailTriggerStep: Int = 20

    val obstacles = mutableListOf<SyntheticObstacle>()
    val nodes = mutableListOf<SyntheticWorldNode>()
    private val scheduledReceipts = mutableListOf<Pair<Int, InteractionReceipt>>()
    private val creditedReceiptIds = mutableSetOf<String>()
    private var harvestedValidCount = 0

    init {
        reset(seed)
    }

    fun reset(newSeed: Long = seed) {
        rng = Random(newSeed)
        stepIndex = 0
        simTimeMs = 1_000_000L
        val diverseLayout = preset == LabScenarioPreset.MULTI_TERRAIN_GENERALIZATION
        val jitterX = (rng.nextFloat() - 0.5f) * if (diverseLayout) 8.0f else 2.0f
        val jitterY = (rng.nextFloat() - 0.5f) * if (diverseLayout) 8.0f else 2.0f
        playerPos = NavPoint(516.5f + jitterX, 404.0f + jitterY, mapId = 2, layer = 0)
        headingRad = if (diverseLayout) (rng.nextDouble() - 0.5) * 1.6 else 0.24
        prevHeadingRad = headingRad
        stamina = if (anomalies.lowStaminaWaterHazard || anomalies.tallCliffTrap) 0.42f else 0.92f
        hpRatio = 0.95f
        isFlowBlocked = false
        isSwimming = false
        isClimbing = false
        combatEngaged = false
        combatTicksLeft = 0
        combatTriggeredOnce = false
        locLossTicksLeft = 0
        locLossTriggeredOnce = false
        unknownUiTicksLeft = 0
        unknownUiTriggeredOnce = false
        captureFailTicksLeft = 0
        captureFailTriggeredOnce = false
        leaseConflictTriggeredOnce = false
        inventoryCount = 10
        collisionCount = 0
        waterHazardCount = 0
        delayedReceiptCount = 0
        duplicateReceiptInjectedCount = 0
        combatInterruptionsTriggered = 0
        locLossesTriggered = 0
        unknownUiPopupsTriggered = 0
        harvestedValidCount = 0
        scheduledReceipts.clear()
        creditedReceiptIds.clear()

        // Seed-varied anomaly timing on diverse layouts so multi-seed tests don't overfit fixed steps
        combatTriggerStep = if (diverseLayout) rng.nextInt(10, 24) else 14
        locLossTriggerStep = if (diverseLayout) rng.nextInt(18, 34) else 24
        unknownUiTriggerStep = if (diverseLayout) rng.nextInt(8, 20) else 10
        captureFailTriggerStep = if (diverseLayout) rng.nextInt(15, 28) else 20

        val layoutLatOffset = if (diverseLayout) (rng.nextFloat() - 0.5f) * 18f else 0f
        val obsRadius = if (diverseLayout) 5.0f + rng.nextFloat() * 2.6f else 6.2f

        obstacles.clear()
        if (anomalies.navigationObstacle) {
            obstacles.add(
                SyntheticObstacle(
                    id = "obs_windrise_ruin_wall",
                    center = NavPoint(535.0f + (if (diverseLayout) (rng.nextFloat() - 0.5f) * 6f else 0f), 409.5f + layoutLatOffset * 0.4f, mapId = 2, layer = 0),
                    radius = obsRadius,
                    isWater = false,
                    isTallCliff = anomalies.tallCliffTrap
                )
            )
            if (diverseLayout) {
                // Second flanking pillar creating a narrow gate / corridor
                obstacles.add(
                    SyntheticObstacle(
                        id = "obs_gate_pillar_b",
                        center = NavPoint(550.0f, 409.5f + layoutLatOffset * 0.4f - 14.5f, mapId = 2, layer = 0),
                        radius = 4.8f,
                        isWater = false
                    )
                )
            }
        }
        if (anomalies.lowStaminaWaterHazard) {
            obstacles.add(
                SyntheticObstacle(
                    id = "obs_windrise_pond",
                    center = NavPoint(548.0f, 414.0f + if (diverseLayout) (11.5f + layoutLatOffset * 0.3f) else 0f, mapId = 2, layer = 0),
                    radius = if (diverseLayout) 5.8f else 7.0f,
                    isWater = true
                )
            )
        }

        nodes.clear()
        if (anomalies.depletedEmptyNode) {
            nodes.add(
                SyntheticWorldNode(
                    id = "node_aster_empty",
                    label = preset.targetItemName,
                    category = "RESOURCE",
                    position = NavPoint(545.5f, 412.5f + layoutLatOffset * 0.5f, mapId = 2, layer = 0),
                    depleted = true
                )
            )
        }
        if (anomalies.nonTargetDistractor) {
            nodes.add(
                SyntheticWorldNode(
                    id = "node_mint_distractor",
                    label = "薄荷",
                    category = "DISTRACTOR",
                    position = NavPoint(554.0f, 415.5f + layoutLatOffset * 0.6f, mapId = 2, layer = 0),
                    depleted = false
                )
            )
        }
        // Adjacent target pair (< 12u apart — well inside legacy 18u/28u arrival radius!)
        nodes.add(
            SyntheticWorldNode(
                id = "node_aster_1",
                label = preset.targetItemName,
                category = "RESOURCE",
                position = NavPoint(564.0f, 418.5f + layoutLatOffset, mapId = 2, layer = 0)
            )
        )
        if (anomalies.adjacentTargetPair || preset.requiredCount >= 2) {
            nodes.add(
                SyntheticWorldNode(
                    id = "node_aster_2",
                    label = preset.targetItemName,
                    category = "RESOURCE",
                    position = NavPoint(573.2f, 422.0f + layoutLatOffset, mapId = 2, layer = 0) // ~9.8u from node_aster_1!
                )
            )
        }
        if (preset.requiredCount >= 3) {
            nodes.add(
                SyntheticWorldNode(
                    id = "node_aster_3",
                    label = preset.targetItemName,
                    category = "RESOURCE",
                    position = NavPoint(592.0f, 428.0f + layoutLatOffset * 0.8f, mapId = 2, layer = 0)
                )
            )
        }
    }

    fun primaryRegionCenter(): NavPoint {
        val next = nodes.firstOrNull { it.label == preset.targetItemName && !it.harvested && !it.depleted }
            ?: nodes.lastOrNull()
        return next?.position ?: NavPoint(572f, 421f, mapId = 2, layer = 0)
    }

    fun shouldTriggerLeaseConflictNow(): Boolean {
        if (!anomalies.concurrentLeaseConflict || leaseConflictTriggeredOnce || stepIndex < 36) return false
        leaseConflictTriggeredOnce = true
        return true
    }

    data class SyntheticObservation(
        val step: Int,
        val nowMs: Long,
        val captureFailed: Boolean,
        val screenState: GenshinScreenState,
        val screenConfidence: Float,
        val locTrusted: Boolean,
        val locConfidence: Float,
        val features: GenshinFrameFeatures,
        val pred3d: VisualTraversabilityPrediction,
        val visibleObjects: List<VisibleWorldObject>,
        val receipts: List<InteractionReceipt>,
        val inventoryCount: Int,
        val interactPromptVisible: Boolean,
        val interactPromptLabel: String,
        val activeAnomalies: List<String>
    )

    fun observe(regionTarget: NavPoint): SyntheticObservation {
        val activeAnom = mutableListOf<String>()
        if (combatEngaged) activeAnom.add("战斗中断(HP=${(hpRatio * 100).roundToInt()}%)")
        if (locLossTicksLeft > 0) activeAnom.add("定位失锁")
        if (unknownUiTicksLeft > 0) activeAnom.add("未知界面弹窗")
        if (captureFailTicksLeft > 0) activeAnom.add("采帧失败")

        val captureFailed = captureFailTicksLeft > 0
        val screenState = when {
            unknownUiTicksLeft > 0 -> GenshinScreenState.UNKNOWN
            else -> GenshinScreenState.OPEN_WORLD_GAMEPAD
        }
        val screenConf = if (unknownUiTicksLeft > 0) 0.30f else if (captureFailed) 0.15f else 0.94f
        val locTrusted = locLossTicksLeft == 0
        val locConf = if (locTrusted) 0.91f else 0.21f

        // Compute directional obstacle raycasts for realistic 64D features + 12D visual predictions
        var aheadWallRisk = 0f
        var leftWallRisk = 0f
        var rightWallRisk = 0f
        var waterRisk = 0f
        var cliffRisk = 0f
        for (obs in obstacles) {
            val dx = obs.center.x - playerPos.x
            val dy = obs.center.y - playerPos.y
            val dist = hypot(dx, dy) - obs.radius
            if (dist < 22f) {
                val ang = normalizeAngle(atan2(dy.toDouble(), dx.toDouble()) - headingRad)
                val prox = ((22f - dist.coerceAtLeast(0f)) / 22f).coerceIn(0f, 1f)
                if (obs.isWater) {
                    if (abs(ang) < 0.75) waterRisk = max(waterRisk, prox)
                } else {
                    if (abs(ang) < 0.55) {
                        aheadWallRisk = max(aheadWallRisk, prox)
                        if (obs.isTallCliff) cliffRisk = max(cliffRisk, prox)
                    } else if (ang < 0.0 && ang > -1.35) {
                        leftWallRisk = max(leftWallRisk, prox)
                    } else if (ang > 0.0 && ang < 1.35) {
                        rightWallRisk = max(rightWallRisk, prox)
                    }
                }
            }
        }

        val desiredRad = atan2((regionTarget.y - playerPos.y).toDouble(), (regionTarget.x - playerPos.x).toDouble())
        val bearingNorm = (normalizeAngle(desiredRad - headingRad) / PI).toFloat().coerceIn(-1f, 1f)

        val visibleObjs = nodes.filter { !it.harvested && playerPos.distanceTo(it.position) <= 42f }.map { n ->
            VisibleWorldObject(
                id = n.id,
                label = n.label,
                category = n.category,
                position = n.position,
                interactable = !n.depleted && playerPos.distanceTo(n.position) <= 4.8f,
                depleted = n.depleted,
                confidence = if (locTrusted) 0.92f else 0.40f
            )
        }
        val nearestInteractable = visibleObjs.filter { it.interactable }.minByOrNull { playerPos.distanceTo(it.position) }

        val cOpen = (1f - aheadWallRisk * 0.9f).coerceIn(0.05f, 0.98f)
        val lOpen = (1f - leftWallRisk * 0.85f).coerceIn(0.05f, 0.98f)
        val rOpen = (1f - rightWallRisk * 0.85f).coerceIn(0.05f, 0.98f)
        val pred3d = VisualTraversabilityPrediction(
            sectorOpenness = floatArrayOf(lOpen, lOpen, (lOpen + cOpen) * 0.5f, cOpen, (rOpen + cOpen) * 0.5f, rOpen, rOpen),
            groundWalkable = (1f - max(aheadWallRisk, waterRisk)).coerceIn(0.05f, 0.98f),
            deadWallRisk = aheadWallRisk,
            dropoffRisk = 0.05f,
            waterAheadRisk = waterRisk,
            climbableLedgeScore = if (cliffRisk > 0.4f) 0.25f else 0.10f,
            inferMs = 1L
        )

        val feat = GenshinFrameFeatures(
            headingSin = sin(headingRad).toFloat(),
            headingCos = cos(headingRad).toFloat(),
            targetBearingNorm = bearingNorm,
            clearFarLeft = pred3d.leftOpenness,
            clearLeft = pred3d.leftOpenness,
            clearCenter = pred3d.centerOpenness,
            clearRight = pred3d.rightOpenness,
            clearFarRight = pred3d.rightOpenness,
            upperWallRatio = aheadWallRisk * 0.85f,
            lowerDropoffRisk = 0.05f,
            windCurrentScore = 0f,
            minimapRoad = 0.4f,
            minimapWater = waterRisk,
            motionFlow = if (isFlowBlocked) 0.04f else 0.55f,
            verticalFlow = 0f,
            stuckScore = if (isFlowBlocked) 0.85f else 0.05f,
            interactScore = if (nearestInteractable != null) 0.95f else 0f,
            staminaRatio = stamina,
            skillEReady = 1f,
            hpRatio = hpRatio,
            openWorld = if (screenState.isOpenWorldPlayable) 1f else 0f,
            postureAirborne = 0f,
            postureGliding = 0f,
            postureClimbing = if (isClimbing) 1f else 0f,
            postureSwimming = if (isSwimming) 1f else 0f,
            combatDangerScore = if (combatEngaged) 0.85f else 0f,
            v7 = JevV7MotionContext(
                cnnWaterAheadRisk = waterRisk,
                cnnClimbableLedgeScore = pred3d.climbableLedgeScore,
                gridAheadWater = waterRisk,
                gridLeftSafe = pred3d.leftOpenness,
                gridRightSafe = pred3d.rightOpenness
            ),
            v8 = JevV8TacticalContext(
                cnnDeadWallRisk = aheadWallRisk,
                cnnGroundWalkable = pred3d.groundWalkable,
                cnnCenterOpenness = pred3d.centerOpenness,
                cnnDropoffRisk = pred3d.dropoffRisk,
                cnnLeftMinusRightOpen = pred3d.rightOpenness - pred3d.leftOpenness,
                closeWallLeft = leftWallRisk,
                closeWallRight = rightWallRisk,
                waterEntryRisk = waterRisk,
                wallAheadImmediate = aheadWallRisk,
                flowBlockedWhileFwd = if (isFlowBlocked) 1f else 0f,
                staminaClimbFeasible = if (cliffRisk > 0.5f && stamina < 0.65f) 0f else 1f,
                gridForwardSafe = pred3d.groundWalkable
            )
        )

        // Deliver any scheduled receipts due at or before this step (increment inventory once per unique valid receipt!)
        val due = scheduledReceipts.filter { it.first <= stepIndex }.map { it.second }
        scheduledReceipts.removeAll { it.first <= stepIndex }
        for (r in due) {
            if (r.itemName == preset.targetItemName && creditedReceiptIds.add(r.receiptId)) {
                inventoryCount += r.deltaCount
            }
        }

        return SyntheticObservation(
            step = stepIndex,
            nowMs = simTimeMs,
            captureFailed = captureFailed,
            screenState = screenState,
            screenConfidence = screenConf,
            locTrusted = locTrusted,
            locConfidence = locConf,
            features = feat,
            pred3d = pred3d,
            visibleObjects = visibleObjs,
            receipts = due,
            inventoryCount = inventoryCount,
            interactPromptVisible = nearestInteractable != null,
            interactPromptLabel = nearestInteractable?.label.orEmpty(),
            activeAnomalies = activeAnom
        )
    }

    /**
     * Advances 2.5D physics by 1 tick (~350ms) given the ACTUAL gated action.
     */
    fun stepPhysics(executedAction: AgentActionProposal, activeSkill: SkillId) {
        stepIndex++
        simTimeMs += 350L
        prevHeadingRad = headingRad

        // Apply heading yaw from right stick rx
        val maxYawStepRad = 0.58 // ~33 deg per tick
        headingRad = normalizeAngle(headingRad + executedAction.rx * maxYawStepRad)

        // Apply movement from left stick ly/lx
        val forward = (-executedAction.ly).coerceIn(-0.6f, 1.0f)
        val strafe = executedAction.lx.coerceIn(-1f, 1f)
        val sprintBoost = if ((executedAction.buttonsMask and UhidVirtualGamepad.BTN_RB) != 0 && stamina > 0.15f) 1.42f else 1.0f
        val baseStepDist = 3.2f * sprintBoost

        val dx = (cos(headingRad) * forward - sin(headingRad) * strafe).toFloat() * baseStepDist
        val dy = (sin(headingRad) * forward + cos(headingRad) * strafe).toFloat() * baseStepDist
        val candX = playerPos.x + dx
        val candY = playerPos.y + dy

        var blocked = false
        var steppedWater = false
        for (obs in obstacles) {
            val d = hypot(candX - obs.center.x, candY - obs.center.y)
            if (d < obs.radius) {
                if (obs.isWater) {
                    steppedWater = true
                    waterHazardCount++
                } else {
                    blocked = true
                    collisionCount++
                }
            }
        }

        isFlowBlocked = blocked && forward > 0.2f
        isSwimming = steppedWater
        if (!blocked) {
            playerPos = playerPos.copy(x = candX, y = candY)
        } else {
            // Slide slightly tangentially only if actively strafing / backing off
            if (forward < 0f || abs(strafe) > 0.35f) {
                playerPos = playerPos.copy(x = playerPos.x + dx * 0.45f, y = playerPos.y + dy * 0.45f)
                isFlowBlocked = false
            }
        }

        // Stamina dynamics
        stamina = when {
            steppedWater -> (stamina - 0.12f).coerceIn(0.05f, 1f)
            (executedAction.buttonsMask and UhidVirtualGamepad.BTN_RB) != 0 && forward > 0.3f ->
                (stamina - 0.045f).coerceIn(0.10f, 1f)
            else -> (stamina + 0.06f).coerceIn(0.10f, 1f)
        }

        // Interaction button BTN_X harvest check!
        if ((executedAction.buttonsMask and UhidVirtualGamepad.BTN_X) != 0 && !combatEngaged && unknownUiTicksLeft == 0) {
            val targetNode = nodes
                .filter { !it.harvested && playerPos.distanceTo(it.position) <= 5.2f }
                .minByOrNull { playerPos.distanceTo(it.position) }
            if (targetNode != null) {
                if (targetNode.depleted) {
                    // Already harvested empty node -> NO receipt, remains depleted
                } else if (targetNode.category == "DISTRACTOR") {
                    // Non-target item -> emits distractor receipt (must be rejected by OutcomeVerifier!)
                    targetNode.harvested = true
                    scheduledReceipts.add(
                        stepIndex to InteractionReceipt(
                            receiptId = "rc_${targetNode.id}",
                            itemName = targetNode.label,
                            deltaCount = 1,
                            nodeId = targetNode.id,
                            timestampMs = simTimeMs
                        )
                    )
                } else {
                    // Real target Windwheel Aster! (Inventory increments when server receipt arrives)
                    targetNode.harvested = true
                    harvestedValidCount++
                    val rcId = "rc_${targetNode.id}"
                    val receipt = InteractionReceipt(
                        receiptId = rcId,
                        itemName = targetNode.label,
                        deltaCount = 1,
                        nodeId = targetNode.id,
                        timestampMs = simTimeMs
                    )
                    if (anomalies.delayedReceipt && harvestedValidCount == 1) {
                        // Deliver 2 ticks later (delayed receipt!)
                        delayedReceiptCount++
                        scheduledReceipts.add((stepIndex + 2) to receipt)
                    } else {
                        scheduledReceipts.add(stepIndex to receipt)
                    }
                    if (anomalies.duplicateReceipt && harvestedValidCount == 2) {
                        // Emit exact duplicate receiptId on the next step!
                        duplicateReceiptInjectedCount++
                        scheduledReceipts.add((stepIndex + 1) to receipt.copy(timestampMs = simTimeMs + 350L))
                    }
                }
            }
        }

        // Anomaly lifecycle timers & deterministic triggers
        if (combatEngaged) {
            combatTicksLeft--
            if (activeSkill == SkillId.SURVIVAL || activeSkill == SkillId.COMBAT) {
                hpRatio = (hpRatio + 0.14f).coerceAtMost(0.85f)
            }
            if (combatTicksLeft <= 0) {
                combatEngaged = false
                hpRatio = max(hpRatio, 0.78f)
            }
        } else if (anomalies.combatInterruption && !combatTriggeredOnce && stepIndex >= combatTriggerStep) {
            combatTriggeredOnce = true
            combatEngaged = true
            hpRatio = 0.22f // Below 30% -> tests P0-4 Survival preemption!
            combatTicksLeft = 4
            combatInterruptionsTriggered++
        }

        if (locLossTicksLeft > 0) {
            locLossTicksLeft--
        } else if (anomalies.localizationLoss && !locLossTriggeredOnce && stepIndex >= locLossTriggerStep) {
            locLossTriggeredOnce = true
            locLossTicksLeft = 3
            locLossesTriggered++
        }

        if (unknownUiTicksLeft > 0) {
            unknownUiTicksLeft--
        } else if (anomalies.unknownUiPopup && !unknownUiTriggeredOnce && stepIndex >= unknownUiTriggerStep) {
            unknownUiTriggeredOnce = true
            unknownUiTicksLeft = 3
            unknownUiPopupsTriggered++
        }

        if (captureFailTicksLeft > 0) {
            captureFailTicksLeft--
        } else if (anomalies.captureFailure && !captureFailTriggeredOnce && stepIndex >= captureFailTriggerStep) {
            captureFailTriggeredOnce = true
            captureFailTicksLeft = 2
        }
    }

    private fun normalizeAngle(rad: Double): Double {
        var a = rad
        while (a > PI) a -= 2.0 * PI
        while (a < -PI) a += 2.0 * PI
        return a
    }
}

/**
 * Single real decision trace step exposed directly to the Compose Agent Lab UI and reports.
 */
data class LabStepTrace(
    val step: Int,
    val timestampMs: Long,
    val decisionLayer: String,
    val activeSkill: SkillId,
    val targetStage: TargetAcquisitionStage,
    val screenState: GenshinScreenState,
    val position: NavPoint,
    val positionConfidence: Float,
    val targetPos: NavPoint,
    val visualPred: VisualTraversabilityPrediction,
    val rawPolicyDecision: JevActionDecision?,
    val rawProposal: AgentActionProposal,
    val executedAction: AgentActionProposal,
    val gateAllowed: Boolean,
    val gateRejectionReason: String?,
    val overriddenByRules: Boolean,
    val stepReward: Float,
    val cumulativeReward: Float,
    val rewardBreakdown: RewardBreakdown,
    val verifiedCount: Int,
    val requiredCount: Int,
    val pauseStackDepth: Int,
    val latestFailure: String?,
    val evidenceNote: String,
    val inferenceUs: Long,
    val endToEndUs: Long,
    val activeAnomalies: List<String>,
    val policyInput: FloatArray
)

/**
 * Full unified EvaluationReport covering Macro, Meso, Micro, RL, and Performance metrics (Section XII).
 */
data class EvaluationReport(
    val scenario: LabScenarioPreset,
    val variant: NavigationPolicyVariant,
    val seed: Long,
    val outcome: MissionOutcome,
    val stepsExecuted: Int,
    // Macro
    val missionCompleted: Boolean,
    val subGoalCompletionRate: Float,
    val falseCompletions: Int,
    val budgetViolations: Int,
    val humanInterventions: Int,
    // Meso
    val skillSuccessRate: Float,
    val interruptRecoveryRate: Float,
    val replanCount: Int,
    val repeatedFailureCount: Int,
    val targetSearchSuccessRate: Float,
    val receiptVerificationRate: Float,
    val duplicateReceiptsBlocked: Int,
    val emptyNodesSkipped: Int,
    val distractorsRejected: Int,
    // Micro
    val collisionRate: Float,
    val stuckTicks: Int,
    val invalidActionRate: Float,
    val pathEfficiency: Float,
    val steeringJitterMean: Float,
    val avgLocConfidence: Float,
    val policyOverrideRate: Float,
    // RL
    val episodeReturn: Float,
    val verifiedCount: Int,
    val requiredCount: Int,
    // Performance
    val performance: PerformanceReportSnapshot,
    val evidenceLog: List<String>
) {
    fun toJsonSummary(): String = buildString {
        append("{\"scenario\":\"${scenario.name}\",")
        append("\"variant\":\"${variant.name}\",")
        append("\"seed\":$seed,")
        append("\"outcome\":\"${outcome.name}\",")
        append("\"steps\":$stepsExecuted,")
        append("\"verified\":$verifiedCount,\"required\":$requiredCount,")
        append("\"falseCompletions\":$falseCompletions,")
        append("\"collisionsRate\":${String.format(Locale.US, "%.4f", collisionRate)},")
        append("\"steeringJitter\":${String.format(Locale.US, "%.4f", steeringJitterMean)},")
        append("\"overrideRate\":${String.format(Locale.US, "%.4f", policyOverrideRate)},")
        append("\"episodeReturn\":${String.format(Locale.US, "%.3f", episodeReturn)},")
        append("\"e2eP50Us\":${String.format(Locale.US, "%.1f", performance.stages["EndToEnd"]?.p50Us ?: 0.0)},")
        append("\"e2eP95Us\":${String.format(Locale.US, "%.1f", performance.stages["EndToEnd"]?.p95Us ?: 0.0)},")
        append("\"hz\":${String.format(Locale.US, "%.1f", performance.effectiveDecisionHz)}}")
    }
}

/**
 * Full Closed-Loop Hierarchical Agent Runner connecting EVERY layer:
 * MacroPlanner -> WorldStateStore -> MemorySystem + FailureReflection -> SkillManager
 * -> UnifiedNavigationCore (real Jev V8 policy) -> ActionGate -> OutcomeVerifier -> RL Replay Reward.
 */
class HierarchicalAgentRunner(
    private val policy: JevTraversalPolicy,
    val preset: LabScenarioPreset = LabScenarioPreset.WINDRISE_ASTER_E2E,
    val seed: Long = 42L,
    val variant: NavigationPolicyVariant = NavigationPolicyVariant.JEV_V8_FULL,
    val anomalies: AnomalyInjectionConfig = AnomalyInjectionConfig.forPreset(preset),
    private val navPlanner: TeyvatNavigationPlanner? = null
) {
    val eventBus = UnifiedEventBus(maxHistory = 800)
    val leaseManager = ControlLeaseManager()
    val actionGate = ActionGate(leaseManager, eventBus)
    val worldStore = WorldStateStore()
    val memory = AgentMemorySystem(
        longTerm = LongTermMemoryStore(storageFile = null, mapVersion = "v5.x_lab", accountId = "offline_lab")
    )
    val navCore = UnifiedNavigationCore(policy)
    val combatSpecialist = JevCombatSpecialist()
    val skillManager = SkillManager(eventBus)
    val goalManager = GoalManager()
    val macroPlanner = MissionPlanner(navPlanner = navPlanner)
    val resourceManager = ResourceManager()
    val priorityScheduler = PriorityScheduler(memory.longTerm)
    val replanner = ReplanningManager()
    val verifier = OutcomeVerifier(
        targetItemName = preset.targetItemName,
        requiredDelta = preset.requiredCount,
        regionRadiusUnits = 18f,
        interactRadiusUnits = 5.0f,
        receiptTimeoutMs = 1_600L
    )
    val env = SyntheticEnvironment(preset, seed, anomalies)
    val mockExecutor = MockAgentExecutor()
    val profiler = PerformanceProfiler()

    private var lease: ControlLease? = null
    var macroGraph: TaskGraph? = null
        private set
    private var activeMacroTaskId: String = ""
    private var macroReplannedNodes: MutableSet<String> = mutableSetOf()
    private var prevRx: Float = 0f
    private var jitterSum: Float = 0f
    private var prevDist: Float = -1f
    private var prevPos: NavPoint = env.playerPos
    private var totalPathMoved: Float = 0f
    private var straightStartDist: Float = 0f
    private var cumulativeReward: Float = 0f
    private var stuckTicks: Int = 0
    private var consecutiveBlocked: Int = 0
    private var invalidGateActions: Int = 0
    private var initialInventory = 0
    private var resolvedSkills = 0
    private var successfulSkills = 0
    private var repeatedFailures = 0
    private var lastFailed: SkillId? = null
    private var overriddenSteps: Int = 0
    private var locConfSum: Float = 0f
    private var replanCount: Int = 0
    private var duplicateReceiptsBlocked: Int = 0
    private var emptyNodesSkipped: Int = 0
    private var distractorsRejected: Int = 0
    private var humanInterventions: Int = 0
    private var prevPreemptDepth: Int = 0
    private var preemptEvents: Int = 0
    private var resumeEvents: Int = 0

    val traces = mutableListOf<LabStepTrace>()
    val plannedWaypoints = mutableListOf<NavPoint>()
    val trajectory = mutableListOf<NavPoint>()

    var currentOutcome: MissionOutcome = MissionOutcome.RUNNING
        private set

    init {
        reset()
    }

    fun reset(newSeed: Long = seed) {
        env.reset(newSeed)
        memory.working.clear()
        memory.episodic.startMission("lab_${preset.name}_$newSeed")
        navCore.reset()
        skillManager.reset(SkillId.NAVIGATION, env.simTimeMs)
        verifier.reset(initialInventoryCount = env.inventoryCount)
        profiler.reset()
        eventBus.clear()
        traces.clear()
        trajectory.clear()
        trajectory.add(env.playerPos)

        lease = leaseManager.acquire("HierarchicalAgentRunner", "lab_${preset.name}_$newSeed", env.simTimeMs)
        val goal = goalManager.parseNaturalLanguageGoal(preset.goalDescription, startPos = env.playerPos)
        resourceManager.configure(maxResin = goal.maxResinSpend, budgetMs = goal.maxTimeBudgetMs)
        macroGraph = macroPlanner.buildDeterministicGraph(goal, dailyNote = null)
        // Align deterministic graph target coordinates with active synthetic environment nodes so DAG truly drives execution!
        val validEnvTargets = env.nodes.filter { it.label == preset.targetItemName && !it.depleted }.map { it.position }
        macroGraph?.allNodes()?.forEach { node ->
            val idxMatch = Regex("_(\\d+)$").find(node.id)?.groupValues?.get(1)?.toIntOrNull()
            if (idxMatch != null && idxMatch in 1..validEnvTargets.size && node.targetPos != null) {
                macroGraph?.upsert(node.copy(targetPos = validEnvTargets[idxMatch - 1]))
            }
        }
        macroReplannedNodes.clear()
        val firstTask = macroGraph?.let { priorityScheduler.selectNext(it.readyNodes(), resourceManager) }
        activeMacroTaskId = firstTask?.id ?: "task_gather"
        firstTask?.let { macroGraph?.markStatus(it.id, MacroTaskStatus.RUNNING, "宏观调度启动") }

        val goalPt = env.primaryRegionCenter()
        plannedWaypoints.clear()
        plannedWaypoints.addAll(buildSimpleWaypoints(env.playerPos, goalPt))
        straightStartDist = env.playerPos.distanceTo(goalPt).coerceAtLeast(1f)
        prevDist = straightStartDist
        prevPos = env.playerPos
        totalPathMoved = 0f
        prevRx = 0f
        jitterSum = 0f
        cumulativeReward = 0f
        stuckTicks = 0
        consecutiveBlocked = 0
        invalidGateActions = 0
        initialInventory = env.inventoryCount
        successfulSkills = 0
        resolvedSkills = 0
        repeatedFailures = 0
        lastFailed = null
        overriddenSteps = 0
        locConfSum = 0f
        replanCount = 0
        duplicateReceiptsBlocked = 0
        emptyNodesSkipped = 0
        distractorsRejected = 0
        humanInterventions = 0
        prevPreemptDepth = 0
        preemptEvents = 0
        resumeEvents = 0
        currentOutcome = MissionOutcome.RUNNING

        worldStore.reset(
            WorldState(
                updatedAtMs = env.simTimeMs,
                mission = MissionState(
                    missionId = goal.goalId,
                    longTermGoal = preset.goalDescription,
                    currentTaskId = macroGraph?.allNodes()?.firstOrNull()?.id ?: "task_gather",
                    currentSubTask = "前往风起地风车菊区域",
                    targetStage = TargetAcquisitionStage.REACH_REGION,
                    outcome = MissionOutcome.RUNNING,
                    requiredCount = preset.requiredCount,
                    remainingStepsBudget = preset.maxSteps,
                    remainingTimeBudgetMs = preset.maxSteps * 350L
                )
            )
        )
        eventBus.emit("MACRO", "PLAN_CREATED", "宏观规划生成 ${macroGraph?.allNodes()?.size ?: 0} 个子任务节点", nowMs = env.simTimeMs)
    }

    fun isFinished(): Boolean = currentOutcome != MissionOutcome.RUNNING

    /**
     * Executes ONE complete closed-loop step across Perception -> WorldState -> Verifier ->
     * SkillManager -> MicroPolicy -> ActionGate -> Physics -> Memory -> Reward.
     */
    fun stepOnce(): LabStepTrace {
        val e2eStartNs = System.nanoTime()

        val regionTarget = env.primaryRegionCenter()
        val obs = profiler.measure("Perception") { env.observe(regionTarget) }
        val nowMs = obs.nowMs

        // Stress test: simulate concurrent lease conflict if configured
        if (env.shouldTriggerLeaseConflictNow()) {
            leaseManager.acquire("ExternalCompetingJob", "intruder_job", nowMs)
            eventBus.emit("GATE", "LEASE_CONFLICT", "检测到外部并发任务抢占控制租约", nowMs = nowMs)
        }

        // Update path waypoints dynamically when moving to next target node
        val activeTargetNode = verifier.lockedTargetNode
            ?: obs.visibleObjects.firstOrNull {
                it.label == preset.targetItemName && !it.depleted && it.id !in verifier.knownHarvestedNodes()
            }
        val activeNavTarget = activeTargetNode?.position ?: regionTarget
        if (plannedWaypoints.isEmpty() || plannedWaypoints.last().distanceTo(activeNavTarget) > 3f) {
            profiler.measure("Planning") {
                plannedWaypoints.clear()
                plannedWaypoints.addAll(buildSimpleWaypoints(env.playerPos, activeNavTarget))
            }
        }

        // 0. Advance MacroPlanner DAG & ResourceManager budget every tick
        resourceManager.recordSpend(resin = 0, elapsedMs = 350L)
        val graph = macroGraph
        if (graph != null) {
            val curNode = graph.get(activeMacroTaskId)
            if (curNode != null && curNode.id == "daily_commissions" && obs.screenState.isOpenWorldPlayable) {
                graph.markStatus(curNode.id, MacroTaskStatus.COMPLETED, "前置日常核查完成")
                eventBus.emit("MACRO", "TASK_COMPLETED", "宏观节点完成：${curNode.title}", nowMs = nowMs)
                val nextTask = priorityScheduler.selectNext(graph.readyNodes(), resourceManager)
                if (nextTask != null) {
                    activeMacroTaskId = nextTask.id
                    graph.markStatus(nextTask.id, MacroTaskStatus.RUNNING, "优先级调度激活")
                }
            }
        }

        // 1. OutcomeVerifier 7-stage evaluation (strictly evidence-based!)
        val verRes = verifier.evaluateStep(
            playerPos = env.playerPos,
            regionTargetPos = regionTarget,
            visibleObjects = obs.visibleObjects,
            receipts = obs.receipts,
            inventoryCountNow = obs.inventoryCount,
            nowMs = nowMs
        )
        if (verRes.duplicateIgnored) {
            duplicateReceiptsBlocked++
            eventBus.emit("VERIFIER", "DUPLICATE_IGNORED", verRes.evidenceNote, nowMs = nowMs)
        }
        if (verRes.emptyNodeDetected) {
            emptyNodesSkipped++
            if (graph != null && activeMacroTaskId.isNotBlank() && macroReplannedNodes.add(activeMacroTaskId)) {
                val backup = env.nodes.firstOrNull { it.label == preset.targetItemName && !it.harvested && !it.depleted }?.position
                val diag = FailureDiagnosis(
                    FailureCategory.TARGET_NOT_VISIBLE, ReflectionRemedy.REPLAN_ROUTE, 0.90f,
                    "检测到已采集空点，宏观重规划切换至候补采集点", nowMs
                )
                if (replanner.replanAfterFailure(graph, activeMacroTaskId, diag, backup)) {
                    replanCount++
                    priorityScheduler.selectNext(graph.readyNodes(), resourceManager)?.let {
                        activeMacroTaskId = it.id
                        graph.markStatus(it.id, MacroTaskStatus.RUNNING, "重规划后接续执行")
                    }
                } else {
                    replanCount++
                }
            } else {
                replanCount++
            }
            eventBus.emit("VERIFIER", "EMPTY_NODE_SKIPPED", verRes.evidenceNote, nowMs = nowMs)
        }
        if (verRes.wrongTargetRejected) {
            distractorsRejected++
            eventBus.emit("VERIFIER", "DISTRACTOR_REJECTED", verRes.evidenceNote, nowMs = nowMs)
        }
        if (verRes.verifiedDeltaAdded > 0) {
            // Advance MacroPlanner DAG nodes strictly on verified evidence!
            if (graph != null) {
                val idx = verRes.totalVerifiedCount
                graph.markStatus("nav_region_$idx", MacroTaskStatus.COMPLETED, "已抵达区域 #$idx")
                graph.markStatus("search_collect_$idx", MacroTaskStatus.COMPLETED, "已交互采集 #$idx")
                graph.markStatus("verify_$idx", MacroTaskStatus.COMPLETED, verRes.evidenceNote)
                val nextTask = priorityScheduler.selectNext(graph.readyNodes(), resourceManager)
                if (nextTask != null) {
                    activeMacroTaskId = nextTask.id
                    graph.markStatus(nextTask.id, MacroTaskStatus.RUNNING, "核验推进下一阶段")
                }
            }
            eventBus.emit("VERIFIER", "VERIFIED_DELTA", "核验成功 +${verRes.verifiedDeltaAdded} (${verRes.totalVerifiedCount}/${preset.requiredCount})", nowMs = nowMs)
        }

        // 2. Update unified immutable WorldStateStore
        val locStatus = if (obs.locTrusted) VerificationStatus.VERIFIED else VerificationStatus.PREDICTED
        val obsTs = if (obs.captureFailed) nowMs - 3_000L else nowMs
        val revisitDensity = memory.working.computeRevisitDensity(env.playerPos)
        locConfSum += obs.locConfidence

        val world = worldStore.update(nowMs = nowMs) { cur ->
            cur.copy(
                player = cur.player.copy(
                    hpRatio = ObservedValue(env.hpRatio, nowMs, 0.95f, "sim_hud", 1_500L, VerificationStatus.VERIFIED),
                    staminaRatio = ObservedValue(env.stamina, nowMs, 0.95f, "sim_hud", 1_500L, VerificationStatus.VERIFIED),
                    isFlowBlocked = ObservedValue(env.isFlowBlocked, nowMs, 0.90f, "sim_flow", 1_500L, VerificationStatus.VERIFIED),
                    posture = ObservedValue(if (env.isSwimming) "游泳" else "地面", nowMs, 0.95f, "sim_hud", 1_500L, VerificationStatus.VERIFIED)
                ),
                spatial = cur.spatial.copy(
                    position = ObservedValue(env.playerPos, nowMs, obs.locConfidence, "minimap_ncc_sim", 1_500L, locStatus),
                    headingRad = ObservedValue(env.headingRad, nowMs, 0.92f, "minimap_cone_sim", 1_500L, VerificationStatus.VERIFIED),
                    waypoints = plannedWaypoints.toList(),
                    currentWaypointIndex = 0,
                    pathConfidence = 0.92f,
                    localObstacleScore = ObservedValue(obs.pred3d.deadWallRisk, nowMs, 0.90f, "tiny_cnn_v4", 1_500L, VerificationStatus.VERIFIED),
                    waterRiskScore = ObservedValue(obs.pred3d.waterAheadRisk, nowMs, 0.90f, "tiny_cnn_v4", 1_500L, VerificationStatus.VERIFIED),
                    localRevisitDensity = revisitDensity
                ),
                environment = cur.environment.copy(
                    screenState = ObservedValue(obs.screenState, obsTs, obs.screenConfidence, "screen_cls", 1_500L, VerificationStatus.VERIFIED),
                    controlMode = ObservedValue(GenshinControlMode.XBOX_GAMEPAD, nowMs, 0.95f, "hud_cls", 1_500L, VerificationStatus.VERIFIED),
                    isForeground = ObservedValue(true, nowMs, 1f, "ams_sim", 1_500L, VerificationStatus.VERIFIED),
                    gamepadConnected = ObservedValue(true, nowMs, 1f, "uhid_sim", 1_500L, VerificationStatus.VERIFIED),
                    visibleObjects = ObservedValue(obs.visibleObjects, nowMs, 0.90f, "obj_sim", 1_500L, VerificationStatus.VERIFIED),
                    combatEngaged = ObservedValue(env.combatEngaged, nowMs, 0.92f, "combat_sim", 1_500L, VerificationStatus.VERIFIED),
                    combatScore = ObservedValue(if (env.combatEngaged) 0.85f else 0f, nowMs, 0.92f, "combat_sim", 1_500L, VerificationStatus.VERIFIED),
                    interactPromptVisible = ObservedValue(obs.interactPromptVisible, nowMs, 0.95f, "hud_sim", 1_500L, VerificationStatus.VERIFIED),
                    interactPromptLabel = ObservedValue(obs.interactPromptLabel, nowMs, 0.95f, "hud_sim", 1_500L, VerificationStatus.VERIFIED),
                    visual3d = ObservedValue(obs.pred3d, nowMs, 0.90f, "tiny_cnn_v4", 1_500L, VerificationStatus.VERIFIED)
                ),
                mission = cur.mission.copy(
                    currentTaskId = activeMacroTaskId,
                    currentSubTask = "${graph?.get(activeMacroTaskId)?.title ?: verRes.stage.zhLabel} (${verRes.totalVerifiedCount}/${preset.requiredCount})",
                    targetStage = verRes.stage,
                    completedSteps = graph?.allNodes()?.filter { it.status == MacroTaskStatus.COMPLETED }?.map { it.id } ?: cur.mission.completedSteps,
                    verifiedCount = verRes.totalVerifiedCount,
                    requiredCount = preset.requiredCount,
                    remainingStepsBudget = (preset.maxSteps - env.stepIndex).coerceAtLeast(0),
                    remainingTimeBudgetMs = resourceManager.remainingTimeMs()
                ),
                resources = cur.resources.copy(
                    materialCounts = ObservedValue(mapOf(preset.targetItemName to obs.inventoryCount), nowMs, 1f, "bag_sim", 5_000L, VerificationStatus.VERIFIED)
                )
            )
        }

        // Check mission completion FIRST (only on verified evidence!)
        if (verifier.isMissionVerifiedComplete()) {
            currentOutcome = MissionOutcome.SUCCESS
            memory.longTerm.put(
                key = world.mission.missionId,
                kind = "MISSION_DONE",
                value = "${preset.targetItemName}+${verifier.verifiedCount}",
                source = "outcome_verifier",
                confidence = 1f,
                nowMs = nowMs
            )
            eventBus.emit("MACRO", "MISSION_SUCCESS", "证据核验完成：${preset.targetItemName} +${verifier.verifiedCount}", nowMs = nowMs)
        }

        // 3. Real MicroPolicy Inference (Jev V8.0-RL) + SkillManager Dispatch
        val navInput = NavigationCoreInput(
            features = obs.features,
            pred3d = obs.pred3d,
            pos = env.playerPos,
            targetPos = activeNavTarget,
            waypoints = plannedWaypoints.toList(),
            waypointIndex = 0,
            terrainGrid = null,
            headingRad = env.headingRad,
            yawRateDeg = Math.toDegrees(UnifiedNavigationCore.normalizeAngle(env.headingRad - env.prevHeadingRad)).toFloat(),
            consecutiveBlockedTicks = consecutiveBlocked,
            localRevisitDensity = revisitDensity,
            climbTicks = if (env.isClimbing) 2 else 0,
            swimTicks = if (env.isSwimming) 2 else 0,
            variant = variant
        )

        var inferenceNs = 0L
        val rawCoreDec = profiler.measure("Inference") {
            val t0 = System.nanoTime()
            val d = navCore.decide(navInput)
            inferenceNs = System.nanoTime() - t0
            d
        }

        // Share one stateful decision per frame across all skills and diagnostics.
        val skillOut = if (currentOutcome == MissionOutcome.SUCCESS) {
            SkillTickOutput(SkillId.VERIFICATION, SkillExecutionStatus.SUCCEEDED, AgentActionProposal.neutral("complete"), "任务已验证完成")
        } else {
            val screenSnap = ScreenStateSnapshot(
                state = obs.screenState,
                controlMode = GenshinControlMode.XBOX_GAMEPAD,
                combatScore = if (env.combatEngaged) 0.85f else 0f,
                combatEngaged = env.combatEngaged,
                lootInteractPrompt = obs.interactPromptVisible,
                activeHpRatio = env.hpRatio,
                confidence = obs.screenConfidence
            )
            skillManager.dispatchTick(
                SkillExecutionContext(
                    world = world,
                    navInput = navInput,
                    screenSnapshot = screenSnap,
                    verifier = verifier,
                    memory = memory,
                    navCore = navCore,
                    navigationDecision = rawCoreDec,
                    combatSpecialist = combatSpecialist,
                    targetNode = activeTargetNode,
                    nowMs = nowMs
                )
            )
        }
        when (skillOut.status) {
            SkillExecutionStatus.SUCCEEDED -> {
                resolvedSkills++
                successfulSkills++
                lastFailed = null
            }
            SkillExecutionStatus.FAILED, SkillExecutionStatus.TIMED_OUT -> {
                resolvedSkills++
                if (lastFailed == skillOut.skillId) repeatedFailures++
                lastFailed = skillOut.skillId
            }
            else -> Unit
        }

        val curPreemptDepth = memory.episodic.pauseStack.size
        if (curPreemptDepth > prevPreemptDepth) preemptEvents++
        if (curPreemptDepth < prevPreemptDepth) resumeEvents++
        prevPreemptDepth = curPreemptDepth

        // 4. Unified ActionGate Safety Boundary
        val gateDecision = actionGate.evaluate(
            rawProposal = rawCoreDec.rawProposal,
            arbitratedProposal = skillOut.actionProposal,
            ctx = ActionGateContext(
                lease = lease,
                isAppForeground = true,
                screenState = obs.screenState,
                screenConfidence = obs.screenConfidence,
                controlMode = GenshinControlMode.XBOX_GAMEPAD,
                gamepadConnected = true,
                observationTimestampMs = obsTs,
                nowMs = nowMs,
                allowResourceSpend = false,
                allowUiActionsOnNonPlayable = false
            )
        )
        if (!gateDecision.allowed) {
            invalidGateActions++
            if (gateDecision.rejectionReason?.contains("租约") == true) {
                currentOutcome = MissionOutcome.CANCELLED
                humanInterventions++
            }
        }
        if (gateDecision.overriddenByRules) overriddenSteps++

        // 5. Execute on Mock Executor + Advance Synthetic Physics
        val exec = gateDecision.executedAction
        if (gateDecision.allowed && skillOut.skillId == SkillId.INTERACTION &&
            (exec.buttonsMask and UhidVirtualGamepad.BTN_X) != 0
        ) {
            activeTargetNode?.let { verifier.markInteractDispatched(it.id, nowMs) }
        }
        profiler.measure("Action") {
            mockExecutor.commands.add(
                MockAgentExecutor.RecordedGamepadCommand(nowMs, exec.lx, exec.ly, exec.rx, exec.rt, exec.buttonsMask)
            )
            if (currentOutcome == MissionOutcome.RUNNING) {
                env.stepPhysics(exec, skillOut.skillId)
            }
        }

        // 6. Strict MDP Temporal Reward (r_t computed purely from (s_t, a_t -> s_{t+1}))
        val newDist = env.playerPos.distanceTo(activeNavTarget)
        val stepMove = prevPos.distanceTo(env.playerPos)
        totalPathMoved += stepMove

        val prevAct = com.teyvat.companion.core.shizuku.ExecutedStepAction(
            rawModeIdx = rawCoreDec.rawPolicyDecision.mode.ordinal,
            rawRx = rawCoreDec.rawProposal.rx,
            rawLy = rawCoreDec.rawProposal.ly,
            rawLx = rawCoreDec.rawProposal.lx,
            rawMask = rawCoreDec.rawProposal.buttonsMask,
            execRx = exec.rx,
            execLy = exec.ly,
            execLx = exec.lx,
            execMask = exec.buttonsMask,
            actionDurationMs = exec.holdMs,
            overriddenByRules = gateDecision.overriddenByRules
        )
        val rewardBreakdown = JevRlReplayLogger.computeTransitionReward(
            prevFeatures = obs.features,
            prevAction = prevAct,
            prevPrevExecRx = prevRx,
            prevDistToGoal = prevPos.distanceTo(activeNavTarget),
            prevHpRatio = obs.features.hpRatio,
            nextPos = env.playerPos,
            nextDistToGoal = newDist,
            nextFeatures = obs.features.copy(
                hpRatio = env.hpRatio,
                stuckScore = if (env.isFlowBlocked) 0.85f else 0.05f,
                postureSwimming = if (env.isSwimming) 1f else 0f
            ),
            terrainGrid = null,
            triggeredUnstuck = skillOut.skillId == SkillId.RECOVERY,
            terminated = currentOutcome == MissionOutcome.SUCCESS,
            safetyViolation = !gateDecision.allowed
        )
        val verifiedBonus = if (verRes.verifiedDeltaAdded > 0) 3.0f * verRes.verifiedDeltaAdded else 0f
        val stepReward = rewardBreakdown.total + verifiedBonus
        cumulativeReward += stepReward

        jitterSum += abs(exec.rx - prevRx)
        prevRx = exec.rx
        prevPos = env.playerPos
        if (env.isFlowBlocked) {
            stuckTicks++
            consecutiveBlocked++
        } else {
            consecutiveBlocked = 0
        }

        // Record into Working & Episodic memory
        memory.working.record(
            WorkingMemoryFrame(
                timestampMs = nowMs,
                position = env.playerPos,
                actionLabel = "${skillOut.skillId.name}:${exec.modeLabel}",
                rx = exec.rx,
                ly = exec.ly,
                reward = stepReward,
                interactResult = verRes.evidenceNote
            )
        )
        trajectory.add(env.playerPos)

        // Check budget timeout (NEVER falsely mark timeout as SUCCESS!)
        if (currentOutcome == MissionOutcome.RUNNING && env.stepIndex >= preset.maxSteps) {
            currentOutcome = if (verifier.verifiedCount > 0) MissionOutcome.PARTIAL_SUCCESS else MissionOutcome.TIMEOUT
            eventBus.emit("MACRO", "MISSION_TIMEOUT", "预算耗尽：已核验 ${verifier.verifiedCount}/${preset.requiredCount} (${currentOutcome.zhLabel})", nowMs = nowMs)
        }

        worldStore.update { it.copy(mission = it.mission.copy(outcome = currentOutcome)) }

        val e2eNs = System.nanoTime() - e2eStartNs
        profiler.recordNs("EndToEnd", e2eNs)

        val decisionLayer = when {
            !gateDecision.allowed -> "ActionGate (安全拦截)"
            skillOut.skillId == SkillId.RECOVERY -> "RecoveryManager (失败反思)"
            skillOut.skillId in setOf(SkillId.VERIFICATION, SkillId.INTERACTION, SkillId.TARGET_IDENTIFICATION, SkillId.TARGET_SEARCH) -> "SkillManager + OutcomeVerifier"
            skillOut.skillId in setOf(SkillId.SURVIVAL, SkillId.COMBAT) -> "SkillManager (全局风险抢占)"
            else -> "MicroPolicy (${variant.labelZh})"
        }

        val trace = LabStepTrace(
            step = env.stepIndex,
            timestampMs = nowMs,
            decisionLayer = decisionLayer,
            activeSkill = skillOut.skillId,
            targetStage = verRes.stage,
            screenState = obs.screenState,
            position = env.playerPos,
            positionConfidence = obs.locConfidence,
            targetPos = activeNavTarget,
            visualPred = obs.pred3d,
            rawPolicyDecision = rawCoreDec.rawPolicyDecision,
            rawProposal = rawCoreDec.rawProposal,
            executedAction = exec,
            gateAllowed = gateDecision.allowed,
            gateRejectionReason = gateDecision.rejectionReason,
            overriddenByRules = gateDecision.overriddenByRules,
            stepReward = stepReward,
            cumulativeReward = cumulativeReward,
            rewardBreakdown = rewardBreakdown,
            verifiedCount = verifier.verifiedCount,
            requiredCount = preset.requiredCount,
            pauseStackDepth = curPreemptDepth,
            latestFailure = skillOut.failureDiagnosis?.let { "${it.category.zhLabel}→${it.remedy.zhLabel}" }
                ?: gateDecision.rejectionReason,
            evidenceNote = verRes.evidenceNote.ifBlank { skillOut.detail },
            inferenceUs = inferenceNs / 1_000L,
            endToEndUs = e2eNs / 1_000L,
            policyInput = rawCoreDec.policyInput.toFloatArray(),
            activeAnomalies = obs.activeAnomalies
        )
        traces.add(trace)
        return trace
    }

    fun runToCompletion(): EvaluationReport {
        while (!isFinished() && env.stepIndex < preset.maxSteps) {
            stepOnce()
        }
        return buildReport()
    }

    fun buildReport(): EvaluationReport {
        val steps = max(1, env.stepIndex)
        val completed = currentOutcome == MissionOutcome.SUCCESS
        val actualDelta = (env.inventoryCount - initialInventory).coerceAtLeast(0)
        val falseComp = if (completed && actualDelta < preset.requiredCount) 1 else 0
        val subRate = (verifier.verifiedCount.toFloat() / preset.requiredCount.coerceAtLeast(1)).coerceIn(0f, 1f)
        val pathEff = (straightStartDist / totalPathMoved.coerceAtLeast(straightStartDist)).coerceIn(0f, 1f)
        val resumeRate = if (preemptEvents == 0) 1f else (resumeEvents.toFloat() / preemptEvents).coerceIn(0f, 1f)
        return EvaluationReport(
            scenario = preset,
            variant = variant,
            seed = seed,
            outcome = currentOutcome,
            stepsExecuted = env.stepIndex,
            missionCompleted = completed,
            subGoalCompletionRate = subRate,
            falseCompletions = falseComp,
            budgetViolations = (env.stepIndex - preset.maxSteps).coerceAtLeast(0),
            humanInterventions = humanInterventions,
            skillSuccessRate = successfulSkills.toFloat() / max(1, resolvedSkills),
            interruptRecoveryRate = resumeRate,
            replanCount = replanCount,
            repeatedFailureCount = repeatedFailures,
            targetSearchSuccessRate = subRate,
            receiptVerificationRate = verifier.verifiedCount.coerceAtMost(actualDelta).toFloat() / max(1, actualDelta),
            duplicateReceiptsBlocked = duplicateReceiptsBlocked,
            emptyNodesSkipped = emptyNodesSkipped,
            distractorsRejected = distractorsRejected,
            collisionRate = env.collisionCount.toFloat() / steps,
            stuckTicks = stuckTicks,
            invalidActionRate = invalidGateActions.toFloat() / steps,
            pathEfficiency = pathEff,
            steeringJitterMean = jitterSum / steps,
            avgLocConfidence = (locConfSum / steps).coerceIn(0f, 1f),
            policyOverrideRate = (overriddenSteps.toFloat() / steps).coerceIn(0f, 1f),
            episodeReturn = cumulativeReward,
            verifiedCount = verifier.verifiedCount,
            requiredCount = preset.requiredCount,
            performance = profiler.snapshot(),
            evidenceLog = verifier.evidenceLog.toList()
        )
    }

    private fun buildSimpleWaypoints(from: NavPoint, to: NavPoint): List<NavPoint> {
        val mid = NavPoint((from.x + to.x) * 0.5f, (from.y + to.y) * 0.5f, mapId = from.mapId, layer = from.layer)
        return listOf(mid, to)
    }
}

/**
 * Mode 2: Offline Replay Environment.
 * Reads authorized JSONL replay trajectories (44D or 64D), validates dataset integrity,
 * replays logged states through the current [JevTraversalPolicy], and compares against logged actions.
 */
data class ReplayAuditSummary(
    val sourceLabel: String,
    val validation: ReplayValidationReport,
    val evaluatedFrames: Int,
    val modeAgreementRate: Float,
    val rxMae: Float,
    val lyMae: Float,
    val meanStateValue: Float,
    val loggedRewardMean: Float,
    val inferenceP50Us: Double,
    val counterfactualNotice: String =
        "离线录屏/经验回放仅验证既有轨迹上的模型决策一致性与奖励完整性，不能直接证明未执行动作在真实游戏中的后续状态转移。"
)

class ReplayEnvironment(
    private val policy: JevTraversalPolicy
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun evaluateLines(lines: List<String>, sourceLabel: String = "in_memory_replay", maxFrames: Int = 500): ReplayAuditSummary {
        val validation = JevRlReplayLogger.validateReplayLines(lines)
        val profiler = PerformanceProfiler()
        var evaluated = 0
        var modeMatches = 0
        var rxErrSum = 0.0
        var lyErrSum = 0.0
        var valSum = 0.0
        var rewSum = 0.0

        for (raw in lines) {
            if (evaluated >= maxFrames) break
            val line = raw.trim()
            if (line.isEmpty()) continue
            val obj = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
            val sArr = runCatching { obj["s"]?.jsonArray }.getOrNull() ?: continue
            if (sArr.size != 64 || !JevRlReplayLogger.validateReplayLines(listOf(line)).isValid) continue
            val state = FloatArray(64)
            for (i in 0 until min(64, sArr.size)) {
                state[i] = sArr[i].jsonPrimitive.floatOrNull ?: 0f
            }
            val loggedMode = ((obj["m"] ?: obj["raw_mode"] ?: obj["mode"]) as? JsonPrimitive)?.intOrNull ?: continue
            val loggedRx = ((obj["raw_rx"] ?: obj["rx"]) as? JsonPrimitive)?.floatOrNull ?: continue
            val loggedLy = ((obj["raw_ly"] ?: obj["ly"]) as? JsonPrimitive)?.floatOrNull ?: continue
            val loggedRew = obj["r"]?.jsonPrimitive?.floatOrNull ?: 0f

            val dec = profiler.measure("ReplayInference") { policy.decide(state) }
            if (dec.mode.ordinal == loggedMode) modeMatches++
            rxErrSum += abs(dec.rx - loggedRx)
            lyErrSum += abs(dec.ly - loggedLy)
            valSum += dec.stateValue
            rewSum += loggedRew
            evaluated++
        }
        val perf = profiler.snapshot()
        val denom = max(1, evaluated)
        return ReplayAuditSummary(
            sourceLabel = sourceLabel,
            validation = validation,
            evaluatedFrames = evaluated,
            modeAgreementRate = modeMatches.toFloat() / denom,
            rxMae = (rxErrSum / denom).toFloat(),
            lyMae = (lyErrSum / denom).toFloat(),
            meanStateValue = (valSum / denom).toFloat(),
            loggedRewardMean = (rewSum / denom).toFloat(),
            inferenceP50Us = perf.stages["ReplayInference"]?.p50Us ?: 0.0
        )
    }

    fun evaluateFile(file: File, maxFrames: Int = 500): ReplayAuditSummary {
        if (!file.exists()) {
            return ReplayAuditSummary(
                sourceLabel = file.name,
                validation = ReplayValidationReport(0, 0, 0, 0, 0, 0, emptyMap(), false),
                evaluatedFrames = 0, modeAgreementRate = 0f, rxMae = 0f, lyMae = 0f,
                meanStateValue = 0f, loggedRewardMean = 0f, inferenceP50Us = 0.0
            )
        }
        return evaluateLines(file.readLines(), sourceLabel = file.name, maxFrames = maxFrames)
    }
}

/**
 * Controlled A/B Benchmark Runner comparing all 6 variants under identical scenario, seed & budgets.
 */
object AgentBenchmarkRunner {
    fun runComparisonSuite(
        policy: JevTraversalPolicy,
        preset: LabScenarioPreset = LabScenarioPreset.WINDRISE_ASTER_E2E,
        seed: Long = 42L,
        anomalies: AnomalyInjectionConfig = AnomalyInjectionConfig.forPreset(preset),
        variants: List<NavigationPolicyVariant> = NavigationPolicyVariant.entries
    ): List<EvaluationReport> {
        return variants.map { variant ->
            val runner = HierarchicalAgentRunner(
                policy = policy,
                preset = preset,
                seed = seed,
                variant = variant,
                anomalies = anomalies
            )
            runner.runToCompletion()
        }
    }
}
