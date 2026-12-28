package com.teyvat.companion.core.agent

import com.teyvat.companion.core.shizuku.UhidVirtualGamepad
import com.teyvat.companion.core.shizuku.GenshinControlMode
import com.teyvat.companion.core.shizuku.GenshinScreenState

/** Compare physical commands only. Diagnostic labels and telemetry never change control. */
fun AgentActionProposal.sameCommand(other: AgentActionProposal) =
    lx == other.lx && ly == other.ly && rx == other.rx && rt == other.rt &&
        dpad == other.dpad && buttonsMask == other.buttonsMask && holdMs == other.holdMs

/**
 * Safety & permission context evaluated by [ActionGate] before ANY actuation reaches an executor.
 */
data class ActionGateContext(
    val lease: ControlLease?,
    val isAppForeground: Boolean,
    val screenState: GenshinScreenState,
    val screenConfidence: Float,
    val controlMode: GenshinControlMode,
    val gamepadConnected: Boolean,
    val observationTimestampMs: Long,
    val nowMs: Long,
    val maxObservationAgeMs: Long = 1_500L,
    val minConfidence: Float = 0.45f,
    val allowResourceSpend: Boolean = false,
    val allowTouchFallback: Boolean = false,
    val allowUiActionsOnNonPlayable: Boolean = false
)

/**
 * Unified safety boundary preventing stale observations, cancelled/wrong sessions, low-confidence
 * frames, UNKNOWN screens, foreground loss, or unauthorized resource spend from executing actions.
 */
class ActionGate(
    private val leaseManager: ControlLeaseManager,
    private val eventBus: UnifiedEventBus? = null
) {
    fun evaluate(
        rawProposal: AgentActionProposal,
        arbitratedProposal: AgentActionProposal,
        ctx: ActionGateContext
    ): GatedActionDecision {
        val passed = mutableListOf<String>()
        val overridden = !rawProposal.sameCommand(arbitratedProposal)

        fun reject(reason: String): GatedActionDecision {
            eventBus?.emit("GATE", "ACTION_REJECTED", reason, mapOf("source" to arbitratedProposal.source), ctx.nowMs)
            return GatedActionDecision(
                allowed = false,
                rawProposal = rawProposal,
                executedAction = AgentActionProposal.neutral(source = "action_gate", reason = reason),
                overriddenByRules = true,
                rejectionReason = reason,
                gateChecksPassed = passed
            )
        }

        // 1. Exclusive control lease verification (prevents stale/cancelled coroutines acting)
        if (!leaseManager.isValid(ctx.lease)) {
            return reject("控制权租约已失效或被抢占")
        }
        passed.add("lease_valid")

        if (!ctx.screenConfidence.isFinite() || !arbitratedProposal.confidence.isFinite() ||
            !arbitratedProposal.lx.isFinite() || !arbitratedProposal.ly.isFinite() ||
            !arbitratedProposal.rx.isFinite() || !arbitratedProposal.rt.isFinite()
        ) return reject("无效的摇杆或置信度数值")

        // 2. Foreground check (never fire blind gamepad inputs into other apps)
        if (!ctx.isAppForeground || ctx.screenState == GenshinScreenState.NOT_IN_GENSHIN) {
            return reject("目标应用未处于前台")
        }
        passed.add("foreground_ok")

        // 3. Observation freshness check (reject expired frames)
        val ageMs = (ctx.nowMs - ctx.observationTimestampMs).coerceAtLeast(0L)
        if (ctx.observationTimestampMs <= 0L || ctx.nowMs < ctx.observationTimestampMs || ageMs > ctx.maxObservationAgeMs) {
            return reject("观测帧已过期 (${ageMs}ms > ${ctx.maxObservationAgeMs}ms)")
        }
        passed.add("obs_fresh")

        // 4. Screen perception confidence check
        if (ctx.screenConfidence < ctx.minConfidence) {
            return reject("画面分类置信度过低 (${String.format(java.util.Locale.US, "%.2f", ctx.screenConfidence)})")
        }
        passed.add("confidence_ok")

        // 5. UNKNOWN / destructive UI safety guard
        if (ctx.screenState == GenshinScreenState.UNKNOWN) {
            return reject("未知界面禁止盲目确认或移动操作")
        }
        if (ctx.screenState == GenshinScreenState.REVIVE_FOOD && with(arbitratedProposal) {
                !ctx.gamepadConnected || ctx.controlMode != GenshinControlMode.XBOX_GAMEPAD ||
                    buttonsMask != UhidVirtualGamepad.BTN_A || dpad != 0 ||
                    lx != 0f || ly != 0f || rx != 0f || rt != 0f
            }) return reject("复苏食物框仅允许手柄 A 取消")
        if (arbitratedProposal.isDestructiveUiAction) {
            return reject("拒绝高风险不可逆 UI 操作")
        }
        if (!ctx.screenState.isOpenWorldPlayable && !ctx.allowUiActionsOnNonPlayable) {
            return reject("非大世界状态 (${ctx.screenState.labelZh}) 拒绝运动控制")
        }
        passed.add("screen_state_ok")

        // 6. Control mode vs gamepad hardware consistency check
        if (ctx.screenState == GenshinScreenState.OPEN_WORLD_GAMEPAD && !ctx.gamepadConnected && !ctx.allowTouchFallback) {
            return reject("界面为手柄模式但虚拟手柄未连接")
        }
        if (ctx.screenState == GenshinScreenState.OPEN_WORLD_TOUCH && ctx.controlMode == GenshinControlMode.TOUCH_SCREEN &&
            !ctx.allowTouchFallback && !ctx.allowUiActionsOnNonPlayable
        ) {
            return reject("当前为触屏模式且未授权触屏动作")
        }
        passed.add("control_mode_ok")

        // 7. Resource spending authorization check (e.g., resin/primogem/item consumption)
        if (arbitratedProposal.requiresResourceSpend && !ctx.allowResourceSpend) {
            return reject("未授权消耗游戏资源的操作")
        }
        passed.add("auth_ok")

        // Clamp analog stick values strictly into [-1, 1] and rt into [0, 1]
        val clamped = arbitratedProposal.copy(
            lx = arbitratedProposal.lx.coerceIn(-1f, 1f),
            ly = arbitratedProposal.ly.coerceIn(-1f, 1f),
            rx = arbitratedProposal.rx.coerceIn(-1f, 1f),
            rt = arbitratedProposal.rt.coerceIn(0f, 1f),
            holdMs = arbitratedProposal.holdMs.coerceIn(0L, 1_500L)
        )
        return GatedActionDecision(
            allowed = true,
            rawProposal = rawProposal,
            executedAction = clamped,
            overriddenByRules = overridden || clamped != arbitratedProposal,
            rejectionReason = null,
            gateChecksPassed = passed
        )
    }
}
