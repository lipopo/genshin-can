package com.teyvat.companion.core.agent

import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * Strict 9-state mission / skill terminal outcome taxonomy.
 *
 * `SUCCESS` is ONLY allowed when verifiable evidence satisfies the mission's success predicate.
 * Reaching a rough region, exhausting step budgets, or merely executing actions NEVER yields `SUCCESS`.
 */
enum class MissionOutcome(val zhLabel: String, val isTerminal: Boolean) {
    RUNNING("运行中", false),
    SUCCESS("已验证成功", true),
    PARTIAL_SUCCESS("部分完成", true),
    BLOCKED("阻塞", true),
    FAILED("失败", true),
    TIMEOUT("超时截断", true),
    CANCELLED("已取消", true),
    NEED_HUMAN("需人工介入", true),
    UNKNOWN("未知状态", true)
}

/**
 * Explicit epistemic provenance for every piece of perceived or inferred state.
 */
enum class VerificationStatus {
    UNKNOWN,
    PREDICTED,
    VERIFIED
}

/**
 * Timestamped, confidence-scored, TTL-bounded observation wrapper so stale or unverified
 * readings can never silently steer actions.
 */
data class ObservedValue<T>(
    val value: T,
    val timestampMs: Long,
    val confidence: Float,
    val source: String,
    val ttlMs: Long = 3_000L,
    val status: VerificationStatus = VerificationStatus.VERIFIED
) {
    fun isFresh(nowMs: Long): Boolean = (nowMs - timestampMs) in 0..ttlMs

    fun ageMs(nowMs: Long): Long = (nowMs - timestampMs).coerceAtLeast(0L)

    companion object {
        fun <T> unknown(defaultValue: T, nowMs: Long = System.currentTimeMillis(), source: String = "init"): ObservedValue<T> =
            ObservedValue(
                value = defaultValue,
                timestampMs = nowMs,
                confidence = 0f,
                source = source,
                ttlMs = 0L,
                status = VerificationStatus.UNKNOWN
            )
    }
}

/**
 * Exclusive control lease preventing concurrent jobs (AgentWorkflowBrain, GuidedJevNavigator,
 * Repository traversal) from fighting over the virtual gamepad or issuing stale actions after cancel.
 */
data class ControlLease(
    val leaseId: String,
    val owner: String,
    val missionId: String,
    val acquiredAtMs: Long
)

class ControlLeaseManager {
    private val active = AtomicReference<ControlLease?>(null)

    fun acquire(owner: String, missionId: String, nowMs: Long = System.currentTimeMillis()): ControlLease {
        val lease = ControlLease(
            leaseId = UUID.randomUUID().toString(),
            owner = owner,
            missionId = missionId,
            acquiredAtMs = nowMs
        )
        active.set(lease)
        return lease
    }

    fun isValid(lease: ControlLease?): Boolean {
        if (lease == null) return false
        return active.get()?.leaseId == lease.leaseId
    }

    fun currentLease(): ControlLease? = active.get()

    fun release(lease: ControlLease?): Boolean {
        if (lease == null) return false
        return active.compareAndSet(lease, null)
    }

    fun revokeAll(): ControlLease? = active.getAndSet(null)
}

/**
 * Action proposal produced by a micro-policy or skill before passing through [ActionArbiter] & [ActionGate].
 */
data class AgentActionProposal(
    val source: String,
    val modeIndex: Int,
    val modeLabel: String,
    val lx: Float = 0f,
    val ly: Float = 0f,
    val rx: Float = 0f,
    val rt: Float = 0f,
    val dpad: Int = 0,
    val buttonsMask: Int = 0,
    val holdMs: Long = 220L,
    val requiresResourceSpend: Boolean = false,
    val isDestructiveUiAction: Boolean = false,
    val confidence: Float = 1f,
    val reason: String = ""
) {
    companion object {
        fun neutral(source: String = "safe_stop", reason: String = "neutral"): AgentActionProposal =
            AgentActionProposal(
                source = source,
                modeIndex = 0,
                modeLabel = "安全待机",
                lx = 0f, ly = 0f, rx = 0f, rt = 0f,
                dpad = 0, buttonsMask = 0, holdMs = 0L,
                confidence = 1f, reason = reason
            )
    }
}

/**
 * Result of passing a raw proposal through arbitration and safety gating.
 */
data class GatedActionDecision(
    val allowed: Boolean,
    val rawProposal: AgentActionProposal,
    val executedAction: AgentActionProposal,
    val overriddenByRules: Boolean,
    val rejectionReason: String? = null,
    val gateChecksPassed: List<String> = emptyList()
)

/**
 * Structured unified event emitted across all agent layers for timeline visualization,
 * offline replay auditing, and post-mortem failure reflection.
 */
data class UnifiedAgentEvent(
    val seq: Long,
    val timestampMs: Long,
    val layer: String, // "PERCEPTION", "WORLD_STATE", "MACRO", "SKILL", "MICRO", "GATE", "VERIFIER", "RECOVERY", "MEMORY"
    val eventType: String,
    val summary: String,
    val metadata: Map<String, String> = emptyMap()
)

class UnifiedEventBus(private val maxHistory: Int = 600) {
    private val lock = Any()
    private var seqCounter = 0L
    private val events = ArrayDeque<UnifiedAgentEvent>()

    fun emit(layer: String, eventType: String, summary: String, metadata: Map<String, String> = emptyMap(), nowMs: Long = System.currentTimeMillis()): UnifiedAgentEvent {
        synchronized(lock) {
            val evt = UnifiedAgentEvent(++seqCounter, nowMs, layer, eventType, summary, metadata)
            events.addLast(evt)
            while (events.size > maxHistory) events.removeFirst()
            return evt
        }
    }

    fun recent(limit: Int = 80): List<UnifiedAgentEvent> = synchronized(lock) {
        if (events.size <= limit) events.toList() else events.toList().takeLast(limit)
    }

    fun clear() = synchronized(lock) {
        events.clear()
        seqCounter = 0L
    }
}

/**
 * Shared process-wide coordination hub ensuring ALL navigation/automation loops
 * (`AgentWorkflowBrain`, `GuidedJevNavigator`, `ShizukuAutomationRepository.runAutonomousJevTraversal`)
 * obey a single exclusive [ControlLeaseManager] and emit into one [UnifiedEventBus].
 */
object AgentControlHub {
    val leaseManager: ControlLeaseManager = ControlLeaseManager()
    val eventBus: UnifiedEventBus = UnifiedEventBus()

    fun emergencyStopAll(reason: String = "emergency_stop") {
        leaseManager.revokeAll()
        eventBus.emit(
            layer = "GATE",
            eventType = "EMERGENCY_STOP",
            summary = "全局急停：$reason"
        )
    }
}
