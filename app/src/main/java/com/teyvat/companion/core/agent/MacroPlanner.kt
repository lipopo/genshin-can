package com.teyvat.companion.core.agent

import com.teyvat.companion.core.shizuku.NavPoint
import com.teyvat.companion.core.shizuku.TeyvatNavigationPlanner
import com.teyvat.companion.data.api.DailyNoteData

enum class MacroTaskStatus { PENDING, READY, RUNNING, COMPLETED, FAILED, BLOCKED, SKIPPED }

data class MacroGoalSpec(
    val goalId: String,
    val description: String,
    val targetMaterial: String? = null,
    val requiredDelta: Int = 0,
    val prioritizeDailyCommissions: Boolean = false,
    val maxTimeBudgetMs: Long = 15L * 60_000L,
    val maxResinSpend: Int = 0,
    val allowTeleport: Boolean = true,
    val startPos: NavPoint = NavPoint(516.5f, 404.0f) // Windrise Statue default
)

data class TaskNode(
    val id: String,
    val title: String,
    val requiredSkill: SkillId,
    val dependsOn: Set<String> = emptySet(),
    val targetPos: NavPoint? = null,
    val targetItem: String? = null,
    val expectedDelta: Int = 0,
    val estimatedCostSec: Int = 45,
    val rewardUtility: Float = 1.0f,
    val riskScore: Float = 0.2f,
    val resinCost: Int = 0,
    val preconditions: List<String> = emptyList(),
    val status: MacroTaskStatus = MacroTaskStatus.PENDING,
    val attempts: Int = 0,
    val evidenceNote: String = ""
)

/**
 * Directed Acyclic Graph (DAG) representing multi-stage macro mission plans with
 * explicit dependencies, checkpoint persistence, and dynamic re-planning.
 */
class TaskGraph(initialNodes: List<TaskNode> = emptyList()) {
    private val nodes = LinkedHashMap<String, TaskNode>()

    init {
        initialNodes.forEach { nodes[it.id] = it }
    }

    fun allNodes(): List<TaskNode> = nodes.values.toList()

    fun get(id: String): TaskNode? = nodes[id]

    fun upsert(node: TaskNode) {
        nodes[node.id] = node
    }

    fun markStatus(id: String, status: MacroTaskStatus, note: String = "") {
        val cur = nodes[id] ?: return
        nodes[id] = cur.copy(
            status = status,
            attempts = if (status == MacroTaskStatus.RUNNING) cur.attempts + 1 else cur.attempts,
            evidenceNote = note.ifBlank { cur.evidenceNote }
        )
    }

    fun readyNodes(): List<TaskNode> = nodes.values.filter { n ->
        (n.status == MacroTaskStatus.PENDING || n.status == MacroTaskStatus.READY) &&
            n.dependsOn.all { depId -> nodes[depId]?.status == MacroTaskStatus.COMPLETED }
    }

    fun hasCycle(): Boolean {
        val state = mutableMapOf<String, Int>() // 0=unvisited, 1=visiting, 2=done
        fun dfs(id: String): Boolean {
            val st = state[id] ?: 0
            if (st == 1) return true
            if (st == 2) return false
            state[id] = 1
            for (dep in nodes[id]?.dependsOn.orEmpty()) {
                if (dep in nodes && dfs(dep)) return true
            }
            state[id] = 2
            return false
        }
        return nodes.keys.any { dfs(it) }
    }

    fun isAllCompleted(): Boolean = nodes.isNotEmpty() && nodes.values.all {
        it.status == MacroTaskStatus.COMPLETED || it.status == MacroTaskStatus.SKIPPED
    }
}

/**
 * Tracks resin, material targets, daily commissions, and time budget constraints.
 */
class ResourceManager(
    private var maxResinSpend: Int = 0,
    private var spentResin: Int = 0,
    private var timeBudgetMs: Long = 15L * 60_000L,
    private var elapsedTimeMs: Long = 0L
) {
    fun configure(maxResin: Int, budgetMs: Long) {
        maxResinSpend = maxResin.coerceAtLeast(0)
        spentResin = 0
        timeBudgetMs = budgetMs.coerceAtLeast(1_000L)
        elapsedTimeMs = 0L
    }

    fun canAfford(node: TaskNode): Boolean =
        (spentResin + node.resinCost) <= maxResinSpend &&
            (elapsedTimeMs + node.estimatedCostSec * 1000L) <= timeBudgetMs * 1.25f

    fun recordSpend(resin: Int, elapsedMs: Long) {
        spentResin += resin.coerceAtLeast(0)
        elapsedTimeMs += elapsedMs.coerceAtLeast(0L)
    }

    fun remainingTimeMs(): Long = (timeBudgetMs - elapsedTimeMs).coerceAtLeast(0L)

    fun remainingResinBudget(): Int = (maxResinSpend - spentResin).coerceAtLeast(0)

    fun isTimeExhausted(): Boolean = elapsedTimeMs >= timeBudgetMs
}

/**
 * Scores ready DAG nodes by utility, risk, skill historical success rate, and time cost.
 */
class PriorityScheduler(private val longTermMemory: LongTermMemoryStore? = null) {
    fun selectNext(
        readyNodes: List<TaskNode>,
        resourceManager: ResourceManager
    ): TaskNode? {
        return readyNodes
            .filter { resourceManager.canAfford(it) }
            .maxByOrNull { node ->
                val skillProb = longTermMemory?.skillSuccessRate(node.requiredSkill.name) ?: 0.75f
                val timePenalty = (node.estimatedCostSec / 120f).coerceAtMost(1.5f)
                (node.rewardUtility * 2.0f * skillProb) - (node.riskScore * 1.1f) - (timePenalty * 0.4f) - (node.attempts * 0.5f)
            }
    }
}

/**
 * Parses natural-language Chinese/English goals into structured [MacroGoalSpec].
 */
class GoalManager {
    private val goalHistory = mutableListOf<MacroGoalSpec>()

    fun parseNaturalLanguageGoal(
        prompt: String,
        startPos: NavPoint = NavPoint(516.5f, 404.0f),
        knownMaterials: Collection<String> = listOf("风车菊", "夜泊石", "圣金虫", "幽光星星", "塞西莉亚花", "清心", "琉璃袋", "绯樱绣球", "月莲", "霓裳花")
    ): MacroGoalSpec {
        val text = prompt.trim()
        val matchedMat = knownMaterials.firstOrNull { text.contains(it) }
        val explicitCountMatch = Regex("(\\d+)\\s*(份|个|朵|颗|枚)").find(text)
            ?: Regex("(?:收集|采集|新增|获取)\\D{0,4}(\\d+)").find(text)
        val reqCount = explicitCountMatch?.groupValues?.get(1)?.toIntOrNull() ?: if (matchedMat != null) 3 else 0
        val minMatch = Regex("(\\d+)\\s*(分钟|分|min)").find(text)
        val budgetMs = (minMatch?.groupValues?.get(1)?.toLongOrNull() ?: 15L) * 60_000L
        val prioDaily = text.contains("日常") || text.contains("委托")
        val noTp = text.contains("不传送") || text.contains("纯步行") || text.contains("徒步")

        val spec = MacroGoalSpec(
            goalId = "goal_${System.currentTimeMillis()}",
            description = text,
            targetMaterial = matchedMat,
            requiredDelta = reqCount,
            prioritizeDailyCommissions = prioDaily,
            maxTimeBudgetMs = budgetMs,
            maxResinSpend = 0, // Never allow resin spending unless explicitly authorized!
            allowTeleport = !noTp,
            startPos = startPos
        )
        goalHistory.add(spec)
        return spec
    }

    fun recentGoals(): List<MacroGoalSpec> = goalHistory.toList()
}

/**
 * Strict structured output contract for optional pluggable LLM / VLM macro planners.
 */
data class StructuredLlmPlanProposal(
    val rationale: String,
    val proposedTasks: List<ProposedLlmTask>
)

data class ProposedLlmTask(
    val id: String,
    val title: String,
    val skillName: String,
    val dependsOn: List<String> = emptyList(),
    val resinCost: Int = 0,
    val estimatedCostSec: Int = 60
)

interface StructuredLlmPlannerPort {
    suspend fun proposePlan(goal: MacroGoalSpec, world: WorldState): StructuredLlmPlanProposal?
}

data class CapabilityValidationResult(
    val valid: Boolean,
    val rejectedReasons: List<String>,
    val validatedNodes: List<TaskNode>
)

/**
 * Capability & Safety Validator for any LLM/VLM-generated macro plan.
 * Strictly forbids unknown/unsupported skills and forbids escalating resource spending!
 */
class CapabilityValidator(
    private val supportedSkills: Set<SkillId>
) {
    fun validate(proposal: StructuredLlmPlanProposal, goal: MacroGoalSpec): CapabilityValidationResult {
        val reasons = mutableListOf<String>()
        val validNodes = mutableListOf<TaskNode>()
        var totalResin = 0

        for (t in proposal.proposedTasks) {
            val skill = runCatching { SkillId.valueOf(t.skillName) }.getOrNull()
            if (skill == null || skill !in supportedSkills) {
                reasons.add("拒绝项目尚未支持的技能: ${t.skillName} (任务 ${t.id})")
                continue
            }
            if (t.resinCost < 0) {
                reasons.add("非法负树脂消耗: ${t.resinCost}")
                continue
            }
            totalResin += t.resinCost
            if (totalResin > goal.maxResinSpend) {
                reasons.add("禁止擅自扩大资源消耗权限: 计划总树脂 $totalResin > 授权上限 ${goal.maxResinSpend}")
                continue
            }
            validNodes.add(
                TaskNode(
                    id = t.id,
                    title = t.title,
                    requiredSkill = skill,
                    dependsOn = t.dependsOn.toSet(),
                    estimatedCostSec = t.estimatedCostSec.coerceIn(5, 600),
                    resinCost = t.resinCost
                )
            )
        }
        val graph = TaskGraph(validNodes)
        if (graph.hasCycle()) {
            reasons.add("任务依赖图存在循环依赖")
        }
        return CapabilityValidationResult(
            valid = reasons.isEmpty() && validNodes.isNotEmpty(),
            rejectedReasons = reasons,
            validatedNodes = if (reasons.isEmpty()) validNodes else emptyList()
        )
    }
}

/**
 * Deterministic Macro Mission Planner & Dynamic Replanner integrating existing
 * [DailyNoteData] + [TeyvatNavigationPlanner] map metadata + optional validated LLM port.
 */
class MissionPlanner(
    private val navPlanner: TeyvatNavigationPlanner? = null,
    private val capabilityValidator: CapabilityValidator = CapabilityValidator(SkillId.entries.toSet()),
    private val llmPort: StructuredLlmPlannerPort? = null
) {
    fun buildDeterministicGraph(
        goal: MacroGoalSpec,
        dailyNote: DailyNoteData? = null
    ): TaskGraph {
        val nodes = mutableListOf<TaskNode>()
        val prevIds = mutableSetOf<String>()

        // 1. Optional Daily Commission priority check using real DailyNoteData!
        val unfinishedDailies = dailyNote?.let { (it.totalTaskNum - it.finishedTaskNum).coerceAtLeast(0) } ?: 0
        if (goal.prioritizeDailyCommissions && (dailyNote == null || unfinishedDailies > 0)) {
            val dailyId = "daily_commissions"
            nodes.add(
                TaskNode(
                    id = dailyId,
                    title = "优先核查并处理未完成日常委托 (${if (dailyNote != null) "剩余$unfinishedDailies" else "待核验"})",
                    requiredSkill = SkillId.VERIFICATION,
                    estimatedCostSec = 120,
                    rewardUtility = 2.5f,
                    riskScore = 0.15f,
                    preconditions = listOf("open_world_gamepad")
                )
            )
            prevIds.add(dailyId)
        }

        // 2. Multi-stage material gathering DAG (Region Nav -> Local Search -> Identify -> Interact -> Verify)
        val mat = goal.targetMaterial
        if (mat != null && goal.requiredDelta > 0) {
            val routes = navPlanner?.planMultiStopFarmingRoute(
                resourceName = mat,
                startPos = goal.startPos,
                maxStops = (goal.requiredDelta + 2).coerceAtMost(6)
            ).orEmpty()

            val targetStops = if (routes.isNotEmpty()) {
                routes.map { it.targetPos }
            } else {
                // Fallback single Windrise Windwheel Aster cluster if planner absent in lightweight test
                listOf(NavPoint(525f, 412f), NavPoint(532f, 418f), NavPoint(548f, 426f))
            }

            targetStops.forEachIndexed { idx, stopPos ->
                val navId = "nav_region_${idx + 1}"
                val searchId = "search_collect_${idx + 1}"
                val verifyId = "verify_${idx + 1}"
                nodes.add(
                    TaskNode(
                        id = navId,
                        title = "导航至 $mat 采集区 #${idx + 1}",
                        requiredSkill = SkillId.NAVIGATION,
                        dependsOn = prevIds.toSet(),
                        targetPos = stopPos,
                        targetItem = mat,
                        estimatedCostSec = 35,
                        rewardUtility = 1.4f,
                        riskScore = 0.20f
                    )
                )
                nodes.add(
                    TaskNode(
                        id = searchId,
                        title = "区域搜索、识别并采集 $mat #${idx + 1}",
                        requiredSkill = SkillId.TARGET_SEARCH,
                        dependsOn = setOf(navId),
                        targetPos = stopPos,
                        targetItem = mat,
                        expectedDelta = 1,
                        estimatedCostSec = 20,
                        rewardUtility = 1.8f,
                        riskScore = 0.25f
                    )
                )
                nodes.add(
                    TaskNode(
                        id = verifyId,
                        title = "核验 $mat #${idx + 1} 增量回执",
                        requiredSkill = SkillId.VERIFICATION,
                        dependsOn = setOf(searchId),
                        targetItem = mat,
                        expectedDelta = 1,
                        estimatedCostSec = 5,
                        rewardUtility = 2.0f,
                        riskScore = 0.05f
                    )
                )
                prevIds.clear()
                prevIds.add(verifyId)
            }
        }
        return TaskGraph(nodes)
    }

    suspend fun planWithOptionalLlm(
        goal: MacroGoalSpec,
        world: WorldState,
        dailyNote: DailyNoteData? = null
    ): Pair<TaskGraph, List<String>> {
        val port = llmPort
        if (port != null) {
            val prop = port.proposePlan(goal, world)
            if (prop != null) {
                val valRes = capabilityValidator.validate(prop, goal)
                if (valRes.valid) {
                    return TaskGraph(valRes.validatedNodes) to emptyList()
                }
                return buildDeterministicGraph(goal, dailyNote) to valRes.rejectedReasons
            }
        }
        return buildDeterministicGraph(goal, dailyNote) to emptyList()
    }
}

/**
 * Dynamic Replanning Manager: replaces depleted/blocked task nodes with backup cluster stops
 * while preserving the user's original macro goal and verified progress.
 */
class ReplanningManager {
    fun replanAfterFailure(
        graph: TaskGraph,
        failedNodeId: String,
        diagnosis: FailureDiagnosis,
        backupPosition: NavPoint?
    ): Boolean {
        val failed = graph.get(failedNodeId) ?: return false
        graph.markStatus(failedNodeId, MacroTaskStatus.FAILED, diagnosis.explanation)
        if (backupPosition == null || diagnosis.remedy == ReflectionRemedy.REQUEST_HUMAN) {
            return false
        }
        val replId = "${failedNodeId}_alt_${failed.attempts + 1}"
        graph.upsert(
            failed.copy(
                id = replId,
                title = "${failed.title} (备选点位重规划)",
                targetPos = backupPosition,
                dependsOn = failed.dependsOn,
                status = MacroTaskStatus.READY,
                attempts = 0,
                evidenceNote = "由 ${diagnosis.category.zhLabel} 触发动态重规划"
            )
        )
        // Rewire downstream dependents to accept the replacement node
        for (node in graph.allNodes()) {
            if (failedNodeId in node.dependsOn) {
                graph.upsert(node.copy(dependsOn = (node.dependsOn - failedNodeId) + replId))
            }
        }
        return true
    }
}

/**
 * Macro Mission Verifier: strictly confirms goal achievement using verifiable counts/evidence.
 */
object MissionVerifier {
    fun evaluate(
        goal: MacroGoalSpec,
        graph: TaskGraph,
        verifiedItemDelta: Int,
        resourceManager: ResourceManager,
        cancelled: Boolean,
        needsHuman: Boolean
    ): MissionOutcome = when {
        cancelled -> MissionOutcome.CANCELLED
        needsHuman -> MissionOutcome.NEED_HUMAN
        goal.requiredDelta > 0 && verifiedItemDelta >= goal.requiredDelta -> MissionOutcome.SUCCESS
        goal.requiredDelta == 0 && graph.isAllCompleted() -> MissionOutcome.SUCCESS
        resourceManager.isTimeExhausted() -> if (verifiedItemDelta > 0) MissionOutcome.PARTIAL_SUCCESS else MissionOutcome.TIMEOUT
        graph.readyNodes().isEmpty() && graph.allNodes().any { it.status == MacroTaskStatus.FAILED } ->
            if (verifiedItemDelta > 0) MissionOutcome.PARTIAL_SUCCESS else MissionOutcome.FAILED
        else -> MissionOutcome.RUNNING
    }
}
