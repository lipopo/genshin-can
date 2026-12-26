package com.teyvat.companion.core.shizuku

import android.graphics.BitmapFactory
import android.util.Base64
import kotlinx.coroutines.CancellationException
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
import com.teyvat.companion.core.agent.ControlLease
import com.teyvat.companion.core.agent.ControlLeaseManager
import com.teyvat.companion.core.agent.MissionOutcome
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * High-level user-selectable autonomous agent missions orchestrated by [AgentWorkflowBrain].
 */
enum class AgentMissionType(val labelZh: String, val shortLabel: String) {
    DAILY_FULL_ROUTINE("全自动日常一条龙", "一键日常"),
    SMART_NAVIGATE("智能跑图(含战斗/拾取)", "智能跑图"),
    COMBAT_SPECIALIST("自主战斗清怪", "自主战斗"),
    LOOT_AND_DIALOG("自动拾取/开箱/过剧情", "拾取对话"),
    SWITCH_TO_GAMEPAD("环境自检并切手柄模式", "切手柄")
}

/**
 * Which micro-specialist currently owns gamepad/touch actuation.
 */
enum class ActiveSpecialist(val labelZh: String) {
    IDLE("待机"),
    BRAIN_BOOTSTRAP("大脑·环境初始化"),
    UI_INTERACTION("UI交互专家"),
    COMBAT("战斗专家"),
    TRAVERSAL_JEV("Jev跑图专家(3D-CNN+RL)"),
    MAP_TELEPORT("大地图传送专家")
}

/**
 * Concrete step status in the hierarchical workflow checklist.
 */
enum class WorkflowStepStatus { PENDING, RUNNING, DONE, SKIPPED, FAILED }

data class WorkflowStepState(
    val id: String,
    val title: String,
    val status: WorkflowStepStatus = WorkflowStepStatus.PENDING,
    val note: String = ""
)

/**
 * Live state exposed to both the System Floating Ball Overlay and in-app Automation Dialog.
 */
data class AgentBrainSnapshot(
    val running: Boolean = false,
    val mission: AgentMissionType? = null,
    val specialist: ActiveSpecialist = ActiveSpecialist.IDLE,
    val screenState: GenshinScreenState = GenshinScreenState.UNKNOWN,
    val controlMode: GenshinControlMode = GenshinControlMode.UNKNOWN,
    val gamepadConnected: Boolean = false,
    val autoCombatEnabled: Boolean = true,
    val autoLootEnabled: Boolean = true,
    val currentStepTitle: String = "待命中",
    val statusLine: String = "点击悬浮球选择任务即可自主运行",
    val gpsText: String = "--",
    val jevTelemetry: String = "--",
    val vision3dText: String = "--",
    val steps: List<WorkflowStepState> = emptyList(),
    val recentLogs: List<String> = emptyList(),
    val ticksExecuted: Int = 0,
    val combatEncounters: Int = 0,
    val lootInteractions: Int = 0,
    val uiRecoveries: Int = 0,
    val outcome: MissionOutcome = MissionOutcome.UNKNOWN
)

/**
 * Pure-logic state-routing policy of the Workflow Brain (100% JVM unit-testable!).
 *
 * P0-4 Fix: Independent global survival priority overrides opportunistic looting across ALL
 * missions whenever HP is critically low (< 30%) in combat!
 */
object WorkflowBrainRouter {
    enum class RouteAction {
        WAIT_RECONNECT_OR_LOAD,
        HANDLE_BLOCKING_UI,
        SWITCH_TOUCH_TO_GAMEPAD,
        SURVIVAL_EVADE,
        ENGAGE_COMBAT,
        COLLECT_LOOT,
        RUN_TRAVERSAL_STEP,
        IDLE_MONITOR
    }

    fun decideRoute(
        snapshot: ScreenStateSnapshot,
        mission: AgentMissionType,
        autoCombatEnabled: Boolean,
        autoLootEnabled: Boolean
    ): RouteAction {
        // 1. Always handle loading/reconnecting first without button spam
        if (snapshot.state == GenshinScreenState.RECONNECTING_SERVER ||
            snapshot.state == GenshinScreenState.LOADING_SCREEN
        ) {
            return RouteAction.WAIT_RECONNECT_OR_LOAD
        }

        // 2. Blocking popups / Welkin / Title / Death Revive / Accidental Menus / Dialogs / UNKNOWN
        if (!snapshot.isPlayable) {
            return RouteAction.HANDLE_BLOCKING_UI
        }

        // 3. Control mode check: if Genshin is in Touch Mode, switch to Xbox Controller first!
        if (snapshot.needsSwitchToGamepad && mission != AgentMissionType.LOOT_AND_DIALOG) {
            return RouteAction.SWITCH_TOUCH_TO_GAMEPAD
        }

        // 4. Global Survival Priority (P0-4 Fix, independent of mission type):
        //    Critically low HP (< 30%) while in active combat MUST NEVER stop to pick up loot!
        if (snapshot.combatEngaged && snapshot.activeHpRatio < 0.30f) {
            return if (mission == AgentMissionType.SMART_NAVIGATE && !snapshot.lootInteractPrompt) {
                RouteAction.RUN_TRAVERSAL_STEP
            } else {
                RouteAction.SURVIVAL_EVADE
            }
        }

        // 5. Switch-to-gamepad-only mission stops here once gamepad mode is active
        if (mission == AgentMissionType.SWITCH_TO_GAMEPAD) {
            return RouteAction.IDLE_MONITOR
        }

        // 4a. Combat preemption (only brawl when HP is safe)
        val allowCombatNow = when (mission) {
            AgentMissionType.COMBAT_SPECIALIST -> true
            AgentMissionType.DAILY_FULL_ROUTINE -> autoCombatEnabled && snapshot.activeHpRatio >= 0.35f
            AgentMissionType.SMART_NAVIGATE -> autoCombatEnabled && snapshot.activeHpRatio >= 0.40f
            else -> false
        }
        if (snapshot.combatEngaged && allowCombatNow) {
            return RouteAction.ENGAGE_COMBAT
        }

        // 4b. Opportunistic Loot / Chest / Statue / NPC [X] pickup (strictly gated by autoLootEnabled)
        if (snapshot.lootInteractPrompt &&
            (mission == AgentMissionType.LOOT_AND_DIALOG ||
                (autoLootEnabled &&
                    (mission == AgentMissionType.DAILY_FULL_ROUTINE ||
                        mission == AgentMissionType.SMART_NAVIGATE ||
                        mission == AgentMissionType.COMBAT_SPECIALIST)))
        ) {
            return RouteAction.COLLECT_LOOT
        }

        // 4c. Mission-specific main loop
        return when (mission) {
            AgentMissionType.DAILY_FULL_ROUTINE,
            AgentMissionType.SMART_NAVIGATE -> RouteAction.RUN_TRAVERSAL_STEP
            AgentMissionType.COMBAT_SPECIALIST -> RouteAction.IDLE_MONITOR
            AgentMissionType.LOOT_AND_DIALOG -> RouteAction.IDLE_MONITOR
            AgentMissionType.SWITCH_TO_GAMEPAD -> RouteAction.IDLE_MONITOR
        }
    }
}

/**
 * Core Hierarchical Workflow Decision Brain (`工作流核心决策大脑`).
 *
 * Orchestrates long-horizon Genshin daily routines step-by-step while delegating short-horizon
 * real-time execution to dedicated specialists:
 * - [GenshinScreenStateClassifier] + [TinyVisualTraversabilityNet] (Real-time perception)
 * - [UiInteractionSpecialist] (Welkin, Reconnect, Touch->Gamepad switch, Revive, Dialog, Loot, Handbook)
 * - [JevCombatSpecialist] (4-character Q/E/Shield/Combo/Dodge autonomous combat)
 * - [GuidedJevNavigator] / [JevTraversalPolicy] (A* road-network + Minimap NCC + Jev v5.3-RL + 3D-CNN)
 */
class AgentWorkflowBrain(
    private val executor: ShizukuExecutor,
    private val featureExtractor: GenshinFrameFeatureExtractor,
    private val traversalPolicyProvider: () -> JevTraversalPolicy,
    private val visual3dNetProvider: () -> TinyVisualTraversabilityNet?,
    private val navPlannerProvider: () -> TeyvatNavigationPlanner?,
    private val minimapLocalizerProvider: () -> MinimapLocalizer?,
    private val genshinPackageProvider: () -> String = { "com.miHoYo.Yuanshen" },
    private val leaseManager: ControlLeaseManager = com.teyvat.companion.core.agent.AgentControlHub.leaseManager
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateClassifier = GenshinScreenStateClassifier()
    private val combatSpecialist = JevCombatSpecialist()

    @Volatile
    private var currentLease: ControlLease? = null

    private var screenWidth = 2560
    private var screenHeight = 1600
    private val uiSpecialist = UiInteractionSpecialist(
        executor = executor,
        screenWidthProvider = { screenWidth },
        screenHeightProvider = { screenHeight }
    )

    private val _snapshot = MutableStateFlow(AgentBrainSnapshot())
    val snapshot: StateFlow<AgentBrainSnapshot> = _snapshot.asStateFlow()

    @Volatile
    private var activeJob: Job? = null

    @Volatile
    private var lastVerifiedPos: NavPoint? = null

    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    fun setAutoCombatEnabled(enabled: Boolean) {
        _snapshot.value = _snapshot.value.copy(autoCombatEnabled = enabled)
    }

    fun setAutoLootEnabled(enabled: Boolean) {
        _snapshot.value = _snapshot.value.copy(autoLootEnabled = enabled)
    }

    /**
     * Emergency stop: cancels any running workflow immediately and resets all UHID gamepad inputs.
     */
    fun stop(reason: String = "用户手动急停") {
        leaseManager.revokeAll()
        currentLease = null
        activeJob?.cancel()
        activeJob = null
        scope.launch {
            runCatching { executor.gamepadReset() }
        }
        val cur = _snapshot.value
        _snapshot.value = cur.copy(
            running = false,
            specialist = ActiveSpecialist.IDLE,
            currentStepTitle = "已停止",
            statusLine = reason,
            outcome = MissionOutcome.CANCELLED,
            recentLogs = appendLog(cur.recentLogs, "急停：$reason")
        )
    }

    /**
     * Starts a step-by-step autonomous mission managed by the Workflow Brain.
     */
    fun startMission(
        mission: AgentMissionType,
        targetName: String = "护世森·无郁稠林 · 七天神像",
        targetX: Float = -3093.5f,
        targetY: Float = 2331.8f,
        noTeleportOverland: Boolean = true,
        maxTicks: Int = 15_000
    ) {
        activeJob?.cancel()
        val lease = leaseManager.acquire("AgentWorkflowBrain", "${mission.name}@${System.currentTimeMillis()}")
        currentLease = lease
        stateClassifier.reset()
        combatSpecialist.reset()
        featureExtractor.reset()

        val initialSteps = buildStepsForMission(mission)
        _snapshot.value = _snapshot.value.copy(
            running = true,
            mission = mission,
            specialist = ActiveSpecialist.BRAIN_BOOTSTRAP,
            currentStepTitle = initialSteps.firstOrNull()?.title ?: "启动中",
            statusLine = "启动任务：${mission.labelZh}",
            steps = initialSteps,
            ticksExecuted = 0,
            combatEncounters = 0,
            lootInteractions = 0,
            uiRecoveries = 0,
            outcome = MissionOutcome.RUNNING,
            recentLogs = appendLog(_snapshot.value.recentLogs, "▶ 启动「${mission.labelZh}」")
        )

        activeJob = scope.launch {
            try {
                runWorkflowPipeline(
                    lease = lease,
                    mission = mission,
                    targetName = targetName,
                    targetX = targetX,
                    targetY = targetY,
                    noTeleportOverland = noTeleportOverland,
                    maxTicks = maxTicks
                )
            } catch (_: CancellationException) {
                runCatching { executor.gamepadReset() }
            } catch (e: Throwable) {
                runCatching { executor.gamepadReset() }
                logLine("⚠ 异常中止：${e.message ?: e::class.java.simpleName}")
                _snapshot.value = _snapshot.value.copy(
                    running = false,
                    specialist = ActiveSpecialist.IDLE,
                    currentStepTitle = "异常停止",
                    statusLine = "异常：${e.message ?: "未知错误"}",
                    outcome = MissionOutcome.FAILED
                )
            } finally {
                leaseManager.release(lease)
            }
        }
    }

    private suspend fun runWorkflowPipeline(
        lease: ControlLease,
        mission: AgentMissionType,
        targetName: String,
        targetX: Float,
        targetY: Float,
        noTeleportOverland: Boolean,
        maxTicks: Int
    ) {
        // =========================================================================
        // STEP 1: Environment Bootstrap (Shizuku + UHID Gamepad + Foreground Genshin)
        // =========================================================================
        markStep("bootstrap", WorkflowStepStatus.RUNNING, "检查 Shizuku、虚拟手柄与原神前台")
        val status = executor.refreshStatus()
        if (!status.isReady) {
            markStep("bootstrap", WorkflowStepStatus.FAILED, "Shizuku 未就绪")
            finishWorkflow("Shizuku 未授权或未运行，请先开启 Shizuku")
            return
        }

        // Detect live screen resolution once for touch-fallback coordinates
        detectScreenSize()

        var gamepadOk = executor.gamepadIsConnected()
        if (!gamepadOk) {
            logLine("正在自动连接内核级 UHID 虚拟 Xbox 手柄...")
            gamepadOk = executor.gamepadConnect()
            delay(600L)
        }
        _snapshot.value = _snapshot.value.copy(gamepadConnected = gamepadOk)

        // Ensure Genshin Impact is in the foreground
        val pkg = genshinPackageProvider()
        if (!isPackageForeground(pkg)) {
            logLine("原神不在前台，正在拉起 $pkg ...")
            executor.execShell("monkey -p $pkg -c android.intent.category.LAUNCHER 1", timeoutMs = 8000L)
            delay(2500L)
        }
        markStep("bootstrap", WorkflowStepStatus.DONE, if (gamepadOk) "手柄已连接 · 原神在前台" else "触屏兜底 · 原神在前台")

        // =========================================================================
        // STEP 2: Entry Blocker Clearance (Reconnect / Welkin / Title / Revive / Popups)
        // =========================================================================
        markStep("clear_entry", WorkflowStepStatus.RUNNING, "实时监测画面并清理开屏/空月/重连弹窗")
        var entryReadySnap: ScreenStateSnapshot? = null
        var entryAttempts = 0
        while (scope.isActive && activeJob?.isActive == true && entryAttempts < 24) {
            entryAttempts++
            val snap = captureAndClassify()
            if (snap == null) {
                delay(700L)
                continue
            }
            if (snap.isPlayable) {
                entryReadySnap = snap
                break
            }
            _snapshot.value = _snapshot.value.copy(
                specialist = ActiveSpecialist.UI_INTERACTION,
                statusLine = "处理「${snap.state.labelZh}」(#$entryAttempts)"
            )
            val actionDesc = uiSpecialist.handleBlockingState(snap, gamepadOk)
            incrementUiRecovery(actionDesc)
        }
        if (entryReadySnap == null) {
            markStep("clear_entry", WorkflowStepStatus.FAILED, "多次尝试后仍未进入大世界")
            finishWorkflow("未能进入原神大世界，请检查登录状态或网络连接")
            return
        }
        markStep("clear_entry", WorkflowStepStatus.DONE, "已进入大世界 (${entryReadySnap.controlMode.labelZh})")

        // =========================================================================
        // STEP 3: Control Mode Verification & Auto-Switch (Touch -> Xbox Controller)
        // =========================================================================
        markStep("verify_ctrl", WorkflowStepStatus.RUNNING, "检测当前交互模式 (触屏 vs 手柄)")
        var verifiedSnap = entryReadySnap
        if (verifiedSnap.needsSwitchToGamepad && gamepadOk) {
            _snapshot.value = _snapshot.value.copy(
                specialist = ActiveSpecialist.UI_INTERACTION,
                statusLine = "检测到触屏模式，自动切至 Xbox 手柄"
            )
            uiSpecialist.switchTouchToGamepadSequence { msg -> logLine(msg) }
            delay(1000L)
            verifiedSnap = captureAndClassify() ?: verifiedSnap
            if (!verifiedSnap.isPlayable) {
                uiSpecialist.handleBlockingState(verifiedSnap, gamepadOk)
                verifiedSnap = captureAndClassify() ?: verifiedSnap
            }
        }
        val ctrlNote = if (verifiedSnap.isGamepadReady) {
            "已确认 Xbox 手柄模式"
        } else {
            "当前为 ${verifiedSnap.controlMode.labelZh}"
        }
        markStep("verify_ctrl", WorkflowStepStatus.DONE, ctrlNote)

        if (mission == AgentMissionType.SWITCH_TO_GAMEPAD) {
            finishWorkflow("环境自检完成：$ctrlNote")
            return
        }

        // =========================================================================
        // STEP 4: Daily Routine Check (Adventurer Handbook Encounter Points)
        // =========================================================================
        if (mission == AgentMissionType.DAILY_FULL_ROUTINE) {
            markStep("daily_claim", WorkflowStepStatus.RUNNING, "检查冒险之证每日历练点与奖励")
            _snapshot.value = _snapshot.value.copy(
                specialist = ActiveSpecialist.UI_INTERACTION,
                statusLine = "巡检「冒险之证」每日奖励"
            )
            val res = uiSpecialist.tryClaimAdventurerHandbookDaily(gamepadOk) { msg -> logLine(msg) }
            logLine(res)
            // Make sure we are cleanly back in open world
            val postHandbook = captureAndClassify()
            if (postHandbook != null && !postHandbook.isPlayable) {
                uiSpecialist.handleBlockingState(postHandbook, gamepadOk)
            }
            markStep("daily_claim", WorkflowStepStatus.DONE, "已完成冒险之证巡检")
        }

        // =========================================================================
        // STEP 5: Main Autonomous Execution Loop (Brain + Specialists + Preemption)
        // =========================================================================
        markStep("main_loop", WorkflowStepStatus.RUNNING, "进入实时监控 + 多专家协同执行")
        val policy = traversalPolicyProvider()
        val visual3d = visual3dNetProvider()
        val planner = navPlannerProvider()
        val localizer = minimapLocalizerProvider()

        var liveX = -173.5f
        var liveY = 475.5f
        var hasGps = false
        var forceNextGlobalSnap = true
        var waypoints: List<NavPoint> = emptyList()
        var wpIdx = 0
        var lastGpsTick = -99
        var inCombatSession = false
        var touchModeStreak = 0
        var prevLy = 0f
        var prevRx = 0f
        var prevHeadingRad: Double? = null
        var cruiseLocked = false
        var cruiseLockTicks = 0
        var escapedSinceLastLog = false

        // Live 64D RL Experience Replay Logger (continuously collects real-device 64D transitions while running!)
        val replayLogger = JevRlReplayLogger(JevRlReplayLogger.DEFAULT_REPLAY_64D_PATH).also { it.open() }

        // Hardened overland navigation state: GPS stagnation + loop/revisit memory + 3D-CNN wall-follow + stamina gates
        val savedPrior = lastVerifiedPos
        if (savedPrior != null) {
            liveX = savedPrior.x
            liveY = savedPrior.y
        }
        val terrainGrid = planner?.terrainGrid
        val gpsHistory = ArrayDeque<Pair<Float, Float>>()
        val recentCells90 = ArrayDeque<Pair<Int, Int>>()
        val recentGoalDists30 = ArrayDeque<Float>()
        val softCliffCells = ArrayDeque<Pair<Int, Int>>()
        var wallFollowTicksLeft = 0
        var wallFollowTargetRad: Double? = null
        var climbTicks = 0
        var swimTicks = 0
        var lowMotionTicks = 0
        var consecutiveBlockedTicks = 0
        var lowNccStreak = 0
        var lastGpsMoveTick = 0
        var lastMovedX = 0f
        var lastMovedY = 0f
        var escapeCountInSpot = 0
        var lastEscapePos: Pair<Float, Float>? = null
        var lastEscapeTick = -99

        var verifiedGamepadOnce = verifiedSnap.isGamepadReady || gamepadOk
        var cachedForeground = true
        var lastForegroundCheckTick = 0
        var tick = 0
        var finalOutcome = MissionOutcome.TIMEOUT
        var lastLoggedFeatures: GenshinFrameFeatures? = null
        val liveMapId = savedPrior?.mapId ?: 2
        val liveLayer = savedPrior?.layer ?: 0
        val liveZ = savedPrior?.z ?: 0
        try {
        while (activeJob?.isActive == true && leaseManager.isValid(lease) && tick < maxTicks) {
            tick++
            val frameBytes = captureJpegBytes()
            if (frameBytes == null) {
                // P0-7 Fix: immediately neutralize gamepad on capture failure so stale sticks never keep pushing!
                runCatching { executor.gamepadReset() }
                delay(400L)
                continue
            }
            val bmp = BitmapFactory.decodeByteArray(frameBytes, 0, frameBytes.size)
            if (bmp == null) {
                runCatching { executor.gamepadReset() }
                delay(350L)
                continue
            }
            try {
                if (tick == 1 || tick - lastForegroundCheckTick >= 15) {
                    cachedForeground = isPackageForeground(pkg)
                    lastForegroundCheckTick = tick
                }
                val snap = stateClassifier.classify(bmp, isGenshinForeground = cachedForeground)
                if (snap.isGamepadReady) verifiedGamepadOnce = true
                _snapshot.value = _snapshot.value.copy(
                    screenState = if (verifiedGamepadOnce && snap.state == GenshinScreenState.OPEN_WORLD_TOUCH) {
                        GenshinScreenState.OPEN_WORLD_GAMEPAD
                    } else snap.state,
                    controlMode = if (verifiedGamepadOnce && snap.isPlayable) {
                        GenshinControlMode.XBOX_GAMEPAD
                    } else snap.controlMode,
                    ticksExecuted = tick
                )

                // Once Xbox Gamepad mode is verified in Step 3, never falsely trigger Touch->Gamepad
                // switching mid-run when Paimon border cutscenes / dusk / climbing dim the HUD!
                val effectiveSnap = if (verifiedGamepadOnce && snap.state == GenshinScreenState.OPEN_WORLD_TOUCH) {
                    snap.copy(
                        state = GenshinScreenState.OPEN_WORLD_GAMEPAD,
                        controlMode = GenshinControlMode.XBOX_GAMEPAD
                    )
                } else snap

                val route = WorkflowBrainRouter.decideRoute(
                    snapshot = effectiveSnap,
                    mission = mission,
                    autoCombatEnabled = _snapshot.value.autoCombatEnabled,
                    autoLootEnabled = _snapshot.value.autoLootEnabled
                )

                when (route) {
                    WorkflowBrainRouter.RouteAction.WAIT_RECONNECT_OR_LOAD -> {
                        executor.gamepadReset()
                        _snapshot.value = _snapshot.value.copy(
                            specialist = ActiveSpecialist.UI_INTERACTION,
                            statusLine = snap.detail
                        )
                        uiSpecialist.handleBlockingState(snap, gamepadOk)
                    }

                    WorkflowBrainRouter.RouteAction.HANDLE_BLOCKING_UI -> {
                        executor.gamepadReset()
                        _snapshot.value = _snapshot.value.copy(
                            specialist = ActiveSpecialist.UI_INTERACTION,
                            statusLine = "自愈：${snap.state.labelZh}"
                        )
                        val desc = uiSpecialist.handleBlockingState(snap, gamepadOk)
                        incrementUiRecovery(desc)
                        // After revive or menu exit, force GPS resync
                        lastGpsTick = -99
                        forceNextGlobalSnap = true
                    }

                    WorkflowBrainRouter.RouteAction.SWITCH_TOUCH_TO_GAMEPAD -> {
                        // Hysteresis: require 5 consecutive Touch-mode frames before switching mid-run
                        // (prevents false triggers during climbing/gliding/swimming HUD fadeouts)
                        touchModeStreak++
                        if (touchModeStreak >= 5) {
                            touchModeStreak = 0
                            executor.gamepadReset()
                            _snapshot.value = _snapshot.value.copy(
                                specialist = ActiveSpecialist.UI_INTERACTION,
                                statusLine = "连续检测到触屏模式，自动切回手柄"
                            )
                            uiSpecialist.switchTouchToGamepadSequence { msg -> logLine(msg) }
                            incrementUiRecovery("触屏→手柄自动切换")
                        } else {
                            delay(220L)
                        }
                    }

                    WorkflowBrainRouter.RouteAction.SURVIVAL_EVADE -> {
                        // P0-4 Global Survival Priority: swap to healthiest teammate / shield / dodge away; NEVER loot!
                        val decision = combatSpecialist.decide(snap)
                        _snapshot.value = _snapshot.value.copy(
                            specialist = ActiveSpecialist.COMBAT,
                            statusLine = "残血生存避险(${(snap.activeHpRatio * 100).toInt()}%)：${decision.action.labelZh}",
                            jevTelemetry = decision.detail
                        )
                        combatSpecialist.executeDecision(executor, decision)
                    }

                    WorkflowBrainRouter.RouteAction.ENGAGE_COMBAT -> {
                        if (!inCombatSession) {
                            inCombatSession = true
                            combatSpecialist.reset()
                            val cnt = _snapshot.value.combatEncounters + 1
                            _snapshot.value = _snapshot.value.copy(combatEncounters = cnt)
                            logLine("⚔ 遇怪切入「战斗专家」(#$cnt, score=${String.format(Locale.US, "%.2f", snap.combatScore)})")
                        }
                        val decision = combatSpecialist.decide(snap)
                        _snapshot.value = _snapshot.value.copy(
                            specialist = ActiveSpecialist.COMBAT,
                            statusLine = "战斗：${decision.action.labelZh}",
                            jevTelemetry = decision.detail
                        )
                        combatSpecialist.executeDecision(executor, decision)
                    }

                    WorkflowBrainRouter.RouteAction.COLLECT_LOOT -> {
                        executor.gamepadReset()
                        val cnt = _snapshot.value.lootInteractions + 1
                        _snapshot.value = _snapshot.value.copy(
                            specialist = ActiveSpecialist.UI_INTERACTION,
                            lootInteractions = cnt,
                            statusLine = "自动拾取/交互 [X] (#$cnt)"
                        )
                        val desc = uiSpecialist.collectLootInteract(gamepadOk, burstCount = 3)
                        logLine("✦ $desc")
                    }

                    WorkflowBrainRouter.RouteAction.RUN_TRAVERSAL_STEP -> {
                        touchModeStreak = 0
                        if (inCombatSession && combatSpecialist.isCombatCleared(snap, calmThreshold = 3)) {
                            inCombatSession = false
                            if (_snapshot.value.autoLootEnabled) {
                                logLine("✓ 战斗清场完毕，自动拾取并切回「Jev跑图专家」")
                                uiSpecialist.collectLootInteract(gamepadOk, burstCount = 2)
                            } else {
                                logLine("✓ 战斗清场完毕，切回「Jev跑图专家」（自动拾取已关闭）")
                            }
                        }

                        // 1. Periodic Minimap NCC real-time GPS localization (every 6 ticks, < 4ms!)
                        val rawFeat = featureExtractor.extract(
                            bitmap = bmp,
                            targetBearingNorm = 0f,
                            prevLy = prevLy,
                            prevRx = prevRx
                        )
                        val headingRadNow = kotlin.math.atan2(rawFeat.headingSin.toDouble(), rawFeat.headingCos.toDouble())
                        if (localizer != null && (tick - lastGpsTick >= 6 || !hasGps)) {
                            // Always prefer local match around known prior (or persisted lastVerifiedPos) first,
                            // so valid Liyue/Sumeru matches (NCC 0.66-0.76 with minimap icons) are NEVER rejected!
                            val canTryLocal = hasGps || (!forceNextGlobalSnap && savedPrior != null)
                            val localTry = if (canTryLocal && !forceNextGlobalSnap) {
                                localizer.localize(
                                    frameBitmap = bmp,
                                    priorPos = NavPoint(liveX, liveY),
                                    headingRad = headingRadNow,
                                    forceGlobal = false
                                )
                            } else null
                            val usedGlobal = localTry == null || localTry.ncc < 0.50f
                            val fix = if (!usedGlobal) localTry else localizer.localize(
                                frameBitmap = bmp,
                                priorPos = NavPoint(liveX, liveY),
                                headingRad = headingRadNow,
                                forceGlobal = true
                            )
                            val jumpDist = if (fix != null && hasGps) {
                                kotlin.math.hypot((fix.pos.x - liveX).toDouble(), (fix.pos.y - liveY).toDouble())
                            } else 0.0
                            // - Cold global snap (!hasGps): require >=0.78f in water (blocks Cider Lake) or >=0.68f on dry land
                            // - Local tracking (jumpDist <= 120): accept >=0.50f so Domain/Waypoint/Boss icons on the minimap NEVER freeze GPS!
                            // - Medium local (120 < jumpDist <= 180): accept >=0.62f
                            // - Long global jump (>180u): require >=0.82f so noisy frames never teleport GPS across continents!
                            val validFix = fix != null && (
                                if (!hasGps) {
                                    if (usedGlobal) fix.ncc >= (if (rawFeat.isSwimming) 0.78f else 0.68f)
                                    else fix.ncc >= 0.60f
                                } else if (jumpDist <= 120.0) {
                                    fix.ncc >= 0.50f
                                } else if (jumpDist <= 180.0) {
                                    fix.ncc >= 0.62f
                                } else {
                                    fix.ncc >= 0.82f
                                }
                            )
                            if (validFix && fix != null) {
                                lowNccStreak = if (fix.ncc < 0.48f) lowNccStreak + 1 else 0
                                liveX = fix.pos.x
                                liveY = fix.pos.y
                                hasGps = true
                                forceNextGlobalSnap = false
                                lastGpsTick = tick
                                if (kotlin.math.hypot((liveX - lastMovedX).toDouble(), (liveY - lastMovedY).toDouble()) >= 14.0 || lastGpsMoveTick == 0) {
                                    lastMovedX = liveX
                                    lastMovedY = liveY
                                    lastGpsMoveTick = tick
                                }
                                if (fix.ncc >= 0.80f) {
                                    lastVerifiedPos = NavPoint(liveX, liveY)
                                }
                                gpsHistory.addLast(liveX to liveY)
                                if (gpsHistory.size > 5) gpsHistory.removeFirst()

                                val remDist = kotlin.math.hypot((targetX - liveX).toDouble(), (targetY - liveY).toDouble()).toInt()
                                _snapshot.value = _snapshot.value.copy(
                                    gpsText = String.format(Locale.US, "(%.0f, %.0f) NCC=%.2f 距目标=%d", liveX, liveY, fix.ncc, remDist)
                                )
                                runCatching {
                                    android.util.Log.i(
                                        "TeyvatBrain",
                                        "GPS tick=$tick pos=(${liveX.toInt()},${liveY.toInt()}) ncc=${String.format(Locale.US, "%.2f", fix.ncc)} rem=$remDist wp=$wpIdx/${waypoints.size}"
                                    )
                                }

                                // Replan road-aware A* path on first fix, completion, or >65u drift off current waypoint
                                val distToCurWp = if (wpIdx < waypoints.size) {
                                    kotlin.math.hypot((waypoints[wpIdx].x - liveX).toDouble(), (waypoints[wpIdx].y - liveY).toDouble())
                                } else 999.0
                                if (planner != null && (waypoints.isEmpty() || wpIdx >= waypoints.size || distToCurWp > 75.0)) {
                                    val plan = planner.planRoute(
                                        currentPos = NavPoint(liveX, liveY),
                                        targetPos = NavPoint(targetX, targetY),
                                        targetLabel = targetName,
                                        steepCliffCells = softCliffCells.toSet(),
                                        teleportThresholdUnits = if (noTeleportOverland) 1_000_000f else TeyvatNavigationPlanner.DEFAULT_TELEPORT_THRESHOLD_UNITS
                                    )
                                    waypoints = plan.waypoints
                                    wpIdx = 0
                                    logLine("🗺 A* 规划完成：${waypoints.size} 航点 -> $targetName (距目标 $remDist)")
                                }
                                // Check arrival!
                                if (remDist <= 28) {
                                    executor.gamepadReset()
                                    logLine("🎉 已抵达目的地：$targetName ($liveX, $liveY)!")
                                    if (mission == AgentMissionType.SMART_NAVIGATE || mission == AgentMissionType.DAILY_FULL_ROUTINE) {
                                        markStep("main_loop", WorkflowStepStatus.DONE, "已抵达 $targetName")
                                        finishWorkflow("🎉 已纯徒步自主抵达 $targetName (${liveX.toInt()}, ${liveY.toInt()})！")
                                        return
                                    }
                                }
                            } else if (hasGps) {
                                lastGpsTick = tick
                                lowNccStreak++
                                if (lowNccStreak >= 6) {
                                    lowNccStreak = 0
                                    forceNextGlobalSnap = true
                                    logLine("📡 GPS 连续失锁，触发全图重定位校准")
                                }
                            }
                        }

                        // Advance waypoint pointer (allow lookahead skip if already closer to wpIdx+1)
                        while (wpIdx < waypoints.lastIndex) {
                            val wp = waypoints[wpIdx]
                            val d = kotlin.math.hypot((wp.x - liveX).toDouble(), (wp.y - liveY).toDouble())
                            if (d < 24.0) wpIdx++ else break
                        }

                        // 2. Run Colab-distilled Tiny-CNN v2 3D Visual Traversability perception (~2ms, 12D global-depth!)
                        val pred3d = visual3d?.predict(bmp)
                        if (pred3d != null) {
                            _snapshot.value = _snapshot.value.copy(
                                vision3dText = String.format(
                                    Locale.US,
                                    "3D通道=%d/6 平路=%.2f 死墙=%.2f 水险=%.2f (%dms)",
                                    pred3d.bestCorridorSector(),
                                    pred3d.groundWalkable,
                                    pred3d.deadWallRisk,
                                    pred3d.waterAheadRisk,
                                    pred3d.inferMs
                                )
                            )
                        }

                        // Track vertical climbing, swimming, and visual optical-flow freeze (works even before GPS lock!)
                        if (rawFeat.isClimbing) climbTicks++ else climbTicks = 0
                        if (rawFeat.isSwimming) swimTicks++ else swimTicks = 0
                        if (rawFeat.motionFlow < 0.045f && !rawFeat.isSwimming) lowMotionTicks++ else lowMotionTicks = 0

                        // 3. Check GPS stagnation OR visual optical-flow freeze (>=14 low-flow ticks or 4 GPS fixes < 14u)
                        // Track consecutive blocked-while-moving ticks + 90-tick local revisit loop density + 30-tick net progress
                        if (rawFeat.v8.flowBlockedWhileFwd >= 0.55f) {
                            consecutiveBlockedTicks = (consecutiveBlockedTicks + 1).coerceAtMost(24)
                        } else if (rawFeat.motionFlow >= 0.11f) {
                            consecutiveBlockedTicks = 0
                        }
                        val curCell24 = kotlin.math.floor(liveX / 24f).toInt() to kotlin.math.floor(liveY / 24f).toInt()
                        if (hasGps) {
                            recentCells90.addLast(curCell24)
                            while (recentCells90.size > 90) recentCells90.removeFirst()
                            val remNow = kotlin.math.hypot((targetX - liveX).toDouble(), (targetY - liveY).toDouble()).toFloat()
                            recentGoalDists30.addLast(remNow)
                            while (recentGoalDists30.size > 30) recentGoalDists30.removeFirst()
                        }
                        val localRevisitDensity = if (hasGps && recentCells90.size >= 18) {
                            var sameOrAdj = 0
                            for (c in recentCells90) {
                                if (kotlin.math.abs(c.first - curCell24.first) <= 1 && kotlin.math.abs(c.second - curCell24.second) <= 1) {
                                    sameOrAdj++
                                }
                            }
                            (sameOrAdj.toFloat() / recentCells90.size).coerceIn(0f, 1f)
                        } else 0f
                        val netProgress10sNorm = if (recentGoalDists30.size >= 10) {
                            ((recentGoalDists30.first() - recentGoalDists30.last()) / 45f).coerceIn(-1f, 1f)
                        } else 0f

                        val gpsStagnant = hasGps &&
                            gpsHistory.size >= 4 &&
                            kotlin.math.hypot(
                                (gpsHistory.last().first - gpsHistory.first().first).toDouble(),
                                (gpsHistory.last().second - gpsHistory.first().second).toDouble()
                            ) < 14.0
                        val visualStagnant = lowMotionTicks >= 12 || consecutiveBlockedTicks >= 8
                        val loopStagnant = hasGps && recentCells90.size >= 45 && localRevisitDensity >= 0.68f && netProgress10sNorm <= 0.08f
                        val gpsNoProgressStagnant = hasGps && lastGpsMoveTick > 0 && (tick - lastGpsMoveTick) >= 32
                        val isStagnant = wallFollowTicksLeft == 0 &&
                            (tick - lastEscapeTick) >= 18 &&
                            !(rawFeat.isClimbing && rawFeat.motionFlow >= 0.12f && climbTicks < 10 && rawFeat.v8.staminaClimbFeasible >= 0.30f) &&
                            (gpsStagnant || visualStagnant || loopStagnant || gpsNoProgressStagnant)

                        if (isStagnant) {
                            lowMotionTicks = 0
                            lastGpsMoveTick = tick
                            lastEscapeTick = tick
                            val prevEsc = lastEscapePos
                            if (prevEsc != null && kotlin.math.hypot((liveX - prevEsc.first).toDouble(), (liveY - prevEsc.second).toDouble()) < 55.0) {
                                escapeCountInSpot++
                            } else {
                                escapeCountInSpot = 1
                            }
                            lastEscapePos = liveX to liveY

                            // Mark current stuck area softly (rolling max 6 cells)
                            val cx = kotlin.math.floor(liveX / 60f).toInt()
                            val cy = kotlin.math.floor(liveY / 60f).toInt()
                            softCliffCells.addLast(cx to cy)
                            while (softCliffCells.size > 6) softCliffCells.removeFirst()

                            performPhysicalUnstick(rawFeat, escapeCountInSpot)

                            // Choose escalating escape direction anchored to A* road bearing (NOT blind straight-line through mountains!):
                            val aStarRef = if (waypoints.isNotEmpty() && wpIdx < waypoints.size) {
                                waypoints[minOf(wpIdx + 1, waypoints.lastIndex)]
                            } else null
                            val baseGoalRad = if (aStarRef != null) {
                                kotlin.math.atan2((aStarRef.y - liveY).toDouble(), (aStarRef.x - liveX).toDouble())
                            } else {
                                kotlin.math.atan2((targetY - liveY).toDouble(), (targetX - liveX).toDouble())
                            }
                            val nearestRoadRad = if (hasGps && terrainGrid?.isRoadAt(liveX, liveY) != true) {
                                terrainGrid?.bearingToNearestRoad(liveX, liveY)
                            } else null
                            if (escapeCountInSpot == 2 && nearestRoadRad != null) {
                                wallFollowTargetRad = nearestRoadRad
                                wallFollowTicksLeft = 34
                                logLine("🛣 脱困回吸最近官道(#2)：离开野区峭壁，重回大路(${wallFollowTicksLeft}步)！")
                            } else if (escapeCountInSpot >= 2) {
                                val offsetsDeg = doubleArrayOf(0.0, -45.0, 45.0, -90.0, 90.0, -135.0, 135.0, 180.0)
                                val candidates = offsetsDeg.map { off ->
                                    val rad = baseGoalRad + Math.toRadians(off)
                                    val safe = if (hasGps && terrainGrid != null) {
                                        val la = terrainGrid.sampleDirectionalLookahead(liveX, liveY, rad)
                                        var rayScore = 0f
                                        for (d in doubleArrayOf(16.0, 32.0, 48.0)) {
                                            val cls = terrainGrid.classAtWorld(
                                                (liveX + kotlin.math.cos(rad) * d).toFloat(),
                                                (liveY + kotlin.math.sin(rad) * d).toFloat()
                                            )
                                            rayScore += when (cls) {
                                                TeyvatTerrainCostGrid.CLASS_ROAD -> 0.85f
                                                TeyvatTerrainCostGrid.CLASS_PLAINS -> 0.45f
                                                TeyvatTerrainCostGrid.CLASS_HILLS -> 0.15f
                                                else -> -1.4f
                                            }
                                        }
                                        rayScore + 0.4f * (la.leftSafe + la.rightSafe) - 1.2f * la.aheadWater
                                    } else 0f
                                    Triple(off, rad, safe)
                                }.sortedByDescending { it.third }
                                val positiveSafe = candidates.filter { it.third > 0f }
                                val pool = if (positiveSafe.isNotEmpty()) positiveSafe else candidates.take(1)
                                val chosen = pool[(escapeCountInSpot - 2) % minOf(3, pool.size)]
                                val dryFallback = if (chosen.third <= 0f && hasGps) {
                                    terrainGrid?.bearingToNearestDryLand(liveX, liveY)
                                        ?: terrainGrid?.bearingToNearestRoad(liveX, liveY)
                                } else null
                                wallFollowTargetRad = dryFallback ?: chosen.second
                                wallFollowTicksLeft = if (escapeCountInSpot >= 3) 36 else 24
                                logLine("🧭 A*地形避崖脱困(#$escapeCountInSpot)：偏转 ${chosen.first.toInt()}° (safe=${String.format(Locale.US, "%.2f", chosen.third)}, ${wallFollowTicksLeft}步)！")
                            } else {
                                val (bestHeading, bestScore) = scanOpenCorridorHeading(
                                    baseGoalRad = baseGoalRad,
                                    escapeCountInSpot = escapeCountInSpot,
                                    visual3d = visual3d,
                                    terrainGrid = if (hasGps) terrainGrid else null,
                                    liveX = liveX,
                                    liveY = liveY
                                )
                                wallFollowTargetRad = bestHeading
                                wallFollowTicksLeft = 16
                                logLine("🔍 3D-CNN+地形扫视脱墙(#$escapeCountInSpot)：锁定最安全通道(score=${String.format(Locale.US, "%.2f", bestScore)})")
                            }
                            gpsHistory.clear()
                            waypoints = emptyList() // force clean replan after escape
                            cruiseLocked = false
                            cruiseLockTicks = 0
                            escapedSinceLastLog = true
                            continue
                        }

                        // 4. Compute Pure-Pursuit Lookahead + Directional Grid Lookahead + Motion Yaw-Rate
                        val yawRateDeg = prevHeadingRad?.let { prevH ->
                            var dh = headingRadNow - prevH
                            while (dh > Math.PI) dh -= 2.0 * Math.PI
                            while (dh < -Math.PI) dh += 2.0 * Math.PI
                            Math.toDegrees(dh).toFloat()
                        } ?: 0f
                        prevHeadingRad = headingRadNow
                        val yawRateNorm = (yawRateDeg / 45f).coerceIn(-1f, 1f)

                        val pursuit = computePurePursuitLookahead(
                            liveX = liveX,
                            liveY = liveY,
                            waypoints = waypoints,
                            wpIdx = wpIdx,
                            targetX = targetX,
                            targetY = targetY,
                            lookaheadUnits = 55f
                        )
                        val gridLookahead = if (hasGps && terrainGrid != null) {
                            terrainGrid.sampleDirectionalLookahead(liveX, liveY, headingRadNow)
                        } else {
                            TeyvatTerrainCostGrid.DirectionalTerrainLookahead(0f, 0.75f, 0.75f)
                        }

                        // Compute target bearing (Active Stagnation Escape > Emergency Swim Shore Rescue > Pure-Pursuit Lookahead)
                        val desiredBearingRad: Double
                        val navOverrideTag: String?
                        if (wallFollowTicksLeft > 0 && wallFollowTargetRad != null) {
                            wallFollowTicksLeft--
                            desiredBearingRad = wallFollowTargetRad!!
                            navOverrideTag = if (rawFeat.isSwimming) {
                                "水域脱桩绕行(${wallFollowTicksLeft})"
                            } else {
                                "3D视觉脱墙绕行(${wallFollowTicksLeft})"
                            }
                        } else if (rawFeat.isSwimming && (rawFeat.staminaRatio < 0.65f || swimTicks >= 6 || terrainGrid?.isRoadAt(liveX, liveY) == true)) {
                            val shoreRad = terrainGrid?.bearingToNearestDryLand(liveX, liveY)
                            desiredBearingRad = shoreRad ?: if (hasGps) {
                                kotlin.math.atan2((pursuit.lookaheadY - liveY).toDouble(), (pursuit.lookaheadX - liveX).toDouble())
                            } else headingRadNow
                            navOverrideTag = "落水寻缓坡干岸"
                        } else {
                            desiredBearingRad = if (hasGps) {
                                kotlin.math.atan2((pursuit.lookaheadY - liveY).toDouble(), (pursuit.lookaheadX - liveX).toDouble())
                            } else headingRadNow
                            navOverrideTag = null
                        }

                        val fusedFeat = fuse3dVisionIntoFeatures(
                            raw = rawFeat,
                            pred3d = pred3d,
                            hasGps = hasGps,
                            desiredBearingRad = desiredBearingRad,
                            worldX = liveX,
                            prevRx = prevRx,
                            prevLy = prevLy,
                            yawRateNorm = yawRateNorm,
                            cruiseLockRatio = (cruiseLockTicks / 10f).coerceIn(0f, 1f),
                            distToLookaheadNorm = (pursuit.distToLookahead / 80f).coerceIn(0f, 1f),
                            nextTurnAngleNorm = pursuit.nextTurnAngleNorm,
                            crossTrackErrorNorm = pursuit.crossTrackErrorNorm,
                            gridLookahead = gridLookahead,
                            consecutiveBlockedNorm = (consecutiveBlockedTicks / 8f).coerceIn(0f, 1f),
                            localRevisitDensity = localRevisitDensity,
                            netProgress10sNorm = netProgress10sNorm
                        )
                        val bearingDeg = fusedFeat.targetBearingNorm * 180f
                        // PD-damped bearing steering with deadband (eliminates S-curve overshoot!)
                        val bearingSteer = if (kotlin.math.abs(bearingDeg) <= 7f) {
                            0f
                        } else {
                            ((bearingDeg / 56f) - (yawRateDeg / 95f)).coerceIn(-0.90f, 0.90f)
                        }
                        val decision = policy.decide(fusedFeat)

                        // Update ALIGN <-> CRUISE_LOCK hysteresis state machine:
                        // Once aligned (<= 12°) with clear road & no water/wall/sharp turn ahead, LOCK rx=0
                        // and sprint straight until bearing drifts > 22° or hazard/turn appears!
                        val onOfficialRoad = hasGps && !rawFeat.isSwimming && (
                            terrainGrid?.isRoadAt(liveX, liveY) == true ||
                                waypoints.getOrNull(wpIdx)?.hint == WaypointTraversalHint.ROAD_FOLLOW
                            )
                        val nearBridgeWater = pred3d != null && pred3d.waterAheadRisk >= 0.35f
                        val hardWallAhead = fusedFeat.v8.wallAheadImmediate >= 0.68f || consecutiveBlockedTicks >= 3
                        val lowStamWaterBlock = !fusedFeat.isSwimming && fusedFeat.v8.waterEntryRisk >= 0.45f && fusedFeat.staminaRatio < 0.58f
                        val canCruiseLock = hasGps &&
                            navOverrideTag == null &&
                            !fusedFeat.isSwimming &&
                            !fusedFeat.isClimbing &&
                            !fusedFeat.isAirborne &&
                            !fusedFeat.isGliding &&
                            !hardWallAhead &&
                            !lowStamWaterBlock &&
                            (pred3d == null || (pred3d.deadWallRisk < 0.45f && pred3d.waterAheadRisk < 0.50f)) &&
                            (onOfficialRoad || gridLookahead.aheadWater < 0.45f) &&
                            kotlin.math.abs(pursuit.nextTurnAngleNorm) < 0.45f &&
                            pursuit.distToLookahead >= 20f
                        cruiseLocked = when {
                            !canCruiseLock -> false
                            cruiseLocked -> kotlin.math.abs(bearingDeg) <= 22f
                            else -> kotlin.math.abs(bearingDeg) <= 12f
                        }
                        if (cruiseLocked) cruiseLockTicks++ else cruiseLockTicks = 0

                        // 5. Tactical Arbitration: Hard Physical Safety Gates (Stamina / Wall-Stop / Swim-Gate) + Jev RL
                        var finalLx = decision.lx
                        var finalLy = decision.ly
                        var finalRx = decision.rx
                        var finalMask = decision.nativeButtonsMask
                        var finalRt = decision.nativeRtTrigger
                        var modeNote = navOverrideTag ?: decision.mode.zhLabel

                        val prefAz = (bearingDeg / 55f).coerceIn(-1f, 1f)
                        val flankPolarity = (
                            (fusedFeat.v8.cnnLeftMinusRightOpen * 0.50f) +
                                ((fusedFeat.v8.closeWallLeft - fusedFeat.v8.closeWallRight) * 0.35f) +
                                ((gridLookahead.rightSafe - gridLookahead.leftSafe) * 0.45f)
                            )
                        val bestOpenSideDir = if (kotlin.math.abs(flankPolarity) >= 0.08f) {
                            if (flankPolarity >= 0f) 0.85f else -0.85f
                        } else if (bearingSteer >= 0f) 0.80f else -0.80f

                        when {
                            // A. Swimming safety: swim steadily toward nearest gentle grass beach (NEVER sprint-swim
                            // and NEVER nose-ram sheer stone walls / wooden bridge pilings!)
                            fusedFeat.isSwimming -> {
                                val wallBlockingSwim = fusedFeat.v8.wallAheadImmediate >= 0.55f || (pred3d != null && pred3d.deadWallRisk >= 0.42f)
                                val swimOpenSteer = pred3d?.bestCorridorSteerNorm(prefAz) ?: bestOpenSideDir
                                finalLx = 0f
                                finalLy = if (kotlin.math.abs(bearingDeg) > 70f) 0.15f else -1f
                                finalRx = if (wallBlockingSwim) {
                                    (0.40f * bearingSteer + 0.60f * swimOpenSteer).coerceIn(-0.95f, 0.95f)
                                } else {
                                    bearingSteer
                                }
                                finalMask = 0
                                finalRt = 0f
                                modeNote = if (wallBlockingSwim) {
                                    "水域避石壁绕岸(体${(fusedFeat.staminaRatio * 100).toInt()}%)"
                                } else {
                                    navOverrideTag ?: "稳速寻岸(体${(fusedFeat.staminaRatio * 100).toInt()}%)"
                                }
                            }
                            // A2. HARD STAMINA-WATER GATE: NEVER walk into water with insufficient stamina (< 58%)!
                            // Pivot in place toward dry shore instead of blindly backing up into pond behind!
                            lowStamWaterBlock -> {
                                val dryRad = if (hasGps) terrainGrid?.bearingToNearestDryLand(liveX, liveY) else null
                                val drySteer = if (dryRad != null) {
                                    var d = dryRad - headingRadNow
                                    while (d > Math.PI) d -= 2.0 * Math.PI
                                    while (d < -Math.PI) d += 2.0 * Math.PI
                                    (Math.toDegrees(d).toFloat() / 50f).coerceIn(-0.90f, 0.90f)
                                } else bestOpenSideDir
                                finalLx = 0f
                                finalLy = if (kotlin.math.abs(drySteer) < 0.35f) -0.45f else 0.0f
                                finalRx = drySteer
                                finalMask = 0
                                finalRt = 0f
                                modeNote = "低体禁水(${(fusedFeat.staminaRatio * 100).toInt()}%):原地转向干岸"
                            }
                            // C. Climbing safety: stamina-feasibility check! Abort immediately if stamina < 32% OR tall un-climbable cliff!
                            fusedFeat.isClimbing -> {
                                val cannotSummit = fusedFeat.staminaRatio < 0.32f ||
                                    fusedFeat.v8.staminaClimbFeasible < 0.25f ||
                                    climbTicks >= 12 ||
                                    navOverrideTag != null
                                if (cannotSummit) {
                                    val detachSteer = bestOpenSideDir
                                    finalLx = detachSteer.coerceIn(-0.8f, 0.8f)
                                    finalLy = 0.85f
                                    finalRx = (detachSteer * 0.92f).coerceIn(-0.95f, 0.95f)
                                    finalMask = UhidVirtualGamepad.BTN_B
                                    finalRt = 0f
                                    climbTicks = 0
                                    modeNote = if (fusedFeat.staminaRatio < 0.32f) {
                                        "攀爬低体(${(fusedFeat.staminaRatio * 100).toInt()}%)安全松手"
                                    } else {
                                        "高崖体力不足(可行${(fusedFeat.v8.staminaClimbFeasible * 100).toInt()}%)主动撤离"
                                    }
                                } else {
                                    finalLx = 0f
                                    finalLy = -1f
                                    finalRx = (bearingSteer * 0.45f).coerceIn(-0.55f, 0.55f)
                                    finalMask = 0
                                    finalRt = 0f
                                    modeNote = "矮崖攀爬登顶(体${(fusedFeat.staminaRatio * 100).toInt()}%)"
                                }
                            }
                            // B. Active escape override (NEVER push straight into a close wall during escape either!)
                            navOverrideTag != null -> {
                                val cnnSteer = pred3d?.bestCorridorSteerNorm(prefAz) ?: bestOpenSideDir
                                if (hardWallAhead) {
                                    finalLx = 0f
                                    finalLy = if (fusedFeat.minimapWater > 0.35f) 0.0f else 0.30f
                                    finalRx = bestOpenSideDir
                                    finalMask = 0
                                    finalRt = 0f
                                    modeNote = "脱困遇墙急停转向"
                                } else if (kotlin.math.abs(bearingDeg) > 65f) {
                                    finalLx = 0f
                                    finalLy = 0.0f // pivot in place — never back into pond!
                                    finalRx = bearingSteer.coerceIn(-0.95f, 0.95f)
                                    finalMask = 0
                                    finalRt = 0f
                                } else {
                                    finalLx = 0f
                                    finalLy = -1f
                                    finalRx = (0.82f * bearingSteer + 0.18f * cnnSteer).coerceIn(-0.95f, 0.95f)
                                    finalMask = if (fusedFeat.staminaRatio > 0.38f && kotlin.math.abs(bearingDeg) < 42f) {
                                        UhidVirtualGamepad.BTN_RB
                                    } else 0
                                    finalRt = 0f
                                }
                            }
                            // D. Gliding safety: NEVER tap A while gliding, smooth bearing turn!
                            fusedFeat.isGliding -> {
                                finalLx = 0f
                                finalLy = -1f
                                finalRx = if (kotlin.math.abs(bearingDeg) <= 10f) 0f else (0.70f * bearingSteer + 0.30f * decision.rx).coerceIn(-0.75f, 0.75f)
                                finalMask = 0
                                finalRt = 0f
                            }
                            // E. Airborne safety: immediately deploy glider!
                            fusedFeat.isAirborne -> {
                                finalLx = 0f
                                finalLy = -0.8f
                                finalRx = bearingSteer * 0.4f
                                finalMask = UhidVirtualGamepad.BTN_A
                                finalRt = 0f
                                modeNote = "腾空自动开翼"
                            }
                            // E2. HARD WALL / DOOR / WINDOW BRAKE: Stop ramming forward immediately and pivot toward open flank!
                            hardWallAhead -> {
                                finalLx = (bestOpenSideDir * 0.35f).coerceIn(-0.5f, 0.5f)
                                finalLy = if (consecutiveBlockedTicks >= 3 || fusedFeat.v8.wallAheadImmediate >= 0.80f) 0.40f else 0.10f
                                finalRx = bestOpenSideDir
                                finalMask = 0
                                finalRt = 0f
                                modeNote = "近墙/门窗急停转向(${if (bestOpenSideDir < 0) "左撤" else "右撤"} 墙=${(fusedFeat.v8.wallAheadImmediate * 100).toInt()}%)"
                            }
                            // F. Proactive water-ahead avoidance (3D-CNN visual OR directional nav-grid water ahead when off-road!)
                            !onOfficialRoad && ((pred3d != null && pred3d.waterAheadRisk >= 0.52f) || gridLookahead.aheadWater >= 0.50f) -> {
                                val openSteer = pred3d?.bestCorridorSteerNorm(prefAz) ?: 0f
                                val gridDir = if (gridLookahead.leftSafe >= gridLookahead.rightSafe) -0.80f else 0.80f
                                val avoidDir = if (kotlin.math.abs(openSteer) >= 0.25f) openSteer else gridDir
                                finalLx = 0f
                                finalLy = 0.05f // brake before shoreline while turning onto dry path!
                                finalRx = (avoidDir * 0.88f).coerceIn(-0.92f, 0.92f)
                                finalMask = 0
                                finalRt = 0f
                                modeNote = "前瞻避水转向(水险${((pred3d?.waterAheadRisk ?: gridLookahead.aheadWater) * 100).toInt()}%)"
                            }
                            // F2. Moderate dead-wall ahead -> slow down & steer smoothly into Soft-Centroid open corridor!
                            pred3d != null && pred3d.deadWallRisk >= 0.48f -> {
                                val openSteer = pred3d.bestCorridorSteerNorm(prefAz)
                                finalLx = 0f
                                finalRx = (0.72f * openSteer + 0.28f * bearingSteer).coerceIn(-0.90f, 0.90f)
                                finalLy = if (pred3d.groundWalkable >= 0.50f && pred3d.deadWallRisk < 0.62f) -0.45f else 0.10f
                                finalMask = 0
                                finalRt = 0f
                                modeNote = "3D视觉避墙减速(${if (openSteer < 0) "偏左" else "偏右"})"
                            }
                            // G0. CRUISE_LOCK: Aligned on clear path -> ZERO camera wobble (rx = 0f), full-speed straight sprint!
                            cruiseLocked -> {
                                finalLx = 0f
                                finalLy = -1f
                                finalRx = 0f
                                finalMask = if (fusedFeat.staminaRatio > 0.35f && !nearBridgeWater) {
                                    UhidVirtualGamepad.BTN_RB
                                } else 0
                                finalRt = 0f
                                modeNote = if (nearBridgeWater) {
                                    "稳步锁航过桥(${cruiseLockTicks}步)"
                                } else {
                                    "锁航直冲(${cruiseLockTicks}步 偏${bearingDeg.toInt()}° 体${(fusedFeat.staminaRatio * 100).toInt()}%)"
                                }
                            }
                            // G. Official Road / Narrow Bridge Alignment (PD-damped smooth alignment, zero S-curve wobble!)
                            onOfficialRoad -> {
                                val cnnSteer = pred3d?.bestCorridorSteerNorm(prefAz) ?: 0f
                                val cnnWeight = if (nearBridgeWater) 0.0f else 0.10f
                                finalLx = 0f
                                finalLy = if (kotlin.math.abs(bearingDeg) > 55f) -0.35f else -1f
                                finalRx = ((1f - cnnWeight) * bearingSteer + cnnWeight * cnnSteer).coerceIn(-0.85f, 0.85f)
                                finalMask = if (fusedFeat.staminaRatio > 0.35f && kotlin.math.abs(bearingDeg) < 24f && !nearBridgeWater) {
                                    UhidVirtualGamepad.BTN_RB
                                } else 0
                                finalRt = 0f
                                modeNote = if (nearBridgeWater) {
                                    "稳步过桥对准(偏${bearingDeg.toInt()}°)"
                                } else {
                                    "官道对准(${bearingDeg.toInt()}° 体${(fusedFeat.staminaRatio * 100).toInt()}%)"
                                }
                            }
                            // H. General open-ground Jev RL with PD-damped bearing assist & stamina reserve!
                            else -> {
                                if (kotlin.math.abs(bearingDeg) > 18f) {
                                    finalRx = (0.65f * bearingSteer + 0.35f * decision.rx).coerceIn(-0.85f, 0.85f)
                                } else if (kotlin.math.abs(bearingDeg) <= 10f && kotlin.math.abs(decision.rx) < 0.28f) {
                                    finalRx = 0f
                                }
                                if (fusedFeat.staminaRatio < 0.35f) {
                                    finalMask = finalMask and UhidVirtualGamepad.BTN_RB.inv()
                                }
                                finalMask = finalMask and UhidVirtualGamepad.BTN_B.inv()
                                if (decision.mode == TacticalMode.DIVE_UNDERWATER && (!hasGps || liveX > -2400f)) {
                                    finalMask = finalMask and UhidVirtualGamepad.BTN_LB.inv()
                                    modeNote = "巡航奔跑(屏蔽非枫丹潜水)"
                                }
                            }
                        }

                        if (hasGps) {
                            lastLoggedFeatures = fusedFeat
                            val remDistFloat = kotlin.math.hypot((targetX - liveX).toDouble(), (targetY - liveY).toDouble()).toFloat()
                            val curNavPos = NavPoint(liveX, liveY, mapId = liveMapId, layer = liveLayer, z = liveZ)
                            replayLogger.recordStep(
                                stateVec = fusedFeat.toFloatArray(),
                                decision = decision,
                                outRx = finalRx,
                                outLy = finalLy,
                                outMask = finalMask,
                                estPos = curNavPos,
                                distToGoal = remDistFloat,
                                features = fusedFeat,
                                terrainGrid = terrainGrid,
                                triggeredUnstuck = escapedSinceLastLog,
                                done = false,
                                outLx = finalLx,
                                sessionId = lease.leaseId,
                                specialistId = "traversal_jev",
                                overriddenByRules = (finalRx != decision.rx || finalLy != decision.ly || finalMask != decision.nativeButtonsMask)
                            )
                            escapedSinceLastLog = false
                        }

                        _snapshot.value = _snapshot.value.copy(
                            specialist = ActiveSpecialist.TRAVERSAL_JEV,
                            statusLine = "跑图：$modeNote | 姿态=${fusedFeat.postureLabel}",
                            jevTelemetry = String.format(
                                Locale.US,
                                "%s rx=%+.2f ly=%.2f stam=%d%% 录:%d",
                                if (cruiseLocked) "LOCK" else decision.mode.name,
                                finalRx,
                                finalLy,
                                (fusedFeat.staminaRatio * 100).toInt(),
                                replayLogger.loggedTransitions
                            )
                        )

                        val useShortTurnPulse = !fusedFeat.isSwimming &&
                            !fusedFeat.isClimbing &&
                            !cruiseLocked &&
                            kotlin.math.abs(finalRx) > 0.05f &&
                            kotlin.math.abs(bearingDeg) in 9f..42f
                        actuateWithPulseDamping(
                            lx = finalLx,
                            ly = finalLy,
                            rx = finalRx,
                            rt = finalRt,
                            mask = finalMask,
                            bearingDeg = bearingDeg,
                            useShortTurnPulse = useShortTurnPulse
                        )
                        prevLy = finalLy
                        prevRx = if (useShortTurnPulse) finalRx * 0.4f else finalRx
                    }

                    WorkflowBrainRouter.RouteAction.IDLE_MONITOR -> {
                        if (inCombatSession && combatSpecialist.isCombatCleared(snap, calmThreshold = 4)) {
                            inCombatSession = false
                            if (_snapshot.value.autoLootEnabled) {
                                logLine("✓ 战斗已结束，执行自动清场拾取 [X]")
                                uiSpecialist.collectLootInteract(gamepadOk, burstCount = 3)
                            }
                        }
                        executor.gamepadReset()
                        _snapshot.value = _snapshot.value.copy(
                            specialist = when (mission) {
                                AgentMissionType.COMBAT_SPECIALIST -> ActiveSpecialist.COMBAT
                                else -> ActiveSpecialist.UI_INTERACTION
                            },
                            statusLine = "实时巡检中：${snap.detail}"
                        )
                        delay(450L)
                    }
                }
            } finally {
                bmp.recycle()
            }
        }
        } finally {
            val termFeat = lastLoggedFeatures
            if (termFeat != null && hasGps) {
                val remDist = kotlin.math.hypot((targetX - liveX).toDouble(), (targetY - liveY).toDouble()).toFloat()
                val cancelled = !leaseManager.isValid(lease) || activeJob?.isActive != true
                val reason = when {
                    cancelled -> EpisodeTerminationReason.USER_CANCELLED
                    remDist <= 28f -> EpisodeTerminationReason.NATURAL_TERMINATION
                    tick >= maxTicks -> EpisodeTerminationReason.TIMEOUT_TRUNCATED
                    else -> EpisodeTerminationReason.ENV_ANOMALY
                }
                replayLogger.finishEpisode(
                    terminalStateVec = termFeat.toFloatArray(),
                    terminalPos = NavPoint(liveX, liveY, mapId = liveMapId, layer = liveLayer, z = liveZ),
                    terminalDistToGoal = remDist,
                    terminalFeatures = termFeat,
                    terrainGrid = terrainGrid,
                    terminated = reason == EpisodeTerminationReason.NATURAL_TERMINATION,
                    truncated = reason == EpisodeTerminationReason.TIMEOUT_TRUNCATED || reason == EpisodeTerminationReason.USER_CANCELLED,
                    reason = reason
                )
            }
            replayLogger.close()
            runCatching { executor.gamepadReset() }
        }

        if (tick >= maxTicks) {
            finalOutcome = MissionOutcome.TIMEOUT
            markStep("main_loop", WorkflowStepStatus.FAILED, "达到步数上限($maxTicks)，未获成功证据")
            finishWorkflow("达到最大步数预算($maxTicks)，任务超时截断（未判定成功）", outcome = finalOutcome)
        } else if (!leaseManager.isValid(lease)) {
            finalOutcome = MissionOutcome.CANCELLED
            markStep("main_loop", WorkflowStepStatus.SKIPPED, "任务被取消")
            finishWorkflow("任务已取消", outcome = finalOutcome)
        } else {
            val stepStatus = if (finalOutcome == MissionOutcome.SUCCESS) WorkflowStepStatus.DONE else WorkflowStepStatus.FAILED
            markStep("main_loop", stepStatus, "结束状态=${finalOutcome.zhLabel} ($tick 步, 采集${replayLogger.loggedTransitions}条样本)")
            finishWorkflow("运行结束（状态：${finalOutcome.zhLabel}）", outcome = finalOutcome)
        }
    }

    private suspend fun performPhysicalUnstick(rawFeat: GenshinFrameFeatures, escapeCountInSpot: Int) {
        if (rawFeat.isClimbing && !rawFeat.isSwimming) {
            executor.gamepadSetState(buttonsMask = UhidVirtualGamepad.BTN_B)
            delay(160L)
            executor.gamepadReset()
            delay(400L)
        }
        if (!rawFeat.isSwimming) {
            val strafeSign = if (escapeCountInSpot % 2 == 1) 1f else -1f
            when {
                escapeCountInSpot <= 2 -> {
                    logLine("↩ 障碍脱困(#$escapeCountInSpot)：后退 + 侧移跳跃脱离栅栏/屋檐/树干")
                    executor.gamepadSetState(lx = 0f, ly = 1f, rx = strafeSign * 0.45f)
                    delay(850L)
                    executor.gamepadSetState(lx = strafeSign, ly = 0.25f, rx = strafeSign * 0.65f, buttonsMask = UhidVirtualGamepad.BTN_A)
                    delay(220L)
                    executor.gamepadSetState(lx = strafeSign, ly = -0.75f, rx = strafeSign * 0.35f, buttonsMask = UhidVirtualGamepad.BTN_RB)
                    delay(750L)
                    executor.gamepadReset()
                }
                escapeCountInSpot % 3 == 0 -> {
                    logLine("↩ 桥底/死角深度脱困(#$escapeCountInSpot)：松手 + 长距离纯直退(禁跳) + 侧后撤离")
                    executor.gamepadSetState(ly = 1f, buttonsMask = UhidVirtualGamepad.BTN_B)
                    delay(160L)
                    executor.gamepadSetState(lx = 0f, ly = 1f, rx = 0f)
                    delay(1800L)
                    executor.gamepadSetState(lx = strafeSign, ly = 0.65f, rx = 0f)
                    delay(1200L)
                    executor.gamepadReset()
                }
                escapeCountInSpot % 3 == 1 -> {
                    logLine("↩ 桥底掉头脱困(#$escapeCountInSpot)：纯直退 + 原地180°掉头 + 冲刺撤离桥区")
                    executor.gamepadSetState(ly = 1f, buttonsMask = UhidVirtualGamepad.BTN_B)
                    delay(160L)
                    executor.gamepadSetState(lx = 0f, ly = 1f, rx = 0f)
                    delay(1600L)
                    executor.gamepadSetState(lx = 0f, ly = 0f, rx = strafeSign * 0.95f)
                    delay(1100L)
                    executor.gamepadSetState(lx = 0f, ly = -1f, rx = 0f, buttonsMask = UhidVirtualGamepad.BTN_RB)
                    delay(1400L)
                    executor.gamepadReset()
                }
                else -> {
                    val swapDpad = when ((escapeCountInSpot / 3) % 3) {
                        0 -> UhidVirtualGamepad.DPAD_UP
                        1 -> UhidVirtualGamepad.DPAD_RIGHT
                        else -> UhidVirtualGamepad.DPAD_LEFT
                    }
                    logLine("⚡ 地形穿模脱困(#$escapeCountInSpot)：松手 + 切换碰撞箱 + 倒退转向撤离！")
                    executor.gamepadSetState(ly = 1f, buttonsMask = UhidVirtualGamepad.BTN_B)
                    delay(180L)
                    executor.gamepadReset()
                    delay(240L)
                    executor.gamepadSetState(dpad = swapDpad)
                    delay(160L)
                    executor.gamepadReset()
                    delay(380L)
                    executor.gamepadSetState(lx = 0f, ly = 1f, rx = 0f)
                    delay(1300L)
                    executor.gamepadSetState(lx = strafeSign * 0.85f, ly = 0.25f, rx = strafeSign * 0.85f)
                    delay(900L)
                    executor.gamepadSetState(lx = 0f, ly = -1f, rt = 1f)
                    delay(220L)
                    executor.gamepadSetState(lx = 0f, ly = -1f, buttonsMask = UhidVirtualGamepad.BTN_RB)
                    delay(900L)
                    executor.gamepadReset()
                }
            }
        } else if (escapeCountInSpot >= 2) {
            val swimTurn = if (escapeCountInSpot % 2 == 1) 1f else -1f
            logLine("🏊 水域卡桩脱困(#$escapeCountInSpot)：倒游退离桥墩 + 侧转寻岸")
            executor.gamepadSetState(lx = 0f, ly = 1f, rx = 0f)
            delay(1000L)
            executor.gamepadSetState(lx = swimTurn * 0.8f, ly = 0.2f, rx = swimTurn * 0.88f)
            delay(750L)
            executor.gamepadReset()
        }
    }

    private suspend fun scanOpenCorridorHeading(
        baseGoalRad: Double,
        escapeCountInSpot: Int,
        visual3d: TinyVisualTraversabilityNet?,
        terrainGrid: TeyvatTerrainCostGrid? = null,
        liveX: Float = 0f,
        liveY: Float = 0f
    ): Pair<Double, Float> {
        var bestScore = -99f
        var bestHeading = baseGoalRad
        val scanDir = if (escapeCountInSpot % 2 == 1) 0.78f else -0.78f
        repeat(4) {
            executor.gamepadSetState(lx = 0f, ly = 0f, rx = scanDir)
            delay(300L)
            executor.gamepadReset()
            val sb = captureJpegBytes()
            val sBmp = sb?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
            if (sBmp != null) {
                try {
                    val sf = featureExtractor.extract(sBmp, 0f, 0f, 0f)
                    val sp = visual3d?.predict(sBmp)
                    val sHead = kotlin.math.atan2(sf.headingSin.toDouble(), sf.headingCos.toDouble())
                    val visScore = if (sp != null) {
                        sp.centerOpenness + sp.groundWalkable - sp.deadWallRisk - 0.5f * sp.dropoffRisk - 0.8f * sp.waterAheadRisk
                    } else {
                        sf.clearCenter - sf.upperWallRatio
                    }
                    val gridScore = if (terrainGrid != null) {
                        var gs = 0f
                        for (d in doubleArrayOf(16.0, 32.0, 48.0)) {
                            val cls = terrainGrid.classAtWorld(
                                (liveX + kotlin.math.cos(sHead) * d).toFloat(),
                                (liveY + kotlin.math.sin(sHead) * d).toFloat()
                            )
                            gs += when (cls) {
                                TeyvatTerrainCostGrid.CLASS_ROAD -> 0.85f
                                TeyvatTerrainCostGrid.CLASS_PLAINS -> 0.45f
                                TeyvatTerrainCostGrid.CLASS_HILLS -> 0.10f
                                else -> -1.6f
                            }
                        }
                        gs
                    } else 0f
                    val alignBonus = 0.55f * kotlin.math.cos(sHead - baseGoalRad).toFloat()
                    val sc = visScore + gridScore + alignBonus
                    if (sc > bestScore) {
                        bestScore = sc
                        bestHeading = sHead
                    }
                } finally {
                    sBmp.recycle()
                }
            }
        }
        return bestHeading to bestScore
    }

    private suspend fun actuateWithPulseDamping(
        lx: Float,
        ly: Float,
        rx: Float,
        rt: Float,
        mask: Int,
        bearingDeg: Float,
        useShortTurnPulse: Boolean
    ) {
        if (useShortTurnPulse) {
            val pulseMs = (75L + (kotlin.math.abs(bearingDeg) * 2.1f).toLong()).coerceIn(85L, 165L)
            executor.gamepadSetState(lx = lx, ly = ly, rx = rx, rt = rt, buttonsMask = mask)
            delay(pulseMs)
            executor.gamepadSetState(lx = lx, ly = ly, rx = 0f, rt = rt, buttonsMask = mask)
            delay(340L - pulseMs)
        } else {
            executor.gamepadSetState(lx = lx, ly = ly, rx = rx, rt = rt, buttonsMask = mask)
            delay(340L)
        }
    }

    private data class PurePursuitLookahead(
        val lookaheadX: Float,
        val lookaheadY: Float,
        val distToLookahead: Float,
        val nextTurnAngleNorm: Float,
        val crossTrackErrorNorm: Float
    )

    /**
     * Pure-Pursuit polyline lookahead (`55u` ahead along A* path) + upcoming road curvature & cross-track offset.
     * Eliminates waypoint-overshoot whip-back and gives Jev v7.0-RL smooth forward geometry!
     */
    private fun computePurePursuitLookahead(
        liveX: Float,
        liveY: Float,
        waypoints: List<NavPoint>,
        wpIdx: Int,
        targetX: Float,
        targetY: Float,
        lookaheadUnits: Float = 55f
    ): PurePursuitLookahead {
        if (waypoints.isEmpty() || wpIdx >= waypoints.size) {
            val d = kotlin.math.hypot((targetX - liveX).toDouble(), (targetY - liveY).toDouble()).toFloat()
            return PurePursuitLookahead(targetX, targetY, d, 0f, 0f)
        }
        // Upcoming bend angle between current segment and next segment (computed first so hairpin corners shrink lookahead!)
        val nextTurnNorm = if (wpIdx + 1 < waypoints.size) {
            val w0 = waypoints[wpIdx]
            val w1 = waypoints[wpIdx + 1]
            val a1 = kotlin.math.atan2((w0.y - liveY).toDouble(), (w0.x - liveX).toDouble())
            val a2 = kotlin.math.atan2((w1.y - w0.y).toDouble(), (w1.x - w0.x).toDouble())
            var da = a2 - a1
            while (da > Math.PI) da -= 2.0 * Math.PI
            while (da < -Math.PI) da += 2.0 * Math.PI
            (Math.toDegrees(da) / 90.0).toFloat().coerceIn(-1f, 1f)
        } else 0f

        // Corner-safe adaptive lookahead: shrink chord on sharp mountain bends (>= 22°) so she NEVER cuts corners into cliffs!
        val effectiveLookahead = if (kotlin.math.abs(nextTurnNorm) >= 0.25f) {
            (lookaheadUnits * (1f - 0.60f * kotlin.math.abs(nextTurnNorm))).coerceIn(20f, lookaheadUnits)
        } else lookaheadUnits

        var lx = waypoints.last().x
        var ly = waypoints.last().y
        var prevX = liveX
        var prevY = liveY
        var prevSegAng: Double? = null
        var accDist = 0f
        for (i in wpIdx until waypoints.size) {
            val wx = waypoints[i].x
            val wy = waypoints[i].y
            val segLen = kotlin.math.hypot((wx - prevX).toDouble(), (wy - prevY).toDouble()).toFloat()
            val segAng = if (segLen > 1e-3f) kotlin.math.atan2((wy - prevY).toDouble(), (wx - prevX).toDouble()) else prevSegAng
            if (prevSegAng != null && segAng != null) {
                var bend = segAng - prevSegAng
                while (bend > Math.PI) bend -= 2.0 * Math.PI
                while (bend < -Math.PI) bend += 2.0 * Math.PI
                if (kotlin.math.abs(Math.toDegrees(bend)) >= 28.0 && accDist >= 12f) {
                    // Stop right at the corner vertex instead of cutting through an inner cliff!
                    lx = prevX
                    ly = prevY
                    break
                }
            }
            if (accDist + segLen >= effectiveLookahead && segLen > 1e-3f) {
                val t = ((effectiveLookahead - accDist) / segLen).coerceIn(0f, 1f)
                lx = prevX + (wx - prevX) * t
                ly = prevY + (wy - prevY) * t
                break
            }
            accDist += segLen
            lx = wx
            ly = wy
            prevX = wx
            prevY = wy
            prevSegAng = segAng
        }
        val distToLa = kotlin.math.hypot((lx - liveX).toDouble(), (ly - liveY).toDouble()).toFloat()

        // Signed cross-track error relative to current road segment (wpIdx-1 -> wpIdx)
        val crossTrackNorm = if (wpIdx > 0 && wpIdx < waypoints.size) {
            val a = waypoints[wpIdx - 1]
            val b = waypoints[wpIdx]
            val dx = (b.x - a.x).toDouble()
            val dy = (b.y - a.y).toDouble()
            val len = kotlin.math.hypot(dx, dy)
            if (len > 1e-3) {
                val signedDist = ((liveX - a.x) * dy - (liveY - a.y) * dx) / len
                (signedDist / 32.0).toFloat().coerceIn(-1f, 1f)
            } else 0f
        } else 0f

        return PurePursuitLookahead(lx, ly, distToLa, nextTurnNorm, crossTrackNorm)
    }

    /**
     * Fuses Colab-distilled 3D-CNN v2 predictions, Pure-Pursuit geometry, motion inertia, and
     * directional grid water/land lookahead into Jev v7.0-RL's 44D feature vector.
     */
    private fun fuse3dVisionIntoFeatures(
        raw: GenshinFrameFeatures,
        pred3d: VisualTraversabilityPrediction?,
        hasGps: Boolean,
        desiredBearingRad: Double,
        worldX: Float,
        prevRx: Float = 0f,
        prevLy: Float = 0f,
        yawRateNorm: Float = 0f,
        cruiseLockRatio: Float = 0f,
        distToLookaheadNorm: Float = 0f,
        nextTurnAngleNorm: Float = 0f,
        crossTrackErrorNorm: Float = 0f,
        gridLookahead: TeyvatTerrainCostGrid.DirectionalTerrainLookahead =
            TeyvatTerrainCostGrid.DirectionalTerrainLookahead(0f, 0.75f, 0.75f, 0.75f),
        consecutiveBlockedNorm: Float = 0f,
        localRevisitDensity: Float = 0f,
        netProgress10sNorm: Float = 0f
    ): GenshinFrameFeatures {
        val headingRad = kotlin.math.atan2(raw.headingSin.toDouble(), raw.headingCos.toDouble())
        val bearingNorm = if (hasGps) {
            var diff = desiredBearingRad - headingRad
            while (diff > Math.PI) diff -= 2.0 * Math.PI
            while (diff < -Math.PI) diff += 2.0 * Math.PI
            (diff / Math.PI).toFloat().coerceIn(-1f, 1f)
        } else {
            raw.targetBearingNorm
        }

        val v7Ctx = JevV7MotionContext(
            prevRx = prevRx,
            prevLy = prevLy,
            yawRateNorm = yawRateNorm,
            cruiseLockRatio = cruiseLockRatio,
            distToLookaheadNorm = distToLookaheadNorm,
            nextTurnAngleNorm = nextTurnAngleNorm,
            crossTrackErrorNorm = crossTrackErrorNorm,
            gridAheadWater = gridLookahead.aheadWater,
            gridLeftSafe = gridLookahead.leftSafe,
            gridRightSafe = gridLookahead.rightSafe,
            cnnWaterAheadRisk = pred3d?.waterAheadRisk ?: 0f,
            cnnClimbableLedgeScore = pred3d?.climbableLedgeScore ?: 0f
        )

        val cnnWall = pred3d?.deadWallRisk ?: 0f
        val cnnWalk = pred3d?.groundWalkable ?: 0.70f
        val cnnOpen = pred3d?.centerOpenness ?: 0.70f
        val cnnDrop = pred3d?.dropoffRisk ?: 0f
        val cnnLrDiff = if (pred3d != null) (pred3d.rightOpenness - pred3d.leftOpenness).coerceIn(-1f, 1f) else 0f
        // Depth-gated close wall: when Tiny-CNN v4 sees open flat ground (deadWall < 0.30, walk > 0.45)
        // and character is NOT physically flow-blocked, NEVER mistake a distant blue mountain 50m away
        // for an immediate close wall!
        val rgbCloseWall = if (pred3d == null || cnnWall >= 0.32f || cnnWalk < 0.45f || raw.v8.flowBlockedWhileFwd >= 0.50f) {
            maxOf(raw.v8.closeWallCenter, raw.v8.torsoObstacleScore)
        } else {
            0f
        }
        val fusedUpperWall = if (pred3d != null) {
            maxOf(0.65f * cnnWall + 0.35f * raw.upperWallRatio, rgbCloseWall * 0.85f)
        } else {
            maxOf(raw.upperWallRatio, raw.v8.closeWallCenter * 0.85f)
        }
        val wallAheadImm = maxOf(
            cnnWall,
            rgbCloseWall,
            if (raw.isClimbing) 0.90f else 0f
        ).coerceIn(0f, 1f)
        val waterEntry = maxOf(
            pred3d?.waterAheadRisk ?: 0f,
            gridLookahead.aheadWater,
            raw.v8.waterEntryRisk
        ).coerceIn(0f, 1f)
        val stamClimbFeas = (((raw.staminaRatio - 0.30f) / 0.45f).coerceIn(0f, 1f) * (1f - 0.65f * fusedUpperWall)).coerceIn(0f, 1f)
        val v8Ctx = raw.v8.copy(
            cnnDeadWallRisk = cnnWall,
            cnnGroundWalkable = cnnWalk,
            cnnCenterOpenness = cnnOpen,
            cnnDropoffRisk = cnnDrop,
            cnnLeftMinusRightOpen = cnnLrDiff,
            consecutiveBlockedNorm = consecutiveBlockedNorm,
            localRevisitDensity = localRevisitDensity,
            netProgress10sNorm = netProgress10sNorm,
            staminaClimbFeasible = stamClimbFeas,
            wallAheadImmediate = wallAheadImm,
            waterEntryRisk = waterEntry,
            gridForwardSafe = gridLookahead.forwardSafe
        )

        if (pred3d == null) {
            return raw.copy(
                targetBearingNorm = bearingNorm,
                upperWallRatio = fusedUpperWall,
                postureDiving = if (hasGps && worldX > -2400f) 0f else raw.postureDiving,
                v7 = v7Ctx,
                v8 = v8Ctx
            )
        }
        val five = pred3d.toFiveSectors()
        // Blend 65% learned 3D-CNN depth openness + 35% legacy sky/horizon cues for rock-solid stability
        return raw.copy(
            targetBearingNorm = bearingNorm,
            clearFarLeft = 0.65f * five[0] + 0.35f * raw.clearFarLeft,
            clearLeft = 0.65f * five[1] + 0.35f * raw.clearLeft,
            clearCenter = 0.65f * five[2] + 0.35f * raw.clearCenter,
            clearRight = 0.65f * five[3] + 0.35f * raw.clearRight,
            clearFarRight = 0.65f * five[4] + 0.35f * raw.clearFarRight,
            upperWallRatio = fusedUpperWall,
            lowerDropoffRisk = 0.60f * pred3d.dropoffRisk + 0.40f * raw.lowerDropoffRisk,
            roadAheadCenter = maxOf(raw.roadAheadCenter, pred3d.groundWalkable * 0.85f),
            postureDiving = if (hasGps && worldX > -2400f) 0f else raw.postureDiving,
            v7 = v7Ctx,
            v8 = v8Ctx
        )
    }

    private suspend fun captureJpegBytes(): ByteArray? {
        val b64 = executor.captureScreenBase64Jpeg(maxWidth = 960, quality = 76)
        if (b64.isBlank()) return null
        return runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull()
    }

    private suspend fun captureAndClassify(): ScreenStateSnapshot? {
        val bytes = captureJpegBytes() ?: return null
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        return try {
            val snap = stateClassifier.classify(bmp, isGenshinForeground = true)
            _snapshot.value = _snapshot.value.copy(
                screenState = snap.state,
                controlMode = snap.controlMode
            )
            snap
        } finally {
            bmp.recycle()
        }
    }

    private suspend fun isPackageForeground(pkg: String): Boolean {
        val res = executor.execShell("dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity'", timeoutMs = 4000L)
        return res.stdout.contains(pkg)
    }

    private suspend fun detectScreenSize() {
        val res = executor.execShell("wm size", timeoutMs = 3000L)
        val m = Regex("(\\d+)x(\\d+)").find(res.stdout) ?: return
        val a = m.groupValues[1].toIntOrNull() ?: return
        val b = m.groupValues[2].toIntOrNull() ?: return
        // Genshin runs in landscape
        screenWidth = maxOf(a, b)
        screenHeight = minOf(a, b)
    }

    private fun buildStepsForMission(mission: AgentMissionType): List<WorkflowStepState> = when (mission) {
        AgentMissionType.DAILY_FULL_ROUTINE -> listOf(
            WorkflowStepState("bootstrap", "1. 启动原神 & 连接虚拟手柄"),
            WorkflowStepState("clear_entry", "2. 清理重连/空月祝福/开屏弹窗"),
            WorkflowStepState("verify_ctrl", "3. 核验或自动切换手柄模式"),
            WorkflowStepState("daily_claim", "4. 巡检冒险之证每日历练点"),
            WorkflowStepState("main_loop", "5. 自主跑图 + 遇怪战斗 + 自动拾取")
        )
        AgentMissionType.SMART_NAVIGATE -> listOf(
            WorkflowStepState("bootstrap", "1. 启动原神 & 连接虚拟手柄"),
            WorkflowStepState("clear_entry", "2. 清理开屏/空月/复苏弹窗"),
            WorkflowStepState("verify_ctrl", "3. 核验或自动切换手柄模式"),
            WorkflowStepState("main_loop", "4. A*+3D视觉+Jev跑图(含战斗拾取)")
        )
        AgentMissionType.COMBAT_SPECIALIST -> listOf(
            WorkflowStepState("bootstrap", "1. 启动原神 & 连接虚拟手柄"),
            WorkflowStepState("clear_entry", "2. 清理开屏/复苏弹窗"),
            WorkflowStepState("verify_ctrl", "3. 核验手柄模式"),
            WorkflowStepState("main_loop", "4. 战斗专家接管(Q/E/盾/切人/清场拾取)")
        )
        AgentMissionType.LOOT_AND_DIALOG -> listOf(
            WorkflowStepState("bootstrap", "1. 启动原神 & 连接虚拟手柄"),
            WorkflowStepState("clear_entry", "2. 清理开屏弹窗"),
            WorkflowStepState("verify_ctrl", "3. 核验控制模式"),
            WorkflowStepState("main_loop", "4. 持续监测自动拾取[X]与对话跳过")
        )
        AgentMissionType.SWITCH_TO_GAMEPAD -> listOf(
            WorkflowStepState("bootstrap", "1. 启动原神 & 连接虚拟手柄"),
            WorkflowStepState("clear_entry", "2. 清理开屏弹窗"),
            WorkflowStepState("verify_ctrl", "3. 自动切至 Xbox 手柄模式")
        )
    }

    private fun markStep(id: String, status: WorkflowStepStatus, note: String) {
        val cur = _snapshot.value
        val updated = cur.steps.map {
            if (it.id == id) it.copy(status = status, note = note) else it
        }
        val title = updated.firstOrNull { it.id == id }?.title ?: cur.currentStepTitle
        _snapshot.value = cur.copy(
            steps = updated,
            currentStepTitle = title,
            statusLine = "$title：$note",
            recentLogs = appendLog(cur.recentLogs, "[${status.name}] $title - $note")
        )
    }

    private fun incrementUiRecovery(desc: String) {
        val cur = _snapshot.value
        _snapshot.value = cur.copy(
            uiRecoveries = cur.uiRecoveries + 1,
            recentLogs = appendLog(cur.recentLogs, "🛠 $desc")
        )
    }

    private fun logLine(msg: String) {
        val cur = _snapshot.value
        _snapshot.value = cur.copy(recentLogs = appendLog(cur.recentLogs, msg))
    }

    private fun finishWorkflow(summary: String, outcome: MissionOutcome = MissionOutcome.UNKNOWN) {
        val cur = _snapshot.value
        _snapshot.value = cur.copy(
            running = false,
            specialist = ActiveSpecialist.IDLE,
            currentStepTitle = outcome.zhLabel,
            statusLine = summary,
            outcome = outcome,
            recentLogs = appendLog(cur.recentLogs, "■ [${outcome.name}] $summary")
        )
    }

    private fun appendLog(existing: List<String>, line: String): List<String> {
        val stamped = "${timeFmt.format(Date())} $line"
        return (listOf(stamped) + existing).take(16)
    }
}
