package com.teyvat.companion.core.agent

import com.teyvat.companion.core.shizuku.GenshinScreenState
import com.teyvat.companion.core.shizuku.JevCombatSpecialist
import com.teyvat.companion.core.shizuku.NavPoint
import com.teyvat.companion.core.shizuku.ScreenStateSnapshot
import com.teyvat.companion.core.shizuku.UhidVirtualGamepad
import kotlin.math.abs
import kotlin.math.atan2

enum class SkillId(val zhLabel: String) {
    NAVIGATION("导航移动技能"),
    EXPLORATION("区域探索技能"),
    TARGET_SEARCH("局部目标搜索技能"),
    TARGET_IDENTIFICATION("目标身份核验技能"),
    INTERACTION("目标交互采集技能"),
    COMBAT("战斗清怪技能"),
    SURVIVAL("生存避险技能"),
    DIALOGUE("剧情对话技能"),
    PUZZLE("机关解谜技能"),
    RECOVERY("失败脱困恢复技能"),
    VERIFICATION("结果回执验证技能")
}

data class SkillRetryPolicy(
    val maxRetries: Int = 3,
    val backoffMs: Long = 300L,
    val switchStrategyAfterFailures: Int = 2
)

enum class SkillExecutionStatus {
    RUNNING,
    SUCCEEDED,
    FAILED,
    TIMED_OUT,
    PREEMPTED,
    CANCELLED,
    NEED_HUMAN
}

data class SkillTickOutput(
    val skillId: SkillId,
    val status: SkillExecutionStatus,
    val actionProposal: AgentActionProposal,
    val detail: String,
    val nextRecommendedSkill: SkillId? = null,
    val failureDiagnosis: FailureDiagnosis? = null
)

data class SkillExecutionContext(
    val world: WorldState,
    val navInput: NavigationCoreInput? = null,
    val screenSnapshot: ScreenStateSnapshot? = null,
    val verifier: OutcomeVerifier? = null,
    val memory: AgentMemorySystem,
    val navCore: UnifiedNavigationCore,
    val combatSpecialist: JevCombatSpecialist,
    val targetNode: VisibleWorldObject? = null,
    val nowMs: Long,
    val navigationDecision: NavigationCoreDecision? = null
)

/**
 * Composable Meso-Level Skill Contract (HFSM + Behavior Tree + TaskGraph unified interface).
 * Every skill defines explicit preconditions, expected observations, timeout, retry policy,
 * start/tick/interrupt/resume/cancel/recover lifecycle, and verifiable success/failure predicates.
 */
interface AgentSkill {
    val skillId: SkillId
    val expectedObservation: String
    val timeoutMs: Long
    val retryPolicy: SkillRetryPolicy
    val parameters: Map<String, String> get() = emptyMap()

    fun checkPreconditions(world: WorldState, nowMs: Long): Boolean
    fun isSuccess(world: WorldState, verifier: OutcomeVerifier?): Boolean
    fun isFailure(world: WorldState, elapsedMs: Long, attempts: Int): Boolean
    fun start(ctx: SkillExecutionContext)
    fun tick(ctx: SkillExecutionContext): SkillTickOutput
    fun interrupt(reason: String, ctx: SkillExecutionContext): InterruptedSkillFrame
    fun resume(frame: InterruptedSkillFrame, ctx: SkillExecutionContext)
    fun cancel(reason: String)
    fun recover(diagnosis: FailureDiagnosis, ctx: SkillExecutionContext): SkillTickOutput
    fun lastResult(): SkillExecutionStatus
}

abstract class BaseAgentSkill(
    override val skillId: SkillId,
    override val expectedObservation: String,
    override val timeoutMs: Long = 20_000L,
    override val retryPolicy: SkillRetryPolicy = SkillRetryPolicy()
) : AgentSkill {
    protected var startedAtMs: Long = 0L
    protected var ticksInSkill: Int = 0
    protected var retryCount: Int = 0
    protected var status: SkillExecutionStatus = SkillExecutionStatus.RUNNING

    override fun checkPreconditions(world: WorldState, nowMs: Long): Boolean =
        world.environment.screenState.value.isOpenWorldPlayable

    override fun isFailure(world: WorldState, elapsedMs: Long, attempts: Int): Boolean =
        elapsedMs > timeoutMs || attempts > retryPolicy.maxRetries

    override fun start(ctx: SkillExecutionContext) {
        startedAtMs = ctx.nowMs
        ticksInSkill = 0
        status = SkillExecutionStatus.RUNNING
    }

    override fun interrupt(reason: String, ctx: SkillExecutionContext): InterruptedSkillFrame {
        status = SkillExecutionStatus.PREEMPTED
        return InterruptedSkillFrame(
            skillId = skillId.name,
            savedStage = ctx.world.mission.targetStage,
            savedPosition = ctx.world.spatial.position.value,
            savedNote = reason,
            interruptedAtMs = ctx.nowMs
        )
    }

    override fun resume(frame: InterruptedSkillFrame, ctx: SkillExecutionContext) {
        status = SkillExecutionStatus.RUNNING
        startedAtMs = ctx.nowMs
    }

    override fun cancel(reason: String) {
        status = SkillExecutionStatus.CANCELLED
    }

    override fun recover(diagnosis: FailureDiagnosis, ctx: SkillExecutionContext): SkillTickOutput {
        retryCount++
        return SkillTickOutput(
            skillId = skillId,
            status = if (retryCount > retryPolicy.maxRetries) SkillExecutionStatus.FAILED else SkillExecutionStatus.RUNNING,
            actionProposal = AgentActionProposal.neutral(source = skillId.name, reason = diagnosis.explanation),
            detail = "恢复尝试 #$retryCount：${diagnosis.remedy.zhLabel}",
            nextRecommendedSkill = when (diagnosis.remedy) {
                ReflectionRemedy.RELOCALIZE, ReflectionRemedy.REPLAN_ROUTE, ReflectionRemedy.RECOVER_STAMINA -> SkillId.RECOVERY
                ReflectionRemedy.REOBSERVE -> SkillId.VERIFICATION
                else -> null
            },
            failureDiagnosis = diagnosis
        )
    }

    override fun lastResult(): SkillExecutionStatus = status
}

class NavigationSkill : BaseAgentSkill(SkillId.NAVIGATION, "位置稳定向目标区域推进", timeoutMs = 45_000L) {
    override fun isSuccess(world: WorldState, verifier: OutcomeVerifier?): Boolean =
        world.mission.targetStage != TargetAcquisitionStage.REACH_REGION

    override fun tick(ctx: SkillExecutionContext): SkillTickOutput {
        ticksInSkill++
        val navIn = ctx.navInput ?: return SkillTickOutput(
            skillId, SkillExecutionStatus.FAILED, AgentActionProposal.neutral(), "缺少导航输入"
        )
        val dec = ctx.navigationDecision ?: ctx.navCore.decide(navIn)
        val done = isSuccess(ctx.world, ctx.verifier)
        status = if (done) SkillExecutionStatus.SUCCEEDED else SkillExecutionStatus.RUNNING
        return SkillTickOutput(
            skillId = skillId,
            status = status,
            actionProposal = dec.arbitratedProposal,
            detail = dec.modeNote,
            nextRecommendedSkill = if (done) SkillId.TARGET_SEARCH else null
        )
    }
}

class ExplorationSkill : BaseAgentSkill(SkillId.EXPLORATION, "发现未探索扇区与新目标线索", timeoutMs = 25_000L) {
    private var sweepPhase = 0
    override fun isSuccess(world: WorldState, verifier: OutcomeVerifier?): Boolean =
        world.environment.visibleObjects.value.any { it.category == "RESOURCE" && !it.depleted }

    override fun tick(ctx: SkillExecutionContext): SkillTickOutput {
        ticksInSkill++
        sweepPhase = (sweepPhase + 1) % 6
        val rx = if (sweepPhase < 3) 0.55f else -0.55f
        val prop = AgentActionProposal(
            source = skillId.name, modeIndex = 0, modeLabel = "扇区探索扫描",
            lx = 0f, ly = -0.65f, rx = rx, holdMs = 220L, reason = "explore_sector_$sweepPhase"
        )
        val found = isSuccess(ctx.world, ctx.verifier)
        status = if (found) SkillExecutionStatus.SUCCEEDED else SkillExecutionStatus.RUNNING
        return SkillTickOutput(skillId, status, prop, "探索未搜索区域(扇区 $sweepPhase)", if (found) SkillId.TARGET_IDENTIFICATION else null)
    }
}

class TargetSearchSkill : BaseAgentSkill(SkillId.TARGET_SEARCH, "区域内扫描并定位未采集目标物", timeoutMs = 18_000L) {
    override fun isSuccess(world: WorldState, verifier: OutcomeVerifier?): Boolean =
        verifier?.lockedTargetNode != null ||
            world.mission.targetStage in setOf(TargetAcquisitionStage.APPROACH_TARGET, TargetAcquisitionStage.INTERACT)

    override fun tick(ctx: SkillExecutionContext): SkillTickOutput {
        ticksInSkill++
        ctx.memory.episodic.markSearched(ctx.world.spatial.position.value)
        if (isSuccess(ctx.world, ctx.verifier)) {
            status = SkillExecutionStatus.SUCCEEDED
            return SkillTickOutput(skillId, status, AgentActionProposal.neutral(skillId.name, "target_found"), "锁定区域内候选目标", SkillId.TARGET_IDENTIFICATION)
        }
        // Spiral scan within region without leaving the patch
        val scanRx = if ((ticksInSkill / 4) % 2 == 0) 0.62f else -0.42f
        val scanLy = if (ticksInSkill % 3 == 0) -0.55f else -0.25f
        val prop = AgentActionProposal(
            source = skillId.name, modeIndex = 0, modeLabel = "局部螺旋搜寻",
            lx = 0f, ly = scanLy, rx = scanRx, holdMs = 220L, reason = "local_search_tick_$ticksInSkill"
        )
        return SkillTickOutput(skillId, SkillExecutionStatus.RUNNING, prop, "局部搜索未采集目标(第${ticksInSkill}步)")
    }
}

class TargetIdentificationSkill : BaseAgentSkill(SkillId.TARGET_IDENTIFICATION, "确认目标身份与可交互距离", timeoutMs = 12_000L) {
    override fun isSuccess(world: WorldState, verifier: OutcomeVerifier?): Boolean =
        world.mission.targetStage == TargetAcquisitionStage.INTERACT

    override fun tick(ctx: SkillExecutionContext): SkillTickOutput {
        ticksInSkill++
        val node = ctx.targetNode ?: ctx.verifier?.lockedTargetNode
        if (node == null || node.depleted) {
            status = SkillExecutionStatus.FAILED
            return SkillTickOutput(skillId, status, AgentActionProposal.neutral(skillId.name, "no_valid_node"), "候选节点失效或已空，返回搜索", SkillId.TARGET_SEARCH)
        }
        val pos = ctx.world.spatial.position.value
        val dist = pos.distanceTo(node.position)
        if (dist <= 4.5f && node.interactable) {
            status = SkillExecutionStatus.SUCCEEDED
            return SkillTickOutput(skillId, status, AgentActionProposal.neutral(skillId.name, "ready_interact"), "目标身份确认：${node.label}(${node.id})，进入采集", SkillId.INTERACTION)
        }
        if (ctx.world.spatial.localObstacleScore.value >= 0.55f && ctx.navInput != null) {
            val avoidDec = ctx.navigationDecision ?: ctx.navCore.decide(ctx.navInput)
            return SkillTickOutput(skillId, SkillExecutionStatus.RUNNING, avoidDec.arbitratedProposal, "近距避障绕行中：${avoidDec.modeNote}")
        }
        val aimRad = atan2((node.position.y - pos.y).toDouble(), (node.position.x - pos.x).toDouble())
        val diffDeg = Math.toDegrees(UnifiedNavigationCore.normalizeAngle(aimRad - ctx.world.spatial.headingRad.value)).toFloat()
        val rx = (diffDeg / 45f).coerceIn(-0.80f, 0.80f)
        val ly = if (abs(diffDeg) > 55f) 0f else -0.80f
        val prop = AgentActionProposal(
            source = skillId.name, modeIndex = 0, modeLabel = "精准贴近目标",
            lx = 0f, ly = ly, rx = rx, holdMs = 180L, reason = "approach_${node.id}_dist_${dist.toInt()}"
        )
        return SkillTickOutput(skillId, SkillExecutionStatus.RUNNING, prop, "确认目标 ${node.label}(${node.id}) 并贴近(距 ${String.format(java.util.Locale.US, "%.1f", dist)}u)")
    }
}

class InteractionSkill : BaseAgentSkill(SkillId.INTERACTION, "触发 [X] 交互采集并转入回执验证", timeoutMs = 8_000L) {
    override fun isSuccess(world: WorldState, verifier: OutcomeVerifier?): Boolean =
        world.mission.targetStage == TargetAcquisitionStage.VERIFY_RESULT ||
            world.mission.targetStage == TargetAcquisitionStage.COMPLETE

    override fun tick(ctx: SkillExecutionContext): SkillTickOutput {
        ticksInSkill++
        val node = ctx.targetNode ?: ctx.verifier?.lockedTargetNode
        if (node == null) {
            status = SkillExecutionStatus.FAILED
            return SkillTickOutput(skillId, status, AgentActionProposal.neutral(skillId.name, "missing_target"), "无有效交互节点", SkillId.TARGET_SEARCH)
        }
        val prop = AgentActionProposal(
            source = skillId.name, modeIndex = 0, modeLabel = "采集交互[X]",
            lx = 0f, ly = 0f, rx = 0f, buttonsMask = UhidVirtualGamepad.BTN_X, holdMs = 140L,
            reason = "interact_${node.id}"
        )
        status = SkillExecutionStatus.SUCCEEDED
        return SkillTickOutput(skillId, status, prop, "向 ${node.label}(${node.id}) 发送交互 [X]", SkillId.VERIFICATION)
    }
}

class VerificationSkill : BaseAgentSkill(SkillId.VERIFICATION, "核验真实回执与背包数量增量", timeoutMs = 6_000L) {
    override fun isSuccess(world: WorldState, verifier: OutcomeVerifier?): Boolean =
        verifier?.stage != TargetAcquisitionStage.VERIFY_RESULT

    override fun tick(ctx: SkillExecutionContext): SkillTickOutput {
        ticksInSkill++
        val done = isSuccess(ctx.world, ctx.verifier)
        status = if (done) SkillExecutionStatus.SUCCEEDED else SkillExecutionStatus.RUNNING
        return SkillTickOutput(
            skillId = skillId,
            status = status,
            actionProposal = AgentActionProposal.neutral(skillId.name, "wait_verify_receipt"),
            detail = if (done) "回执核验完成" else "等待交互回执核验(${ticksInSkill}步)..."
        )
    }
}

class CombatSkill : BaseAgentSkill(SkillId.COMBAT, "安全击退或清除干扰敌人", timeoutMs = 30_000L) {
    override fun isSuccess(world: WorldState, verifier: OutcomeVerifier?): Boolean =
        !world.environment.combatEngaged.value

    override fun tick(ctx: SkillExecutionContext): SkillTickOutput {
        ticksInSkill++
        val snap = ctx.screenSnapshot ?: ScreenStateSnapshot(
            state = ctx.world.environment.screenState.value,
            confidence = ctx.world.environment.screenState.confidence,
            controlMode = ctx.world.environment.controlMode.value,
            combatEngaged = ctx.world.environment.combatEngaged.value,
            combatScore = ctx.world.environment.combatScore.value,
            enemyDirectionHint = ctx.world.environment.enemyDirectionHint.value,
            activeHpRatio = ctx.world.player.hpRatio.value,
            skillEReady = ctx.world.player.skillEReady.value,
            burstQReady = ctx.world.player.burstQReady.value
        )
        val dec = ctx.combatSpecialist.decide(snap)
        val prop = AgentActionProposal(
            source = skillId.name, modeIndex = 9, modeLabel = dec.action.labelZh,
            lx = dec.lx, ly = dec.ly, rx = dec.rx, rt = dec.rt, dpad = dec.dpad,
            buttonsMask = dec.buttonsMask, holdMs = dec.holdMs, reason = dec.detail
        )
        val cleared = !ctx.world.environment.combatEngaged.value
        status = if (cleared) SkillExecutionStatus.SUCCEEDED else SkillExecutionStatus.RUNNING
        return SkillTickOutput(skillId, status, prop, "战斗专家：${dec.detail}")
    }
}

class SurvivalSkill : BaseAgentSkill(SkillId.SURVIVAL, "脱离危险区、切高血队友或恢复体力", timeoutMs = 15_000L) {
    override fun isSuccess(world: WorldState, verifier: OutcomeVerifier?): Boolean =
        world.player.hpRatio.value >= 0.35f && !world.environment.combatEngaged.value && world.player.staminaRatio.value >= 0.45f

    override fun tick(ctx: SkillExecutionContext): SkillTickOutput {
        ticksInSkill++
        val hp = ctx.world.player.hpRatio.value
        val stam = ctx.world.player.staminaRatio.value
        val prop = when {
            hp < 0.30f && ctx.world.environment.combatEngaged.value -> {
                // Swap to healthiest teammate or dodge away — NEVER loot!
                AgentActionProposal(
                    source = skillId.name, modeIndex = 9, modeLabel = "残血生存闪避/切盾",
                    lx = if (ticksInSkill % 2 == 0) 0.75f else -0.75f,
                    ly = 0.55f, rx = 0f, rt = if (ctx.world.player.skillEReady.value) 1f else 0f,
                    buttonsMask = if (stam > 0.30f) UhidVirtualGamepad.BTN_RB else 0,
                    holdMs = 200L, reason = "survival_evade_hp_${(hp * 100).toInt()}"
                )
            }
            stam < 0.45f -> AgentActionProposal.neutral(skillId.name, "recover_stamina_${(stam * 100).toInt()}")
            else -> AgentActionProposal(
                source = skillId.name, modeIndex = 9, modeLabel = "脱险撤离",
                lx = 0f, ly = -0.80f, rx = 0.45f, holdMs = 200L, reason = "survival_disengage"
            )
        }
        val safe = isSuccess(ctx.world, ctx.verifier)
        status = if (safe) SkillExecutionStatus.SUCCEEDED else SkillExecutionStatus.RUNNING
        return SkillTickOutput(skillId, status, prop, "生存优先接管(HP=${(hp * 100).toInt()}%, 体=${(stam * 100).toInt()}%)")
    }
}

class DialogueSkill : BaseAgentSkill(SkillId.DIALOGUE, "安全推进 NPC 对话并返回大世界", timeoutMs = 15_000L) {
    override fun checkPreconditions(world: WorldState, nowMs: Long): Boolean =
        world.environment.screenState.value == GenshinScreenState.DIALOG_NPC

    override fun isSuccess(world: WorldState, verifier: OutcomeVerifier?): Boolean =
        world.environment.screenState.value.isOpenWorldPlayable

    override fun tick(ctx: SkillExecutionContext): SkillTickOutput {
        ticksInSkill++
        val prop = AgentActionProposal(
            source = skillId.name, modeIndex = 0, modeLabel = "推进剧情对话",
            buttonsMask = UhidVirtualGamepad.BTN_B, holdMs = 120L, reason = "advance_npc_dialog"
        )
        return SkillTickOutput(skillId, if (isSuccess(ctx.world, ctx.verifier)) SkillExecutionStatus.SUCCEEDED else SkillExecutionStatus.RUNNING, prop, "推进 NPC 对话")
    }
}

class PuzzleSkill : BaseAgentSkill(SkillId.PUZZLE, "检测机关并保守交互，不支持的复杂谜题请求人工", timeoutMs = 12_000L) {
    override fun isSuccess(world: WorldState, verifier: OutcomeVerifier?): Boolean =
        world.environment.visibleObjects.value.none { it.category == "MECHANISM" && it.interactable }

    override fun tick(ctx: SkillExecutionContext): SkillTickOutput {
        ticksInSkill++
        val mech = ctx.world.environment.visibleObjects.value.firstOrNull { it.category == "MECHANISM" && it.interactable }
        if (mech == null) {
            status = SkillExecutionStatus.SUCCEEDED
            return SkillTickOutput(skillId, status, AgentActionProposal.neutral(skillId.name, "no_mechanism"), "无待处理机关")
        }
        if (ticksInSkill > 3) {
            status = SkillExecutionStatus.NEED_HUMAN
            return SkillTickOutput(skillId, status, AgentActionProposal.neutral(skillId.name, "complex_puzzle"), "复杂机关超出当前技能范围，请求人工介入")
        }
        val prop = AgentActionProposal(
            source = skillId.name, modeIndex = 0, modeLabel = "基础机关交互[X]",
            buttonsMask = UhidVirtualGamepad.BTN_X, holdMs = 140L, reason = "puzzle_interact_${mech.id}"
        )
        return SkillTickOutput(skillId, SkillExecutionStatus.RUNNING, prop, "尝试基础机关交互：${mech.label}")
    }
}

class RecoverySkill : BaseAgentSkill(SkillId.RECOVERY, "根据失败反思结果执行脱困、重定位或重规划", timeoutMs = 12_000L) {
    private var strategyIdx = 0

    override fun checkPreconditions(world: WorldState, nowMs: Long): Boolean = true

    override fun isSuccess(world: WorldState, verifier: OutcomeVerifier?): Boolean =
        world.spatial.localRevisitDensity < 0.45f && !world.player.isFlowBlocked.value &&
            world.spatial.isLocationTrusted(world.updatedAtMs)

    override fun tick(ctx: SkillExecutionContext): SkillTickOutput {
        ticksInSkill++
        val diag = FailureReflection.diagnose(ctx.world, nowMs = ctx.nowMs)
        ctx.memory.episodic.failureHistory.add(diag)
        val dirBucket = ((Math.toDegrees(ctx.world.spatial.headingRad.value).toInt() + 360) / 45) % 8
        val failCount = ctx.memory.episodic.recordRouteFailure(ctx.world.spatial.position.value, dirBucket)
        // Never repeat the exact same failed recovery direction: rotate strategy based on failure memory!
        strategyIdx = (strategyIdx + failCount) % 4
        val prop = when (diag.remedy) {
            ReflectionRemedy.RELOCALIZE, ReflectionRemedy.REOBSERVE, ReflectionRemedy.RECOVER_STAMINA ->
                AgentActionProposal.neutral(skillId.name, diag.remedy.name)
            ReflectionRemedy.REQUEST_HUMAN -> {
                status = SkillExecutionStatus.NEED_HUMAN
                return SkillTickOutput(skillId, status, AgentActionProposal.neutral(skillId.name, "need_human"), diag.explanation, failureDiagnosis = diag)
            }
            else -> {
                val turnDir = when (strategyIdx) {
                    0 -> -0.85f
                    1 -> 0.85f
                    2 -> -0.60f
                    else -> 0.60f
                }
                AgentActionProposal(
                    source = skillId.name, modeIndex = if (turnDir < 0) 1 else 2, modeLabel = "反思策略脱困(#$strategyIdx)",
                    lx = turnDir * 0.4f, ly = if (ticksInSkill <= 2) 0.45f else -0.75f, rx = turnDir,
                    holdMs = 220L, reason = "recovery_${diag.category.name}_strat_$strategyIdx"
                )
            }
        }
        val done = ticksInSkill >= 3 && isSuccess(ctx.world, ctx.verifier)
        status = if (done) SkillExecutionStatus.SUCCEEDED else SkillExecutionStatus.RUNNING
        return SkillTickOutput(skillId, status, prop, "失败反思[${diag.category.zhLabel}]→${diag.remedy.zhLabel}(策略#$strategyIdx)", failureDiagnosis = diag)
    }
}

/**
 * Meso-Level Skill Manager with Preemption, Pause/Resume Stack, Failure Memory & Loop Guard.
 */
class SkillManager(
    private val eventBus: UnifiedEventBus? = null
) {
    private val skills: Map<SkillId, AgentSkill> = mapOf(
        SkillId.NAVIGATION to NavigationSkill(),
        SkillId.EXPLORATION to ExplorationSkill(),
        SkillId.TARGET_SEARCH to TargetSearchSkill(),
        SkillId.TARGET_IDENTIFICATION to TargetIdentificationSkill(),
        SkillId.INTERACTION to InteractionSkill(),
        SkillId.COMBAT to CombatSkill(),
        SkillId.SURVIVAL to SurvivalSkill(),
        SkillId.DIALOGUE to DialogueSkill(),
        SkillId.PUZZLE to PuzzleSkill(),
        SkillId.RECOVERY to RecoverySkill(),
        SkillId.VERIFICATION to VerificationSkill()
    )

    var activeSkillId: SkillId = SkillId.NAVIGATION
        private set
    private var activeSkillStartMs: Long = 0L
    private var totalRecoveryCalls: Int = 0

    fun getSkill(id: SkillId): AgentSkill = skills.getValue(id)

    fun supportedSkillIds(): Set<SkillId> = skills.keys

    fun reset(initialSkill: SkillId = SkillId.NAVIGATION, nowMs: Long = 0L) {
        activeSkillId = initialSkill
        activeSkillStartMs = nowMs
        totalRecoveryCalls = 0
        skills.values.forEach { it.cancel("reset") }
    }

    /**
     * Selects or preempts the active skill based on global risk, localization health,
     * receipt verification, and the 7-stage target pipeline, preserving paused skills on the stack!
     */
    fun dispatchTick(ctx: SkillExecutionContext): SkillTickOutput {
        val w = ctx.world
        val desiredSkill = selectHighestPrioritySkill(w, ctx.verifier, ctx.nowMs, ctx.memory.working)

        if (desiredSkill != activeSkillId) {
            val current = skills.getValue(activeSkillId)
            val isPreemption = desiredSkill in setOf(SkillId.SURVIVAL, SkillId.COMBAT, SkillId.RECOVERY, SkillId.DIALOGUE)
            val wasPreempting = activeSkillId in setOf(SkillId.SURVIVAL, SkillId.COMBAT, SkillId.RECOVERY, SkillId.DIALOGUE)
            if (isPreemption && !wasPreempting) {
                val frame = current.interrupt("被 ${desiredSkill.zhLabel} 抢占", ctx)
                ctx.memory.episodic.pushInterrupted(frame)
                eventBus?.emit("SKILL", "SKILL_PREEMPTED", "${activeSkillId.zhLabel} 暂停入栈 → ${desiredSkill.zhLabel}", nowMs = ctx.nowMs)
            }
            activeSkillId = desiredSkill
            activeSkillStartMs = ctx.nowMs
            val paused = if (wasPreempting && !isPreemption) ctx.memory.episodic.popInterrupted() else null
            if (paused?.skillId == desiredSkill.name) {
                skills.getValue(desiredSkill).resume(paused, ctx)
                eventBus?.emit("SKILL", "SKILL_RESUMED", "风险解除，恢复原技能：${desiredSkill.zhLabel}", nowMs = ctx.nowMs)
            } else {
                skills.getValue(desiredSkill).start(ctx)
            }
            if (desiredSkill == SkillId.RECOVERY) totalRecoveryCalls++
            eventBus?.emit("SKILL", "SKILL_SWITCH", "激活技能：${desiredSkill.zhLabel}", nowMs = ctx.nowMs)
        }

        val active = skills.getValue(activeSkillId)
        val out = active.tick(ctx)

        // If a preempting skill finished cleanly, verify & pop the interrupted skill from the pause stack!
        if (out.status == SkillExecutionStatus.SUCCEEDED) {
            ctx.memory.longTerm.recordSkillOutcome(activeSkillId.name, true, ctx.nowMs - activeSkillStartMs)
            if (activeSkillId in setOf(SkillId.SURVIVAL, SkillId.COMBAT, SkillId.RECOVERY, SkillId.DIALOGUE)) {
                val resumed = ctx.memory.episodic.popInterrupted()
                if (resumed != null) {
                    val resumeId = runCatching { SkillId.valueOf(resumed.skillId) }.getOrDefault(SkillId.NAVIGATION)
                    activeSkillId = resumeId
                    activeSkillStartMs = ctx.nowMs
                    skills.getValue(resumeId).resume(resumed, ctx)
                    eventBus?.emit("SKILL", "SKILL_RESUMED", "风险解除，恢复原技能：${resumeId.zhLabel}", nowMs = ctx.nowMs)
                }
            }
        } else if (out.status == SkillExecutionStatus.FAILED || out.status == SkillExecutionStatus.TIMED_OUT) {
            ctx.memory.longTerm.recordSkillOutcome(activeSkillId.name, false, ctx.nowMs - activeSkillStartMs)
        }
        return out
    }

    private fun selectHighestPrioritySkill(world: WorldState, verifier: OutcomeVerifier?, nowMs: Long, memory: WorkingMemory): SkillId {
        // 1. Global Survival Priority (critical HP in combat OR critically low stamina in hazard)
        if (world.player.hpRatio.value < 0.30f && (world.environment.combatEngaged.value || world.environment.combatScore.value >= 0.35f)) {
            return SkillId.SURVIVAL
        }
        // 2. Non-playable dialogue handling
        if (world.environment.screenState.value == GenshinScreenState.DIALOG_NPC) {
            return SkillId.DIALOGUE
        }
        // 3. Localization lost or navigation blocked/looping -> RecoverySkill
        //    Note: revisitDensity loop guard applies ONLY during macro region navigation (REACH_REGION),
        //    NOT during intentional close-range target search / verification / adjacent harvesting!
        val curStage = verifier?.stage ?: world.mission.targetStage
        // Nearby cells also contain normal forward travel. Require poor displacement before preempting.
        val navLoopDetected = curStage == TargetAcquisitionStage.REACH_REGION &&
            world.spatial.localRevisitDensity >= 0.70f && memory.netDisplacement(12) < 6f
        if (!world.spatial.isLocationTrusted(nowMs) ||
            world.player.isFlowBlocked.value ||
            navLoopDetected
        ) {
            return SkillId.RECOVERY
        }
        // 4. Combat interruption when HP is healthy
        if (world.environment.combatEngaged.value) {
            return SkillId.COMBAT
        }
        // 5. Strict 7-stage target acquisition & verification pipeline
        return when (verifier?.stage ?: world.mission.targetStage) {
            TargetAcquisitionStage.VERIFY_RESULT -> SkillId.VERIFICATION
            TargetAcquisitionStage.INTERACT -> SkillId.INTERACTION
            TargetAcquisitionStage.IDENTIFY_TARGET,
            TargetAcquisitionStage.APPROACH_TARGET -> SkillId.TARGET_IDENTIFICATION
            TargetAcquisitionStage.SEARCH_TARGET -> SkillId.TARGET_SEARCH
            TargetAcquisitionStage.REACH_REGION -> SkillId.NAVIGATION
            TargetAcquisitionStage.COMPLETE -> SkillId.VERIFICATION
        }
    }
}
