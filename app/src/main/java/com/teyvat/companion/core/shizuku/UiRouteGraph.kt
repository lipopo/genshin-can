package com.teyvat.companion.core.shizuku

import java.io.File
import java.util.Locale

/**
 * Phase A — Deterministic UI Route Graph, Pre/Post Transition Verifier & Persistent Route Ledger.
 *
 * Strictly separates discrete, patch-sensitive UI protocol routing (startup door, Welkin, reconnect,
 * Touch -> Xbox Gamepad switch, menu dismissal, death revive) from neural continuous control (JEV-MoE).
 * Every UI action is paired with an explicit expected post-state assertion, audited via
 * [UiTransitionVerifier], and persisted in [UiRouteMemoryStore] so UI drift triggers safe
 * escalation (`NEED_HUMAN`) instead of blind looping.
 */
enum class UiRouteId(
    val labelZh: String,
    val fromStates: Set<GenshinScreenState>,
    val expectedNextStates: Set<GenshinScreenState>,
    val expectedControlMode: GenshinControlMode? = null,
    val maxConsecutiveFailures: Int = 3
) {
    TITLE_TO_OPEN_WORLD(
        labelZh = "登录开门进入大世界",
        fromStates = setOf(GenshinScreenState.TITLE_OR_DOOR),
        expectedNextStates = setOf(
            GenshinScreenState.OPEN_WORLD_GAMEPAD,
            GenshinScreenState.OPEN_WORLD_TOUCH,
            GenshinScreenState.LOADING_SCREEN,
            GenshinScreenState.WELKIN_MOON
        ),
        maxConsecutiveFailures = 4
    ),
    WELKIN_DISMISS(
        labelZh = "领取空月祝福",
        fromStates = setOf(GenshinScreenState.WELKIN_MOON),
        expectedNextStates = setOf(
            GenshinScreenState.OPEN_WORLD_GAMEPAD,
            GenshinScreenState.OPEN_WORLD_TOUCH,
            GenshinScreenState.REWARD_POPUP,
            GenshinScreenState.LOADING_SCREEN
        ),
        maxConsecutiveFailures = 3
    ),
    REWARD_DISMISS(
        labelZh = "关闭奖励/系统弹窗",
        fromStates = setOf(GenshinScreenState.REWARD_POPUP),
        expectedNextStates = setOf(
            GenshinScreenState.OPEN_WORLD_GAMEPAD,
            GenshinScreenState.OPEN_WORLD_TOUCH,
            GenshinScreenState.DIALOG_NPC,
            GenshinScreenState.PAIMON_MENU
        ),
        maxConsecutiveFailures = 3
    ),
    REVIVE_FOOD_CANCEL(
        labelZh = "取消复苏食物弹窗",
        fromStates = setOf(GenshinScreenState.REVIVE_FOOD),
        expectedNextStates = setOf(
            GenshinScreenState.OPEN_WORLD_GAMEPAD,
            GenshinScreenState.OPEN_WORLD_TOUCH
        ),
        maxConsecutiveFailures = 2
    ),
    DEATH_REVIVE_CONFIRM(
        labelZh = "队伍全灭自动复苏",
        fromStates = setOf(GenshinScreenState.DEATH_REVIVE),
        expectedNextStates = setOf(
            GenshinScreenState.LOADING_SCREEN,
            GenshinScreenState.OPEN_WORLD_GAMEPAD,
            GenshinScreenState.OPEN_WORLD_TOUCH
        ),
        maxConsecutiveFailures = 3
    ),
    DIALOG_ADVANCE(
        labelZh = "推进 NPC/剧情对话",
        fromStates = setOf(GenshinScreenState.DIALOG_NPC),
        expectedNextStates = setOf(
            GenshinScreenState.OPEN_WORLD_GAMEPAD,
            GenshinScreenState.OPEN_WORLD_TOUCH,
            GenshinScreenState.REWARD_POPUP,
            GenshinScreenState.LOADING_SCREEN
        ),
        maxConsecutiveFailures = 6
    ),
    EXIT_OVERLAY_MENU(
        labelZh = "退出菜单/地图/手册返回大世界",
        fromStates = setOf(
            GenshinScreenState.PAIMON_MENU,
            GenshinScreenState.SETTINGS_SCREEN,
            GenshinScreenState.WORLD_MAP,
            GenshinScreenState.ADVENTURER_HANDBOOK
        ),
        expectedNextStates = setOf(
            GenshinScreenState.OPEN_WORLD_GAMEPAD,
            GenshinScreenState.OPEN_WORLD_TOUCH,
            GenshinScreenState.PAIMON_MENU
        ),
        maxConsecutiveFailures = 3
    ),
    TOUCH_OPEN_PAIMON(
        labelZh = "触屏大世界打开派蒙菜单",
        fromStates = setOf(GenshinScreenState.OPEN_WORLD_TOUCH),
        expectedNextStates = setOf(
            GenshinScreenState.PAIMON_MENU,
            GenshinScreenState.OPEN_WORLD_GAMEPAD
        ),
        maxConsecutiveFailures = 3
    ),
    PAIMON_OPEN_SETTINGS(
        labelZh = "派蒙菜单进入设置",
        fromStates = setOf(GenshinScreenState.PAIMON_MENU),
        expectedNextStates = setOf(GenshinScreenState.SETTINGS_SCREEN),
        maxConsecutiveFailures = 3
    ),
    SETTINGS_SWITCH_TO_GAMEPAD(
        labelZh = "设置→控制→切换 Xbox 手柄",
        fromStates = setOf(GenshinScreenState.SETTINGS_SCREEN),
        expectedNextStates = setOf(GenshinScreenState.SETTINGS_SCREEN),
        expectedControlMode = GenshinControlMode.XBOX_GAMEPAD,
        maxConsecutiveFailures = 3
    ),
    SETTINGS_EXIT_TO_PAIMON(
        labelZh = "手柄设置页退出返回派蒙/大世界",
        fromStates = setOf(GenshinScreenState.SETTINGS_SCREEN),
        expectedNextStates = setOf(
            GenshinScreenState.PAIMON_MENU,
            GenshinScreenState.OPEN_WORLD_GAMEPAD
        ),
        maxConsecutiveFailures = 3
    ),
    PAIMON_EXIT_TO_GAMEPAD(
        labelZh = "派蒙菜单退出返回手柄大世界",
        fromStates = setOf(GenshinScreenState.PAIMON_MENU),
        expectedNextStates = setOf(GenshinScreenState.OPEN_WORLD_GAMEPAD),
        expectedControlMode = GenshinControlMode.XBOX_GAMEPAD,
        maxConsecutiveFailures = 3
    );

    companion object {
        fun forBlockingState(state: GenshinScreenState): UiRouteId? = when (state) {
            GenshinScreenState.TITLE_OR_DOOR -> TITLE_TO_OPEN_WORLD
            GenshinScreenState.WELKIN_MOON -> WELKIN_DISMISS
            GenshinScreenState.REWARD_POPUP -> REWARD_DISMISS
            GenshinScreenState.REVIVE_FOOD -> REVIVE_FOOD_CANCEL
            GenshinScreenState.DEATH_REVIVE -> DEATH_REVIVE_CONFIRM
            GenshinScreenState.DIALOG_NPC -> DIALOG_ADVANCE
            GenshinScreenState.PAIMON_MENU,
            GenshinScreenState.SETTINGS_SCREEN,
            GenshinScreenState.WORLD_MAP,
            GenshinScreenState.ADVENTURER_HANDBOOK -> EXIT_OVERLAY_MENU
            else -> null
        }
    }
}

enum class TransitionVerdict(val isSuccess: Boolean, val countsAsFailure: Boolean) {
    VERIFIED_SUCCESS(isSuccess = true, countsAsFailure = false),
    IN_PROGRESS_TRANSITION(isSuccess = false, countsAsFailure = false),
    NO_STATE_CHANGE(isSuccess = false, countsAsFailure = true),
    UNEXPECTED_STATE(isSuccess = false, countsAsFailure = true),
    LOST_FOREGROUND(isSuccess = false, countsAsFailure = true),
    CAPTURE_FAILED(isSuccess = false, countsAsFailure = true)
}

data class UiTransitionAudit(
    val routeId: UiRouteId,
    val beforeState: GenshinScreenState,
    val beforeControlMode: GenshinControlMode,
    val afterState: GenshinScreenState?,
    val afterControlMode: GenshinControlMode?,
    val verdict: TransitionVerdict,
    val latencyMs: Long,
    val reasonZh: String
)

/**
 * Pure pre/post verifier for discrete UI transitions (100% JVM unit-testable).
 */
object UiTransitionVerifier {
    fun evaluate(
        routeId: UiRouteId,
        before: ScreenStateSnapshot,
        after: ScreenStateSnapshot?,
        foregroundAfter: Boolean,
        latencyMs: Long
    ): UiTransitionAudit {
        if (!foregroundAfter) {
            return UiTransitionAudit(
                routeId = routeId,
                beforeState = before.state,
                beforeControlMode = before.controlMode,
                afterState = after?.state,
                afterControlMode = after?.controlMode,
                verdict = TransitionVerdict.LOST_FOREGROUND,
                latencyMs = latencyMs,
                reasonZh = "执行「${routeId.labelZh}」后游戏离开前台"
            )
        }
        if (after == null) {
            return UiTransitionAudit(
                routeId = routeId,
                beforeState = before.state,
                beforeControlMode = before.controlMode,
                afterState = null,
                afterControlMode = null,
                verdict = TransitionVerdict.CAPTURE_FAILED,
                latencyMs = latencyMs,
                reasonZh = "执行「${routeId.labelZh}」后采帧失败，无法核验结果"
            )
        }

        val stateMatched = after.state in routeId.expectedNextStates
        val modeMatched = routeId.expectedControlMode == null || after.controlMode == routeId.expectedControlMode
        if (stateMatched && modeMatched) {
            return UiTransitionAudit(
                routeId = routeId,
                beforeState = before.state,
                beforeControlMode = before.controlMode,
                afterState = after.state,
                afterControlMode = after.controlMode,
                verdict = TransitionVerdict.VERIFIED_SUCCESS,
                latencyMs = latencyMs,
                reasonZh = "已核验：${before.state.labelZh} → ${after.state.labelZh} (${latencyMs}ms)"
            )
        }

        if (after.state == GenshinScreenState.LOADING_SCREEN ||
            after.state == GenshinScreenState.RECONNECTING_SERVER
        ) {
            return UiTransitionAudit(
                routeId = routeId,
                beforeState = before.state,
                beforeControlMode = before.controlMode,
                afterState = after.state,
                afterControlMode = after.controlMode,
                verdict = TransitionVerdict.IN_PROGRESS_TRANSITION,
                latencyMs = latencyMs,
                reasonZh = "界面切换加载中：${after.state.labelZh}"
            )
        }

        if (after.state == before.state && after.controlMode == before.controlMode) {
            return UiTransitionAudit(
                routeId = routeId,
                beforeState = before.state,
                beforeControlMode = before.controlMode,
                afterState = after.state,
                afterControlMode = after.controlMode,
                verdict = TransitionVerdict.NO_STATE_CHANGE,
                latencyMs = latencyMs,
                reasonZh = "无画面变化（仍停留 ${after.state.labelZh}/${after.controlMode.name}），疑似坐标漂移或输入未生效"
            )
        }

        return UiTransitionAudit(
            routeId = routeId,
            beforeState = before.state,
            beforeControlMode = before.controlMode,
            afterState = after.state,
            afterControlMode = after.controlMode,
            verdict = TransitionVerdict.UNEXPECTED_STATE,
            latencyMs = latencyMs,
            reasonZh = "非预期跳转：${before.state.labelZh} → ${after.state.labelZh}/${after.controlMode.name}"
        )
    }
}

data class UiRouteStats(
    val routeId: UiRouteId,
    val screenProfile: String,
    val attempts: Int = 0,
    val verifiedSuccess: Int = 0,
    val noChangeCount: Int = 0,
    val unexpectedCount: Int = 0,
    val consecutiveFailures: Int = 0,
    val emaLatencyMs: Float = 0f,
    val lastVerifiedEpochMs: Long = 0L,
    val lastFailReason: String = ""
) {
    val successRate: Float
        get() = if (attempts > 0) verifiedSuccess.toFloat() / attempts.toFloat() else 0f

    val isDriftTripped: Boolean
        get() = consecutiveFailures >= routeId.maxConsecutiveFailures
}

/**
 * Persistent CSV ledger of UI route execution reliability, EMA latency, and UI drift detection.
 * Keyed by `(UiRouteId, screenProfile)` such as `2560x1600`.
 */
class UiRouteMemoryStore(private val file: File?) {
    private val stats = LinkedHashMap<String, UiRouteStats>()

    init {
        load()
    }

    private fun key(routeId: UiRouteId, screenProfile: String): String =
        "${routeId.name}@${screenProfile.ifBlank { "default" }}"

    @Synchronized
    fun getStats(routeId: UiRouteId, screenProfile: String): UiRouteStats =
        stats[key(routeId, screenProfile)] ?: UiRouteStats(routeId, screenProfile)

    @Synchronized
    fun isDriftTripped(routeId: UiRouteId, screenProfile: String): Boolean =
        getStats(routeId, screenProfile).isDriftTripped

    @Synchronized
    fun record(
        audit: UiTransitionAudit,
        screenProfile: String,
        nowEpochMs: Long = System.currentTimeMillis()
    ): UiRouteStats {
        val k = key(audit.routeId, screenProfile)
        val cur = stats[k] ?: UiRouteStats(audit.routeId, screenProfile)
        val newEma = if (cur.attempts == 0) {
            audit.latencyMs.toFloat()
        } else {
            cur.emaLatencyMs * 0.75f + audit.latencyMs.toFloat() * 0.25f
        }
        val next = when (audit.verdict) {
            TransitionVerdict.VERIFIED_SUCCESS -> cur.copy(
                attempts = cur.attempts + 1,
                verifiedSuccess = cur.verifiedSuccess + 1,
                consecutiveFailures = 0,
                emaLatencyMs = newEma,
                lastVerifiedEpochMs = nowEpochMs,
                lastFailReason = ""
            )
            TransitionVerdict.IN_PROGRESS_TRANSITION -> cur.copy(
                emaLatencyMs = newEma
            )
            TransitionVerdict.NO_STATE_CHANGE -> cur.copy(
                attempts = cur.attempts + 1,
                noChangeCount = cur.noChangeCount + 1,
                consecutiveFailures = cur.consecutiveFailures + 1,
                emaLatencyMs = newEma,
                lastFailReason = audit.reasonZh
            )
            TransitionVerdict.UNEXPECTED_STATE,
            TransitionVerdict.LOST_FOREGROUND,
            TransitionVerdict.CAPTURE_FAILED -> cur.copy(
                attempts = cur.attempts + 1,
                unexpectedCount = cur.unexpectedCount + 1,
                consecutiveFailures = cur.consecutiveFailures + 1,
                emaLatencyMs = newEma,
                lastFailReason = audit.reasonZh
            )
        }
        stats[k] = next
        save()
        return next
    }

    @Synchronized
    fun resetDrift(routeId: UiRouteId, screenProfile: String) {
        val k = key(routeId, screenProfile)
        stats[k]?.let {
            stats[k] = it.copy(consecutiveFailures = 0, lastFailReason = "")
            save()
        }
    }

    @Synchronized
    fun snapshot(): List<UiRouteStats> = stats.values.toList()

    @Synchronized
    fun summaryLine(): String {
        if (stats.isEmpty()) return "ui_routes=0"
        val total = stats.values.sumOf { it.attempts }
        val ok = stats.values.sumOf { it.verifiedSuccess }
        val tripped = stats.values.count { it.isDriftTripped }
        return String.format(
            Locale.US,
            "ui_routes=%d ok=%d/%d drift=%d",
            stats.size, ok, total, tripped
        )
    }

    private fun load() {
        val f = file ?: return
        if (!f.isFile) return
        runCatching {
            f.readLines(Charsets.UTF_8).drop(1).forEach { line ->
                if (line.isBlank()) return@forEach
                val cols = line.split('\t')
                if (cols.size < 10) return@forEach
                val routeId = runCatching { UiRouteId.valueOf(cols[0]) }.getOrNull() ?: return@forEach
                val profile = cols[1]
                stats[key(routeId, profile)] = UiRouteStats(
                    routeId = routeId,
                    screenProfile = profile,
                    attempts = cols[2].toIntOrNull() ?: 0,
                    verifiedSuccess = cols[3].toIntOrNull() ?: 0,
                    noChangeCount = cols[4].toIntOrNull() ?: 0,
                    unexpectedCount = cols[5].toIntOrNull() ?: 0,
                    consecutiveFailures = cols[6].toIntOrNull() ?: 0,
                    emaLatencyMs = cols[7].toFloatOrNull() ?: 0f,
                    lastVerifiedEpochMs = cols[8].toLongOrNull() ?: 0L,
                    lastFailReason = cols[9]
                )
            }
        }
    }

    private fun save() {
        val f = file ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val sb = StringBuilder()
            sb.append("routeId\tscreenProfile\tattempts\tverifiedSuccess\tnoChange\tunexpected\tconsecutiveFail\temaLatencyMs\tlastVerifiedMs\tlastFailReason\n")
            for (s in stats.values) {
                sb.append(s.routeId.name).append('\t')
                    .append(s.screenProfile).append('\t')
                    .append(s.attempts).append('\t')
                    .append(s.verifiedSuccess).append('\t')
                    .append(s.noChangeCount).append('\t')
                    .append(s.unexpectedCount).append('\t')
                    .append(s.consecutiveFailures).append('\t')
                    .append(String.format(Locale.US, "%.1f", s.emaLatencyMs)).append('\t')
                    .append(s.lastVerifiedEpochMs).append('\t')
                    .append(s.lastFailReason.replace('\t', ' ').replace('\n', ' '))
                    .append('\n')
            }
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(sb.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                f.writeText(sb.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }
}
