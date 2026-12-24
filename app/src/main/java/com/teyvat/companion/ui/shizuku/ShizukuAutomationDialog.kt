package com.teyvat.companion.ui.shizuku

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
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.RocketLaunch
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.TouchApp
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
    val diagnostics by vm.deviceDiagnostics.collectAsState()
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
