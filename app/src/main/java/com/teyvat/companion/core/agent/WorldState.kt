package com.teyvat.companion.core.agent

import com.teyvat.companion.core.shizuku.GenshinControlMode
import com.teyvat.companion.core.shizuku.GenshinScreenState
import com.teyvat.companion.core.shizuku.NavPoint
import com.teyvat.companion.core.shizuku.VisualTraversabilityPrediction
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class PlayerState(
    val activeCharacter: ObservedValue<String> = ObservedValue.unknown("未知"),
    val partyMembers: ObservedValue<List<String>> = ObservedValue.unknown(emptyList()),
    val hpRatio: ObservedValue<Float> = ObservedValue.unknown(1f),
    val partyHpRatios: ObservedValue<List<Float>> = ObservedValue.unknown(listOf(1f, 1f, 1f, 1f)),
    val staminaRatio: ObservedValue<Float> = ObservedValue.unknown(1f),
    val skillEReady: ObservedValue<Boolean> = ObservedValue.unknown(false),
    val burstQReady: ObservedValue<Boolean> = ObservedValue.unknown(false),
    val posture: ObservedValue<String> = ObservedValue.unknown("未知"),
    val motionSpeedNorm: ObservedValue<Float> = ObservedValue.unknown(0f),
    val isFlowBlocked: ObservedValue<Boolean> = ObservedValue.unknown(false)
)

data class SpatialState(
    val position: ObservedValue<NavPoint> = ObservedValue.unknown(NavPoint(0f, 0f)),
    val headingRad: ObservedValue<Double> = ObservedValue.unknown(0.0),
    val waypoints: List<NavPoint> = emptyList(),
    val currentWaypointIndex: Int = 0,
    val pathConfidence: Float = 0f,
    val isFallbackPath: Boolean = false,
    val localObstacleScore: ObservedValue<Float> = ObservedValue.unknown(0f),
    val waterRiskScore: ObservedValue<Float> = ObservedValue.unknown(0f),
    val localRevisitDensity: Float = 0f,
    val pathProgressRatio: Float = 0f
) {
    val mapId: Int get() = position.value.mapId
    val layer: Int get() = position.value.layer
    fun isLocationTrusted(nowMs: Long, minConfidence: Float = 0.50f): Boolean =
        position.status == VerificationStatus.VERIFIED &&
            position.isFresh(nowMs) &&
            position.confidence >= minConfidence
}

data class VisibleWorldObject(
    val id: String,
    val label: String,
    val category: String, // "RESOURCE", "NPC", "ENEMY", "CHEST", "MECHANISM", "DISTRACTOR"
    val position: NavPoint,
    val interactable: Boolean,
    val depleted: Boolean = false,
    val confidence: Float = 0.9f
)

data class EnvironmentState(
    val screenState: ObservedValue<GenshinScreenState> = ObservedValue.unknown(GenshinScreenState.UNKNOWN),
    val controlMode: ObservedValue<GenshinControlMode> = ObservedValue.unknown(GenshinControlMode.UNKNOWN),
    val isForeground: ObservedValue<Boolean> = ObservedValue.unknown(false),
    val gamepadConnected: ObservedValue<Boolean> = ObservedValue.unknown(false),
    val visibleObjects: ObservedValue<List<VisibleWorldObject>> = ObservedValue.unknown(emptyList()),
    val combatEngaged: ObservedValue<Boolean> = ObservedValue.unknown(false),
    val combatScore: ObservedValue<Float> = ObservedValue.unknown(0f),
    val enemyDirectionHint: ObservedValue<Float> = ObservedValue.unknown(0f),
    val interactPromptVisible: ObservedValue<Boolean> = ObservedValue.unknown(false),
    val interactPromptLabel: ObservedValue<String> = ObservedValue.unknown(""),
    val visual3d: ObservedValue<VisualTraversabilityPrediction?> = ObservedValue.unknown(null),
    val hazardZoneActive: Boolean = false
)

enum class TargetAcquisitionStage(val zhLabel: String) {
    REACH_REGION("抵达目标区域"),
    SEARCH_TARGET("局部搜索目标"),
    IDENTIFY_TARGET("识别确认身份"),
    APPROACH_TARGET("贴近可交互范围"),
    INTERACT("执行采集/交互"),
    VERIFY_RESULT("核验回执与增量"),
    COMPLETE("验证完成")
}

data class MissionState(
    val missionId: String = "",
    val longTermGoal: String = "",
    val currentTaskId: String = "",
    val currentSubTask: String = "",
    val targetStage: TargetAcquisitionStage = TargetAcquisitionStage.REACH_REGION,
    val outcome: MissionOutcome = MissionOutcome.UNKNOWN,
    val completedSteps: List<String> = emptyList(),
    val pendingVerificationIds: Set<String> = emptySet(),
    val verifiedCount: Int = 0,
    val requiredCount: Int = 0,
    val resumeCheckpoint: NavPoint? = null,
    val remainingStepsBudget: Int = 0,
    val remainingTimeBudgetMs: Long = 0L,
    val failureCount: Int = 0
)

data class ResourceState(
    val resinCurrent: ObservedValue<Int> = ObservedValue.unknown(0),
    val resinMax: Int = 200,
    val materialCounts: ObservedValue<Map<String, Int>> = ObservedValue.unknown(emptyMap()),
    val dailyCommissionsFinished: ObservedValue<Int> = ObservedValue.unknown(0),
    val dailyCommissionsTotal: Int = 4,
    val timeBudgetMs: Long = 0L
)

data class MemorySummaryState(
    val recentPositions: List<NavPoint> = emptyList(),
    val recentActions: List<String> = emptyList(),
    val searchedAreaKeys: Set<String> = emptySet(),
    val failedRouteKeys: Set<String> = emptySet(),
    val depletedNodeIds: Set<String> = emptySet(),
    val recentFailureDiagnoses: List<String> = emptyList(),
    val completedMissionIds: Set<String> = emptySet()
)

/**
 * Unified immutable snapshot of the entire Teyvat Agent world state.
 * All layers (MacroPlanner, SkillManager, MicroPolicy, ActionGate, OutcomeVerifier, UI Lab)
 * read from this single source of truth.
 */
data class WorldState(
    val version: Long = 0L,
    val updatedAtMs: Long = 0L,
    val player: PlayerState = PlayerState(),
    val spatial: SpatialState = SpatialState(),
    val environment: EnvironmentState = EnvironmentState(),
    val mission: MissionState = MissionState(),
    val resources: ResourceState = ResourceState(),
    val memory: MemorySummaryState = MemorySummaryState()
)

/**
 * Concurrency-safe, serialized [StateFlow] store for [WorldState].
 * Eliminates multi-coroutine partial-overwrite races by applying atomic pure reducers under a lock.
 */
class WorldStateStore(initial: WorldState = WorldState()) {
    private val lock = Any()
    private val _state = MutableStateFlow(initial)
    val state: StateFlow<WorldState> = _state.asStateFlow()

    val current: WorldState get() = _state.value

    fun update(nowMs: Long = System.currentTimeMillis(), reducer: (WorldState) -> WorldState): WorldState {
        synchronized(lock) {
            val prev = _state.value
            val next = reducer(prev).copy(version = prev.version + 1L, updatedAtMs = nowMs)
            _state.value = next
            return next
        }
    }

    fun reset(fresh: WorldState = WorldState()) {
        synchronized(lock) {
            _state.value = fresh
        }
    }
}
