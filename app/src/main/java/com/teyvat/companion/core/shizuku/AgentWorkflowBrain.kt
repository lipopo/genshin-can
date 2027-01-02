package com.teyvat.companion.core.shizuku

import android.graphics.Bitmap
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
import com.teyvat.companion.core.agent.NavigationCoreInput
import com.teyvat.companion.core.agent.UnifiedNavigationCore
import com.teyvat.companion.core.agent.sameCommand
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * High-level user-selectable autonomous agent missions orchestrated by [AgentWorkflowBrain].
 */
enum class AgentMissionType(val labelZh: String, val shortLabel: String) {
    DAILY_FULL_ROUTINE("每日委托与奖励", "一键日常"),
    SMART_NAVIGATE("智能跑图(含战斗/拾取)", "智能跑图"),
    CLEAR_CAMP("传送跑点清怪拾取", "清怪闭环"),
    WORLD_GATHER("全域材料采集", "全域采集"),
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
    val spatialDebugText: String = "--",
    val spatialGatherMode: GatherControlMode = GatherControlMode.SPATIAL_ASSIST,
    val spatialDebugEnabled: Boolean = false,
    val unifiedMoEMode: UnifiedMoEMode = UnifiedMoEMode.OFF,
    val moeTelemetry: String = "--",
    val latencyText: String = "--",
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
        //    Freeze break-free prompt MUST immediately enter combat specialist to mash [A],
        //    and critically low HP (< 30%) while in active combat MUST NEVER stop to pick up loot!
        if (snapshot.breakFreePrompt) {
            return RouteAction.ENGAGE_COMBAT
        }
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

        // 4a. Combat preemption (engage down to 30% HP; <30% handled by global SURVIVAL_EVADE above)
        val allowCombatNow = when (mission) {
            AgentMissionType.COMBAT_SPECIALIST,
            AgentMissionType.WORLD_GATHER,
            AgentMissionType.CLEAR_CAMP -> true
            AgentMissionType.DAILY_FULL_ROUTINE -> autoCombatEnabled && snapshot.activeHpRatio >= 0.30f
            AgentMissionType.SMART_NAVIGATE -> autoCombatEnabled && snapshot.activeHpRatio >= 0.30f
            else -> false
        }
        val activeTargetVisible = mission == AgentMissionType.CLEAR_CAMP &&
            (snapshot.enemyLevelX != null || snapshot.targetBarX != null || snapshot.threatChevron)
        if ((snapshot.combatEngaged || activeTargetVisible) && allowCombatNow) {
            return RouteAction.ENGAGE_COMBAT
        }

        // 4b. Opportunistic Loot / Chest / Statue / NPC [X] pickup (strictly gated by autoLootEnabled)
        if (snapshot.lootInteractPrompt &&
            (mission == AgentMissionType.LOOT_AND_DIALOG ||
                (autoLootEnabled &&
                    (mission == AgentMissionType.DAILY_FULL_ROUTINE ||
                        mission == AgentMissionType.SMART_NAVIGATE ||
                        mission == AgentMissionType.CLEAR_CAMP ||
                        mission == AgentMissionType.COMBAT_SPECIALIST)))
        ) {
            return RouteAction.COLLECT_LOOT
        }

        // 4c. Mission-specific main loop
        return when (mission) {
            AgentMissionType.DAILY_FULL_ROUTINE,
            AgentMissionType.WORLD_GATHER,
            AgentMissionType.SMART_NAVIGATE,
            AgentMissionType.CLEAR_CAMP -> RouteAction.RUN_TRAVERSAL_STEP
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
    executor: ShizukuExecutor,
    private val featureExtractor: GenshinFrameFeatureExtractor,
    private val traversalPolicyProvider: () -> JevTraversalPolicy,
    private val visual3dNetProvider: () -> TinyVisualTraversabilityNet?,
    private val navPlannerProvider: () -> TeyvatNavigationPlanner?,
    private val minimapLocalizerProvider: () -> MinimapLocalizer?,
    private val genshinPackageProvider: () -> String = { "com.miHoYo.Yuanshen" },
    private val leaseManager: ControlLeaseManager = com.teyvat.companion.core.agent.AgentControlHub.leaseManager,
    private val stallModel: StallModel? = null,
    private val replayPath: String = JevRlReplayLogger.DEFAULT_REPLAY_64D_PATH,
    private val movementOnly: Boolean = false,
    private val waypointMode: WaypointMode = WaypointMode.OFF,
    private val waypointModel: TinyVisualTraversabilityV5Net? = null,
    private val waypointLog: java.io.File? = null,
    private val motionCalibrationProvider: () -> GatherMotionCalibration = { GatherMotionCalibration() },
    private val spatialPerceptionProvider: () -> GatherSpatialPerception? = { null },
    private val unifiedMoEProvider: () -> JevUnifiedMoENet? = { null }
) {
    private val executor = SessionGamepad(executor, leaseManager)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateClassifier = GenshinScreenStateClassifier()

    @Volatile
    private var currentLease: ControlLease? = null

    private var screenWidth = 2560
    private var screenHeight = 1600
    private val uiRouteStore = UiRouteMemoryStore(
        java.io.File(java.io.File(replayPath).absoluteFile.parentFile, "ui_route_memory.csv")
    )
    private val uiSpecialist = UiInteractionSpecialist(
        executor = this.executor,
        screenWidthProvider = { screenWidth },
        screenHeightProvider = { screenHeight },
        routeStore = uiRouteStore
    )

    private val _snapshot = MutableStateFlow(AgentBrainSnapshot())
    val snapshot: StateFlow<AgentBrainSnapshot> = _snapshot.asStateFlow()

    private val _hudTelemetry = MutableStateFlow(JevHudTelemetry())
    val hudTelemetry: StateFlow<JevHudTelemetry> = _hudTelemetry.asStateFlow()

    @Volatile
    private var activeJob: Job? = null

    @Volatile
    private var passiveHudJob: Job? = null

    @Volatile
    private var lastVerifiedPos: NavPoint? = null

    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    fun setAutoCombatEnabled(enabled: Boolean) {
        _snapshot.value = _snapshot.value.copy(autoCombatEnabled = enabled)
    }

    fun setAutoLootEnabled(enabled: Boolean) {
        _snapshot.value = _snapshot.value.copy(autoLootEnabled = enabled)
    }

    fun setSpatialGatherMode(mode: GatherControlMode) {
        _snapshot.value = _snapshot.value.copy(spatialGatherMode = mode)
    }

    fun setSpatialDebugEnabled(enabled: Boolean) {
        _snapshot.value = _snapshot.value.copy(
            spatialDebugEnabled = enabled,
            spatialDebugText = if (enabled) _snapshot.value.spatialDebugText else "--"
        )
    }

    fun setUnifiedMoEMode(mode: UnifiedMoEMode) {
        _snapshot.value = _snapshot.value.copy(
            unifiedMoEMode = mode,
            moeTelemetry = if (mode == UnifiedMoEMode.OFF) "--" else _snapshot.value.moeTelemetry
        )
    }

    internal fun renderExtendedMapPatch(worldX: Float, worldY: Float): GatherAtlas.TilePatch? =
        minimapLocalizerProvider()?.renderExtendedTilePatch(worldX, worldY)

    internal fun planHudSegmentAStar(x0: Float, y0: Float, x1: Float, y1: Float): List<Pair<Float, Float>>? {
        val planner = navPlannerProvider() ?: return null
        val plan = runCatching {
            planner.planRoute(
                currentPos = NavPoint(x0, y0),
                targetPos = NavPoint(x1, y1),
                allowTeleport = false
            )
        }.getOrNull() ?: return null
        if (!plan.isFeasible || plan.waypoints.size < 2) return null
        return plan.waypoints.map { it.x to it.y }
    }

    internal fun startHudPlannedRoute(plan: HudBoxRoutePlan) {
        val active = plan.activeStops
        if (active.isEmpty()) return
        val first = active.first().node
        val last = active.last().node
        val mats = active.map { it.node.material }.distinct().joinToString(",")
        _hudTelemetry.value = _hudTelemetry.value.copy(
            hasMacroTarget = true,
            macroTargetName = "框选终点·${last.material}(${active.size}点)",
            macroTargetX = last.x,
            macroTargetY = last.y,
            hasTarget = true,
            targetName = "${first.material} #${first.id}",
            targetX = first.x,
            targetY = first.y,
            waypoints = plan.polyline,
            waypointIndex = 0
        )
        startMission(
            mission = AgentMissionType.WORLD_GATHER,
            targetName = first.material,
            targetX = first.x,
            targetY = first.y,
            noTeleportOverland = false,
            gatherMaterial = mats,
            gatherStops = active.size.coerceIn(1, 20),
            maxTicks = (active.size * 70).coerceIn(120, 600)
        )
    }

    fun cycleSpatialGatherMode(): GatherControlMode {
        val all = GatherControlMode.entries
        val next = all[(_snapshot.value.spatialGatherMode.ordinal + 1) % all.size]
        setSpatialGatherMode(next)
        return next
    }

    /**
     * Enables or disables lightweight ~1 Hz read-only passive GPS & perception telemetry
     * whenever an external display HUD is attached while no autonomous mission is running.
     * Never sends gamepad/touch input and yields immediately whenever a mission starts.
     */
    fun setExternalHudActive(active: Boolean) {
        if (!active) {
            passiveHudJob?.cancel()
            passiveHudJob = null
            return
        }
        if (passiveHudJob?.isActive == true) return
        passiveHudJob = scope.launch {
            val passiveTrail = ArrayDeque<Pair<Float, Float>>()
            val recentFixStore = RecentMinimapFix(
                java.io.File(java.io.File(replayPath).absoluteFile.parentFile, "last_verified_fix.csv")
            )
            val passiveSpatialMem = UnifiedSpatialExperienceMemory(
                java.io.File(java.io.File(replayPath).absoluteFile.parentFile, "unified_spatial_memory.csv")
            )
            var passiveX = (lastVerifiedPos ?: recentFixStore.load())?.x ?: -173.5f
            var passiveY = (lastVerifiedPos ?: recentFixStore.load())?.y ?: 475.5f
            var hasPassiveGps = lastVerifiedPos != null
            var passiveNcc = 0f
            var passiveTick = 0
            var lastGlobalAttemptTick = -99
            var passiveLocalMissStreak = 0
            var passiveCombatStreak = 0
            val hpMedianBuf = ArrayDeque<Float>(5)
            val stamMedianBuf = ArrayDeque<Float>(5)

            fun pushMedian(buf: ArrayDeque<Float>, v: Float): Float {
                buf.addLast(v)
                while (buf.size > 3) buf.removeFirst()
                val sorted = buf.sorted()
                return sorted[sorted.size / 2]
            }

            while (isActive) {
                if (activeJob?.isActive == true || _snapshot.value.running) {
                    delay(600L)
                    continue
                }
                val shizukuStatus = runCatching { executor.refreshStatus() }.getOrNull()
                if (shizukuStatus == null || !shizukuStatus.isReady) {
                    val cur = _hudTelemetry.value
                    _hudTelemetry.value = cur.copy(
                        updatedEpochMs = System.currentTimeMillis(),
                        running = false,
                        missionLabel = "实时监控 · 请先启动 Shizuku",
                        specialistLabel = "等待 Shizuku",
                        statusLine = shizukuStatus?.detail ?: "Shizuku 未运行或未授权，无法读取画面与实时定位"
                    )
                    delay(1500L)
                    continue
                }
                val pkg = genshinPackageProvider()
                val fg = runCatching { isPackageForeground(pkg) }.getOrDefault(false)
                if (!fg) {
                    val cur = _hudTelemetry.value
                    _hudTelemetry.value = cur.copy(
                        updatedEpochMs = System.currentTimeMillis(),
                        running = false,
                        missionLabel = "实时监控 · 未在原神前台",
                        specialistLabel = "待命中",
                        statusLine = "请切回原神画面以启动实时 GPS 与感知监控"
                    )
                    delay(1500L)
                    continue
                }

                val frameBytes = runCatching { captureJpegBytes() }.getOrNull()
                if (frameBytes == null) {
                    delay(900L)
                    continue
                }
                val bmp = BitmapFactory.decodeByteArray(frameBytes, 0, frameBytes.size)
                if (bmp == null) {
                    delay(900L)
                    continue
                }
                try {
                    passiveTick++
                    val snap = stateClassifier.classify(bmp, isGenshinForeground = true)
                    val feat = featureExtractor.extract(
                        bitmap = bmp,
                        targetBearingNorm = 0f,
                        prevLy = 0f,
                        prevRx = 0f
                    )
                    val headingRad = kotlin.math.atan2(feat.headingSin.toDouble(), feat.headingCos.toDouble())
                    // Immediately invalidate stale coordinates on loading/teleport/world-map/death so
                    // the very first playable frame after warping snaps cleanly via top-left minimap!
                    if (snap.state == GenshinScreenState.LOADING_SCREEN ||
                        snap.state == GenshinScreenState.WORLD_MAP ||
                        snap.state == GenshinScreenState.DEATH_REVIVE
                    ) {
                        hasPassiveGps = false
                        passiveLocalMissStreak = 0
                        lastGlobalAttemptTick = -99
                        passiveTrail.clear()
                    }
                    val localizer = minimapLocalizerProvider()
                    if (localizer != null && snap.minimapPresent) {
                        val tryLocal = if (hasPassiveGps) {
                            localizer.localize(
                                frameBitmap = bmp,
                                priorPos = NavPoint(passiveX, passiveY),
                                headingRad = headingRad,
                                searchRadiusUnits = 112f,
                                forceGlobal = false
                            )
                        } else null
                        val localOk = tryLocal != null && tryLocal.ncc >= 0.44f
                        if (hasPassiveGps && !localOk) {
                            passiveLocalMissStreak++
                        } else if (localOk) {
                            passiveLocalMissStreak = 0
                        }
                        val needGlobal = !localOk && (
                            !hasPassiveGps ||
                                passiveLocalMissStreak >= 2 ||
                                (passiveTick - lastGlobalAttemptTick) >= 3
                            )
                        val fix = if (needGlobal) {
                            lastGlobalAttemptTick = passiveTick
                            localizer.localize(
                                frameBitmap = bmp,
                                priorPos = NavPoint(passiveX, passiveY),
                                headingRad = headingRad,
                                forceGlobal = true
                            )
                        } else tryLocal

                        val minNcc = if (hasPassiveGps && !needGlobal) 0.38f else 0.50f
                        if (fix != null && fix.ncc >= minNcc) {
                            val jump = if (hasPassiveGps) {
                                kotlin.math.hypot((fix.pos.x - passiveX).toDouble(), (fix.pos.y - passiveY).toDouble())
                            } else 0.0
                            if (jump > 140.0) {
                                // Detected post-teleport jump: reset trail so no straight line crosses the whole map
                                passiveTrail.clear()
                            }
                            passiveX = fix.pos.x
                            passiveY = fix.pos.y
                            passiveNcc = fix.ncc
                            hasPassiveGps = true
                            passiveLocalMissStreak = 0
                            lastVerifiedPos = fix.pos
                            if (passiveTrail.isEmpty() ||
                                kotlin.math.hypot(
                                    (passiveX - passiveTrail.last().first).toDouble(),
                                    (passiveY - passiveTrail.last().second).toDouble()
                                ) >= 2.5
                            ) {
                                passiveTrail.addLast(passiveX to passiveY)
                                while (passiveTrail.size > 160) passiveTrail.removeFirst()
                            }
                        }
                    }

                    val modeHint = when {
                        snap.isGamepadReady -> "手动监控 · 手柄就绪"
                        snap.needsSwitchToGamepad -> "手动监控 · 触屏(需切手柄)"
                        else -> "手动监控 · ${snap.state.labelZh}"
                    }
                    val hasHardCombatCue = snap.combatEngaged && (
                        snap.targetBarX != null || snap.bossBarVisible || snap.enemyLevelX != null || snap.threatChevron
                        )
                    passiveCombatStreak = if (hasHardCombatCue) (passiveCombatStreak + 1).coerceAtMost(6) else 0
                    val passiveSceneMode = when {
                        passiveCombatStreak >= 2 -> HudSceneMode.COMBAT_TACTICAL
                        snap.state == GenshinScreenState.DIALOG_NPC ||
                            snap.state == GenshinScreenState.REWARD_POPUP ||
                            snap.state == GenshinScreenState.LOADING_SCREEN -> HudSceneMode.STORY_DIALOG
                        else -> HudSceneMode.OVERLAND_TACTICAL
                    }
                    val rawHpNow = if (snap.activeHpRatio in 0.01f..1f) snap.activeHpRatio else feat.hpRatio
                    val smoothHp = if (rawHpNow > 0.01f) pushMedian(hpMedianBuf, rawHpNow) else _hudTelemetry.value.hpRatio
                    val smoothStam = pushMedian(stamMedianBuf, feat.staminaRatio)
                    val pred3d = runCatching { visual3dNetProvider()?.predict(bmp) }.getOrNull()
                    val snapNow = _snapshot.value
                    _hudTelemetry.value = _hudTelemetry.value.copy(
                        updatedEpochMs = System.currentTimeMillis(),
                        running = false,
                        tick = passiveTick,
                        sceneMode = passiveSceneMode,
                        screenStateLabel = snap.state.labelZh,
                        controlModeLabel = snap.controlMode.labelZh,
                        missionLabel = modeHint,
                        specialistLabel = if (hasPassiveGps) "实时定位中" else "小地图全局校准中",
                        statusLine = snap.detail,
                        hasGps = hasPassiveGps,
                        worldX = passiveX,
                        worldY = passiveY,
                        mapId = 2,
                        layer = 0,
                        headingRad = headingRad,
                        gpsNcc = passiveNcc,
                        trail = passiveTrail.toList(),
                        spatialCells = passiveSpatialMem.snapshotHudCells(passiveX, passiveY, 2, 0),
                        clearSectors5 = floatArrayOf(
                            feat.clearFarLeft,
                            feat.clearLeft,
                            feat.clearCenter,
                            feat.clearRight,
                            feat.clearFarRight
                        ),
                        targetBearingNorm = feat.targetBearingNorm,
                        upperWallRatio = feat.upperWallRatio,
                        lowerDropoffRisk = feat.lowerDropoffRisk,
                        waterAheadRatio = feat.v8.waterEntryRisk,
                        roadAheadCenter = feat.roadAheadCenter,
                        speedNorm = feat.v8.wallAheadImmediate,
                        vis3dWallProb = pred3d?.deadWallRisk ?: 0f,
                        vis3dDropProb = pred3d?.dropoffRisk ?: 0f,
                        vis3dGroundProb = pred3d?.groundWalkable ?: 0f,
                        hpRatio = smoothHp,
                        partyHpRatios = snap.partySlotHpRatios.copyOf(),
                        skillEReady = snap.skillEReady,
                        burstQReady = snap.burstQReady,
                        enemyBearingHint = snap.enemyDirectionHint,
                        staminaRatio = smoothStam,
                        staminaSwimFeasible = feat.v8.staminaSwimFeasible,
                        staminaClimbFeasible = feat.v8.staminaClimbFeasible,
                        postureLabel = feat.postureLabel,
                        motionFlow = feat.motionFlow,
                        stuckScore = feat.stuckScore,
                        combatDangerScore = maxOf(feat.combatDangerScore, snap.combatScore),
                        spatialCellCount = passiveSpatialMem.size(),
                        uiRouteSummary = uiRouteStore.summaryLine(),
                        recentLogs = snapNow.recentLogs.take(8)
                    )
                } finally {
                    bmp.recycle()
                }
                delay(850L)
            }
        }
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
        maxTicks: Int = 15_000,
        startStatueId: Int? = null,
        gatherMaterial: String = "*",
        gatherStops: Int = 0,
        gatherAccount: String = GatherAccountScope.DEFAULT_ACCOUNT,
        gatherMode: GatherControlMode? = null,
        spatialDebug: Boolean? = null,
        isolatedGatherOnly: Boolean = false,
        moeMode: UnifiedMoEMode? = null
    ) {
        activeJob?.cancel()
        if (gatherMode != null) setSpatialGatherMode(gatherMode)
        if (spatialDebug != null) setSpatialDebugEnabled(spatialDebug)
        if (moeMode != null) setUnifiedMoEMode(moeMode)
        val effectiveGatherMode = _snapshot.value.spatialGatherMode
        val effectiveSpatialDebug = _snapshot.value.spatialDebugEnabled
        val effectiveMoEMode = _snapshot.value.unifiedMoEMode
        val lease = leaseManager.acquire("AgentWorkflowBrain", "${mission.name}@${System.currentTimeMillis()}")
        currentLease = lease
        stateClassifier.reset()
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

        activeJob = scope.launch(InputSession(lease, genshinPackageProvider())) {
            try {
                runWorkflowPipeline(
                    lease = lease,
                    mission = mission,
                    initialName = if (mission == AgentMissionType.WORLD_GATHER) gatherMaterial else targetName,
                    initialX = targetX,
                    initialY = targetY,
                    gatherStops = gatherStops,
                    gatherAccount = gatherAccount,
                    gatherMode = effectiveGatherMode,
                    spatialDebug = effectiveSpatialDebug,
                    isolatedGatherOnly = isolatedGatherOnly && effectiveGatherMode == GatherControlMode.SPATIAL_SHADOW,
                    moeMode = effectiveMoEMode,
                    noTeleportOverland = noTeleportOverland,
                    maxTicks = maxTicks,
                    startStatueId = startStatueId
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
                executor.finish(lease)
            }
        }
    }

    /** Scope UI retries to one workflow and keep the navigation coroutine below JVM method limits. */
    private inner class WorkflowUi(val mission: AgentMissionType, val gamepadOk: Boolean) {
        var foodCancelSent = false
        var touchModeStreak = 0
        var consecutiveLootTicks = 0
        var lootCooldownUntilTick = 0
        var touchSwitchCooldownUntilTick = 0
        private var uncertainFrames = 0
        private var pendingUiTransition: Triple<UiRouteId, ScreenStateSnapshot, Long>? = null

        suspend fun handle(route: WorkflowBrainRouter.RouteAction, snap: ScreenStateSnapshot, tick: Int): Boolean {
            if (snap.state != GenshinScreenState.UNKNOWN) uncertainFrames = 0
            // Audit previous blocking-UI action against the newly observed frame
            pendingUiTransition?.let { (prevRoute, beforeSnap, startMs) ->
                val audit = uiSpecialist.verifyAndRecordTransition(
                    routeId = prevRoute,
                    before = beforeSnap,
                    after = snap,
                    foregroundAfter = true,
                    latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
                )
                pendingUiTransition = null
                val profile = "${screenWidth}x${screenHeight}"
                if (audit.verdict != TransitionVerdict.VERIFIED_SUCCESS &&
                    audit.verdict != TransitionVerdict.IN_PROGRESS_TRANSITION
                ) {
                    logLine("ui_verify ${prevRoute.name} ${audit.verdict.name}: ${audit.reasonZh}")
                }
                if (uiRouteStore.isDriftTripped(prevRoute, profile)) {
                    finishWorkflow(
                        "UI 路由「${prevRoute.labelZh}」连续失败(${profile})，疑似版本界面变化，需人工确认",
                        MissionOutcome.NEED_HUMAN
                    )
                    return false
                }
            }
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
                    if (mission == AgentMissionType.WORLD_GATHER) {
                        if (snap.state == GenshinScreenState.UNKNOWN && ++uncertainFrames <= 3) {
                            delay(350L)
                            return true
                        }
                        finishWorkflow("采集中遇到${snap.state.labelZh}，停止输入", MissionOutcome.BLOCKED)
                        return false
                    }
                    _snapshot.value = _snapshot.value.copy(
                        specialist = ActiveSpecialist.UI_INTERACTION,
                        statusLine = "自愈：${snap.state.labelZh}"
                    )
                    if (mission == AgentMissionType.CLEAR_CAMP && snap.state == GenshinScreenState.DEATH_REVIVE) {
                        finishWorkflow("队伍全灭，清营中止", MissionOutcome.BLOCKED)
                        return false
                    }
                    if (snap.state == GenshinScreenState.REVIVE_FOOD) {
                        if (foodCancelSent || !gamepadOk) {
                            finishWorkflow("复苏食物框未确认关闭，停止输入", MissionOutcome.BLOCKED)
                            return false
                        }
                        foodCancelSent = true
                    }
                    UiRouteId.forBlockingState(snap.state)?.let { rId ->
                        pendingUiTransition = Triple(rId, snap, System.currentTimeMillis())
                    }
                    val desc = uiSpecialist.handleBlockingState(snap, gamepadOk)
                    incrementUiRecovery(desc)
                }

                WorkflowBrainRouter.RouteAction.SWITCH_TOUCH_TO_GAMEPAD -> {
                    // Strong hysteresis (10 consecutive Touch-mode frames) + 120-tick cooldown after
                    // touch-ignored physical proof so dimmed climbing/water HUD never traps the Brain in UI loop!
                    if (tick < touchSwitchCooldownUntilTick && executor.gamepadIsConnected()) {
                        touchModeStreak = 0
                        // Treat as active Xbox gamepad (touch already proved disabled) -> skip UI loop
                        delay(80L)
                    } else {
                        touchModeStreak++
                        if (touchModeStreak >= 10) {
                            touchModeStreak = 0
                            if (restoreGamepad()) touchSwitchCooldownUntilTick = tick + 120
                        } else {
                            delay(220L)
                        }
                    }
                }

                WorkflowBrainRouter.RouteAction.COLLECT_LOOT -> {
                    consecutiveLootTicks++
                    executor.gamepadReset()
                    val cnt = _snapshot.value.lootInteractions + 1
                    _snapshot.value = _snapshot.value.copy(
                        specialist = ActiveSpecialist.UI_INTERACTION,
                        lootInteractions = cnt,
                        statusLine = "自动拾取/交互 [X] (#$cnt)"
                    )
                    val desc = uiSpecialist.collectLootInteract(gamepadOk, burstCount = 2)
                    logLine("✦ $desc")
                    // Anti-stuck cooldown: if a prompt persists across 2 consecutive attempts
                    // (e.g. NPC, cooking stove, bulletin board), cool down auto-loot for 25 ticks so
                    // traversal NEVER loops spamming [X] in place!
                    if (consecutiveLootTicks >= 2) {
                        consecutiveLootTicks = 0
                        lootCooldownUntilTick = tick + 25
                        logLine("⏭ 连续交互未消失，暂停自动拾取 25 步继续跑图")
                    }
                }
                else -> error("Unexpected UI route $route")
            }
            return true
        }
    }

    private suspend fun runWorkflowPipeline(
        lease: ControlLease,
        mission: AgentMissionType,
        initialName: String,
        initialX: Float,
        initialY: Float,
        gatherStops: Int,
        gatherAccount: String,
        gatherMode: GatherControlMode,
        spatialDebug: Boolean,
        isolatedGatherOnly: Boolean,
        moeMode: UnifiedMoEMode,
        noTeleportOverland: Boolean,
        maxTicks: Int,
        startStatueId: Int?
    ) {
        val setup = runBootstrapAndEntrySetup(mission) ?: return
        val gamepadOk = setup
        if (mission == AgentMissionType.SWITCH_TO_GAMEPAD) return
        val session = requireNotNull(kotlin.coroutines.coroutineContext[InputSession])
        if (mission == AgentMissionType.DAILY_FULL_ROUTINE) {
            val pkg = genshinPackageProvider()
            markStep("daily_claim", WorkflowStepStatus.RUNNING, "检查委托进度")
            val day = DailyHandbook(executor, stateClassifier, { isPackageForeground(pkg) }, ::logLine,
                minimapLocalizerProvider(),navPlannerProvider()?.anchors.orEmpty(),featureExtractor)
            val result = day.use { it.run(initialName) }
            val goal = day.destination
            val landing = day.landing
            if (landing == null || goal == null) {
                markStep("daily_claim", WorkflowStepStatus.FAILED, result.second)
                finishWorkflow(result.second, result.first)
                return
            }
            logLine("daily_destination=$goal landing=$landing")
            markStep("daily_claim", WorkflowStepStatus.DONE, "委托目标和传送落点已确认")
            MissionLoop(lease, AgentMissionType.CLEAR_CAMP, "每日委托·${day.commissionName}", goal.x, goal.y,
                0, gatherAccount, gatherMode, spatialDebug, true, maxTicks.coerceAtMost(320), null, gamepadOk, session, landing,
                moeMode = moeMode).run()
            return
        }
        MissionLoop(lease, mission, initialName, initialX, initialY, gatherStops, gatherAccount, gatherMode,
            spatialDebug, noTeleportOverland, maxTicks, startStatueId, gamepadOk, session,
            isolatedGatherOnly = isolatedGatherOnly, moeMode = moeMode).run()
    }

    // Per-lease state. Avoid spilling dozens of fields at every suspend point (JVM 64K method limit).
    private inner class MissionLoop(
        private val lease: ControlLease, private val mission: AgentMissionType,
        private val initialName: String, initialX: Float, initialY: Float, private val gatherStops: Int,
        private val gatherAccount: String,
        private val gatherMode: GatherControlMode,
        private val spatialDebug: Boolean,
        private val noTeleportOverland: Boolean, private val maxTicks: Int, private val startStatueId: Int?,
        gamepadOk: Boolean, private val liveSession: InputSession, private val dailyLanding: NavPoint? = null,
        private val isolatedGatherOnly: Boolean = false,
        private val moeMode: UnifiedMoEMode = UnifiedMoEMode.OFF
    ) {
        private var targetName = initialName
        private var targetX = initialX
        private var targetY = initialY
        private val gathering = mission == AgentMissionType.WORLD_GATHER
        private val commission = if (mission == AgentMissionType.CLEAR_CAMP &&
            (dailyLanding != null || initialName.startsWith("每日委托·"))) CommissionGuide() else null
        private val gatherThreat = GatherThreat()
        private val pkg = genshinPackageProvider()

        // =========================================================================
        // STEP 5: Main Autonomous Execution Loop (Brain + Specialists + Preemption)
        // =========================================================================
        private val navigationCore = UnifiedNavigationCore(traversalPolicyProvider())
        private val moeNet = if (moeMode != UnifiedMoEMode.OFF) {
            unifiedMoEProvider()?.also {
                it.resetAllStates()
                it.onlineBanditEnabled = true
            }
        } else null
        private val moePrevNavAct = FloatArray(8)
        private val spatialExpMem = UnifiedSpatialExperienceMemory(
            java.io.File(java.io.File(replayPath).absoluteFile.parentFile, "unified_spatial_memory.csv")
        )
        private val unifiedExpLogger = if (moeMode != UnifiedMoEMode.OFF) {
            JevUnifiedExperienceLogger(
                java.io.File(java.io.File(replayPath).absoluteFile.parentFile, "jev_unified_experience.jsonl")
            ).also { it.open() }
        } else null
        private var lastMoeProgressPos: NavPoint? = null
        private var lastMoeVisualRefreshTick = -99
        private var lastMoeNavPred: JevUnifiedMoENet.NavPrediction? = null
        private var lastMoeKinMem16: FloatArray = FloatArray(16)
        private val hudTrail = ArrayDeque<Pair<Float, Float>>()
        private val hudRewards = ArrayDeque<Float>()
        private var lastFixNcc = 0f
        private val pivotGuard = PivotGuard()
        private val pilot = if (gathering || mission == AgentMissionType.SMART_NAVIGATE || mission == AgentMissionType.CLEAR_CAMP)
            OverlandPilot(stallModel) else null
        private var teleportedToAnchor = false
        private var recovery: StatueRecovery? = null
        private val gatherHealth = GatherHealth()
        private var campArrived = false
        private val combat = CombatSession()
        private var campSearchTicks = 0
        private val visualSession = if (pilot != null && waypointMode != WaypointMode.OFF)
            WaypointSession(waypointMode, waypointModel, waypointLog) else null
        private var missedFixes = 0
        private var mapPrior: NavPoint? = null
        private var mapRescueAt = -100
        private var arrivalFixes = 0
        private val visual3d = visual3dNetProvider()
        private val planner = navPlannerProvider()
        private val selectedStatue = startStatueId?.let { id ->
            planner?.anchors?.firstOrNull { it.id == id && it.kind == "statue" }
        }
        private val requiredStart = selectedStatue?.takeUnless { gathering }
        private var gatherStart = selectedStatue?.takeIf { gathering }
        private val localizer = minimapLocalizerProvider()

        private val recentFix = RecentMinimapFix(java.io.File(java.io.File(replayPath).absoluteFile.parentFile,
            "last_verified_fix.csv"))
        private val recentPrior = dailyLanding ?: if (pilot != null) recentFix.load() else null
        private val savedPrior = recentPrior ?: lastVerifiedPos
        private var liveX = savedPrior?.x ?: -173.5f
        private var liveY = savedPrior?.y ?: 475.5f
        private var hasGps = false
        private var forceNextGlobalSnap = savedPrior == null
        private var waypoints: List<NavPoint> = emptyList()
        private var wpIdx = 0
        private var lastGpsTick = -99
        private var respawnNeedsReplan = false
        private val ui = WorkflowUi(mission, gamepadOk)
        private var prevLy = 0f
        private var prevRx = 0f
        private var prevHeadingRad: Double? = null
        private var cruiseLocked = false
        private var cruiseLockTicks = 0

        // Live 64D RL Experience Replay Logger (continuously collects real-device 64D transitions while running!)
        // Hardened overland navigation state: GPS stagnation + loop/revisit memory + 3D-CNN wall-follow + stamina gates

        private val terrainGrid = planner?.terrainGrid
        private val gpsHistory = ArrayDeque<Pair<Float, Float>>()
        private val recentCells90 = ArrayDeque<Pair<Int, Int>>()
        private val recentGoalDists30 = ArrayDeque<Float>()
        private val softCliffCells = ArrayDeque<Pair<Int, Int>>()
        private var wallFollowTicksLeft = 0
        private var wallFollowTargetRad: Double? = null
        private var climbTicks = 0
        private var swimTicks = 0
        private var lowMotionTicks = 0
        private var consecutiveBlockedTicks = 0
        private var lowNccStreak = 0
        private var lastTrustedFixTick = -1
        private var lastGpsMoveTick = 0
        private var lastMovedX = 0f
        private var lastMovedY = 0f
        private var escapeCountInSpot = 0
        private var lastEscapePos: Pair<Float, Float>? = null
        private var lastEscapeTick = -99

        private var cachedForeground = true
        private var lastForegroundCheckTick = 0
        private var consecutiveGateRejects = 0
        private var swapDeathGrace = 0
        private var lastObservedClimbing = false
        private var lastTraversabilityPred: VisualTraversabilityPrediction? = null
        private var tick = 0
        private var finalOutcome = MissionOutcome.TIMEOUT
        private val liveMapId = savedPrior?.mapId ?: 2
        private val liveLayer = savedPrior?.layer ?: 0
        private val liveZ = savedPrior?.z ?: 0
        private val stageProfiler = com.teyvat.companion.core.agent.PerformanceProfiler()

        suspend fun run() {
        markStep("main_loop", WorkflowStepStatus.RUNNING, "进入实时监控 + 多专家协同执行")
        if (startStatueId != null && (noTeleportOverland || selectedStatue == null ||
            (!gathering && mission != AgentMissionType.CLEAR_CAMP))) {
            finishWorkflow("任务起点神像无效或禁止传送", MissionOutcome.BLOCKED)
            return
        }
        if (pilot != null && (planner == null || localizer == null)) {
            finishWorkflow("缺少地形规划器或定位器，停止徒步", MissionOutcome.BLOCKED)
            return
        }
        val gather = if (gathering) {
            val dir = requireNotNull(java.io.File(replayPath).absoluteFile.parentFile)
            val accountScope = GatherAccountScope(dir, gatherAccount)
            val obstacleMem = LocalObstacleMemory(accountScope.obstaclesFile)
            val regionStats = GatherRegionStats(accountScope.statsFile)
            val navPlanner = requireNotNull(planner)
            val routeScorer = GatherRouteScorer(
                terrainGrid = terrainGrid,
                teleportAnchors = navPlanner.anchors.map { it.point },
                allowTeleport = !noTeleportOverland
            )
            val route = GatherRoute(
                nodes = navPlanner.gatherNodes,
                request = initialName,
                ledger = accountScope.ledgerFile,
                isolatedOnly = isolatedGatherOnly,
                maxStops = gatherStops,
                obstacles = obstacleMem,
                stats = regionStats,
                scorer = routeScorer
            )
            val motionCalib = motionCalibrationProvider()
            val spModel = if (gatherMode != GatherControlMode.LEGACY) spatialPerceptionProvider() else null
            val spMemory = GatherSpatialMemory(
                file = accountScope.spatialMemoryFile,
                calibrationVersion = motionCalib.version
            )
            val spReplay = if (gatherMode != GatherControlMode.LEGACY) {
                GatherSpatialReplayLogger(accountScope.spatialReplayFile)
            } else null
            logLine("gather_start account=${accountScope.accountId} mode=${gatherMode.name} spModel=${spModel?.quantization ?: "none"} spMem=${spMemory.size()} items=$initialName total=${route.total} limit=$gatherStops obstacles=${obstacleMem.snapshot().size} ${regionStats.summaryLine()}")
            GatherRuntime(
                route = route,
                pad = executor,
                log = ::logLine,
                controlMode = gatherMode,
                spatialDebug = spatialDebug,
                lease = lease,
                leaseManager = leaseManager,
                sessionKey = lease.leaseId,
                calibration = motionCalib,
                spatialModel = spModel,
                spatialMemory = spMemory,
                spatialReplayLogger = spReplay,
                traversabilityProvider = { lastTraversabilityPred },
                onSpatialDebug = { dbg ->
                    _snapshot.value = _snapshot.value.copy(spatialDebugText = dbg)
                }
            )
        } else null
        val replayLogger = JevRlReplayLogger(replayPath).also { it.open() }
        val battle = CombatRuntime(replayPath, lease.leaseId, targetName) { logLine(it) }

        try {
        while (activeJob?.isActive == true && leaseManager.isValid(lease) && tick < maxTicks) {
            tick++
            val tickStartNs = System.nanoTime()
            val tCap0 = System.nanoTime()
            val frameBytes = captureJpegBytes()
            stageProfiler.recordNs("Capture", System.nanoTime() - tCap0)
            if (frameBytes == null) {
                replayLogger.discardPending()
                battle.interrupt()
                navigationCore.reset()
                // P0-7 Fix: immediately neutralize gamepad on capture failure so stale sticks never keep pushing!
                runCatching { executor.gamepadReset() }
                delay(400L)
                continue
            }
            // Mark observation timestamp AFTER screencap returns so screencap IPC latency
            // never prematurely ages out a freshly captured frame inside SessionGamepad/ActionGate!
            liveSession.beginFrame()
            val observedAt = System.currentTimeMillis()
            val tDec0 = System.nanoTime()
            val bmp = BitmapFactory.decodeByteArray(frameBytes, 0, frameBytes.size)
            stageProfiler.recordNs("Decode", System.nanoTime() - tDec0)
            if (bmp == null) {
                replayLogger.discardPending()
                battle.interrupt()
                navigationCore.reset()
                runCatching { executor.gamepadReset() }
                delay(350L)
                continue
            }
            try {
                if (gathering || commission != null || tick == 1 || tick - lastForegroundCheckTick >= 15) {
                    cachedForeground = isPackageForeground(pkg)
                    lastForegroundCheckTick = tick
                }
                val tCls0 = System.nanoTime()
                val classified = stateClassifier.classify(bmp, isGenshinForeground = cachedForeground)
                val observed = if (gathering) gatherThreat.filter(classified,
                    gatherThreat.barConfirmed(bmp, classified), awaitingOrigin = gatherStart != null) else classified
                val hasDirectCombatCue = observed.breakFreePrompt ||
                    ((mission == AgentMissionType.CLEAR_CAMP || gathering) && observed.isGamepadReady &&
                        (observed.enemyLevelX != null || observed.targetBarX != null ||
                            (combat.active && (observed.threatChevron ||
                                observed.enemyIndicatorVisible || observed.combatScore >= 0.35f))))
                val snap = if (hasDirectCombatCue && !observed.combatEngaged) {
                    observed.copy(combatEngaged = true, combatScore = maxOf(observed.combatScore, 0.50f))
                } else observed
                stageProfiler.recordNs("Classify", System.nanoTime() - tCls0)
                liveSession.snapshot = snap
                liveSession.navigation = snap.isPlayable
                publishFrame(tick, snap, stageProfiler)
                if ((gathering || commission != null) && !cachedForeground) {
                    executor.gamepadReset()
                    finishWorkflow("原神已离开前台，停止任务", MissionOutcome.BLOCKED)
                    return
                }
                if (gather != null && !snap.combatEngaged && snap.isGamepadReady &&
                    gather.observeReceipt(bmp, liveSession.observedMs)) {
                    _snapshot.value = _snapshot.value.copy(jevTelemetry = gather.route.summary(),
                        lootInteractions = gather.route.receipts)
                    continue
                }
                if (gather != null && (!snap.isGamepadReady || snap.combatEngaged)) gather.route.lastSeen = 0
                if (movementOnly && (!snap.isGamepadReady || !cachedForeground ||
                        (snap.combatEngaged && snap.activeHpRatio < .35f))) {
                    executor.gamepadReset()
                    finishWorkflow("界面变化、失去前台或战斗血量过低，停止徒步", MissionOutcome.BLOCKED)
                    return
                }
                if (cachedForeground && !movementOnly && battle.deferBurstUi(snap, liveSession.observedMs)) {
                    executor.gamepadReset()
                    logLine("camp=$tick burst_hud_wait=${snap.state}")
                    delay(160L)
                    continue
                }
                val route = if (movementOnly) WorkflowBrainRouter.RouteAction.RUN_TRAVERSAL_STEP
                    else WorkflowBrainRouter.decideRoute(
                    snapshot = snap,
                    mission = mission,
                    autoCombatEnabled = _snapshot.value.autoCombatEnabled,
                    autoLootEnabled = commission == null && !combat.active && requiredStart == null && gatherStart == null && recovery == null && _snapshot.value.autoLootEnabled && tick >= ui.lootCooldownUntilTick
                )

                if (mission == AgentMissionType.CLEAR_CAMP) logCampFrame(tick, snap, route)
                if (mission == AgentMissionType.CLEAR_CAMP && snap.isGamepadReady && snap.combatEngaged &&
                    localizer != null && (tick == 1 || tick - lastTrustedFixTick >= 8)) {
                    val view = featureExtractor.extract(bmp)
                    val heading = kotlin.math.atan2(view.headingSin.toDouble(), view.headingCos.toDouble())
                    val fix = localizer.localize(bmp, if (hasGps) NavPoint(liveX, liveY) else NavPoint(targetX, targetY),
                        heading, searchRadiusUnits = 100f)
                    if (fix != null && fix.ncc >= .72f) {
                        liveX = fix.pos.x
                        liveY = fix.pos.y
                        hasGps = true
                        lastTrustedFixTick = tick
                    }
                    // Cold atlas warmup on tick 1 can take >1s; grab a fresh frame instead of sending a stale observation to ActionGate.
                    if (System.nanoTime() / 1_000_000L - liveSession.observedMs >= 800L) {
                        continue
                    }
                }
                val nearCamp = mission == AgentMissionType.CLEAR_CAMP && hasGps &&
                    tick - lastTrustedFixTick <= 3 && NavPoint(liveX, liveY).distanceTo(NavPoint(targetX, targetY)) <= 45f
                val enteredCombat = combat.observe(tick, snap, route, nearCamp)
                battle.observe(combat.active, snap, liveSession.observedMs)
                // A missed or ambiguous food overlay must never enter a generic B-confirm flow.
                // Allow a brief 2-frame grace when a character hits 0 HP mid-swap in open world while
                // Genshin automatically brings in the next living teammate.
                if (liveSession.awaitingSwapFrame || ui.foodCancelSent) {
                    if (snap.isGamepadReady && snap.activeHpRatio > 0f) {
                        liveSession.awaitingSwapFrame = false
                        ui.foodCancelSent = false
                        swapDeathGrace = 0
                    } else if (liveSession.awaitingSwapFrame && !ui.foodCancelSent &&
                        snap.isGamepadReady && snap.activeHpRatio <= 0f && ++swapDeathGrace <= 2) {
                        delay(260L)
                        continue
                    } else if (snap.state != GenshinScreenState.REVIVE_FOOD) {
                        executor.gamepadReset()
                        finishWorkflow("切人或取消后未确认大世界血条，停止输入", MissionOutcome.BLOCKED)
                        return
                    }
                }
                if (route != WorkflowBrainRouter.RouteAction.RUN_TRAVERSAL_STEP) {
                    pivotGuard.reset()
                    replayLogger.discardPending()
                    navigationCore.reset()
                    cruiseLockTicks = 0
                    prevLy = 0f
                    prevRx = 0f
                }
                if (combat.active && !snap.combatEngaged && snap.isGamepadReady &&
                    (route == WorkflowBrainRouter.RouteAction.RUN_TRAVERSAL_STEP ||
                        route == WorkflowBrainRouter.RouteAction.IDLE_MONITOR)) {
                    executor.gamepadReset()
                    delay(160L)
                    continue
                }
                when (route) {
                    WorkflowBrainRouter.RouteAction.WAIT_RECONNECT_OR_LOAD,
                    WorkflowBrainRouter.RouteAction.HANDLE_BLOCKING_UI,
                    WorkflowBrainRouter.RouteAction.SWITCH_TOUCH_TO_GAMEPAD,
                    WorkflowBrainRouter.RouteAction.COLLECT_LOOT -> {
                        if (!ui.handle(route, snap, tick)) return
                        if (snap.state == GenshinScreenState.DEATH_REVIVE ||
                            snap.state == GenshinScreenState.LOADING_SCREEN
                        ) {
                            // After death/revive or warp loading screen, NEVER trek back to old pre-death waypoints!
                            hasGps = false
                            lastGpsTick = -99
                            forceNextGlobalSnap = true
                            waypoints = emptyList()
                            wpIdx = 0
                            respawnNeedsReplan = true
                            hudTrail.clear()
                            pilot?.resetAfterTeleport()
                            navigationCore.reset()
                            logLine("♻ 检测到复活/加载切图，已清空旧航点并准备从新位置重规划")
                        } else if (route == WorkflowBrainRouter.RouteAction.HANDLE_BLOCKING_UI) {
                            lastGpsTick = -99
                            forceNextGlobalSnap = true
                        }
                    }

                    WorkflowBrainRouter.RouteAction.SURVIVAL_EVADE,
                    WorkflowBrainRouter.RouteAction.ENGAGE_COMBAT -> {
                        if (enteredCombat) {
                            moeNet?.resetNavigationState()
                            moePrevNavAct.fill(0f)
                            gather?.onCombatPreempted()
                            _snapshot.value = _snapshot.value.copy(combatEncounters = combat.encounters)
                            logLine("⚔ 遇怪切入「战斗专家」(#${combat.encounters}, score=${snap.combatScore})")
                        }
                        if (nearCamp) campSearchTicks = 0
                        executeCombatOrSwimRecovery(bmp, snap,
                            isSurvival = route == WorkflowBrainRouter.RouteAction.SURVIVAL_EVADE,
                            hasGps = hasGps, terrainGrid = terrainGrid, visual3d = visual3d,
                            liveX = liveX, liveY = liveY,
                            battle = battle, combat = combat, monoMs = liveSession.observedMs)
                    }



                    WorkflowBrainRouter.RouteAction.RUN_TRAVERSAL_STEP -> {
                        ui.touchModeStreak = 0
                        ui.consecutiveLootTicks = 0
                        // Loot is only dispatched by COLLECT_LOOT on a fresh interaction prompt.

                        // Overland actions require a fresh fix. Other missions retain the six-tick cadence.
                        val rawFeat = featureExtractor.extract(
                            bitmap = bmp,
                            targetBearingNorm = 0f,
                            prevLy = prevLy,
                            prevRx = prevRx
                        )
                        lastObservedClimbing = PlayerPosture.fromFeatures(rawFeat) == PlayerPosture.CLIMBING
                        lastTraversabilityPred = if (gathering && gatherMode != GatherControlMode.LEGACY) {
                            visual3d?.predict(bmp)
                        } else null
                        if (!rawFeat.isOpenWorld || !snap.isGamepadReady || snap.confidence < 0.45f) {
                            executor.gamepadReset()
                            replayLogger.discardPending()
                            navigationCore.reset()
                            delay(220L)
                            continue
                        }
                        val headingRadNow = kotlin.math.atan2(rawFeat.headingSin.toDouble(), rawFeat.headingCos.toDouble())
                        if (localizer != null && (recovery != null || pilot != null || tick - lastGpsTick >= 6 || !hasGps)) {
                            // Always prefer local match around known prior (or persisted lastVerifiedPos) first,
                            // so valid Liyue/Sumeru matches (NCC 0.66-0.76 with minimap icons) are NEVER rejected!
                            val resume = recentPrior?.takeIf { !hasGps && mapPrior == null &&
                                !teleportedToAnchor && missedFixes < 2 && lastTrustedFixTick < 0 }
                            val canTryLocal = hasGps || mapPrior != null || savedPrior != null || teleportedToAnchor
                            val localTry = if (canTryLocal && !forceNextGlobalSnap) {
                                localizer.localize(
                                    frameBitmap = bmp,
                                    priorPos = mapPrior ?: NavPoint(liveX, liveY),
                                    headingRad = headingRadNow,
                                    searchRadiusUnits = if (mapPrior != null || resume != null) 36f else 112f,
                                    forceGlobal = false,
                                    // The caller performs one explicit global pass on failure. A weak alternative
                                    // zoom must not burn the entire input freshness budget on a second global scan.
                                    localOnly = gathering,
                                    measurePeak = gathering && gatherMode == GatherControlMode.SPATIAL_SHADOW && spatialDebug
                                )
                            } else null
                            val usedGlobal = localTry == null || localTry.ncc < 0.38f
                            val fix = if (!usedGlobal) localTry else localizer.localize(
                                frameBitmap = bmp,
                                priorPos = NavPoint(liveX, liveY),
                                headingRad = headingRadNow,
                                forceGlobal = true
                            )
                            val jumpDist = if (fix != null && hasGps) {
                                kotlin.math.hypot((fix.pos.x - liveX).toDouble(), (fix.pos.y - liveY).toDouble())
                            } else 0.0
                            // - Cold global snap (!hasGps): require >=0.70f in water or >=0.68f on dry land
                            // - Tight continuous local tracking (jumpDist <= 28): accept >=0.38f so flat
                            //   featureless Mondstadt meadows (true NCC 0.40..0.52) never freeze GPS!
                            // - Medium local (28 < jumpDist <= 120): accept >=0.50f
                            // - Extended local (120 < jumpDist <= 180): accept >=0.62f
                            // - Long global jump (>180u): require >=0.82f so noisy frames never teleport GPS!
                            val confirmedMap = fix != null && mapPrior?.let {
                                !usedGlobal && it.distanceTo(fix.pos) <= 20f && fix.ncc >= .40f &&
                                    !rawFeat.isSwimming && !rawFeat.isGliding && !rawFeat.isAirborne
                            } == true
                            val resumed = resume != null && !usedGlobal && !rawFeat.isSwimming &&
                                !rawFeat.isGliding && !rawFeat.isAirborne && recentFix.corroborates(resume, fix)
                            val validFix = fix != null && (confirmedMap || resumed ||
                                if (!hasGps) {
                                    if (usedGlobal) fix.ncc >= (if (rawFeat.isSwimming) 0.70f else 0.56f)
                                    else fix.ncc >= 0.50f
                                } else if (!usedGlobal && jumpDist <= 28.0) {
                                    fix.ncc >= 0.38f
                                } else if (jumpDist <= 120.0) {
                                    fix.ncc >= 0.50f
                                } else if (jumpDist <= 180.0) {
                                    fix.ncc >= 0.62f
                                } else {
                                    fix.ncc >= 0.82f
                                }
                            )
                            val minPilotNcc = when {
                                resumed -> .42f
                                confirmedMap -> .40f
                                hasGps && !usedGlobal && jumpDist <= 28.0 -> 0.38f
                                !hasGps && !rawFeat.isSwimming -> 0.56f
                                else -> 0.60f
                            }
                            if ((pilot != null || recovery != null) && (!validFix || (!confirmedMap && jumpDist > 48.0) || fix.ncc < minPilotNcc)) {
                                executor.gamepadReset()
                                gather?.route?.lastSeen = 0
                                replayLogger.discardPending()
                                arrivalFixes = 0
                                missedFixes++
                                if (missedFixes == 1 || missedFixes == 7) {
                                    logMissedGpsFix(missedFixes, fix, jumpDist)
                                }
                                forceNextGlobalSnap = !hasGps || (missedFixes % 2 == 0)
                                if (mapPrior != null || (resume != null && missedFixes == 1)) forceNextGlobalSnap = false
                                if (missedFixes == 2 && !movementOnly && !snap.combatEngaged && !rawFeat.isClimbing &&
                                    !rawFeat.isSwimming && !rawFeat.isAirborne && !rawFeat.isGliding &&
                                    System.nanoTime()/1_000_000L - liveSession.observedMs < 630L) {
                                    // Change the translucent cone mask, not the character's position.
                                    executor.gamepadSetState(rx = .52f)
                                    delay(180)
                                    executor.gamepadReset()
                                }
                                if (missedFixes in 4..7 && planner != null && !movementOnly && !combat.active &&
                                    !snap.combatEngaged && !rawFeat.isClimbing && !rawFeat.isSwimming &&
                                    !rawFeat.isAirborne && !rawFeat.isGliding && tick - mapRescueAt >= 40) {
                                    mapRescueAt = tick
                                    liveSession.navigation = false
                                    mapPrior = try {
                                        ScriptedMapTeleporter(executor, featureExtractor, localizer)
                                            .relocalizeViaWorldMap(NavPoint(liveX, liveY), planner.anchors,
                                                if (hasGps) 180f else 1500f) { logLine(it) }
                                    } finally {
                                        executor.gamepadReset()
                                        liveSession.navigation = true
                                    }
                                    val candidate = mapPrior
                                    if (candidate != null) {
                                        logLine("重定位候选 (${candidate.x},${candidate.y})，等待小地图复核")
                                        forceNextGlobalSnap = false
                                    }
                                    continue
                                }
                                if (missedFixes >= 8) {
                                    val start = gatherStart
                                    if (gather != null && start != null && gatherMode == GatherControlMode.SPATIAL_SHADOW &&
                                        canRecoverGatherStart(start.point, !noTeleportOverland,
                                            !hasGps && mapPrior == null && mapRescueAt >= 0 && lastTrustedFixTick < 0,
                                            cachedForeground && snap.isGamepadReady,
                                            !rawFeat.isClimbing && !rawFeat.isGliding && !rawFeat.isAirborne &&
                                                !rawFeat.isSwimming && !rawFeat.isDiving,
                                            combat.active || snap.combatEngaged || classified.combatEngaged)) {
                                        gatherStart = null
                                        logLine("gather_cold_start id=${start.id} 起点未知，仅按目标区域搜索地图")
                                        val result = maybeTeleportToPlanAnchor(liveSession, start.point, start, coldStart = true)
                                        if (!result.success) {
                                            finishWorkflow("跨区起点未确认，停止移动", MissionOutcome.BLOCKED)
                                            return
                                        }
                                        liveX = result.landedPos.x
                                        liveY = result.landedPos.y
                                        mapPrior = result.landedPos
                                        lastVerifiedPos = result.landedPos
                                        missedFixes = 0
                                        forceNextGlobalSnap = false
                                        gather.onTeleportReset(result.landedPos, System.nanoTime() / 1_000_000L)
                                        pilot?.resetAfterTeleport()
                                        recovery = StatueRecovery(start.point)
                                        continue
                                    }
                                    finishWorkflow("无法可靠定位，已停止移动", MissionOutcome.BLOCKED)
                                    return
                                }
                                delay(350)
                                continue
                            }
                            if (validFix) {
                                if (confirmedMap) logLine("大地图与小地图已交叉验证，恢复路径")
                                if (resumed) logLine("连续两帧小地图复核了最近位置，恢复路径")
                                val hadPrevGps = hasGps
                                if (pilot != null) recentFix.record(fix)
                                mapPrior = null
                                missedFixes = 0
                                lowNccStreak = if (fix.ncc < 0.48f) lowNccStreak + 1 else 0
                                lastFixNcc = fix.ncc
                                liveX = fix.pos.x
                                liveY = fix.pos.y
                                hasGps = true
                                if (respawnNeedsReplan || (hadPrevGps && jumpDist > 120.0)) {
                                    // Position shifted (death respawn or teleport): discard old waypoints and
                                    // replan fresh from the new location directly to the final destination!
                                    respawnNeedsReplan = false
                                    waypoints = emptyList()
                                    wpIdx = 0
                                    hudTrail.clear()
                                    pilot?.resetAfterTeleport()
                                    navigationCore.reset()
                                    gather?.onTeleportReset(fix.pos, System.nanoTime() / 1_000_000L)
                                    logLine("♻ 位置变化 (${liveX.toInt()}, ${liveY.toInt()})，已舍弃旧航点并从新位置重新规划路径")
                                }
                                if (hudTrail.isNotEmpty() &&
                                    kotlin.math.hypot((liveX - hudTrail.last().first).toDouble(), (liveY - hudTrail.last().second).toDouble()) > 120.0
                                ) {
                                    hudTrail.clear()
                                }
                                if (hudTrail.isEmpty() ||
                                    kotlin.math.hypot((liveX - hudTrail.last().first).toDouble(), (liveY - hudTrail.last().second).toDouble()) >= 2.0
                                ) {
                                    hudTrail.addLast(liveX to liveY)
                                    while (hudTrail.size > 160) hudTrail.removeFirst()
                                }
                                lastTrustedFixTick = tick
                                forceNextGlobalSnap = false
                                lastGpsTick = tick
                                if (kotlin.math.hypot((liveX - lastMovedX).toDouble(), (liveY - lastMovedY).toDouble()) >= 14.0 || lastGpsMoveTick == 0) {
                                    lastMovedX = liveX
                                    lastMovedY = liveY
                                    lastGpsMoveTick = tick
                                }
                                if (fix.ncc >= 0.80f) {
                                    lastVerifiedPos = NavPoint(liveX, liveY, mapId = liveMapId, layer = liveLayer, z = liveZ)
                                }
                                gpsHistory.addLast(liveX to liveY)
                                if (gpsHistory.size > 5) gpsHistory.removeFirst()

                                if (gather != null && recovery == null) {
                                    val start = gatherStart
                                    val stable = !rawFeat.isAirborne && !rawFeat.isGliding &&
                                        !rawFeat.isSwimming && !rawFeat.isDiving
                                    // An explicit starting statue precedes any route choice. A stationary
                                    // climber can open the map, but must not approach a base on foot.
                                    if (start != null && (!stable || fix.ncc < .60f || snap.combatEngaged)) {
                                        executor.gamepadReset()
                                        replayLogger.discardPending()
                                        delay(350)
                                        continue
                                    }
                                    if (start != null || (stable && !rawFeat.isClimbing && gather.route.pendingAt < 0)) {
                                        val care = if (start != null) GatherHealth.Step.RESTORE
                                        else gatherHealth.observe(snap.activeHpRatio,
                                            fix.ncc >= .60f && !snap.partyDimmed && !snap.combatEngaged,
                                            !noTeleportOverland)
                                        if (care != GatherHealth.Step.WALK) {
                                            executor.gamepadReset()
                                            replayLogger.discardPending()
                                            logLine("gather_health=$care hp=${snap.activeHpRatio}")
                                            if (care == GatherHealth.Step.WAIT) {
                                                delay(350)
                                                continue
                                            }
                                            val statue = start ?: planner?.anchors?.asSequence()
                                                ?.filter { it.kind == "statue" && it.mapId == fix.pos.mapId && it.layer == fix.pos.layer }
                                                ?.minByOrNull { it.point.distanceTo(fix.pos) }
                                            if (care == GatherHealth.Step.STOP || statue == null) {
                                                finishWorkflow("采集途中血量不足，停止移动", MissionOutcome.BLOCKED)
                                                return
                                            }
                                            if (gather.route.current != null) gather.finish(GatherResult.BLOCKED)
                                            if (start != null) {
                                                logLine("gather_origin statue=${start.id} pos=($liveX,$liveY)")
                                                gatherStart = null
                                                if (!rawFeat.isClimbing && fix.ncc >= .72f && fix.pos.distanceTo(start.point) <= 12f) {
                                                    recovery = StatueRecovery(start.point)
                                                    continue
                                                }
                                            }
                                            val result = maybeTeleportToPlanAnchor(liveSession, fix.pos, statue)
                                            if (!result.success) {
                                                finishWorkflow("采集补给传送未确认，停止移动", MissionOutcome.BLOCKED)
                                                return
                                            }
                                            liveX = result.landedPos.x
                                            liveY = result.landedPos.y
                                            lastVerifiedPos = result.landedPos
                                            gather.onTeleportReset(result.landedPos, liveSession.observedMs)
                                            hasGps = false
                                            forceNextGlobalSnap = false
                                            waypoints = emptyList()
                                            wpIdx = 0
                                            pilot?.resetAfterTeleport()
                                            recovery = StatueRecovery(statue.point)
                                            continue
                                        }
                                    }
                                    if (gather.route.current == null) {
                                        executor.gamepadReset()
                                        val started = System.nanoTime()
                                        val dest = gather.route.next(fix.pos)
                                        logLine("gather_plan ms=${(System.nanoTime()-started)/1_000_000} pos=($liveX,$liveY) ncc=${fix.ncc}")
                                        if (dest == null) {
                                            executor.gamepadReset()
                                            logLine("gather_profile ${gather.profiler.summaryLine(gatherMode)}")
                                            val summary = gather.route.summary()
                                            val outcome = when {
                                                gather.route.visited == 0 -> MissionOutcome.BLOCKED
                                                gather.route.receipts == 0 -> MissionOutcome.FAILED
                                                gather.route.receipts == gather.route.visited -> MissionOutcome.SUCCESS
                                                else -> MissionOutcome.PARTIAL_SUCCESS
                                            }
                                            markStep("main_loop", if (gather.route.receipts > 0) WorkflowStepStatus.DONE
                                                else WorkflowStepStatus.FAILED, summary)
                                            finishWorkflow(summary, outcome)
                                            return
                                        }
                                        targetX = dest.pos.x
                                        targetY = dest.pos.y
                                        targetName = "${dest.material} #${dest.id}"
                                        waypoints = emptyList()
                                        wpIdx = 0
                                        teleportedToAnchor = false
                                        arrivalFixes = 0
                                        pilot?.resetAfterTeleport()
                                        pivotGuard.reset()
                                        navigationCore.reset()
                                        replayLogger.discardPending()
                                        visualSession?.reset()
                                        gpsHistory.clear()
                                        recentGoalDists30.clear()
                                        recentCells90.clear()
                                        cruiseLockTicks = 0
                                        escapeCountInSpot = 0
                                        val sb = gather.route.lastScoreBreakdown
                                        val scoreTag = sb?.let {
                                            String.format(Locale.US, "score=%.0f(d=%.0f,ter=%.0f,cl=%.0f,obs=%.0f,st=%.0f,tp=%s)",
                                                it.totalCost, it.travelCost, it.terrainCost, it.clusterBonus, it.obstaclePenalty, it.statsAdjustment, it.teleportAdjusted)
                                        }.orEmpty()
                                        logLine("gather_target $targetName ($targetX,$targetY) $scoreTag ${gather.route.summary()}")
                                        // Never act on a frame captured before a full-catalog search.
                                        continue
                                    }
                                    val handled = gather.handle(bmp, fix.pos, rawFeat, headingRadNow,
                                        liveSession.observedMs, fix.ncc, fix.shadowPeak)
                                    gather.profiler.recordStageUs("CaptureToHandle", (System.nanoTime() - tCap0) / 1000L)
                                    if (handled) {
                                        replayLogger.discardPending()
                                        if (gather.route.climb.stopped) {
                                            finishWorkflow("采集下撤未确认安全落地，停止输入", MissionOutcome.BLOCKED)
                                            return
                                        }
                                        if (gather.route.repeatedObstacle) {
                                            finishWorkflow("采集换点后再次受阻于同一区域，已下撤落地", MissionOutcome.BLOCKED)
                                            return
                                        }
                                        _snapshot.value = _snapshot.value.copy(statusLine = "采集 $targetName",
                                            jevTelemetry = gather.route.summary(), lootInteractions = gather.route.receipts)
                                        continue
                                    }
                                }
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

                                if (!teleportedToAnchor && requiredStart != null &&
                                    fix.ncc >= .72f && fix.pos.distanceTo(requiredStart.point) <= 24f) {
                                    teleportedToAnchor = true
                                    recovery = StatueRecovery(requiredStart.point)
                                    logLine("已在指定神像附近，核验全队血条")
                                }
                                val pending = recovery
                                if (pending != null) {
                                    replayLogger.discardPending()
                                    navigationCore.reset()
                                    when (recoverAtStatue(pending, snap, fix, rawFeat, headingRadNow)) {
                                        StatueRecovery.Step.READY -> {
                                            recovery = null
                                            logLine("神像补给检查通过，恢复路线")
                                            if (gather != null) continue
                                        }
                                        StatueRecovery.Step.BLOCKED -> {
                                            finishWorkflow("神像补给或定位未确认，已停止出发", MissionOutcome.BLOCKED)
                                            return
                                        }
                                        else -> continue
                                    }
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
                                        allowTeleport = !noTeleportOverland && !teleportedToAnchor && requiredStart == null,
                                        teleportThresholdUnits = if (noTeleportOverland) 1_000_000f else TeyvatNavigationPlanner.DEFAULT_TELEPORT_THRESHOLD_UNITS
                                    )
                                    if (!plan.isFeasible) {
                                        if (gather != null) {
                                            executor.gamepadReset()
                                            gather.finish(GatherResult.BLOCKED)
                                            continue
                                        }
                                        finishWorkflow(plan.infeasibleReason ?: "不可达的目的地", MissionOutcome.BLOCKED)
                                        return
                                    }
                                    val tpAnchor = if (!teleportedToAnchor && requiredStart != null) requiredStart
                                    else if (!noTeleportOverland && !teleportedToAnchor && plan.shouldTeleport) {
                                        plan.teleportAnchor
                                    } else null
                                    if (tpAnchor != null) {
                                        teleportedToAnchor = true
                                        val tpRes = maybeTeleportToPlanAnchor(
                                            liveSession,
                                            NavPoint(liveX, liveY, mapId = liveMapId, layer = liveLayer, z = liveZ),
                                            tpAnchor
                                        )
                                        if (!tpRes.success && requiredStart != null) {
                                            finishWorkflow("指定起点传送未确认，停止前往营地", MissionOutcome.BLOCKED)
                                            return
                                        }
                                        if (tpRes.success) {
                                            liveX = tpRes.landedPos.x
                                            liveY = tpRes.landedPos.y
                                            lastVerifiedPos = tpRes.landedPos
                                            gather?.onTeleportReset(tpRes.landedPos, liveSession.observedMs)
                                            if (tpAnchor.kind == "statue" && !gathering) {
                                                recovery = StatueRecovery(tpAnchor.point)
                                                logLine("神像落地，先核验全队血量")
                                            }
                                        }
                                        hasGps = false
                                        forceNextGlobalSnap = !tpRes.success
                                        waypoints = emptyList()
                                        wpIdx = 0
                                        arrivalFixes = 0
                                        gpsHistory.clear()
                                        recentCells90.clear()
                                        recentGoalDists30.clear()
                                        pilot?.resetAfterTeleport()
                                        continue
                                    }
                                    if (gather != null && recovery == null && !plan.shouldTeleport &&
                                        !snap.combatEngaged && !rawFeat.isAirborne && !rawFeat.isGliding &&
                                        !rawFeat.isSwimming && !rawFeat.isDiving && !rawFeat.isClimbing &&
                                        gather.route.deferSamplingDetour(plan.directDistanceUnits, plan.groundRunDistanceUnits, fix.ncc)) {
                                        gather.cancelActiveMotion()
                                        executor.gamepadReset()
                                        replayLogger.discardPending()
                                        waypoints = emptyList()
                                        wpIdx = 0
                                        logLine("gather_sampling_detour $targetName direct=${plan.directDistanceUnits} walk=${plan.groundRunDistanceUnits}")
                                        continue
                                    }
                                    waypoints = plan.waypoints
                                    wpIdx = 0
                                    logLine("🗺 A* 规划完成：${waypoints.size} 航点 -> $targetName (距目标 $remDist)")
                                }
                                // Check arrival! Never declare arrival while enemies are actively engaging us.
                                val distance = NavPoint(liveX, liveY).distanceTo(NavPoint(targetX, targetY))
                                if (mission == AgentMissionType.CLEAR_CAMP) {
                                    if (!campArrived && distance <= 12f && !rawFeat.isSwimming) {
                                        campArrived = true
                                        campSearchTicks = 0
                                        logLine("🎯 已抵达营地「$targetName」，进入索敌清怪闭环")
                                    }
                                    if (campArrived && distance <= 18f) {
                                        val campDone = handleClearCampAtTarget(
                                            targetName = targetName,
                                            confirming = combat.active || combat.foughtNearCamp,
                                            cleared = combat.canFinishCamp(distance,
                                                !rawFeat.isSwimming && !rawFeat.isDiving && !rawFeat.isClimbing &&
                                                    !rawFeat.isAirborne && !rawFeat.isGliding),
                                            campSearchTick = if (!combat.active && !combat.foughtNearCamp) ++campSearchTicks else 0,
                                            liveX = liveX,
                                            liveY = liveY,
                                            targetX = targetX,
                                            targetY = targetY,
                                            headingRad = headingRadNow,
                                            rawFeat = rawFeat
                                        )
                                        if (campDone) return else continue
                                    }
                                }
                                if (pilot != null && !gathering) {
                                    arrivalFixes = if (distance <= 6f && fix.ncc >= .72f &&
                                        !combat.active && !snap.combatEngaged &&
                                        !rawFeat.isClimbing && !rawFeat.isSwimming && !rawFeat.isAirborne &&
                                        !rawFeat.isGliding && !rawFeat.isDiving) arrivalFixes + 1 else 0
                                    if (arrivalFixes == 1) {
                                        executor.gamepadReset()
                                        replayLogger.discardPending()
                                        delay(600)
                                        continue
                                    }
                                }
                                if (!combat.active && !snap.combatEngaged &&
                                    if (pilot != null) arrivalFixes >= 2 else distance <= GuidedJevNavigator.ARRIVAL_RADIUS_UNITS
                                ) {
                                    executor.gamepadReset()
                                    logLine("🎉 已抵达目的地：$targetName ($liveX, $liveY)!")
                                    if (mission == AgentMissionType.SMART_NAVIGATE || mission == AgentMissionType.DAILY_FULL_ROUTINE) {
                                        markStep("main_loop", WorkflowStepStatus.DONE, "已抵达 $targetName")
                                        replayLogger.finishEpisode(
                                            rawFeat.toFloatArray(), NavPoint(liveX, liveY), distance, rawFeat,
                                            terrainGrid, true, false, EpisodeTerminationReason.NATURAL_TERMINATION, observedAt
                                        )
                                        finishWorkflow("已抵达 $targetName ($liveX, $liveY)", MissionOutcome.SUCCESS)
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

                        // Do not drive from the hard-coded initial position or a stale localization.
                        if (!hasGps || tick - lastTrustedFixTick > 12) {
                            replayLogger.discardPending()
                            navigationCore.reset()
                            executor.gamepadReset()
                            prevLy = 0f
                            prevRx = 0f
                            hasGps = false
                            _snapshot.value = _snapshot.value.copy(statusLine = "等待小地图定位，已暂停移动")
                            delay(350L)
                            continue
                        }

                        // Advance waypoint pointer (allow lookahead skip if already closer to wpIdx+1)
                        while (wpIdx < waypoints.lastIndex) {
                            val wp = waypoints[wpIdx]
                            val d = kotlin.math.hypot((wp.x - liveX).toDouble(), (wp.y - liveY).toDouble())
                            if (d < (if (pilot != null) 10.0 else 24.0)) wpIdx++ else break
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
                        val isStagnant = !rawFeat.isAirborne && !rawFeat.isGliding && !rawFeat.isDiving && wallFollowTicksLeft == 0 &&
                            (tick - lastEscapeTick) >= 18 &&
                            !(rawFeat.isClimbing && rawFeat.motionFlow >= 0.12f && climbTicks < 10 && rawFeat.v8.staminaClimbFeasible >= 0.30f) &&
                            (gpsStagnant || visualStagnant || loopStagnant || gpsNoProgressStagnant)

                        if (pilot == null && isStagnant) {
                            navigationCore.reset()
                            moeNet?.resetNavigationState()
                            moePrevNavAct.fill(0f)
                            unifiedExpLogger?.discardPending()
                            if (hasGps) {
                                spatialExpMem.recordObstacleEncounter(
                                    NavPoint(liveX, liveY, mapId = liveMapId, layer = liveLayer, z = liveZ),
                                    headingRadNow
                                )
                            }
                            replayLogger.discardPending()
                            prevLy = 0f
                            prevRx = 0f
                            lowMotionTicks = 0
                            lastGpsMoveTick = tick
                            lastEscapeTick = tick
                            val prevEsc = lastEscapePos
                            escapeCountInSpot = if (prevEsc != null && kotlin.math.hypot((liveX - prevEsc.first).toDouble(), (liveY - prevEsc.second).toDouble()) < 55.0) escapeCountInSpot + 1 else 1
                            lastEscapePos = liveX to liveY
                            softCliffCells.addLast(kotlin.math.floor(liveX / 60f).toInt() to kotlin.math.floor(liveY / 60f).toInt())
                            while (softCliffCells.size > 6) softCliffCells.removeFirst()
                            val esc = resolveStagnationEscape(rawFeat, escapeCountInSpot, waypoints, wpIdx, hasGps, terrainGrid, visual3d, liveX, liveY, targetX, targetY)
                            wallFollowTargetRad = esc.first
                            wallFollowTicksLeft = esc.second
                            gpsHistory.clear()
                            waypoints = emptyList()
                            cruiseLocked = false
                            cruiseLockTicks = 0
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

                        val activeFlank = gather?.route?.flankGoal?.let { fg ->
                            if (NavPoint(liveX, liveY).distanceTo(fg) <= 6f) {
                                gather.route.clearReachedFlank()
                                null
                            } else fg
                        }
                        val navTargetX = activeFlank?.x ?: targetX
                        val navTargetY = activeFlank?.y ?: targetY
                        val pursuit = computePurePursuitLookahead(
                            liveX = liveX,
                            liveY = liveY,
                            waypoints = if (activeFlank != null) emptyList() else waypoints,
                            wpIdx = if (activeFlank != null) 0 else wpIdx,
                            targetX = navTargetX,
                            targetY = navTargetY,
                            lookaheadUnits = if (pilot != null) 14f else 55f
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

                        val goal = if (navOverrideTag == null && !rawFeat.isSwimming && !rawFeat.isClimbing &&
                            !rawFeat.isAirborne && !rawFeat.isGliding && !rawFeat.isDiving) {
                            visualSession?.observe(
                                tick, liveSession.observedMs, headingRadNow,
                                desiredBearingRad, bmp, pred3d, rawFeat,
                                onRoad = hasGps && terrainGrid?.isRoadAt(liveX, liveY) == true,
                                gridAheadWater = if (hasGps && terrainGrid != null) gridLookahead.aheadWater else -1f
                            )
                        } else {
                            visualSession?.reset()
                            null
                        }
                        val activeGoal = goal.takeIf { waypointMode == WaypointMode.ACTIVE }
                        val controlRad = activeGoal?.controlRad ?: desiredBearingRad
                        val fusedFeat = fuse3dVisionIntoFeatures(
                            raw = rawFeat,
                            pred3d = pred3d,
                            hasGps = hasGps,
                            desiredBearingRad = controlRad,
                            worldX = liveX,
                            worldY = liveY,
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
                        val position = NavPoint(liveX, liveY, mapId = liveMapId, layer = liveLayer, z = liveZ)
                        val target = NavPoint(navTargetX, navTargetY)
                        val core = navigationCore.decide(
                            NavigationCoreInput(
                                features = fusedFeat, pred3d = pred3d, pos = position, targetPos = target,
                                waypoints = waypoints, waypointIndex = wpIdx, terrainGrid = terrainGrid.takeIf { hasGps },
                                headingRad = headingRadNow, yawRateDeg = yawRateDeg,
                                consecutiveBlockedTicks = consecutiveBlockedTicks, localRevisitDensity = localRevisitDensity,
                                climbTicks = climbTicks, swimTicks = swimTicks, wallFollowTicksLeft = wallFollowTicksLeft,
                                desiredBearingRad = controlRad,
                                canLock = activeGoal == null && hasGps && navOverrideTag == null &&
                                    pursuit.distToLookahead >= (if (pilot == null) 20f else 11f)
                            )
                        )
                        val decision = core.rawPolicyDecision
                        val bearingDeg = core.bearingDeg
                        if (moeNet != null) {
                            // Dual-frequency 3D visual fusion: refresh cached 128D visual token every 5 ticks
                            if (moeNet.isV2Multimodal && (tick - lastMoeVisualRefreshTick >= 5 || tick == 1)) {
                                moeNet.updateVisualContextBitmap(lease.leaseId, bmp, liveSession.observedMs)
                                lastMoeVisualRefreshTick = tick
                            }
                            val prevPos = lastMoeProgressPos
                            if (hasGps && prevPos != null && !isStagnant) {
                                spatialExpMem.recordSuccessfulProgress(prevPos, position)
                            }
                            if (hasGps) lastMoeProgressPos = position
                            val kinMem16 = spatialExpMem.buildKinMem16(
                                pos = position,
                                headingRad = headingRadNow,
                                gpsNcc = if (hasGps) 0.75f else 0f,
                                gpsAgeMs = ((tick - lastGpsTick).coerceAtLeast(0) * 350L)
                            )
                            lastMoeKinMem16 = kinMem16
                            val moeNav = moeNet.stepNavigation(
                                state64 = core.policyInput.toFloatArray(),
                                prevAction8 = moePrevNavAct,
                                kinMem16 = kinMem16,
                                useCachedVisual = moeNet.isV2Multimodal,
                                nowMonoMs = liveSession.observedMs
                            )
                            lastMoeNavPred = moeNav
                            val expTag = moeNav.routing.topExperts.joinToString(",")
                            val wTag = moeNav.routing.gateWeights.joinToString(",") { String.format(Locale.US, "%.2f", it) }
                            val us = moeNav.routing.latencyNs / 1000L
                            val visTag = if (moeNet.cachedVisualGate(liveSession.observedMs) > 0f) "V3D" else "noV"
                            val summary = String.format(
                                Locale.US,
                                "MoE[%s|%s|%s] m=%d ax=(%.2f,%.2f,%.2f) mem=%d %dus",
                                expTag, wTag, visTag, moeNav.modeIdx, moeNav.rx, moeNav.ly, moeNav.lx, spatialExpMem.size(), us
                            )
                            _snapshot.value = _snapshot.value.copy(moeTelemetry = summary)
                            if (tick == 1 || tick % 10 == 0) {
                                logLine("moe_shadow domain=nav $summary")
                            }
                        }
                        val guide = if (hasGps && lastGpsTick == tick)
                            commission?.steer(bmp,position,NavPoint(targetX,targetY),rawFeat,snap) else null
                        if (commission?.stalled == true) {
                            executor.gamepadReset()
                            val reason = "委托目标未接近，暂停追踪"
                            markStep("main_loop", WorkflowStepStatus.FAILED, reason)
                            finishWorkflow(reason, MissionOutcome.BLOCKED)
                            return
                        }
                        if (guide != null) logLine("daily_guide ${guide.reason} lx=${guide.lx} rx=${guide.rx}")
                        val action = guide ?: if (pilot == null) core.arbitratedProposal else
                            pilot.decide(core, position, target, terrainGrid, headingRadNow, snap, activeGoal)
                        fun recordGoal(outcome: String) {
                            if (goal != null) visualSession?.record(lease.leaseId, tick, observedAt,
                                liveSession.observedMs, position, headingRadNow, goal, action, outcome)
                        }
                        if (action == null) {
                            executor.gamepadReset()
                            replayLogger.discardPending()
                            recordGoal("stopped")
                            val reason = pilot?.stopReason ?: "自主徒步已停止"
                            if (gather != null) {
                                if (pilot?.climbStalled == true && rawFeat.isClimbing &&
                                    rawFeat.staminaRatio >= .16f && !rawFeat.isAirborne &&
                                    !rawFeat.isSwimming && !rawFeat.isGliding && !rawFeat.isDiving) {
                                    // The next fresh frame chooses between descending and confirming ground.
                                    gather.route.climb.requestRetreat()
                                    logLine("gather_climb=REQUEST_RETREAT id=${gather.route.current?.id}")
                                    continue
                                }
                                gather.route.obstacles.recordObstacle(
                                    pos = position,
                                    target = target,
                                    obstacleType = if (rawFeat.isClimbing) "CLIMB_ABORT" else "PILOT_BLOCKED",
                                    wasClimbing = rawFeat.isClimbing,
                                    nowMs = System.currentTimeMillis()
                                )
                                if (!rawFeat.isClimbing && !rawFeat.isSwimming &&
                                    !rawFeat.isAirborne && !rawFeat.isGliding && !rawFeat.isDiving) {
                                    logLine("采集点暂时不可达 $reason")
                                    gather.finish(GatherResult.BLOCKED)
                                    continue
                                }
                                // Even on unsafe-posture stop, persist node as BLOCKED so restart never loops back into the same cliff!
                                if (gather.route.current != null) gather.finish(GatherResult.BLOCKED)
                            }
                            markStep("main_loop", WorkflowStepStatus.FAILED, reason)
                            finishWorkflow(reason, MissionOutcome.BLOCKED)
                            return
                        }
                        val modeNote = if (pilot != null) action.modeLabel else navOverrideTag ?: core.modeNote
                        cruiseLocked = core.cruiseLocked
                        cruiseLockTicks = if (cruiseLocked) cruiseLockTicks + 1 else 0
                        val finalRx = action.rx
                        val finalLx = action.lx
                        val finalLy = action.ly
                        val finalMask = action.buttonsMask
                        val finalRt = action.rt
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

                        if (pivotGuard.wouldRepeat(finalLx, finalLy, finalRx)) {
                            executor.gamepadReset()
                            replayLogger.discardPending()
                            recordGoal("pivot_limit")
                            val reason = "连续原地转向，已停止跑图，请检查小地图朝向和路径"
                            markStep("main_loop", WorkflowStepStatus.FAILED, reason)
                            finishWorkflow(reason, MissionOutcome.BLOCKED)
                            return
                        }
                        val useShortTurnPulse = pilot == null && !fusedFeat.isSwimming &&
                            !fusedFeat.isClimbing &&
                            !cruiseLocked &&
                            kotlin.math.abs(finalRx) > 0.05f &&
                            kotlin.math.abs(bearingDeg) in 9f..42f
                        if (pilot != null) {
                            try {
                                executor.gamepadSetState(lx = finalLx, ly = finalLy, rx = finalRx,
                                    rt = finalRt, dpad = action.dpad, buttonsMask = finalMask)
                            } catch (blocked: IllegalStateException) {
                                recordGoal("not_applied")
                                throw blocked
                            }
                            val keepSmoothStride = finalLy <= -0.5f && finalMask == 0 && action.dpad == 0 &&
                                !fusedFeat.isClimbing && !fusedFeat.isAirborne && !fusedFeat.isGliding
                            holdStride(action.holdMs, keepSmoothStride, finalLx, finalLy, finalRx)
                        } else actuateWithPulseDamping(
                            lx = finalLx,
                            ly = finalLy,
                            rx = finalRx,
                            rt = finalRt,
                            mask = finalMask,
                            bearingDeg = bearingDeg,
                            useShortTurnPulse = useShortTurnPulse
                        )
                        recordGoal("applied")
                        pivotGuard.record(finalLx, finalLy, finalRx)
                        // The replay schema has no D-pad channel. Do not label a swap as idle.
                        if (hasGps && action.dpad == 0) {
                            replayLogger.recordStep(
                                stateVec = core.policyInput.toFloatArray(), decision = decision,
                                outRx = finalRx, outLy = finalLy, outMask = finalMask, outLx = finalLx, outRt = finalRt,
                                estPos = position, distToGoal = position.distanceTo(target), features = core.policyInput,
                                terrainGrid = terrainGrid, sessionId = lease.leaseId, specialistId = "traversal_jev",
                                overriddenByRules = !action.sameCommand(core.rawProposal), obsTimestampMs = observedAt,
                                actionDurationMs = if (pilot != null) action.holdMs else 340L
                            )
                        } else replayLogger.discardPending()
                        prevLy = finalLy
                        prevRx = if (useShortTurnPulse) finalRx * 0.4f else finalRx
                        if (moeNet != null) {
                            moePrevNavAct[0] = finalRx
                            moePrevNavAct[1] = finalLy
                            moePrevNavAct[2] = finalLx
                            moePrevNavAct[3] = if ((finalMask and 128) != 0) 1f else 0f
                            moePrevNavAct[4] = if ((finalMask and 1) != 0) 1f else 0f
                            moePrevNavAct[5] = if ((finalMask and 8) != 0) 1f else 0f
                            moePrevNavAct[6] = if ((finalMask and 2) != 0) 1f else 0f
                            moePrevNavAct[7] = if (finalRt >= 0.5f) 1f else 0f
                            val pred = lastMoeNavPred
                            if (hasGps && action.dpad == 0 && pred != null && unifiedExpLogger != null) {
                                val rawAct = floatArrayOf(
                                    pred.rx, pred.ly, pred.lx,
                                    pred.buttonProbs[0], pred.buttonProbs[1], pred.buttonProbs[2],
                                    pred.buttonProbs[3], pred.buttonProbs[4]
                                )
                                val rIntrinsic = unifiedExpLogger.recordStep(
                                    domain = "nav",
                                    sessionId = lease.leaseId,
                                    tsMs = observedAt,
                                    obs = core.policyInput.toFloatArray(),
                                    kinMem16 = lastMoeKinMem16,
                                    visualValid = moeNet.cachedVisualGate(liveSession.observedMs) > 0f,
                                    actionExec = moePrevNavAct,
                                    actionRaw = rawAct,
                                    overridden = !action.sameCommand(core.rawProposal),
                                    topExperts = pred.routing.topExperts,
                                    distToGoal = position.distanceTo(target),
                                    hpRatio = rawFeat.hpRatio,
                                    staminaRatio = rawFeat.staminaRatio,
                                    isClimbing = rawFeat.isClimbing,
                                    isSwimming = rawFeat.isSwimming,
                                    revisitDensity = localRevisitDensity
                                )
                                moeNet.routerBandit.recordFeedback(
                                    JevUnifiedMoENet.TASK_NAV,
                                    pred.routing.topExperts,
                                    pred.routing.gateWeights,
                                    rIntrinsic
                                )
                                hudRewards.addLast(rIntrinsic)
                                while (hudRewards.size > 40) hudRewards.removeFirst()
                            } else {
                                unifiedExpLogger?.discardPending()
                            }
                        }
                        // Publish unified telemetry snapshot to External Display Tactical HUD
                        val expWeights6 = FloatArray(6)
                        val banditBiases6 = FloatArray(6)
                        lastMoeNavPred?.let { mp ->
                            for (k in mp.routing.topExperts.indices) {
                                val e = mp.routing.topExperts[k]
                                if (e in expWeights6.indices) expWeights6[e] = mp.routing.gateWeights.getOrElse(k) { 0f }
                            }
                        }
                        moeNet?.let { mn ->
                            for (e in banditBiases6.indices) banditBiases6[e] = mn.routerBandit.biasFor(JevUnifiedMoENet.TASK_NAV, e)
                        }
                        val activeSceneMode = when {
                            snap.combatEngaged || combat.active -> HudSceneMode.COMBAT_TACTICAL
                            snap.state == GenshinScreenState.DIALOG_NPC ||
                                snap.state == GenshinScreenState.REWARD_POPUP -> HudSceneMode.STORY_DIALOG
                            else -> HudSceneMode.OVERLAND_TACTICAL
                        }
                        val macroPt = waypoints.lastOrNull()
                        val macroDist = if (macroPt != null) {
                            kotlin.math.hypot((macroPt.x - liveX).toDouble(), (macroPt.y - liveY).toDouble()).toFloat()
                        } else position.distanceTo(target)
                        val shortTargetPt = waypoints.getOrNull(wpIdx)
                        val snapNow = _snapshot.value
                        _hudTelemetry.value = JevHudTelemetry(
                            updatedEpochMs = observedAt,
                            running = snapNow.running,
                            tick = tick,
                            sceneMode = activeSceneMode,
                            screenStateLabel = snap.state.labelZh,
                            controlModeLabel = snap.controlMode.labelZh,
                            missionLabel = mission.labelZh,
                            specialistLabel = snapNow.specialist.labelZh,
                            statusLine = snapNow.statusLine,
                            hasGps = hasGps,
                            worldX = liveX,
                            worldY = liveY,
                            mapId = liveMapId,
                            layer = liveLayer,
                            headingRad = headingRadNow,
                            gpsNcc = lastFixNcc,
                            hasMacroTarget = true,
                            macroTargetName = targetName,
                            macroTargetX = macroPt?.x ?: targetX,
                            macroTargetY = macroPt?.y ?: targetY,
                            macroDistUnits = macroDist,
                            targetName = if (shortTargetPt != null) "局部航点 #${wpIdx + 1}/${waypoints.size}" else targetName,
                            targetX = shortTargetPt?.x ?: navTargetX,
                            targetY = shortTargetPt?.y ?: navTargetY,
                            hasTarget = true,
                            remainingDistUnits = position.distanceTo(target),
                            trail = hudTrail.toList(),
                            waypoints = waypoints.map { it.x to it.y },
                            waypointIndex = wpIdx,
                            spatialCells = spatialExpMem.snapshotHudCells(liveX, liveY, liveMapId, liveLayer),
                            clearSectors5 = floatArrayOf(
                                fusedFeat.clearFarLeft,
                                fusedFeat.clearLeft,
                                fusedFeat.clearCenter,
                                fusedFeat.clearRight,
                                fusedFeat.clearFarRight
                            ),
                            targetBearingNorm = fusedFeat.targetBearingNorm,
                            upperWallRatio = fusedFeat.upperWallRatio,
                            lowerDropoffRisk = fusedFeat.lowerDropoffRisk,
                            waterAheadRatio = fusedFeat.v8.waterEntryRisk,
                            roadAheadCenter = fusedFeat.roadAheadCenter,
                            speedNorm = fusedFeat.v8.wallAheadImmediate,
                            vis3dWallProb = lastTraversabilityPred?.deadWallRisk ?: 0f,
                            vis3dDropProb = lastTraversabilityPred?.dropoffRisk ?: 0f,
                            vis3dGroundProb = lastTraversabilityPred?.groundWalkable ?: 0f,
                            hpRatio = fusedFeat.hpRatio,
                            partyHpRatios = snap.partySlotHpRatios.copyOf(),
                            skillEReady = snap.skillEReady,
                            burstQReady = snap.burstQReady,
                            enemyBearingHint = snap.enemyDirectionHint,
                            staminaRatio = fusedFeat.staminaRatio,
                            staminaSwimFeasible = fusedFeat.v8.staminaSwimFeasible,
                            staminaClimbFeasible = fusedFeat.v8.staminaClimbFeasible,
                            postureLabel = fusedFeat.postureLabel,
                            motionFlow = fusedFeat.motionFlow,
                            stuckScore = fusedFeat.stuckScore,
                            localRevisitDensity = localRevisitDensity,
                            netProgress10s = netProgress10sNorm,
                            combatDangerScore = fusedFeat.combatDangerScore,
                            visGate = moeNet?.cachedVisualGate(liveSession.observedMs) ?: 0f,
                            kinMemCorridorConf = lastMoeKinMem16[7],
                            kinMemObstacleAhead = lastMoeKinMem16[8],
                            moeMode = moeMode,
                            moeDomain = "NAV",
                            moeExpertWeights = expWeights6,
                            moeBanditBiases = banditBiases6,
                            moeTopExperts = lastMoeNavPred?.routing?.topExperts ?: IntArray(0),
                            moeLatencyUs = (lastMoeNavPred?.routing?.latencyNs ?: 0L) / 1000L,
                            trav12Probs = lastMoeNavPred?.trav12Probs ?: FloatArray(0),
                            rawLx = core.rawProposal.lx,
                            rawLy = core.rawProposal.ly,
                            rawRx = core.rawProposal.rx,
                            execLx = finalLx,
                            execLy = finalLy,
                            execRx = finalRx,
                            execButtonsMask = finalMask,
                            execRt = finalRt,
                            overriddenByRules = !action.sameCommand(core.rawProposal),
                            gatherReceipts = gather?.route?.receipts ?: snapNow.lootInteractions,
                            spatialCellCount = spatialExpMem.size(),
                            experienceCount = unifiedExpLogger?.count() ?: 0,
                            recentRewards = hudRewards.toList(),
                            uiRouteSummary = uiRouteStore.summaryLine(),
                            recentLogs = snapNow.recentLogs.take(8)
                        )
                    }

                    WorkflowBrainRouter.RouteAction.IDLE_MONITOR -> {
                        // Continue monitoring until a fresh prompt or engagement.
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
                consecutiveGateRejects = 0
            } catch (cancelled: CancellationException) {
                // CancellationException is also an IllegalStateException on the JVM.
                throw cancelled
            } catch (gateErr: IllegalStateException) {
                if (!leaseManager.isValid(lease)) return
                visualSession?.reset()
                consecutiveGateRejects++
                battle.interrupt()
                replayLogger.discardPending()
                navigationCore.reset()
                runCatching { executor.gamepadReset() }
                prevLy = 0f
                prevRx = 0f
                if (consecutiveGateRejects == 1 || consecutiveGateRejects % 5 == 0) {
                    logLine("⏳ 门禁拦截已安全跳过(#$consecutiveGateRejects)：${gateErr.message ?: "状态待刷新"}")
                }
                if (consecutiveGateRejects >= 20) {
                    throw gateErr
                }
                delay(220L)
            } finally {
                bmp.recycle()
            }
        }
        // Safe wall-descent settle before mission timeout if WORLD_GATHER ran out of ticks while climbing (Section 5.3)
        if (tick >= maxTicks && gathering && lastObservedClimbing && cachedForeground && leaseManager.isValid(lease)) {
            runCatching {
                var settled = false
                // A stale climbing flag must not move a grounded player or a different app.
                // Read one final fresh frame after pulse four before declaring a landing.
                for (attempt in 0..4) {
                    if (!leaseManager.isValid(lease) || !isPackageForeground(pkg)) break
                    val fb = captureJpegBytes() ?: break
                    liveSession.beginFrame()
                    val checkBmp = BitmapFactory.decodeByteArray(fb, 0, fb.size) ?: break
                    val posture = try {
                        val screen = stateClassifier.classify(checkBmp, isGenshinForeground = true)
                        if (!screen.isGamepadReady || screen.combatEngaged) break
                        PlayerPosture.fromFeatures(featureExtractor.extract(checkBmp))
                    } finally {
                        checkBmp.recycle()
                    }
                    when (posture) {
                        PlayerPosture.GROUNDED -> {
                            settled = true
                            lastObservedClimbing = false
                            break
                        }
                        PlayerPosture.CLIMBING -> {
                            if (attempt == 4 || !leaseManager.isValid(lease) || !isPackageForeground(pkg)) break
                            if (!executor.gamepadSetState(ly = 1f)) break
                            try { delay(420L) } finally { executor.gamepadReset() }
                        }
                        else -> Unit // Wait without input. Airborne/swimming is not a landing.
                    }
                    delay(180L)
                }
                logLine("gather_timeout_descend settled=$settled")
            }
            runCatching { executor.gamepadReset() }
        }
        gather?.let { logLine("gather_profile ${it.profiler.summaryLine(gatherMode)}") }
        } finally {
            // No next observation on interruption. Never fabricate a terminal self-loop.
            replayLogger.close()
            unifiedExpLogger?.close()
            spatialExpMem.flush()
            battle.close()
            gather?.close()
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
    }

    private fun pickTerrainEscapeHeading(
        baseGoalRad: Double,
        escapeCountInSpot: Int,
        hasGps: Boolean,
        terrainGrid: TeyvatTerrainCostGrid?,
        liveX: Float,
        liveY: Float
    ): Triple<Double, Double, Float> {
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
        return Triple(chosen.first, dryFallback ?: chosen.second, chosen.third)
    }

    private suspend fun handleClearCampAtTarget(
        targetName: String,
        confirming: Boolean,
        cleared: Boolean,
        campSearchTick: Int,
        liveX: Float,
        liveY: Float,
        targetX: Float,
        targetY: Float,
        headingRad: Double,
        rawFeat: GenshinFrameFeatures
    ): Boolean {
        if (confirming && !cleared) {
            executor.gamepadReset()
            delay(160L)
            return false
        }
        if (cleared) {
            executor.gamepadReset()
            markStep("main_loop", WorkflowStepStatus.DONE, "已完成「$targetName」清怪")
            finishWorkflow(
                "已完成「$targetName」清怪闭环（战斗 ${_snapshot.value.combatEncounters} 次，拾取 ${_snapshot.value.lootInteractions} 次）",
                MissionOutcome.SUCCESS
            )
            return true
        }
        if (campSearchTick > 18) {
            executor.gamepadReset()
            markStep("main_loop", WorkflowStepStatus.DONE, "已巡查「$targetName」，未发现存活敌人")
            finishWorkflow("已抵达「$targetName」并巡查完毕，未发现存活敌人", MissionOutcome.PARTIAL_SUCCESS)
            return true
        }
        performCampPatrolStep(campSearchTick, liveX, liveY, targetX, targetY, headingRad, rawFeat)
        return false
    }

    private suspend fun resolveStagnationEscape(
        rawFeat: GenshinFrameFeatures,
        escapeCountInSpot: Int,
        waypoints: List<NavPoint>,
        wpIdx: Int,
        hasGps: Boolean,
        terrainGrid: TeyvatTerrainCostGrid?,
        visual3d: TinyVisualTraversabilityNet?,
        liveX: Float,
        liveY: Float,
        targetX: Float,
        targetY: Float
    ): Pair<Double, Int> {
        performPhysicalUnstick(rawFeat, escapeCountInSpot)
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
        return if (escapeCountInSpot == 2 && nearestRoadRad != null) {
            logLine("🛣 脱困回吸最近官道(#2)：离开野区峭壁，重回大路(34步)！")
            nearestRoadRad to 34
        } else if (escapeCountInSpot >= 2) {
            val (chosenOff, chosenRad, chosenSafe) = pickTerrainEscapeHeading(
                baseGoalRad, escapeCountInSpot, hasGps, terrainGrid, liveX, liveY
            )
            val ticks = if (escapeCountInSpot >= 3) 36 else 24
            logLine("🧭 A*地形避崖脱困(#$escapeCountInSpot)：偏转 ${chosenOff.toInt()}° (safe=${String.format(Locale.US, "%.2f", chosenSafe)}, ${ticks}步)！")
            chosenRad to ticks
        } else {
            val (bestHeading, bestScore) = scanOpenCorridorHeading(
                baseGoalRad = baseGoalRad,
                escapeCountInSpot = escapeCountInSpot,
                visual3d = visual3d,
                terrainGrid = if (hasGps) terrainGrid else null,
                liveX = liveX,
                liveY = liveY
            )
            logLine("🔍 3D-CNN+地形扫视脱墙(#$escapeCountInSpot)：锁定最安全通道(score=${String.format(Locale.US, "%.2f", bestScore)})")
            bestHeading to 16
        }
    }

    private suspend fun executeCombatOrSwimRecovery(
        bmp: android.graphics.Bitmap,
        snap: ScreenStateSnapshot,
        isSurvival: Boolean,
        hasGps: Boolean,
        terrainGrid: TeyvatTerrainCostGrid?,
        visual3d: TinyVisualTraversabilityNet?,
        liveX: Float,
        liveY: Float,
        battle: CombatRuntime,
        combat: CombatSession,
        monoMs: Long
    ) {
        val raw = featureExtractor.extract(bmp)
        val headingRad = kotlin.math.atan2(raw.headingSin.toDouble(), raw.headingCos.toDouble())
        val pred3d = visual3d?.predict(bmp)
        val gridAheadWater = if (hasGps && terrainGrid != null) {
            terrainGrid.sampleDirectionalLookahead(liveX, liveY, headingRad).aheadWater
        } else 0f
        val terrainCtx = CombatTerrainContext(
            waterAheadRisk = maxOf(pred3d?.waterAheadRisk ?: 0f, gridAheadWater),
            dropoffRisk = raw.lowerDropoffRisk,
            isSwimming = raw.isSwimming,
            blockedAhead = 1f - raw.clearCenter,
            staminaRatio = raw.staminaRatio,
            verifiedGround = pred3d != null && pred3d.groundWalkable > .65f && raw.isOpenWorld &&
                !raw.isClimbing && !raw.isDiving && !raw.isGliding && !raw.isAirborne
        )
        if (raw.isSwimming) {
            battle.interrupt()
            val shoreRad = if (hasGps) terrainGrid?.bearingToNearestDryLand(liveX, liveY) else null
            val rel = if (shoreRad != null) shoreRad - headingRad else 0.0
            _snapshot.value = _snapshot.value.copy(
                specialist = ActiveSpecialist.COMBAT,
                statusLine = "战斗落水：先游回岸边再反打"
            )
            val swimDecision = CombatDecision(
                action = CombatActionType.DODGE_IFRAME,
                lx = kotlin.math.sin(rel).toFloat().coerceIn(-1f, 1f),
                ly = (-kotlin.math.cos(rel)).toFloat().coerceIn(-1f, 1f),
                rx = (kotlin.math.sin(rel) * 0.45).toFloat().coerceIn(-0.5f, 0.5f),
                holdMs = 520L,
                detail = "战斗落水游回岸边"
            )
            battle.specialist.executeDecision(executor, swimDecision)
            return
        }
        val decision = battle.specialist.decide(snap, terrainCtx, monoMs)
        _snapshot.value = _snapshot.value.copy(
            specialist = ActiveSpecialist.COMBAT,
            statusLine = if (isSurvival) {
                "残血生存避险(${(snap.activeHpRatio * 100).toInt()}%)：${decision.action.labelZh}"
            } else {
                "战斗：${decision.action.labelZh}"
            },
            jevTelemetry = decision.detail
        )
        android.util.Log.i(
            "TeyvatBrain",
            "combat=${decision.action} dpad=${decision.dpad} src=${battle.specialist.source} pred=${battle.specialist.prediction} " +
                "barX=${snap.targetBarX?.let { String.format(Locale.US, "%.2f", it) } ?: "null"} " +
                "ground=${terrainCtx.verifiedGround} blocked=${String.format(Locale.US, "%.2f", terrainCtx.blockedAhead)} " +
                "water=${String.format(Locale.US, "%.2f", terrainCtx.waterAheadRisk)} detail=${decision.detail}"
        )
        battle.specialist.executeDecision(executor, decision)
        combat.applied(snap, decision.action)
        battle.record(monoMs, snap, decision)
    }

    private suspend fun performCampPatrolStep(
        searchTick: Int,
        liveX: Float,
        liveY: Float,
        targetX: Float,
        targetY: Float,
        headingRad: Double,
        rawFeat: GenshinFrameFeatures
    ) {
        _snapshot.value = _snapshot.value.copy(
            specialist = ActiveSpecialist.COMBAT,
            statusLine = if (searchTick == 0) "确认营地残敌中..." else "营地索敌巡查 (#$searchTick/18)"
        )
        if (rawFeat.isSwimming) {
            executor.gamepadSetState(ly = -1f)
            delay(450L)
            executor.gamepadReset()
            return
        }
        val distFromCenter = kotlin.math.hypot((targetX - liveX).toDouble(), (targetY - liveY).toDouble())
        if (searchTick > 0 && searchTick % 3 == 0) {
            // Short patrol stride around camp center to aggro sleeping/buried Slimes
            val patrolRad = if (distFromCenter > 5.0) {
                kotlin.math.atan2((targetY - liveY).toDouble(), (targetX - liveX).toDouble())
            } else {
                headingRad
            }
            val rel = patrolRad - headingRad
            executor.gamepadSetState(
                lx = kotlin.math.sin(rel).toFloat().coerceIn(-0.8f, 0.8f),
                ly = (-kotlin.math.cos(rel)).toFloat().coerceIn(-1f, 0.5f),
                rx = 0.25f
            )
            delay(480L)
            executor.gamepadReset()
        } else {
            // Smooth 360-degree camera sweep to spot nearby Slimes / Hilichurls
            executor.gamepadSetState(rx = 0.62f)
            delay(360L)
            executor.gamepadReset()
        }
    }

    private suspend fun ensureGamepadConnected(): Boolean {
        val ok = executor.gamepadIsConnected() || run {
            logLine("正在连接内核级 UHID 虚拟 Xbox 手柄...")
            val connected = executor.gamepadConnect()
            if (connected) delay(750L)
            connected
        }
        _snapshot.value = _snapshot.value.copy(gamepadConnected = ok)
        return ok
    }

    private suspend fun runBootstrapAndEntrySetup(mission: AgentMissionType): Boolean? {
        markStep("bootstrap", WorkflowStepStatus.RUNNING, "检查 Shizuku、虚拟手柄与原神前台")
        val status = executor.refreshStatus()
        if (!status.isReady) {
            markStep("bootstrap", WorkflowStepStatus.FAILED, "Shizuku 未就绪")
            finishWorkflow("Shizuku 未授权或未运行，请先开启 Shizuku", MissionOutcome.BLOCKED)
            return null
        }
        if (!detectScreenSize()) {
            val reason = "Shizuku 已授权但助手服务未连接，请检查管理器的 ShizukuManagerProvider 是否可用"
            markStep("bootstrap", WorkflowStepStatus.FAILED, reason)
            finishWorkflow(reason, MissionOutcome.BLOCKED)
            return null
        }
        var gamepadOk = executor.gamepadIsConnected()
        if (!gamepadOk) {
            logLine("正在自动连接内核级 UHID 虚拟 Xbox 手柄...")
            gamepadOk = executor.gamepadConnect()
            delay(600L)
        }
        _snapshot.value = _snapshot.value.copy(gamepadConnected = gamepadOk)
        val pkg = genshinPackageProvider()
        if (mission == AgentMissionType.DAILY_FULL_ROUTINE) {
            if (!gamepadOk || !isPackageForeground(pkg)) {
                finishWorkflow("日常需要原神前台和已连接的手柄", MissionOutcome.BLOCKED)
                return null
            }
            markStep("bootstrap", WorkflowStepStatus.DONE, "原神前台 · Xbox 手柄已连接")
            return true
        }
        if (!isPackageForeground(pkg)) {
            logLine("原神不在前台，正在拉起 $pkg ...")
            executor.execShell("monkey -p $pkg -c android.intent.category.LAUNCHER 1", timeoutMs = 8000L)
            delay(2500L)
        }
        markStep("bootstrap", WorkflowStepStatus.DONE, if (gamepadOk) "手柄已连接 · 原神在前台" else "触屏兜底 · 原神在前台")

        markStep("clear_entry", WorkflowStepStatus.RUNNING,
            if (mission == AgentMissionType.WORLD_GATHER) "核验大世界，遇到交互弹窗停止输入"
            else "实时监测画面并清理开屏/空月/重连弹窗")
        var entryReadySnap: ScreenStateSnapshot? = null
        var entryAttempts = 0
        var mapExits = 0
        var cancelledFood = false
        while (scope.isActive && activeJob?.isActive == true && entryAttempts < 24) {
            entryAttempts++
            if ((mission == AgentMissionType.CLEAR_CAMP || mission == AgentMissionType.WORLD_GATHER ||
                    mission == AgentMissionType.SWITCH_TO_GAMEPAD) &&
                !isPackageForeground(pkg)) {
                executor.gamepadReset()
                finishWorkflow("原神不在前台，停止任务", MissionOutcome.BLOCKED)
                return null
            }
            val snap = captureAndClassify()
            if (snap == null) {
                delay(700L)
                continue
            }
            if (snap.isPlayable || (mission == AgentMissionType.SWITCH_TO_GAMEPAD &&
                (snap.state == GenshinScreenState.PAIMON_MENU || snap.state == GenshinScreenState.SETTINGS_SCREEN))) {
                entryReadySnap = snap
                break
            }
            _snapshot.value = _snapshot.value.copy(
                specialist = ActiveSpecialist.UI_INTERACTION,
                statusLine = "处理「${snap.state.labelZh}」(#$entryAttempts)"
            )
            if (movementOnly) break
            // A daylight sky behind the translucent reward can mimic a map drawer.
            // Verify both text lines before any attempt to close that "map".
            val checkMap = mission == AgentMissionType.SWITCH_TO_GAMEPAD &&
                snap.state == GenshinScreenState.WORLD_MAP && mapExits == 0
            val rewardOnMap = checkMap && DailyHandbook(executor, stateClassifier, { isPackageForeground(pkg) },
                ::logLine, null, emptyList(), featureExtractor).use { it.hasWelkinPrompt() }
            if (checkMap && !isPackageForeground(pkg)) {
                finishWorkflow("原神已离开前台，停止任务", MissionOutcome.BLOCKED)
                return null
            }
            if (snap.state == GenshinScreenState.WORLD_MAP && !rewardOnMap) mapExits++
            if (mapExits > 3 || (mapExits > 0 && snap.state == GenshinScreenState.TITLE_OR_DOOR)) {
                executor.gamepadReset()
                if (mapExits <= 3 && entryAttempts < 6) {
                    delay(600L)
                    continue
                }
                finishWorkflow("退出大地图后未确认派蒙菜单或大世界，停止输入", MissionOutcome.BLOCKED)
                return null
            }
            if (mission == AgentMissionType.WORLD_GATHER && !GatherEvidence.canWaitAtEntry(snap.state)) {
                if (gamepadOk && entryAttempts <= 2 &&
                    snap.state in setOf(GenshinScreenState.TITLE_OR_DOOR, GenshinScreenState.UNKNOWN) &&
                    DailyHandbook(executor, stateClassifier, { isPackageForeground(pkg) }, ::logLine,
                        null, emptyList(), featureExtractor).use { it.leaveCommissionPage() }) {
                    logLine("gather_entry 已核实委托手册并返回，再次确认游戏界面")
                    continue
                }
                executor.gamepadReset()
                if (GatherEvidence.retryEntryFrame(snap.state, entryAttempts)) {
                    logLine("gather_entry 本帧疑似${snap.state.labelZh}，保持中立并重新观测")
                    delay(450)
                    continue
                }
                finishWorkflow("采集入口遇到${snap.state.labelZh}，停止输入", MissionOutcome.BLOCKED)
                return null
            }
            if (mission == AgentMissionType.CLEAR_CAMP && snap.state !in setOf(
                    GenshinScreenState.PAIMON_MENU, GenshinScreenState.WORLD_MAP, GenshinScreenState.REVIVE_FOOD,
                    GenshinScreenState.LOADING_SCREEN, GenshinScreenState.RECONNECTING_SERVER)) {
                if (entryAttempts < 5) {
                    executor.gamepadReset()
                    delay(600)
                    continue
                }
                finishWorkflow("清营入口未确认大世界或地图，停止输入", MissionOutcome.BLOCKED)
                return null
            }
            if (cancelledFood || (mission == AgentMissionType.CLEAR_CAMP && snap.state == GenshinScreenState.DEATH_REVIVE)) {
                finishWorkflow("开场复苏界面未恢复，停止输入", MissionOutcome.BLOCKED)
                return null
            }
            if (snap.state == GenshinScreenState.REVIVE_FOOD) {
                cancelledFood = true
                kotlin.coroutines.coroutineContext[InputSession]?.snapshot = snap
            }
            // Dark blue cutscenes can match the gold Welkin color template.
            val entry = if (rewardOnMap || snap.state == GenshinScreenState.WELKIN_MOON ||
                (mission == AgentMissionType.SWITCH_TO_GAMEPAD && snap.state == GenshinScreenState.UNKNOWN &&
                    entryAttempts % 3 == 1)) {
                val confirmed = rewardOnMap || DailyHandbook(executor, stateClassifier, { isPackageForeground(pkg) }, ::logLine,
                    null, emptyList(), featureExtractor).use {
                    it.hasWelkinPrompt(moonGraphic = snap.state == GenshinScreenState.WELKIN_MOON)
                }
                if (!confirmed || !isPackageForeground(pkg)) {
                    delay(450L)
                    continue
                }
                snap.copy(state = GenshinScreenState.WELKIN_MOON, controlMode = GenshinControlMode.TOUCH_SCREEN)
                    .also { kotlin.coroutines.coroutineContext[InputSession]?.snapshot = it }
            } else snap
            val actionDesc = uiSpecialist.handleBlockingState(entry, gamepadOk)
            incrementUiRecovery(actionDesc)
        }
        if (entryReadySnap == null) {
            markStep("clear_entry", WorkflowStepStatus.FAILED, "多次尝试后仍未进入大世界")
            finishWorkflow("未能进入原神大世界，请检查登录状态或网络连接", MissionOutcome.FAILED)
            return null
        }
        markStep("clear_entry", WorkflowStepStatus.DONE, "已进入大世界 (${entryReadySnap.controlMode.labelZh})")

        markStep("verify_ctrl", WorkflowStepStatus.RUNNING, "检测当前交互模式 (触屏 vs 手柄)")
        var verifiedSnap = entryReadySnap
        if (movementOnly && !verifiedSnap.isGamepadReady) {
            finishWorkflow("需要手柄大世界画面", MissionOutcome.BLOCKED)
            return null
        }
        if (verifiedSnap.needsSwitchToGamepad || !verifiedSnap.isGamepadReady) {
            _snapshot.value = _snapshot.value.copy(
                specialist = ActiveSpecialist.UI_INTERACTION,
                statusLine = "检测到触屏模式，执行闭环切手柄脚本"
            )
            val switchedOk = uiSpecialist.switchTouchToGamepadVerified(
                captureAndClassify = { captureAndClassify() },
                ensureGamepadConnected = {
                    val ok = ensureGamepadConnected()
                    gamepadOk = ok
                    ok
                },
                onProgress = { msg ->
                    _snapshot.value = _snapshot.value.copy(statusLine = msg)
                    logLine(msg)
                }
            )
            verifiedSnap = captureAndClassify() ?: verifiedSnap
            if (!switchedOk && !verifiedSnap.isGamepadReady) {
                markStep("verify_ctrl", WorkflowStepStatus.FAILED, "未能切换至 Xbox 手柄 (${verifiedSnap.state.labelZh})")
                finishWorkflow(
                    "自动切手柄核验失败（当前：${verifiedSnap.state.labelZh}），请检查虚拟手柄接入或重试「切手柄」",
                    MissionOutcome.BLOCKED
                )
                return null
            }
        }
        val ctrlNote = "已核验 Xbox 手柄模式"
        markStep("verify_ctrl", WorkflowStepStatus.DONE, ctrlNote)
        if (mission == AgentMissionType.SWITCH_TO_GAMEPAD) {
            finishWorkflow("环境自检完成：$ctrlNote", MissionOutcome.SUCCESS)
            return gamepadOk
        }
        return gamepadOk
    }

    private fun publishFrame(tick: Int, snap: ScreenStateSnapshot, stageProfiler: com.teyvat.companion.core.agent.PerformanceProfiler) {
        val perfSnap = if (tick % 8 == 0) stageProfiler.snapshot() else null
        val latStr = if (perfSnap != null) {
            String.format(
                Locale.US,
                "cap=%.0fms dec=%.1fms cls=%.1fms",
                (perfSnap.stages["Capture"]?.p50Us ?: 0.0) / 1000.0,
                (perfSnap.stages["Decode"]?.p50Us ?: 0.0) / 1000.0,
                (perfSnap.stages["Classify"]?.p50Us ?: 0.0) / 1000.0
            )
        } else _snapshot.value.latencyText
        _snapshot.value = _snapshot.value.copy(
            screenState = snap.state, controlMode = snap.controlMode, ticksExecuted = tick,
            latencyText = latStr
        )
    }

    private suspend fun holdStride(holdMs: Long, keepSmoothStride: Boolean, finalLx: Float, finalLy: Float, finalRx: Float) {
        var completedHold = false
        try {
            delay(holdMs)
            completedHold = true
        } finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                if (completedHold && keepSmoothStride) {
                    // On straight cruise (rx == 0), stick is already held cleanly; only zero
                    // camera yaw after curved walk-while-steer steps so ActionGate never expires.
                    if (kotlin.math.abs(finalRx) > 0.01f) {
                        runCatching {
                            executor.gamepadSetState(
                                lx = finalLx * 0.35f,
                                ly = finalLy,
                                rx = 0f,
                                rt = 0f,
                                buttonsMask = 0
                            )
                        }.onFailure { runCatching { executor.gamepadReset() } }
                    }
                } else {
                    runCatching { executor.gamepadReset() }
                }
            }
        }
    }

    private suspend fun restoreGamepad(): Boolean {
        executor.gamepadReset()
        _snapshot.value = _snapshot.value.copy(
            specialist = ActiveSpecialist.UI_INTERACTION,
            statusLine = "连续检测到触屏模式，闭环切回手柄"
        )
        val ok = uiSpecialist.switchTouchToGamepadVerified(
            captureAndClassify = { captureAndClassify() },
            ensureGamepadConnected = { ensureGamepadConnected() },
            onProgress = { msg -> logLine(msg) }
        )

        incrementUiRecovery(if (ok) "触屏→手柄闭环切换成功" else "触屏→手柄切换待重试")
        return ok
    }

    private suspend fun recoverAtStatue(
        recovery: StatueRecovery, snap: ScreenStateSnapshot, fix: MinimapFix,
        f: GenshinFrameFeatures, heading: Double
    ): StatueRecovery.Step {
        val safe = f.headingObserved && !f.isClimbing && !f.isSwimming && !f.isDiving &&
            !f.isAirborne && !f.isGliding && f.lowerDropoffRisk < .15f &&
            f.v8.cnnDropoffRisk < .4f && f.v7.cnnWaterAheadRisk < .4f
        val base = recovery.base
        val step = recovery.step(snap, fix.pos.distanceTo(base), fix.ncc, safe)
        when (step) {
            StatueRecovery.Step.APPROACH -> {
                val rel = kotlin.math.atan2((base.y - fix.pos.y).toDouble(), (base.x - fix.pos.x).toDouble()) - heading
                logLine("短步靠近神像基座")
                executor.gamepadSetState(lx = .65f * kotlin.math.sin(rel).toFloat(),
                    ly = -.65f * kotlin.math.cos(rel).toFloat())
                delay(340L)
                executor.gamepadReset()
            }
            StatueRecovery.Step.WAIT -> {
                executor.gamepadReset()
                logLine("停留 2 秒，重新检查全队血条与定位")
                delay(2000L)
            }
            else -> executor.gamepadReset()
        }
        return step
    }

    private suspend fun maybeTeleportToPlanAnchor(
        liveSession: InputSession,
        currentPos: NavPoint,
        anchor: TeyvatNavAnchor,
        coldStart: Boolean = false
    ): MapTeleportResult {
        executor.gamepadReset()
        _snapshot.value = _snapshot.value.copy(
            specialist = ActiveSpecialist.MAP_TELEPORT,
            statusLine = "大地图传送：${anchor.displayName}"
        )
        logLine("🌀 距离较远，传送至最近锚点「${anchor.displayName}」(${anchor.x.toInt()}, ${anchor.y.toInt()})")
        liveSession.navigation = false
        val result = try {
            val verify: ((Bitmap) -> Boolean)? = if (!coldStart) null else { frame ->
                stateClassifier.classify(frame, isGenshinForeground = true).state == GenshinScreenState.WORLD_MAP
            }
            ScriptedMapTeleporter(executor, featureExtractor, minimapLocalizerProvider()).teleportToAnchor(currentPos, anchor, verify) { msg ->
                _snapshot.value = _snapshot.value.copy(statusLine = msg)
                logLine(msg)
            }
        } catch (e: Throwable) {
            MapTeleportResult(false, currentPos, "传送异常：${e.message ?: e::class.java.simpleName}")
        } finally {
            liveSession.navigation = true
            runCatching { executor.gamepadReset() }
        }
        logLine(if (result.success) "✅ ${result.detail}" else "⚠ ${result.detail}")
        return result
    }

    private fun logMissedGpsFix(missedFixes: Int, fix: MinimapFix?, jumpDist: Double) {
        logLine(
            "📡 定位未锁定(#$missedFixes): ncc=${String.format(Locale.US, "%.2f", fix?.ncc ?: 0f)} " +
                "pos=(${fix?.pos?.x?.toInt() ?: 0},${fix?.pos?.y?.toInt() ?: 0}) jump=${jumpDist.toInt()}u"
        )
    }

    private suspend fun performPhysicalUnstick(rawFeat: GenshinFrameFeatures, escapeCountInSpot: Int) {
        // Recover one beat at a time and observe again before deciding another move.
        if (rawFeat.isClimbing) {
            executor.gamepadSetState(buttonsMask = UhidVirtualGamepad.BTN_B)
            delay(160L)
        } else {
            val side = if (escapeCountInSpot % 2 == 1) 1f else -1f
            executor.gamepadSetState(lx = side * 0.7f, ly = 0.6f, rx = side * 0.45f)
            delay(420L)
        }
        executor.gamepadReset()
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
        val session = requireNotNull(kotlin.coroutines.coroutineContext[InputSession])
        repeat(4) {
            val current = captureAndClassify() ?: return bestHeading to bestScore
            if (!current.isGamepadReady) return bestHeading to bestScore
            session.beginFrame()
            session.snapshot = current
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
        executor.gamepadSetState(lx = lx, ly = ly, rx = rx, rt = rt, buttonsMask = mask)
        val heldMask = mask and UhidVirtualGamepad.BTN_RB
        if (useShortTurnPulse || mask != heldMask || rt > 0f) {
            val pulseMs = if (useShortTurnPulse) {
                (75L + (kotlin.math.abs(bearingDeg) * 2.1f).toLong()).coerceIn(85L, 165L)
            } else 160L
            delay(pulseMs)
            executor.gamepadSetState(lx = lx, ly = ly, rx = if (useShortTurnPulse) 0f else rx, buttonsMask = heldMask)
            delay(340L - pulseMs)
        } else delay(340L)
        // A pivot must not keep turning during the next capture, GPS search or inference.
        if (PivotGuard.isPivot(lx, ly, rx) && !useShortTurnPulse) executor.gamepadReset()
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
            (lookaheadUnits * (1f - 0.60f * kotlin.math.abs(nextTurnNorm))).coerceIn(minOf(20f, lookaheadUnits * .5f), lookaheadUnits)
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
        worldY: Float = 0f,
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

        val inFontaineBounds = !hasGps || (worldX <= -3550f && worldY <= 180f)
        if (pred3d == null) {
            return raw.copy(
                targetBearingNorm = bearingNorm,
                upperWallRatio = fusedUpperWall,
                postureDiving = if (inFontaineBounds) raw.postureDiving else 0f,
                v7 = v7Ctx,
                v8 = v8Ctx
            )
        }
        val five = pred3d.toFiveSectors()
        // When RB+RT are hidden on a mossy/green cliff, raw RGB may mislabel climbing as gliding
        // even though Tiny-CNN clearly sees a dead wall with no cliff dropoff beneath.
        val overrideMossyCliffClimb = raw.isGliding &&
            cnnWall >= 0.52f &&
            cnnDrop < 0.18f &&
            raw.lowerDropoffRisk < 0.12f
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
            postureGliding = if (overrideMossyCliffClimb) 0f else raw.postureGliding,
            postureClimbing = if (overrideMossyCliffClimb) 1f else raw.postureClimbing,
            postureDiving = if (inFontaineBounds) raw.postureDiving else 0f,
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
        return res.isSuccess && res.stdout.split(' ', '\n', '\t').any { it.startsWith("$pkg/") }
    }

    private suspend fun detectScreenSize(): Boolean {
        val res = executor.execShell("wm size", timeoutMs = 3000L)
        if (!res.isSuccess && !executor.refreshStatus().serviceBound) return false
        val m = Regex("(\\d+)x(\\d+)").find(res.stdout) ?: return true
        val a = m.groupValues[1].toIntOrNull() ?: return true
        val b = m.groupValues[2].toIntOrNull() ?: return true
        // Genshin runs in landscape
        screenWidth = maxOf(a, b)
        screenHeight = minOf(a, b)
        return true
    }

    private fun buildStepsForMission(mission: AgentMissionType): List<WorkflowStepState> = when (mission) {
        AgentMissionType.DAILY_FULL_ROUTINE -> listOf(
            WorkflowStepState("bootstrap", "1. 核验游戏前台与手柄"),
            WorkflowStepState("daily_claim", "2. 核对委托与追踪目标"),
            WorkflowStepState("main_loop", "3. 前往目标并清怪")
        )
        AgentMissionType.SMART_NAVIGATE -> listOf(
            WorkflowStepState("bootstrap", "1. 启动原神 & 连接虚拟手柄"),
            WorkflowStepState("clear_entry", "2. 清理开屏/空月/复苏弹窗"),
            WorkflowStepState("verify_ctrl", "3. 核验或自动切换手柄模式"),
            WorkflowStepState("main_loop", "4. A*+3D视觉+Jev跑图(含战斗拾取)")
        )
        AgentMissionType.WORLD_GATHER -> listOf(
            WorkflowStepState("bootstrap", "1. 连接虚拟手柄"),
            WorkflowStepState("clear_entry", "2. 检查游戏画面"),
            WorkflowStepState("verify_ctrl", "3. 核验手柄模式"),
            WorkflowStepState("main_loop", "4. 小地图定位与全域材料采集")
        )
        AgentMissionType.CLEAR_CAMP -> listOf(
            WorkflowStepState("bootstrap", "1. 启动原神 & 连接虚拟手柄"),
            WorkflowStepState("clear_entry", "2. 清理开屏/空月/复苏弹窗"),
            WorkflowStepState("verify_ctrl", "3. 核验或自动切换手柄模式"),
            WorkflowStepState("main_loop", "4. 传送跑点→营地索敌清怪→清场拾取")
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

    private fun logCampFrame(tick: Int, s: ScreenStateSnapshot, route: WorkflowBrainRouter.RouteAction) {
        android.util.Log.i("TeyvatBrain", "camp=$tick ${s.state} $route hp=${s.activeHpRatio} " +
            "party=${s.partySlotHpRatios.joinToString()} keys=${s.partySlotKeys.joinToString()} " +
            "threat=${s.combatScore} indicator=${s.enemyIndicatorVisible}")
    }

    private fun logLine(msg: String) {
        val cur = _snapshot.value
        _snapshot.value = cur.copy(recentLogs = appendLog(cur.recentLogs, msg))
    }

    private fun finishWorkflow(summary: String, outcome: MissionOutcome) {
        if (_snapshot.value.mission == AgentMissionType.DAILY_FULL_ROUTINE && outcome == MissionOutcome.SUCCESS) {
            finishWorkflow("清怪结束，需在手册核验委托奖励", MissionOutcome.PARTIAL_SUCCESS)
            return
        }
        runCatching { android.util.Log.i("TeyvatBrain", "FINISH [${outcome.name}] $summary") }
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
        android.util.Log.i("TeyvatBrain", line)
        val stamped = "${timeFmt.format(Date())} $line"
        return (listOf(stamped) + existing).take(16)
    }
}
