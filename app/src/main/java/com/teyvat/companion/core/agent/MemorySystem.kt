package com.teyvat.companion.core.agent

import com.teyvat.companion.core.shizuku.GenshinScreenState
import com.teyvat.companion.core.shizuku.NavPoint
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.math.floor
import kotlin.math.hypot

/**
 * Exhaustive structured root-cause categories diagnosed by [FailureReflection].
 */
enum class FailureCategory(val zhLabel: String) {
    LOCALIZATION_ERROR("定位错误/失锁"),
    TARGET_NOT_VISIBLE("目标不可见/被遮挡"),
    PATH_UNREACHABLE("路径不可达/阻断"),
    INSUFFICIENT_STAMINA("体力不足"),
    CHARACTER_MISMATCH("角色能力不匹配"),
    PRECONDITION_MISSING("任务前置条件不足"),
    UI_CLASSIFICATION_ERROR("UI 识别异常"),
    ACTION_EXECUTION_FAILED("动作执行失败/被拦截"),
    RECEIPT_DELAYED("结果回执尚未到达"),
    POLICY_DECISION_ERROR("微观模型决策偏差")
}

enum class ReflectionRemedy(val zhLabel: String) {
    REOBSERVE("重新观察等待"),
    RELOCALIZE("重新定位校准"),
    SWITCH_SKILL("切换执行技能"),
    REPLAN_ROUTE("封禁失败路段并重规划"),
    RECOVER_STAMINA("停止消耗并恢复体力"),
    PAUSE_AND_RETRY("暂停后重试"),
    REQUEST_HUMAN("请求人工介入")
}

data class FailureDiagnosis(
    val category: FailureCategory,
    val remedy: ReflectionRemedy,
    val confidence: Float,
    val explanation: String,
    val timestampMs: Long
)

data class WorkingMemoryFrame(
    val timestampMs: Long,
    val position: NavPoint,
    val actionLabel: String,
    val rx: Float,
    val ly: Float,
    val reward: Float,
    val interactResult: String = ""
)

/**
 * Tier 1: Short-term Working Memory (recent observations, actions, positions & local loop detection).
 */
class WorkingMemory(private val capacity: Int = 90) {
    private val frames = ArrayDeque<WorkingMemoryFrame>()

    fun record(frame: WorkingMemoryFrame) {
        frames.addLast(frame)
        while (frames.size > capacity) frames.removeFirst()
    }

    fun recent(limit: Int = 20): List<WorkingMemoryFrame> =
        if (frames.size <= limit) frames.toList() else frames.toList().takeLast(limit)

    fun computeRevisitDensity(current: NavPoint, cellSize: Float = 24f): Float {
        if (frames.size < 12) return 0f
        val cx = floor((current.x / cellSize).toDouble()).toInt()
        val cy = floor((current.y / cellSize).toDouble()).toInt()
        var hits = 0
        for (f in frames) {
            val fx = floor((f.position.x / cellSize).toDouble()).toInt()
            val fy = floor((f.position.y / cellSize).toDouble()).toInt()
            if (kotlin.math.abs(fx - cx) <= 1 && kotlin.math.abs(fy - cy) <= 1 && f.position.layer == current.layer) {
                hits++
            }
        }
        return (hits.toFloat() / frames.size).coerceIn(0f, 1f)
    }

    fun netDisplacement(windowSize: Int = 25): Float {
        if (frames.size < 2) return 0f
        val slice = recent(windowSize)
        val a = slice.first().position
        val b = slice.last().position
        return hypot((b.x - a.x).toDouble(), (b.y - a.y).toDouble()).toFloat()
    }

    fun clear() = frames.clear()
}

/**
 * Tier 2: Mission Episodic Memory (active mission phases, executed steps, pause/resume stack,
 * searched spots, depleted nodes, and failure records within the current mission).
 */
data class InterruptedSkillFrame(
    val skillId: String,
    val savedStage: TargetAcquisitionStage,
    val savedPosition: NavPoint,
    val savedNote: String,
    val interruptedAtMs: Long
)

class EpisodicMemory {
    var missionId: String = ""
        private set
    val executedSteps = mutableListOf<String>()
    val searchedAreaKeys = mutableSetOf<String>()
    val depletedNodeIds = mutableSetOf<String>()
    val failedRouteKeys = mutableSetOf<String>()
    val failureHistory = mutableListOf<FailureDiagnosis>()
    val pauseStack = ArrayDeque<InterruptedSkillFrame>()
    val consecutiveFailuresByKey = mutableMapOf<String, Int>()

    fun startMission(id: String) {
        missionId = id
        executedSteps.clear()
        searchedAreaKeys.clear()
        depletedNodeIds.clear()
        failedRouteKeys.clear()
        failureHistory.clear()
        pauseStack.clear()
        consecutiveFailuresByKey.clear()
    }

    fun markSearched(pos: NavPoint, cellSize: Float = 24f): String {
        val key = "${pos.mapId}:${pos.layer}:${floor((pos.x / cellSize).toDouble()).toInt()},${floor((pos.y / cellSize).toDouble()).toInt()}"
        searchedAreaKeys.add(key)
        return key
    }

    fun recordRouteFailure(pos: NavPoint, directionBucket: Int, cellSize: Float = 32f): Int {
        val key = "${pos.mapId}:${pos.layer}:${floor((pos.x / cellSize).toDouble()).toInt()},${floor((pos.y / cellSize).toDouble()).toInt()}:$directionBucket"
        val cnt = (consecutiveFailuresByKey[key] ?: 0) + 1
        consecutiveFailuresByKey[key] = cnt
        if (cnt >= 2) failedRouteKeys.add(key)
        return cnt
    }

    fun pushInterrupted(frame: InterruptedSkillFrame) {
        pauseStack.addLast(frame)
    }

    fun popInterrupted(): InterruptedSkillFrame? = if (pauseStack.isEmpty()) null else pauseStack.removeLast()
}

/**
 * Tier 3: Persistent Long-Term Knowledge Memory with source, confidence, TTL expiration,
 * map version, and account isolation (pure JSON-backed file storage, 100% JVM testable!).
 */
@Serializable
data class LongTermMemoryEntry(
    val key: String,
    val kind: String, // "MISSION_DONE", "RESOURCE_ZONE", "GOOD_ROUTE", "FAILED_ROUTE", "OBSTACLE", "SKILL_STAT", "RECOVERY_EXP"
    val value: String,
    val source: String,
    val confidence: Float,
    val createdAtMs: Long,
    val ttlMs: Long,
    val mapVersion: String,
    val accountId: String
) {
    fun isExpired(nowMs: Long): Boolean = ttlMs > 0L && (nowMs - createdAtMs) > ttlMs
}

@Serializable
data class SkillStatsRecord(
    val skillId: String,
    val successes: Int = 0,
    val failures: Int = 0,
    val totalDurationMs: Long = 0L
) {
    val successRate: Float
        get() = if (successes + failures == 0) 0.5f else successes.toFloat() / (successes + failures)
}

@Serializable
data class LongTermMemorySnapshot(
    val mapVersion: String = "v16.8",
    val accountId: String = "default",
    val entries: List<LongTermMemoryEntry> = emptyList(),
    val skillStats: Map<String, SkillStatsRecord> = emptyMap()
)

class LongTermMemoryStore(
    private val storageFile: File? = null,
    val mapVersion: String = "v16.8",
    val accountId: String = "default"
) {
    private val json = Json { prettyPrint = false; ignoreUnknownKeys = true }
    private val entries = LinkedHashMap<String, LongTermMemoryEntry>()
    private val skillStats = LinkedHashMap<String, SkillStatsRecord>()

    init {
        load()
    }

    fun put(
        key: String,
        kind: String,
        value: String,
        source: String,
        confidence: Float,
        ttlMs: Long = 7L * 24 * 3600 * 1000,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val scopedKey = "$accountId|$mapVersion|$kind|$key"
        entries[scopedKey] = LongTermMemoryEntry(
            key = key,
            kind = kind,
            value = value,
            source = source,
            confidence = confidence.coerceIn(0f, 1f),
            createdAtMs = nowMs,
            ttlMs = ttlMs,
            mapVersion = mapVersion,
            accountId = accountId
        )
        save()
    }

    fun queryByKind(kind: String, nowMs: Long = System.currentTimeMillis()): List<LongTermMemoryEntry> {
        pruneExpired(nowMs)
        return entries.values.filter {
            it.kind == kind && it.accountId == accountId && it.mapVersion == mapVersion
        }
    }

    fun recordSkillOutcome(skillId: String, success: Boolean, durationMs: Long) {
        val prev = skillStats[skillId] ?: SkillStatsRecord(skillId)
        skillStats[skillId] = prev.copy(
            successes = prev.successes + if (success) 1 else 0,
            failures = prev.failures + if (success) 0 else 1,
            totalDurationMs = prev.totalDurationMs + durationMs.coerceAtLeast(0L)
        )
        save()
    }

    fun skillSuccessRate(skillId: String): Float = skillStats[skillId]?.successRate ?: 0.5f

    fun allSkillStats(): Map<String, SkillStatsRecord> = skillStats.toMap()

    fun pruneExpired(nowMs: Long = System.currentTimeMillis()): Int {
        val before = entries.size
        entries.entries.removeIf { it.value.isExpired(nowMs) }
        return before - entries.size
    }

    private fun load() {
        val f = storageFile ?: return
        if (!f.exists()) return
        runCatching {
            val snap = json.decodeFromString<LongTermMemorySnapshot>(f.readText())
            entries.clear()
            for (e in snap.entries) {
                entries["${e.accountId}|${e.mapVersion}|${e.kind}|${e.key}"] = e
            }
            skillStats.clear()
            skillStats.putAll(snap.skillStats)
        }
    }

    private fun save() {
        val f = storageFile ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val snap = LongTermMemorySnapshot(
                mapVersion = mapVersion,
                accountId = accountId,
                entries = entries.values.toList(),
                skillStats = skillStats.toMap()
            )
            f.writeText(json.encodeToString(snap))
        }
    }
}

/**
 * Unified 3-Tier Memory Facade + Structured Failure Reflection Engine.
 */
class AgentMemorySystem(
    val working: WorkingMemory = WorkingMemory(),
    val episodic: EpisodicMemory = EpisodicMemory(),
    val longTerm: LongTermMemoryStore = LongTermMemoryStore()
) {
    fun summarize(nowMs: Long = System.currentTimeMillis()): MemorySummaryState {
        val doneMissions = longTerm.queryByKind("MISSION_DONE", nowMs).map { it.key }.toSet()
        return MemorySummaryState(
            recentPositions = working.recent(24).map { it.position },
            recentActions = working.recent(16).map { it.actionLabel },
            searchedAreaKeys = episodic.searchedAreaKeys.toSet(),
            failedRouteKeys = episodic.failedRouteKeys.toSet(),
            depletedNodeIds = episodic.depletedNodeIds.toSet(),
            recentFailureDiagnoses = episodic.failureHistory.takeLast(8).map { "${it.category.zhLabel}→${it.remedy.zhLabel}" },
            completedMissionIds = doneMissions
        )
    }
}

/**
 * Failure Reflection Module: inspects the current [WorldState], recent [WorkingMemory],
 * and failure context to classify root cause across all 10 failure modes and recommend a concrete remedy.
 */
object FailureReflection {
    fun diagnose(
        world: WorldState,
        lastGateRejection: String? = null,
        pendingReceiptAgeMs: Long = 0L,
        preconditionMissingReason: String? = null,
        characterMismatchReason: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): FailureDiagnosis {
        fun make(cat: FailureCategory, rem: ReflectionRemedy, conf: Float, exp: String) =
            FailureDiagnosis(cat, rem, conf, exp, nowMs)

        if (preconditionMissingReason != null) {
            return make(FailureCategory.PRECONDITION_MISSING, ReflectionRemedy.REQUEST_HUMAN, 0.95f, preconditionMissingReason)
        }
        if (characterMismatchReason != null) {
            return make(FailureCategory.CHARACTER_MISMATCH, ReflectionRemedy.SWITCH_SKILL, 0.90f, characterMismatchReason)
        }
        if (world.environment.screenState.value == GenshinScreenState.UNKNOWN ||
            world.environment.screenState.confidence < 0.45f
        ) {
            return make(FailureCategory.UI_CLASSIFICATION_ERROR, ReflectionRemedy.REOBSERVE, 0.90f, "界面未知或识别置信度过低，重新采样观察")
        }
        if (lastGateRejection != null) {
            return make(FailureCategory.ACTION_EXECUTION_FAILED, ReflectionRemedy.PAUSE_AND_RETRY, 0.88f, "ActionGate 拦截动作：$lastGateRejection")
        }
        if (!world.spatial.isLocationTrusted(nowMs)) {
            return make(FailureCategory.LOCALIZATION_ERROR, ReflectionRemedy.RELOCALIZE, 0.92f, "定位已过期或低置信度，需要重新定位")
        }
        if (world.player.staminaRatio.value < 0.20f ||
            (world.player.staminaRatio.value < 0.35f &&
                (world.spatial.waterRiskScore.value >= 0.45f || world.player.posture.value == "攀爬"))
        ) {
            return make(FailureCategory.INSUFFICIENT_STAMINA, ReflectionRemedy.RECOVER_STAMINA, 0.93f, "当前体力不足以涉水或攀爬，停止消耗并恢复体力")
        }
        if (pendingReceiptAgeMs in 1..2_500L) {
            return make(FailureCategory.RECEIPT_DELAYED, ReflectionRemedy.REOBSERVE, 0.86f, "交互后回执延迟 (${pendingReceiptAgeMs}ms)，继续等待验证")
        }
        if (world.spatial.isFallbackPath || world.spatial.pathConfidence < 0.40f || world.spatial.localRevisitDensity >= 0.60f) {
            return make(FailureCategory.PATH_UNREACHABLE, ReflectionRemedy.REPLAN_ROUTE, 0.87f, "当前路径为直线兜底或局部持续绕圈，封禁该路段并重新规划")
        }
        if (world.mission.targetStage == TargetAcquisitionStage.SEARCH_TARGET &&
            world.environment.visibleObjects.value.none { it.category == "RESOURCE" && !it.depleted }
        ) {
            return make(FailureCategory.TARGET_NOT_VISIBLE, ReflectionRemedy.SWITCH_SKILL, 0.85f, "目标区域内未发现未采集目标物，切换搜索扇区或下一候补点")
        }
        return make(FailureCategory.POLICY_DECISION_ERROR, ReflectionRemedy.SWITCH_SKILL, 0.72f, "微观动作未带来有效推进，切换中观技能绕障")
    }
}
