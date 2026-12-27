package com.teyvat.companion.ui.shizuku

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.RocketLaunch
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import android.content.pm.PackageManager
import androidx.compose.material.icons.filled.Science
import com.teyvat.companion.ui.agent.AgentLabDialog
import com.teyvat.companion.core.shizuku.AgentMissionType
import com.teyvat.companion.core.shizuku.FloatingAgentOverlayService
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.teyvat.companion.core.shizuku.NavPoint
import com.teyvat.companion.core.shizuku.ShizukuAvailability
import com.teyvat.companion.core.shizuku.ShizukuStatus
import com.teyvat.companion.data.repository.AutomationLogEntry
import com.teyvat.companion.data.repository.DeviceDiagnostics
import com.teyvat.companion.data.repository.GenshinClientInfo
import com.teyvat.companion.data.repository.StoryTapConfig
import com.teyvat.companion.data.repository.TurboLaunchOptions
import com.teyvat.companion.ui.MainViewModel
import com.teyvat.companion.ui.theme.CelestialGold
import com.teyvat.companion.ui.theme.LuckyGreen
import com.teyvat.companion.ui.theme.UnluckyRed
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun ShizukuAutomationDialog(
    vm: MainViewModel,
    onDismiss: () -> Unit
) {
    val shizukuStatus by vm.shizukuStatus.collectAsState()
    val clients by vm.detectedGenshinClients.collectAsState()
    val turboActive by vm.shizukuTurboActive.collectAsState()
    val keepAliveActive by vm.shizukuKeepAliveActive.collectAsState()
    val gamepadConnected by vm.shizukuGamepadConnected.collectAsState()
    val jevReport by vm.jevTraversalReport.collectAsState()
    val guidedNav by vm.guidedNavProgress.collectAsState()
    val navPresets = remember { vm.navAnchorPresets }
    val mapMeta = remember { vm.teyvatMapMetaSummary }
    val diagnostics by vm.deviceDiagnostics.collectAsState()

    var selectedStartAnchorId by remember { mutableStateOf(15) } // Default: 鹰翔海滩传送锚点
    var selectedTargetAnchorId by remember { mutableStateOf(13) } // Default: 风起地七天神像
    var simulateLockedNearest by remember { mutableStateOf(false) }
    var offsetToWildSpot by remember { mutableStateOf(false) }
    var placeMapPinFirst by remember { mutableStateOf(false) }
    var noTeleportOverland by remember { mutableStateOf(false) }
    val storyTapProgress by vm.storyTapProgress.collectAsState()
    val logs by vm.shizukuLogs.collectAsState()
    val isBusy by vm.isBusy.collectAsState()

    var selectedPkg by remember { mutableStateOf("com.miHoYo.Yuanshen") }
    var turboPerfMode by remember { mutableStateOf(true) }
    var turboTrimBg by remember { mutableStateOf(true) }
    var turboExtendScreen by remember { mutableStateOf(true) }
    var turboEnableDnd by remember { mutableStateOf(false) }
    var restoreForceStop by remember { mutableStateOf(false) }
    var includeAllZips by remember { mutableStateOf(false) }

    var tapCountFloat by remember { mutableFloatStateOf(30f) }
    var tapIntervalFloat by remember { mutableFloatStateOf(1200f) }
    var tapChoiceArea by remember { mutableStateOf(true) }
    var showAgentLabDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        vm.refreshShizukuStatus()
    }

    LaunchedEffect(clients) {
        val installedFirst = clients.firstOrNull { it.installed }
        if (installedFirst != null && clients.none { it.packageName == selectedPkg && it.installed }) {
            selectedPkg = installedFirst.packageName
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            topBar = {
                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    tonalElevation = 2.dp
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Shizuku 自动化中枢",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "免 Root ADB/Shell 级系统自动化 · 仅操作合法系统接口，不注入游戏进程",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Default.Close, contentDescription = "关闭")
                        }
                    }
                }
            }
        ) { innerPadding ->
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // 0. Shizuku Connection & Permission Header
                item {
                    ShizukuStatusCard(
                        status = shizukuStatus,
                        onRefresh = { vm.refreshShizukuStatus() },
                        onRequestPermission = { vm.requestShizukuPermission() },
                        onOpenShizuku = { vm.openShizukuApp() }
                    )
                }

                // 0.5 Floating Ball Overlay + Hierarchical Workflow Brain Control Card
                item {
                    val ctx = LocalContext.current
                    val brain = remember { vm.container.agentWorkflowBrain }
                    val brainSnap by brain.snapshot.collectAsState()
                    val overlayRunning by FloatingAgentOverlayService.isRunning.collectAsState()
                    var overlayGranted by remember { mutableStateOf(FloatingAgentOverlayService.canDrawOverlays(ctx)) }
                    var notifGranted by remember {
                        mutableStateOf(
                            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                                ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
                        )
                    }
                    val notifLauncher = rememberLauncherForActivityResult(
                        ActivityResultContracts.RequestPermission()
                    ) { granted ->
                        notifGranted = granted
                    }

                    AutomationSectionCard(
                        icon = Icons.Default.Layers,
                        title = "0. 游戏悬浮球 · 分层决策大脑 & 权限申请",
                        subtitle = "无需切出原神！在游戏画面上方直接展开悬浮球，一键启动「全自动日常流（领空月/切手柄/巡检/跑图/遇怪自动战斗/自动拾取）」或随时急停。所需权限：悬浮窗（SYSTEM_ALERT_WINDOW）+ 前台通知。"
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "悬浮窗权限：${if (overlayGranted) "已授权 ✓" else "未授权"}  |  通知权限：${if (notifGranted) "已授权 ✓" else "未授权"}",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (overlayGranted) LuckyGreen else UnluckyRed,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = {
                                overlayGranted = FloatingAgentOverlayService.canDrawOverlays(ctx)
                                notifGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                                    ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
                            }) {
                                Text("刷新状态")
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (!overlayGranted) {
                                Button(
                                    onClick = {
                                        ctx.startActivity(FloatingAgentOverlayService.buildOverlayPermissionIntent(ctx))
                                    },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("申请悬浮窗权限")
                                }
                            }
                            if (!notifGranted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                OutlinedButton(
                                    onClick = { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("申请通知权限")
                                }
                            }
                            Button(
                                onClick = {
                                    overlayGranted = FloatingAgentOverlayService.canDrawOverlays(ctx)
                                    if (!overlayGranted) {
                                        ctx.startActivity(FloatingAgentOverlayService.buildOverlayPermissionIntent(ctx))
                                    } else if (overlayRunning) {
                                        FloatingAgentOverlayService.stop(ctx)
                                    } else {
                                        FloatingAgentOverlayService.start(ctx, expandInitially = true)
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (overlayRunning) UnluckyRed else CelestialGold
                                ),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.Layers, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(if (overlayRunning) "关闭游戏悬浮球" else "开启游戏悬浮球")
                            }
                        }

                        // Live Brain status & quick launch
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = "大脑状态：${brainSnap.specialist.labelZh} · ${brainSnap.screenState.labelZh} (${brainSnap.controlMode.labelZh})",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = brainSnap.statusLine,
                                    style = MaterialTheme.typography.bodySmall
                                )
                                if (brainSnap.vision3dText != "--") {
                                    Text(
                                        text = "3D-CNN 感知：${brainSnap.vision3dText}",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace
                                    )
                                }
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = { brain.startMission(AgentMissionType.DAILY_FULL_ROUTINE) },
                                enabled = shizukuStatus.isReady && !brainSnap.running,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("一键日常流")
                            }
                            OutlinedButton(
                                onClick = { brain.startMission(AgentMissionType.SWITCH_TO_GAMEPAD) },
                                enabled = shizukuStatus.isReady && !brainSnap.running,
                                modifier = Modifier.weight(0.95f)
                            ) {
                                Text("一键切手柄")
                            }
                            OutlinedButton(
                                onClick = { brain.stop("中枢页面急停") },
                                enabled = brainSnap.running,
                                modifier = Modifier.weight(0.75f)
                            ) {
                                Text("急停")
                            }
                        }
                    }
                }

                // Target Genshin Client Picker
                item {
                    TargetClientPickerCard(
                        clients = clients,
                        selectedPkg = selectedPkg,
                        canScan = shizukuStatus.isReady && !isBusy,
                        onSelect = { selectedPkg = it },
                        onScan = { vm.detectGenshinClients() }
                    )
                }

                // Offline Agent Decision Laboratory Entry (zero live game access)
                item {
                    AutomationSectionCard(
                        icon = Icons.Default.Science,
                        title = "智能体决策实验室 (Offline Evaluation Lab)",
                        subtitle = "纯离线仿真 / 离线轨迹回放 / Mock 执行器评测空间：支持单步调试、风起地 9 项全异常端到端验证、2D 轨迹可视化、P50/P95/P99 性能分析与 6 策略 A/B 对照。"
                    ) {
                        Button(
                            onClick = { showAgentLabDialog = true },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.Science, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("打开智能体决策实验室")
                        }
                    }
                }

                // Capability 1: Auto-extract Gacha authkey & sync
                item {
                    AutomationSectionCard(
                        icon = Icons.Default.AutoAwesome,
                        title = "1. 抽卡链接免抓包自动提取 & 同步",
                        subtitle = "突破 Android 11+ 对 /sdcard/Android/data 的目录隔离，自动扫描原神客户端 WebCache 提取最新 authkey 并直接增量同步抽卡记录（兼容官服 / B服 / 国际服）。"
                    ) {
                        Button(
                            onClick = { vm.extractAndSyncGachaViaShizuku(selectedPkg) },
                            enabled = shizukuStatus.isReady && !isBusy,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.AutoAwesome, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("一键提取原神本地抽卡链接并同步")
                        }
                    }
                }

                // Capability 2: Cross-directory 3D Model Collector & Screenshot Backup
                item {
                    AutomationSectionCard(
                        icon = Icons.Default.FolderZip,
                        title = "2. 跨目录 3D 模型自动归集 & 截图备份",
                        subtitle = "直读浏览器 Download、QQ 接收目录、微信下载目录（Android/data 隔离区）中的 GLB/PMX/VRM/ZIP 模型包，自动复制到导入区并匹配绑定角色；亦可一键归档游戏截图。"
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "包含目录内全部 ZIP 压缩包（不限角色名关键词）",
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f)
                            )
                            Switch(checked = includeAllZips, onCheckedChange = { includeAllZips = it })
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = { vm.collect3DModelsViaShizuku(includeAllZips) },
                                enabled = shizukuStatus.isReady && !isBusy,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.FolderZip, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("自动归集 3D 模型")
                            }
                            OutlinedButton(
                                onClick = { vm.backupGenshinScreenshotsViaShizuku(selectedPkg) },
                                enabled = shizukuStatus.isReady && !isBusy,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.PhotoLibrary, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("备份原神截图")
                            }
                        }
                    }
                }

                // Capability 3: Turbo Launch & Restore Normal Mode
                item {
                    AutomationSectionCard(
                        icon = Icons.Default.RocketLaunch,
                        title = "3. 原神满血深渊模式一键启动 / 还原",
                        subtitle = "联动 Android Game Manager 性能模式、后台缓存释放、防息屏与优先勿扰，并自动记录原始系统息屏时长，退出游戏后一键无损还原。"
                    ) {
                        ToggleOptionRow("开启系统 Game Mode 性能模式 (Android 12+)", turboPerfMode) { turboPerfMode = it }
                        ToggleOptionRow("启动前释放闲置后台缓存 (am kill-all)", turboTrimBg) { turboTrimBg = it }
                        ToggleOptionRow("临时延长自动息屏至 30 分钟", turboExtendScreen) { turboExtendScreen = it }
                        ToggleOptionRow("同时开启优先勿扰（防弹窗打断深渊）", turboEnableDnd) { turboEnableDnd = it }
                        ToggleOptionRow("恢复日常时强制结束原神进程省电", restoreForceStop) { restoreForceStop = it }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = {
                                    vm.launchGenshinTurboViaShizuku(
                                        TurboLaunchOptions(
                                            packageName = selectedPkg,
                                            enablePerformanceMode = turboPerfMode,
                                            trimBackgroundApps = turboTrimBg,
                                            extendScreenTimeout = turboExtendScreen,
                                            enableDnd = turboEnableDnd
                                        )
                                    )
                                },
                                enabled = shizukuStatus.isReady && !isBusy,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.RocketLaunch, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(if (turboActive) "再次满血启动" else "满血启动原神")
                            }
                            OutlinedButton(
                                onClick = { vm.restoreNormalModeViaShizuku(selectedPkg, restoreForceStop) },
                                enabled = shizukuStatus.isReady && !isBusy,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.RestartAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("恢复日常模式")
                            }
                        }
                    }
                }

                // Capability 4: Update Keep-Alive & Story Auto-Tap Helper
                item {
                    AutomationSectionCard(
                        icon = Icons.Default.TouchApp,
                        title = "4. 大更新防杀保活 & 剧情自动推进助手",
                        subtitle = "下载大版本资源时自动加 Doze 白名单与充电常亮；长支线剧情时按真实屏幕分辨率自动周期轻点右下角推进对话（纯系统 input tap，随时可一键急停）。"
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(
                                    Icons.Default.BatteryChargingFull,
                                    contentDescription = null,
                                    tint = if (keepAliveActive) LuckyGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                                Column {
                                    Text("大版本更新保活模式", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        text = if (keepAliveActive) "已启用：Doze 白名单 + 充电常亮" else "未启用",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            OutlinedButton(
                                onClick = { vm.toggleUpdateKeepAliveViaShizuku(selectedPkg, !keepAliveActive) },
                                enabled = shizukuStatus.isReady && !isBusy
                            ) {
                                Text(if (keepAliveActive) "关闭保活" else "开启保活")
                            }
                        }

                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "剧情自动推进轮次：${tapCountFloat.roundToInt()} 次 · 间隔 ${String.format(Locale.US, "%.1f", tapIntervalFloat / 1000f)} 秒",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium
                        )
                        Slider(
                            value = tapCountFloat,
                            onValueChange = { tapCountFloat = it },
                            valueRange = 5f..120f,
                            steps = 22
                        )
                        Slider(
                            value = tapIntervalFloat,
                            onValueChange = { tapIntervalFloat = it },
                            valueRange = 500f..3000f,
                            steps = 9
                        )
                        ToggleOptionRow("每 3 次穿插轻点对话选项区（自动选第一项）", tapChoiceArea) { tapChoiceArea = it }

                        val prog = storyTapProgress
                        if (prog != null) {
                            LinearProgressIndicator(
                                progress = { (prog.first.toFloat() / prog.second.coerceAtLeast(1)).coerceIn(0f, 1f) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(4.dp))
                            )
                            Text(
                                text = "自动推进进行中：${prog.first} / ${prog.second}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = {
                                    vm.startStoryAutoTapViaShizuku(
                                        StoryTapConfig(
                                            tapCount = tapCountFloat.roundToInt(),
                                            intervalMs = tapIntervalFloat.roundToInt().toLong(),
                                            alsoTapChoiceArea = tapChoiceArea
                                        )
                                    )
                                },
                                enabled = shizukuStatus.isReady && storyTapProgress == null,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("开始剧情推进")
                            }
                            Button(
                                onClick = { vm.stopStoryAutoTapViaShizuku() },
                                enabled = storyTapProgress != null,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error
                                ),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("立即停止")
                            }
                        }
                    }
                }

                // Capability 5: Diagnostics & Safe Cache Cleanup
                item {
                    AutomationSectionCard(
                        icon = Icons.Default.Memory,
                        title = "5. 设备温控内存诊断 & 安全清理临时缓存",
                        subtitle = "实时采集电池温度、屏幕分辨率、原神内存占用（PSS）；仅清理 Android/data/.../cache 临时网页缓存，绝不触碰游戏资源包。"
                    ) {
                        diagnostics?.let { diag ->
                            DiagnosticsSummaryPanel(diag)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = { vm.collectDeviceDiagnosticsViaShizuku(selectedPkg) },
                                enabled = shizukuStatus.isReady && !isBusy,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.Memory, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("运行状态诊断")
                            }
                            OutlinedButton(
                                onClick = { vm.cleanSafeTempCacheViaShizuku(selectedPkg, includeMiyoushe = true) },
                                enabled = shizukuStatus.isReady && !isBusy,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.CleaningServices, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("安全清缓存")
                            }
                        }
                    }
                }

                // Capability 6: Rootless UHID Virtual Xbox Gamepad & Colab-Trained Jev Vision-Action Traversal Engine
                item {
                    AutomationSectionCard(
                        icon = Icons.Default.SportsEsports,
                        title = "6. 原生 Xbox 虚拟手柄（UHID）& Jev v5-RL 强化学习跑图",
                        subtitle = "Shizuku UID 2000 直连 /dev/uhid 注册 Xbox 手柄 (045e:02fd)，直启原神原生手柄模式；端侧 32 维视觉特征 + Colab T4 PPO/AWAC 强化学习 Jev v5-RL 11 模式决策网络 (<0.6ms · 含 Critic 价值头 V(s) 与真机经验回放落盘) 闭环控图。"
                    ) {
                        if (mapMeta.navAnchors > 0) {
                            Text(
                                text = "已预置提瓦特 v2 多层地图：${mapMeta.subMaps} 张图 · ${mapMeta.navAnchors} 锚点（${mapMeta.undergroundAnchors} 地下/水下）· ${mapMeta.layerPortals} 洞口通路 · ${mapMeta.traversalNodes} 机动机关 · ${mapMeta.featuredResourcePoints} 资源点",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = if (gamepadConnected) "虚拟手柄已接入 (/dev/uhid · Xbox 045e:02fd)" else "虚拟手柄未连接",
                                style = MaterialTheme.typography.labelMedium,
                                color = if (gamepadConnected) LuckyGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                                fontWeight = FontWeight.SemiBold
                            )
                            TextButton(
                                onClick = {
                                    if (gamepadConnected) {
                                        vm.disconnectVirtualGamepadViaShizuku()
                                    } else {
                                        vm.connectVirtualGamepadViaShizuku()
                                    }
                                },
                                enabled = shizukuStatus.isReady && !isBusy && jevReport == null
                            ) {
                                Text(if (gamepadConnected) "断开手柄" else "连接虚拟手柄")
                            }
                        }
                        jevReport?.let { rep ->
                            LinearProgressIndicator(
                                progress = { rep.step.toFloat() / rep.maxSteps.coerceAtLeast(1) },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text(
                                text = "Jev 闭环第 ${rep.step}/${rep.maxSteps} 步 · ${rep.decision.summary()} · 采帧${rep.captureMs}ms/提特征${rep.extractMs}ms",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = LuckyGreen
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = { vm.startJevAutonomousTraversal(selectedPkg, maxSteps = 25) },
                                enabled = shizukuStatus.isReady && !isBusy && jevReport == null,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("启动 Jev 跑图")
                            }
                            OutlinedButton(
                                onClick = { vm.stopJevAutonomousTraversal() },
                                enabled = jevReport != null,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("立即停止")
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = { vm.runGamepadTraversalDemoViaShizuku(selectedPkg) },
                                enabled = shizukuStatus.isReady && !isBusy && jevReport == null,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.SportsEsports, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("原生手柄演示")
                            }
                            OutlinedButton(
                                onClick = { vm.benchmarkShizukuScreenCap() },
                                enabled = shizukuStatus.isReady && !isBusy && jevReport == null,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.PhotoCamera, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("测试高速采帧")
                            }
                        }
                    }
                }

                // Capability 7: Full Point-to-Point Grid A* Navigation (Scripted Teleport + Guided Jev Arrival)
                if (navPresets.isNotEmpty()) {
                    item {
                        val startAnchor = navPresets.firstOrNull { it.id == selectedStartAnchorId } ?: navPresets.first()
                        val targetAnchor = navPresets.firstOrNull { it.id == selectedTargetAnchorId } ?: navPresets.last()
                        val resourceSpot = remember(targetAnchor.id) {
                            vm.resourceSpotForAnchor(targetAnchor)
                        }
                        val targetPos = if (offsetToWildSpot) {
                            resourceSpot.point
                        } else {
                            targetAnchor.point
                        }
                        val targetLabel = if (offsetToWildSpot) {
                            resourceSpot.label
                        } else {
                            targetAnchor.displayName
                        }
                        val lockedIds = if (simulateLockedNearest) setOf(targetAnchor.id) else emptySet()
                        val planPreview = remember(startAnchor.id, targetAnchor.id, simulateLockedNearest, offsetToWildSpot, placeMapPinFirst, noTeleportOverland) {
                            vm.previewNavigationPlan(startAnchor.point, targetPos, targetLabel, lockedIds, placeMapPinFirst, noTeleportOverland)
                        }

                        AutomationSectionCard(
                            icon = Icons.Default.Map,
                            title = "7. 提瓦特道路/水域/3D 多层 A* 定点跑图（小地图实时定位）",
                            subtitle = "内置 8 单位高精度官道/石桥/水域地形网格（725×625 · 石门/望舒客栈官道优先）+ ${mapMeta.navAnchors} 锚点 + 1-2ms 左上角小地图 NCC 零中断实时定位；Jev v5-RL 实时处理道路居中、开翼防摔、游泳/枫丹水下潜游、脱战与贴脸采集。"
                        ) {
                            Text("当前起点锚点：", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                navPresets.forEach { anchor ->
                                    FilterChip(
                                        selected = selectedStartAnchorId == anchor.id,
                                        onClick = { selectedStartAnchorId = anchor.id },
                                        label = { Text(anchor.displayName, style = MaterialTheme.typography.labelSmall) }
                                    )
                                }
                            }
                            Text("目标目的地：", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                navPresets.forEach { anchor ->
                                    FilterChip(
                                        selected = selectedTargetAnchorId == anchor.id,
                                        onClick = { selectedTargetAnchorId = anchor.id },
                                        label = { Text(anchor.displayName, style = MaterialTheme.typography.labelSmall) }
                                    )
                                }
                            }
                            ToggleOptionRow(
                                label = "目标设为锚点周边野外采集点（验证落地后 Jev 跑图）",
                                checked = offsetToWildSpot,
                                onCheckedChange = { offsetToWildSpot = it }
                            )
                            ToggleOptionRow(
                                label = "模拟目标最近锚点未解锁（验证 A* 回退次近已解锁锚点）",
                                checked = simulateLockedNearest,
                                onCheckedChange = { simulateLockedNearest = it }
                            )
                            ToggleOptionRow(
                                label = "大地图先对目标点放置自定义标记（Pin）",
                                checked = placeMapPinFirst,
                                onCheckedChange = { placeMapPinFirst = it }
                            )
                            ToggleOptionRow(
                                label = "全程徒步跨国挑战（禁传送 · 道路/水域A* + 小地图实时定位）",
                                checked = noTeleportOverland,
                                onCheckedChange = { noTeleportOverland = it }
                            )
                            Surface(
                                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = "A* 规划预览：${planPreview.summary()}",
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.padding(10.dp)
                                )
                            }
                            guidedNav?.let { prog ->
                                LinearProgressIndicator(
                                    progress = {
                                        if (prog.phase == "ARRIVED") 1f
                                        else (prog.step.toFloat() / prog.maxSteps.coerceAtLeast(1)).coerceIn(0.05f, 0.99f)
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Text(
                                    text = "[${prog.phase}] ${prog.detail}",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = LuckyGreen
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Button(
                                    onClick = {
                                        vm.startPointToPointNavigation(
                                            packageName = selectedPkg,
                                            startPos = startAnchor.point,
                                            targetPos = targetPos,
                                            targetLabel = targetLabel,
                                            lockedAnchorIds = lockedIds,
                                            placeMapPinFirst = placeMapPinFirst,
                                            noTeleportOverland = noTeleportOverland,
                                            relocalizeIntervalSteps = if (noTeleportOverland) 120 else 0,
                                            maxRunSteps = if (noTeleportOverland) 2400 else 75
                                        )
                                    },
                                    enabled = shizukuStatus.isReady && !isBusy && guidedNav == null && jevReport == null,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("开始定点跑图")
                                }
                                OutlinedButton(
                                    onClick = { vm.stopPointToPointNavigation() },
                                    enabled = guidedNav != null,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("停止导航")
                                }
                            }
                        }
                    }
                }

                // Execution Logs Terminal
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                        )
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(Icons.Default.Terminal, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Text(
                                        text = "自动化执行日志 (${logs.size})",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                                if (logs.isNotEmpty()) {
                                    TextButton(onClick = { vm.clearShizukuLogs() }) {
                                        Icon(Icons.Default.DeleteSweep, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("清空")
                                    }
                                }
                            }
                            if (logs.isEmpty()) {
                                Text(
                                    text = "尚无执行记录。所有 Shizuku 操作均会透明记录于此。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }

                items(logs.take(15), key = { it.id }) { entry ->
                    LogEntryRow(entry)
                }
            }
        }
    }

    if (showAgentLabDialog) {
        AgentLabDialog(
            policyProvider = {
                vm.container.shizukuRepository.getOrLoadJevPolicyPublic()
                    ?: error("无法加载内置 Jev V8.0-RL 决策模型")
            },
            navPlannerProvider = { vm.container.shizukuRepository.getOrLoadNavigationPlanner() },
            onDismiss = { showAgentLabDialog = false }
        )
    }
}

@Composable
private fun ShizukuStatusCard(
    status: ShizukuStatus,
    onRefresh: () -> Unit,
    onRequestPermission: () -> Unit,
    onOpenShizuku: () -> Unit
) {
    val badgeColor = when (status.availability) {
        ShizukuAvailability.READY_ADB, ShizukuAvailability.READY_ROOT -> LuckyGreen
        ShizukuAvailability.UNAUTHORIZED -> CelestialGold
        else -> UnluckyRed
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(Icons.Default.Security, contentDescription = null, tint = badgeColor)
                    Column {
                        Text("Shizuku 运行状态", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        Text(status.badgeLabel, style = MaterialTheme.typography.labelMedium, color = badgeColor, fontWeight = FontWeight.SemiBold)
                    }
                }
                IconButton(onClick = onRefresh) {
                    Icon(Icons.Default.Refresh, contentDescription = "刷新状态")
                }
            }
            Text(
                text = status.detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (!status.isReady) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (status.availability == ShizukuAvailability.UNAUTHORIZED) {
                        Button(onClick = onRequestPermission, modifier = Modifier.weight(1f)) {
                            Text("立即申请 Shizuku 授权")
                        }
                    } else {
                        OutlinedButton(onClick = onOpenShizuku, modifier = Modifier.weight(1f)) {
                            Text("打开 Shizuku App")
                        }
                        OutlinedButton(onClick = onRefresh, modifier = Modifier.weight(1f)) {
                            Text("重新检测")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TargetClientPickerCard(
    clients: List<GenshinClientInfo>,
    selectedPkg: String,
    canScan: Boolean,
    onSelect: (String) -> Unit,
    onScan: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("目标原神客户端", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                TextButton(onClick = onScan, enabled = canScan) {
                    Text("自动检测已安装")
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                clients.forEach { client ->
                    val label = buildString {
                        append(client.displayName)
                        if (client.installed) {
                            append(" ✓")
                            if (client.versionName.isNotBlank()) append(" ${client.versionName}")
                        }
                    }
                    FilterChip(
                        selected = selectedPkg == client.packageName,
                        onClick = { onSelect(client.packageName) },
                        label = { Text(label) }
                    )
                }
            }
        }
    }
}

@Composable
private fun AutomationSectionCard(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    content: @Composable () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            content()
        }
    }
}

@Composable
private fun ToggleOptionRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun DiagnosticsSummaryPanel(diag: DeviceDiagnostics) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f),
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val chargeText = if (diag.isCharging) "充电中" else "放电中"
            val tempText = if (diag.batteryTempC >= 0f) String.format(Locale.US, "%.1f°C", diag.batteryTempC) else "未知"
            Text(
                text = "电池：${diag.batteryLevel}% ($chargeText) · 温度 $tempText",
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = "屏幕：${diag.screenWidth}x${diag.screenHeight} · 原神内存占用：${if (diag.genshinRunningMemMb > 0) "${diag.genshinRunningMemMb} MB" else "未运行"}",
                style = MaterialTheme.typography.bodySmall
            )
            if (diag.foregroundPackage.isNotBlank()) {
                Text(
                    text = "当前前台包名：${diag.foregroundPackage}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun LogEntryRow(entry: AutomationLogEntry) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "${if (entry.success) "✓" else "✕"} ${entry.action}",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = if (entry.success) LuckyGreen else UnluckyRed
                )
                Text(
                    text = entry.timeText,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text(
                text = entry.detail,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
