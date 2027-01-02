package com.teyvat.companion.core.shizuku

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.teyvat.companion.MainActivity
import com.teyvat.companion.TeyvatApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * System-level Floating Ball & Quick Command Panel (`SYSTEM_ALERT_WINDOW`) that stays on top of
 * Genshin Impact so the player can launch Daily Routines, Smart Navigation, Autonomous Combat,
 * Auto-Loot/Dialog, Touch->Gamepad Switching, or Emergency Stop in one tap without switching apps.
 */
class FloatingAgentOverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var params: WindowManager.LayoutParams
    private lateinit var rootContainer: FrameLayout
    private lateinit var ballView: TextView
    private lateinit var panelView: ScrollView

    // Live panel widgets updated from AgentWorkflowBrain.snapshot
    private lateinit var tvStateBadge: TextView
    private lateinit var tvSpecialist: TextView
    private lateinit var tvStatusLine: TextView
    private lateinit var tvTelemetry: TextView
    private lateinit var tvStats: TextView
    private lateinit var tvLogs: TextView
    private lateinit var btnToggleCombat: TextView
    private lateinit var btnToggleLoot: TextView
    private lateinit var btnSpatialMode: TextView
    private lateinit var btnSpatialDebug: TextView
    private lateinit var btnExternalHud: TextView
    private lateinit var btnGrabExternalHud: TextView
    private lateinit var externalHudController: ExternalDisplayHudController

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var expanded = false
    private data class Camp(val name: String, val x: Float, val y: Float)
    private val camps = listOf(
        Camp("风起地西侧丘丘人", 415f, 381f),
        Camp("风起地西侧射手", 408f, 360f),
        Camp("风起地西北丘丘人", 263f, 289f),
        Camp("鹰翔海滩丘丘人", 809f, 449f),
        Camp("风起地史莱姆", 429f, 472f)
    )
    private var campIndex = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        _isRunning.value = true
        startForegroundCompat()

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(18)
            y = dp(160)
        }

        rootContainer = FrameLayout(this)
        ballView = buildBallView()
        panelView = buildPanelView()
        panelView.visibility = View.GONE

        rootContainer.addView(ballView)
        rootContainer.addView(panelView)
        windowManager.addView(rootContainer, params)

        externalHudController = ExternalDisplayHudController(this)
        ExternalHudBus.extendedMapPatchProvider = { wx, wy ->
            brain().renderExtendedMapPatch(wx, wy)
        }
        ExternalHudBus.segmentPlannerProvider = { x0, y0, x1, y1 ->
            brain().planHudSegmentAStar(x0, y0, x1, y1)
        }
        ExternalHudBus.onExecutePlannedRoute = { plan ->
            brain().startHudPlannedRoute(plan)
        }
        ExternalHudBus.onEmergencyStop = {
            brain().stop("外屏快捷键急停")
        }
        ExternalHudBus.onRequestKeyScan = {
            scanHardwareSideKeyOnce()
        }
        externalHudController.start(autoTakeover = true)

        observeBrainState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_EXPAND -> setExpanded(true)
            ACTION_COLLAPSE -> setExpanded(false)
            ACTION_TOGGLE_EXTERNAL_HUD -> if (::externalHudController.isInitialized) {
                externalHudController.toggleTakeover()
            }
            ACTION_GRAB_EXTERNAL_HUD -> if (::externalHudController.isInitialized) {
                externalHudController.forceGrabNow()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        _isRunning.value = false
        uiScope.cancel()
        runCatching { brain().setExternalHudActive(false) }
        runCatching {
            if (::externalHudController.isInitialized) {
                externalHudController.stop()
            }
        }
        runCatching {
            if (::rootContainer.isInitialized) {
                windowManager.removeView(rootContainer)
            }
        }
        super.onDestroy()
    }

    private fun brain(): AgentWorkflowBrain =
        (application as TeyvatApp).container.agentWorkflowBrain

    private var hardwareKeyScanJob: kotlinx.coroutines.Job? = null

    /**
     * One-shot 4-second read-only hardware side-key scan via Shizuku `getevent`, strictly
     * ignoring touchscreens, styluses, haptics, and Xbox virtual/physical gamepads.
     */
    private fun scanHardwareSideKeyOnce() {
        hardwareKeyScanJob?.cancel()
        val shizuku = (application as TeyvatApp).container.shizukuManager
        hardwareKeyScanJob = uiScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val cmd = """
                skip=""
                for p in /sys/class/input/event*/device/name; do
                  n=$(cat "${'$'}p" 2>/dev/null)
                  case "${'$'}n" in
                    *Touch*|*Pen*|*Xbox*|*haptic*|*Headset*)
                      ev=$(echo "${'$'}p" | sed 's|/sys/class/input/\(event[0-9]*\)/.*|/dev/input/\1|')
                      skip="${'$'}skip -e ${'$'}ev:"
                      ;;
                  esac
                done
                if [ -n "${'$'}skip" ]; then
                  timeout 4 getevent -q 2>/dev/null | grep -v ${'$'}skip | grep -m 1 " 0001 .* 00000001"
                else
                  timeout 4 getevent -q 2>/dev/null | grep -m 1 " 0001 .* 00000001"
                fi
            """.trimIndent()
            val res = runCatching { shizuku.execShell(cmd, timeoutMs = 5500L) }.getOrNull() ?: return@launch
            for (line in res.stdout.lineSequence()) {
                val devPath = line.substringBefore(':').trim()
                val scan = HudShortcutMapper.parseLinuxEvKeyDownScanCode(line) ?: continue
                // Skip known touch/gamepad key ranges (BTN_TOUCH=0x14a, BTN_GAMEPAD=0x130..0x13e)
                if (scan in 0x130..0x14f) continue
                val devName = devPath.substringAfterLast('/').ifBlank { "hid-key" }
                val key = CapturedHardwareKey(keyCode = 0, scanCode = scan, deviceName = devName)
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    ExternalHudBus.dispatchHardwareKey(key)
                }
                break
            }
        }
    }

    private fun observeBrainState() {
        uiScope.launch {
            brain().snapshot.collect { snap ->
                updateBallAppearance(snap)
                updatePanelWidgets(snap)
                // Keep external HUD status synced while a mission is active; when idle, passive HUD telemetry drives it
                if (snap.running) {
                    val curHud = brain().hudTelemetry.value
                    externalHudController.updateTelemetry(
                        curHud.copy(
                            running = true,
                            missionLabel = snap.mission?.labelZh ?: curHud.missionLabel,
                            specialistLabel = snap.specialist.labelZh,
                            statusLine = snap.statusLine,
                            recentLogs = snap.recentLogs.take(8)
                        )
                    )
                }
            }
        }
        uiScope.launch {
            brain().hudTelemetry.collect { telemetry ->
                externalHudController.updateTelemetry(telemetry)
            }
        }
        uiScope.launch {
            externalHudController.status.collect { ext ->
                updateExternalHudWidgets(ext)
                brain().setExternalHudActive(ext.active)
            }
        }
    }

    private fun updateExternalHudWidgets(ext: ExternalHudStatus) {
        if (!::btnExternalHud.isInitialized) return
        btnExternalHud.text = ext.badgeLabel()
        btnExternalHud.background = roundRectDrawable(
            when {
                ext.active -> "#1C4A3B"
                ext.takeoverEnabled -> "#1F3554"
                else -> "#2A2E3B"
            },
            when {
                ext.active -> "#3EE29A"
                ext.takeoverEnabled -> "#5EC2FF"
                else -> "#4C556A"
            },
            dp(1),
            dp(8)
        )
        btnGrabExternalHud.text = if (ext.active) "↻ 重抢外屏" else "🖥 抢占外屏"
    }

    private fun setExpanded(expand: Boolean) {
        expanded = expand
        ballView.visibility = if (expand) View.GONE else View.VISIBLE
        panelView.visibility = if (expand) View.VISIBLE else View.GONE
        // Keep expanded floating panel comfortably inside Display 0 bounds (never clipped half-offscreen!)
        val dm = resources.displayMetrics
        if (expand) {
            val panelW = dp(336)
            val maxPanelH = (dm.heightPixels * 0.84f).toInt().coerceAtLeast(dp(260))
            panelView.layoutParams = FrameLayout.LayoutParams(panelW, maxPanelH)
            params.x = params.x.coerceIn(dp(12), (dm.widthPixels - panelW - dp(12)).coerceAtLeast(dp(12)))
            params.y = params.y.coerceIn(dp(16), (dm.heightPixels - maxPanelH - dp(16)).coerceAtLeast(dp(16)))
        }
        runCatching { windowManager.updateViewLayout(rootContainer, params) }
    }

    private fun buildBallView(): TextView {
        val size = dp(56)
        return TextView(this).apply {
            layoutParams = FrameLayout.LayoutParams(size, size)
            gravity = Gravity.CENTER
            text = "JEV"
            setTextColor(Color.parseColor("#F5DFB0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            background = circleDrawable("#E8141A29", "#E6C27A", dp(2))
            elevation = dp(8).toFloat()

            var downRawX = 0f
            var downRawY = 0f
            var startX = 0
            var startY = 0
            var moved = false

            setOnTouchListener { _, ev ->
                when (ev.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = ev.rawX
                        downRawY = ev.rawY
                        startX = params.x
                        startY = params.y
                        moved = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (ev.rawX - downRawX).toInt()
                        val dy = (ev.rawY - downRawY).toInt()
                        if (abs(dx) > dp(6) || abs(dy) > dp(6)) moved = true
                        params.x = startX + dx
                        params.y = startY + dy
                        runCatching { windowManager.updateViewLayout(rootContainer, params) }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) {
                            setExpanded(true)
                        } else {
                            // Snap ball neatly to left or right edge
                            val dm = resources.displayMetrics
                            params.x = if (params.x + size / 2 < dm.widthPixels / 2) {
                                dp(12)
                            } else {
                                (dm.widthPixels - size - dp(12)).coerceAtLeast(dp(12))
                            }
                            params.y = params.y.coerceIn(dp(36), (dm.heightPixels - size - dp(36)).coerceAtLeast(dp(36)))
                            runCatching { windowManager.updateViewLayout(rootContainer, params) }
                        }
                        true
                    }
                    else -> false
                }
            }
        }
    }

    private fun buildPanelView(): ScrollView {
        val outerScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = true
            layoutParams = FrameLayout.LayoutParams(dp(336), FrameLayout.LayoutParams.WRAP_CONTENT)
            background = roundRectDrawable("#EC121724", "#D4B06A", dp(1), dp(16))
            elevation = dp(12).toFloat()
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }

        // 1. Draggable Header Bar
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val title = TextView(this).apply {
            text = "✦ Teyvat Agent"
            setTextColor(Color.parseColor("#F4DC9F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        tvStateBadge = TextView(this).apply {
            text = "待机"
            setTextColor(Color.parseColor("#D9E8FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setPadding(dp(7), dp(3), dp(7), dp(3))
            background = roundRectDrawable("#263A5E", "#5C8AE6", dp(1), dp(8))
        }
        val btnMin = makeIconPill("收起", "#252D40", "#DCE4F5") { setExpanded(false) }
        val btnClose = makeIconPill("✕", "#3B1F26", "#FF98A0") {
            brain().stop("关闭悬浮球")
            stopSelf()
        }
        header.addView(title)
        header.addView(tvStateBadge)
        header.addView(hSpace(dp(5)))
        header.addView(btnMin)
        header.addView(hSpace(dp(4)))
        header.addView(btnClose)
        attachDragHandle(header)
        panel.addView(header)
        panel.addView(vSpace(dp(6)))

        // 2. Live Brain / Specialist Telemetry Box
        val infoBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(9), dp(7), dp(9), dp(7))
            background = roundRectDrawable("#991B2336", "#334366", dp(1), dp(10))
        }
        tvSpecialist = TextView(this).apply {
            text = "大脑：待机"
            setTextColor(Color.parseColor("#7BE0B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
        }
        tvStatusLine = TextView(this).apply {
            text = "点击下方按钮在游戏内一键接管"
            setTextColor(Color.parseColor("#E8EEF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            maxLines = 2
        }
        tvTelemetry = TextView(this).apply {
            text = "GPS: -- | 3D视觉: --"
            setTextColor(Color.parseColor("#9FB4D6"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
            maxLines = 3
        }
        tvStats = TextView(this).apply {
            text = "步数:0 | 战斗:0 | 拾取:0 | 自愈:0"
            setTextColor(Color.parseColor("#E6C27A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
        }
        infoBox.addView(tvSpecialist)
        infoBox.addView(tvStatusLine)
        infoBox.addView(tvTelemetry)
        infoBox.addView(tvStats)
        panel.addView(infoBox)
        panel.addView(vSpace(dp(7)))

        // 3. Quick Action 2x3 Button Grid (auto-collapse panel when launching missions so it never occludes
        // Paimon Settings touch targets or Tiny-CNN left-sector vision!)
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row1.addView(makeActionBtn("✦ 一键日常", "#B8862D", "#121520") {
            setExpanded(false)
            brain().startMission(AgentMissionType.DAILY_FULL_ROUTINE)
        })
        row1.addView(hSpace(dp(6)))
        row1.addView(makeActionBtn("🗺 智能跑图", "#1E4B6E", "#E8F4FF") {
            setExpanded(false)
            brain().startMission(AgentMissionType.SMART_NAVIGATE)
        })
        row1.addView(hSpace(dp(6)))
        row1.addView(makeActionBtn("⚔ 自主战斗", "#6E2331", "#FFE8EC") {
            setExpanded(false)
            brain().startMission(AgentMissionType.COMBAT_SPECIALIST)
        })
        panel.addView(row1)
        panel.addView(vSpace(dp(6)))

        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row2.addView(makeActionBtn("🔥 清怪闭环", "#8A3B12", "#FFF1E0") {
            val camp = camps[campIndex]
            setExpanded(false)
            brain().startMission(
                mission = AgentMissionType.CLEAR_CAMP,
                targetName = camp.name,
                targetX = camp.x,
                targetY = camp.y,
                noTeleportOverland = false,
                maxTicks = 320
            )
        })
        row2.addView(hSpace(dp(6)))
        row2.addView(makeActionBtn("🎮 切手柄", "#3A3268", "#EFEAFF") {
            setExpanded(false)
            brain().startMission(AgentMissionType.SWITCH_TO_GAMEPAD)
        })
        row2.addView(hSpace(dp(6)))
        // Captures include this panel. Keep the stop button outside the enemy HP colour range.
        row2.addView(makeActionBtn("■ 急停", "#FFB84D", "#141A29") {
            brain().stop("悬浮球一键急停")
        })
        panel.addView(row2)
        panel.addView(vSpace(dp(6)))
        val gatherRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((label, material) in listOf("全域采集" to "*", "采风车菊" to "风车菊")) {
            gatherRow.addView(makeActionBtn(label, "#205848", "#F2FFF8") {
                setExpanded(false)
                brain().startMission(AgentMissionType.WORLD_GATHER, noTeleportOverland = false,
                    gatherMaterial = material)
            })
        }
        panel.addView(gatherRow)
        panel.addView(vSpace(dp(6)))

        fun campLabel() = "清怪目标  ·  ${camps[campIndex].name}     换一个 ›"
        val selector = makeToggleChip(campLabel()) {
            campIndex = (campIndex + 1) % camps.size
            text = campLabel()
        }
        panel.addView(selector, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        panel.addView(vSpace(dp(6)))

        // 4. Feature Toggle Strip
        val toggleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        btnToggleCombat = makeToggleChip("✓ 遇怪自动战斗") {
            val cur = brain().snapshot.value.autoCombatEnabled
            brain().setAutoCombatEnabled(!cur)
        }
        btnToggleLoot = makeToggleChip("✓ 自动拾取[X]") {
            val cur = brain().snapshot.value.autoLootEnabled
            brain().setAutoLootEnabled(!cur)
        }
        toggleRow.addView(btnToggleCombat, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        toggleRow.addView(hSpace(dp(6)))
        toggleRow.addView(btnToggleLoot, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        panel.addView(toggleRow)
        panel.addView(vSpace(dp(6)))

        val spatialRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        btnSpatialMode = makeToggleChip("采集模式: LEGACY") {
            brain().cycleSpatialGatherMode()
        }
        btnSpatialDebug = makeToggleChip("空间调试: 关") {
            val cur = brain().snapshot.value.spatialDebugEnabled
            brain().setSpatialDebugEnabled(!cur)
        }
        spatialRow.addView(btnSpatialMode, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.25f))
        spatialRow.addView(hSpace(dp(6)))
        spatialRow.addView(btnSpatialDebug, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.85f))
        panel.addView(spatialRow)
        panel.addView(vSpace(dp(6)))

        // 4b. External Display HUD Takeover Strip (only renders on external display, controlled here)
        val extHudRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        btnExternalHud = makeToggleChip("外屏HUD: 待机(未接外屏)") {
            if (::externalHudController.isInitialized) {
                externalHudController.toggleTakeover()
            }
        }
        btnGrabExternalHud = makeActionBtn("🖥 抢占外屏", "#234268", "#E8F4FF") {
            if (::externalHudController.isInitialized) {
                externalHudController.forceGrabNow()
            }
        }
        extHudRow.addView(btnExternalHud, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.35f))
        extHudRow.addView(hSpace(dp(6)))
        extHudRow.addView(btnGrabExternalHud, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.75f))
        panel.addView(extHudRow)
        panel.addView(vSpace(dp(4)))

        val extQuickRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        extQuickRow.addView(makeActionBtn("＋放大", "#18324F", "#DCEEFF") {
            ExternalHudBus.dispatchShortcutAction(HudShortcutAction.ZOOM_IN)
        })
        extQuickRow.addView(hSpace(dp(4)))
        extQuickRow.addView(makeActionBtn("－缩小", "#18324F", "#DCEEFF") {
            ExternalHudBus.dispatchShortcutAction(HudShortcutAction.ZOOM_OUT)
        })
        extQuickRow.addView(hSpace(dp(4)))
        extQuickRow.addView(makeActionBtn("⌖跟随", "#18324F", "#DCEEFF") {
            ExternalHudBus.dispatchShortcutAction(HudShortcutAction.TOGGLE_FOLLOW)
        })
        extQuickRow.addView(hSpace(dp(4)))
        extQuickRow.addView(makeActionBtn("🌿资源", "#18324F", "#DCEEFF") {
            ExternalHudBus.dispatchShortcutAction(HudShortcutAction.CYCLE_RESOURCE)
        })
        panel.addView(extQuickRow)
        panel.addView(vSpace(dp(6)))

        // 5. Compact Live Log Box
        val logScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(76))
            background = roundRectDrawable("#800C101B", "#26324B", dp(1), dp(8))
            setPadding(dp(7), dp(5), dp(7), dp(5))
        }
        tvLogs = TextView(this).apply {
            text = "等待任务指令..."
            setTextColor(Color.parseColor("#B5C4DC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.MONOSPACE
        }
        logScroll.addView(tvLogs)
        panel.addView(logScroll)
        outerScroll.addView(panel)

        return outerScroll
    }

    private fun updateBallAppearance(snap: AgentBrainSnapshot) {
        val (label, strokeHex, textHex) = when {
            !snap.running -> Triple("JEV", "#E6C27A", "#F5DFB0")
            snap.specialist == ActiveSpecialist.MAP_TELEPORT -> Triple("传送", "#6CC8FF", "#DFF4FF")
            snap.specialist == ActiveSpecialist.COMBAT -> Triple("战斗", "#E4AEFF", "#F2D9FF")
            snap.specialist == ActiveSpecialist.UI_INTERACTION -> Triple("UI", "#FFB84D", "#FFE8C2")
            snap.specialist == ActiveSpecialist.TRAVERSAL_JEV -> Triple("跑图", "#38D39F", "#C8FFEE")
            else -> Triple("运行", "#5CA8FF", "#DCEBFF")
        }
        ballView.text = label
        ballView.setTextColor(Color.parseColor(textHex))
        ballView.background = circleDrawable("#EB141A29", strokeHex, dp(2))
    }

    private fun updatePanelWidgets(snap: AgentBrainSnapshot) {
        tvStateBadge.text = snap.screenState.labelZh
        tvSpecialist.text = "当前：${snap.specialist.labelZh} · ${snap.currentStepTitle}"
        tvStatusLine.text = snap.statusLine
        val tele = buildString {
            append("GPS: ").append(snap.gpsText)
            if (snap.vision3dText != "--") append("\n3D: ").append(snap.vision3dText)
            if (snap.jevTelemetry != "--") append("\n策略: ").append(snap.jevTelemetry)
            if (snap.spatialDebugEnabled && snap.spatialDebugText != "--") append("\n空间: ").append(snap.spatialDebugText)
        }
        tvTelemetry.text = tele
        tvStats.text = "步:${snap.ticksExecuted} | 战:${snap.combatEncounters} | 拾:${snap.lootInteractions} | 愈:${snap.uiRecoveries} | 手柄:${if (snap.gamepadConnected) "连" else "未"}"

        btnSpatialMode.text = "采集控制: ${snap.spatialGatherMode.name.removePrefix("SPATIAL_")}"
        btnSpatialMode.background = roundRectDrawable(
            if (snap.spatialGatherMode == GatherControlMode.LEGACY) "#2A2E3B" else "#1F4258",
            if (snap.spatialGatherMode == GatherControlMode.LEGACY) "#4C556A" else "#5EC2FF",
            dp(1),
            dp(8)
        )
        btnSpatialDebug.text = if (snap.spatialDebugEnabled) "✓ 空间调试" else "空间调试:关"
        btnSpatialDebug.background = roundRectDrawable(
            if (snap.spatialDebugEnabled) "#24473A" else "#2A2E3B",
            if (snap.spatialDebugEnabled) "#4BD6A0" else "#4C556A",
            dp(1),
            dp(8)
        )

        btnToggleCombat.text = if (snap.autoCombatEnabled) "✓ 遇怪自动战" else "✕ 仅避怪不打"
        btnToggleCombat.background = roundRectDrawable(
            if (snap.autoCombatEnabled) "#24473A" else "#2A2E3B",
            if (snap.autoCombatEnabled) "#4BD6A0" else "#4C556A",
            dp(1),
            dp(8)
        )
        btnToggleLoot.text = if (snap.autoLootEnabled) "✓ 自动拾取[X]" else "✕ 关闭拾取"
        btnToggleLoot.background = roundRectDrawable(
            if (snap.autoLootEnabled) "#24473A" else "#2A2E3B",
            if (snap.autoLootEnabled) "#4BD6A0" else "#4C556A",
            dp(1),
            dp(8)
        )
        tvLogs.text = if (snap.recentLogs.isEmpty()) "等待任务指令..." else snap.recentLogs.take(5).joinToString("\n")
    }

    private fun attachDragHandle(handle: View) {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        handle.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    startX = params.x
                    startY = params.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = startX + (ev.rawX - downX).toInt()
                    params.y = startY + (ev.rawY - downY).toInt()
                    runCatching { windowManager.updateViewLayout(rootContainer, params) }
                    true
                }
                else -> false
            }
        }
    }

    private fun makeActionBtn(label: String, bgHex: String, fgHex: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(fgHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(4), dp(8), dp(4), dp(8))
            background = roundRectDrawable(bgHex, "#55FFFFFF", dp(1), dp(9))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { onClick() }
        }
    }

    private fun makeIconPill(label: String, bgHex: String, fgHex: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(fgHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(8), dp(3), dp(8), dp(3))
            background = roundRectDrawable(bgHex, "#44FFFFFF", dp(1), dp(8))
            setOnClickListener { onClick() }
        }
    }

    private fun makeToggleChip(label: String, onClick: TextView.() -> Unit): TextView {
        return TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#E3F5ED"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setPadding(dp(6), dp(5), dp(6), dp(5))
            background = roundRectDrawable("#24473A", "#4BD6A0", dp(1), dp(8))
            setOnClickListener { onClick() }
        }
    }

    private fun circleDrawable(fillHex: String, strokeHex: String, strokePx: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(Color.parseColor(fillHex))
        setStroke(strokePx, Color.parseColor(strokeHex))
    }

    private fun roundRectDrawable(fillHex: String, strokeHex: String, strokePx: Int, radiusPx: Int) =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx.toFloat()
            setColor(Color.parseColor(fillHex))
            setStroke(strokePx, Color.parseColor(strokeHex))
        }

    private fun hSpace(px: Int) = View(this).apply { layoutParams = LinearLayout.LayoutParams(px, 1) }
    private fun vSpace(px: Int) = View(this).apply { layoutParams = LinearLayout.LayoutParams(1, px) }
    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun startForegroundCompat() {
        val channelId = "teyvat_floating_agent"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(channelId) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(channelId, "Teyvat Agent 悬浮球", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notif = builder
            .setContentTitle("Teyvat Agent 悬浮球运行中")
            .setContentText("可在原神内一键启动日常、跑图、自主战斗与拾取")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
        startForeground(1042, notif)
    }

    companion object {
        const val ACTION_START = "com.teyvat.companion.action.OVERLAY_START"
        const val ACTION_STOP = "com.teyvat.companion.action.OVERLAY_STOP"
        const val ACTION_EXPAND = "com.teyvat.companion.action.OVERLAY_EXPAND"
        const val ACTION_COLLAPSE = "com.teyvat.companion.action.OVERLAY_COLLAPSE"
        const val ACTION_TOGGLE_EXTERNAL_HUD = "com.teyvat.companion.action.TOGGLE_EXTERNAL_HUD"
        const val ACTION_GRAB_EXTERNAL_HUD = "com.teyvat.companion.action.GRAB_EXTERNAL_HUD"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        fun canDrawOverlays(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)

        fun buildOverlayPermissionIntent(context: Context): Intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        fun start(context: Context, expandInitially: Boolean = false): Boolean {
            if (!canDrawOverlays(context)) return false
            val intent = Intent(context, FloatingAgentOverlayService::class.java).apply {
                action = if (expandInitially) ACTION_EXPAND else ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            return true
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FloatingAgentOverlayService::class.java))
        }
    }
}
