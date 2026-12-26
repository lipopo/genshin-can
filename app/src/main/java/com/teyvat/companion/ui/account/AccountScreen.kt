package com.teyvat.companion.ui.account

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.teyvat.companion.core.crypto.SaltConfig
import com.teyvat.companion.core.shizuku.ShizukuAvailability
import com.teyvat.companion.core.storage.MetadataStore
import com.teyvat.companion.data.api.DailyNoteData
import com.teyvat.companion.data.db.AccountEntity
import com.teyvat.companion.domain.QrBitmapGenerator
import com.teyvat.companion.ui.MainViewModel
import com.teyvat.companion.ui.QrLoginUiState
import androidx.compose.material.icons.filled.Science
import com.teyvat.companion.ui.agent.AgentLabDialog
import com.teyvat.companion.ui.shizuku.ShizukuAutomationDialog
import com.teyvat.companion.ui.theme.CelestialGold
import com.teyvat.companion.ui.theme.LuckyGreen

@Composable
fun AccountScreen(vm: MainViewModel) {
    val accounts by vm.accounts.collectAsState()
    val activeAccount by vm.activeAccount.collectAsState()
    val dailyNote by vm.dailyNote.collectAsState()
    val qrState by vm.qrState.collectAsState()
    val saltConfig by vm.saltConfig.collectAsState()
    val shizukuStatus by vm.shizukuStatus.collectAsState()
    val isBusy by vm.isBusy.collectAsState()

    var showQrDialog by remember { mutableStateOf(false) }
    var showWebLogin by remember { mutableStateOf(false) }
    var showUidDialog by remember { mutableStateOf(false) }
    var showSaltDialog by remember { mutableStateOf(false) }
    var showShizukuDialog by remember { mutableStateOf(false) }
    var showAgentLabDialog by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 84.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text(
                text = "账号与工具",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold
            )
            val encLabel = if (vm.container.tokenVault.isUsingEncryption) "Keystore 硬件加密存储" else "私有沙盒存储"
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Icon(Icons.Default.Shield, contentDescription = null, tint = LuckyGreen, modifier = Modifier.size(14.dp))
                Text(
                    text = "纯本地直连 · 无第三方服务器 · $encLabel",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // Real-time Resin Card + One-Tap Sync All
        if (activeAccount != null) {
            item {
                Button(
                    onClick = { vm.syncAll() },
                    enabled = !isBusy,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Default.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("一键全部同步（树脂 · 角色圣遗物 · 深渊 · 抽卡）")
                }
            }
            item {
                DailyNoteCard(
                    note = dailyNote,
                    isBusy = isBusy,
                    onRefresh = { vm.refreshDailyNote() }
                )
            }
        }

        // 3 Binding Methods
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("绑定 / 添加账号", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Button(
                        onClick = {
                            showQrDialog = true
                            vm.startQrLogin()
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.QrCode2, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("米游社扫码登录 (推荐 · 支持一键抽卡)")
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = { showWebLogin = true },
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.Language, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("网页登录")
                        }
                        OutlinedButton(
                            onClick = { showUidDialog = true },
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("仅添 UID")
                        }
                    }
                }
            }
        }

        // Saved Accounts List
        item {
            Text(
                text = "已保存账号 (${accounts.size})",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
        }

        if (accounts.isEmpty()) {
            item {
                Text(
                    text = "暂未添加账号，点击上方按钮开始。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            items(accounts, key = { it.uid }) { acct ->
                AccountRow(
                    account = acct,
                    onSelect = { vm.switchAccount(acct.uid) },
                    onDelete = { vm.removeAccount(acct.uid) }
                )
            }
        }

        // Shizuku Automation Hub Entry Card
        item {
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
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                Icons.Default.Bolt,
                                contentDescription = null,
                                tint = if (shizukuStatus.isReady) LuckyGreen else CelestialGold,
                                modifier = Modifier.size(20.dp)
                            )
                            Text("Shizuku 自动化中枢", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        }
                        Surface(
                            color = if (shizukuStatus.isReady) {
                                LuckyGreen.copy(alpha = 0.16f)
                            } else {
                                MaterialTheme.colorScheme.secondaryContainer
                            },
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(
                                text = shizukuStatus.badgeLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (shizukuStatus.isReady) LuckyGreen else MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                    Text(
                        text = "免 Root 解锁 5 项系统级自动化：原神本地抽卡链接提取、跨目录（QQ/微信/下载）3D 模型自动归集、满血性能启动/还原、更新防杀保活与剧情自动推进、温控诊断与安全清缓存。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { showShizukuDialog = true },
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.Bolt, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("打开自动化中枢")
                        }
                        OutlinedButton(
                            onClick = { showAgentLabDialog = true },
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.Science, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("决策实验室")
                        }
                        if (shizukuStatus.availability == ShizukuAvailability.UNAUTHORIZED) {
                            OutlinedButton(
                                onClick = { vm.requestShizukuPermission() }
                            ) {
                                Text("申请授权")
                            }
                        }
                    }
                }
            }
        }

        // Advanced settings
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("高级配置 & 资源", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Text(
                        text = "当前模拟米游社版本：${saltConfig.appVersion}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { showSaltDialog = true },
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.Settings, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("DS 盐值设置")
                        }
                        OutlinedButton(
                            onClick = { vm.refreshMetadata() },
                            enabled = !isBusy,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("更新角色字典")
                        }
                    }
                }
            }
        }
    }

    if (showShizukuDialog) {
        ShizukuAutomationDialog(
            vm = vm,
            onDismiss = { showShizukuDialog = false }
        )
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

    if (showQrDialog) {
        QrLoginDialog(
            state = qrState,
            shizukuReady = shizukuStatus.isReady,
            onRetry = { vm.startQrLogin() },
            onDismiss = {
                vm.cancelQrLogin()
                showQrDialog = false
            },
            onShizukuAssistLaunch = { filename -> vm.assistQrLaunchViaShizuku(filename) },
            onNotify = { vm.notify(it) }
        )
    }

    if (showWebLogin) {
        WebLoginDialog(
            onDismiss = { showWebLogin = false },
            onCookiesCaptured = { cookie ->
                showWebLogin = false
                vm.importWebCookies(cookie)
            }
        )
    }

    if (showUidDialog) {
        AddUidDialog(
            onDismiss = { showUidDialog = false },
            onAdd = { uid ->
                showUidDialog = false
                vm.addUidOnly(uid)
            }
        )
    }

    if (showSaltDialog) {
        SaltSettingsDialog(
            initial = saltConfig,
            onDismiss = { showSaltDialog = false },
            onSave = {
                showSaltDialog = false
                vm.saveSaltConfig(it)
            }
        )
    }
}

@Composable
private fun DailyNoteCard(
    note: DailyNoteData?,
    isBusy: Boolean,
    onRefresh: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("实时便笺 / 树脂", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                OutlinedButton(onClick = onRefresh, enabled = !isBusy) {
                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("刷新")
                }
            }
            if (note == null) {
                Text(
                    text = "点击「刷新」查询原粹树脂、每日委托、周本减半与洞天宝钱。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                val maxR = note.maxResin.coerceAtLeast(1)
                Text(
                    text = "原粹树脂：${note.currentResin} / ${note.maxResin}  (${formatRecovery(note.resinRecoveryTime)})",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold
                )
                LinearProgressIndicator(
                    progress = { (note.currentResin.toFloat() / maxR).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(7.dp).clip(RoundedCornerShape(4.dp))
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        "委托 ${note.finishedTaskNum}/${note.totalTaskNum}" +
                            if (note.isExtraTaskRewardReceived) "(已领)" else "",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text("周本减半 ${note.remainResinDiscountNum}/${note.resinDiscountNumLimit}", style = MaterialTheme.typography.bodySmall)
                    Text("派遣 ${note.currentExpeditionNum}/${note.maxExpeditionNum}", style = MaterialTheme.typography.bodySmall)
                }
                Text(
                    text = "洞天宝钱：${note.currentHomeCoin} / ${note.maxHomeCoin}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun AccountRow(
    account: AccountEntity,
    onSelect: () -> Unit,
    onDelete: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect),
        colors = CardDefaults.cardColors(
            containerColor = if (account.isActive) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
            else MaterialTheme.colorScheme.surface
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (account.isActive) {
                Icon(Icons.Default.CheckCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(10.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(account.nickname.ifBlank { "UID ${account.uid}" }, fontWeight = FontWeight.Bold)
                    val modeLabel = when (account.authMode) {
                        "STOKEN" -> "SToken"
                        "COOKIE" -> "Cookie"
                        "URL_OS" -> "国际服URL"
                        else -> "仅UID"
                    }
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = RoundedCornerShape(6.dp)
                    ) {
                        Text(
                            text = modeLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                        )
                    }
                }
                Text(
                    text = "UID ${account.uid} · ${MetadataStore.regionDisplayName(account.region)}" +
                        if (account.level > 0) " · AR${account.level}" else "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            IconButton(onClick = onDelete) {
                Icon(Icons.Default.Delete, contentDescription = "移除账号", tint = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun QrLoginDialog(
    state: QrLoginUiState,
    shizukuReady: Boolean,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
    onShizukuAssistLaunch: (String) -> Unit,
    onNotify: (String) -> Unit
) {
    val context = LocalContext.current
    var qrBitmap by remember { mutableStateOf<Bitmap?>(null) }

    LaunchedEffect(state) {
        if (state is QrLoginUiState.Waiting) {
            qrBitmap = runCatching { QrBitmapGenerator.generate(state.url, 560) }.getOrNull()
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("米游社扫码登录") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                when (state) {
                    is QrLoginUiState.Idle, is QrLoginUiState.Loading -> {
                        CircularProgressIndicator()
                        Text("正在生成登录二维码...")
                    }
                    is QrLoginUiState.Waiting -> {
                        qrBitmap?.let { bmp ->
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = "登录二维码",
                                modifier = Modifier
                                    .size(210.dp)
                                    .clip(RoundedCornerShape(8.dp))
                            )
                            Button(
                                onClick = {
                                    QrBitmapGenerator.saveQrToGallery(context, bmp)
                                        .onSuccess { filename ->
                                            if (shizukuReady) {
                                                onShizukuAssistLaunch(filename)
                                            } else {
                                                val launched = QrBitmapGenerator.launchMiyousheApp(context)
                                                onNotify(
                                                    if (launched) "二维码已存入相册，请在米游社扫一扫中选择识别"
                                                    else "二维码已存入相册，请手动打开米游社扫一扫识别"
                                                )
                                            }
                                        }
                                        .onFailure { onNotify("保存失败：${it.message}") }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(if (shizukuReady) "保存二维码并由 Shizuku 极速拉起米游社" else "保存二维码并打开米游社")
                            }
                        }
                        Text(
                            text = state.statusText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    is QrLoginUiState.Success -> {
                        Icon(Icons.Default.CheckCircle, contentDescription = null, tint = LuckyGreen, modifier = Modifier.size(44.dp))
                        Text(state.message, style = MaterialTheme.typography.bodyMedium)
                    }
                    is QrLoginUiState.Error -> {
                        Text(state.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                        OutlinedButton(onClick = onRetry) { Text("重新生成二维码") }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(if (state is QrLoginUiState.Success) "完成" else "关闭")
            }
        }
    )
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun WebLoginDialog(
    onDismiss: () -> Unit,
    onCookiesCaptured: (String) -> Unit
) {
    var capturedHint by remember { mutableStateOf("请在下方登录米游社账号，完成后点击「提取 Cookie」") }
    var currentCookie by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("内置网页登录米游社") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(capturedHint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                AndroidView(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(380.dp)
                        .clip(RoundedCornerShape(8.dp)),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            CookieManager.getInstance().setAcceptCookie(true)
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(
                                    view: WebView?,
                                    request: WebResourceRequest?
                                ): Boolean = false

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    val c = listOf(
                                        "https://m.miyoushe.com",
                                        "https://api-takumi.mihoyo.com",
                                        "https://user.mihoyo.com"
                                    ).mapNotNull { CookieManager.getInstance().getCookie(it) }
                                        .joinToString("; ")
                                    currentCookie = c
                                    if (c.contains("ltoken") || c.contains("cookie_token")) {
                                        capturedHint = "已检测到登录状态！点击下方「提取 Cookie」即可完成绑定。"
                                    }
                                }
                            }
                            loadUrl("https://m.miyoushe.com/ys/")
                        }
                    }
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onCookiesCaptured(currentCookie) },
                enabled = currentCookie.isNotBlank()
            ) {
                Text("提取 Cookie")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun CaptchaWebViewDialog(
    cookieHeader: String,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("完成人机验证 (1034)") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "米游社战绩接口触发了风控验证，请在下方官方页面完成滑块验证后关闭窗口，再重试刷新。",
                    style = MaterialTheme.typography.bodySmall
                )
                AndroidView(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(360.dp)
                        .clip(RoundedCornerShape(8.dp)),
                    factory = { ctx ->
                        val cm = CookieManager.getInstance()
                        cm.setAcceptCookie(true)
                        if (cookieHeader.isNotBlank()) {
                            val domains = listOf(
                                "https://webstatic.mihoyo.com",
                                "https://api-takumi-record.mihoyo.com",
                                "https://m.miyoushe.com"
                            )
                            cookieHeader.split(";")
                                .map { it.trim() }
                                .filter { it.contains("=") }
                                .forEach { kv ->
                                    domains.forEach { d -> cm.setCookie(d, "$kv; Path=/") }
                                }
                            cm.flush()
                        }
                        WebView(ctx).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            cm.setAcceptThirdPartyCookies(this, true)
                            webViewClient = WebViewClient()
                            loadUrl("https://webstatic.mihoyo.com/app/community-game-records/index.html")
                        }
                    }
                )
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) { Text("我已完成验证") }
        }
    )
}

@Composable
private fun AddUidDialog(onDismiss: () -> Unit, onAdd: (String) -> Unit) {
    var uid by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("添加 UID（仅展柜模式）") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("免登录即可通过 Enka.Network 查询游戏内角色展柜的武器与圣遗物细粒度面板。", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    value = uid,
                    onValueChange = { uid = it.filter { ch -> ch.isDigit() } },
                    label = { Text("原神 UID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(onClick = { onAdd(uid) }, enabled = uid.length in 9..10) {
                Text("添加")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

@Composable
private fun SaltSettingsDialog(
    initial: SaltConfig,
    onDismiss: () -> Unit,
    onSave: (SaltConfig) -> Unit
) {
    var appVersion by remember { mutableStateOf(initial.appVersion) }
    var saltK2 by remember { mutableStateOf(initial.saltK2) }
    var saltLK2 by remember { mutableStateOf(initial.saltLK2) }
    var salt4X by remember { mutableStateOf(initial.salt4X) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("米游社版本与 DS 盐值") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    "若未来米游社升级导致 genAuthKey 或战绩报错，可在此热更新版本号与对应盐值，无需重新打包 APK。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(value = appVersion, onValueChange = { appVersion = it }, label = { Text("x-rpc-app_version") }, singleLine = true)
                OutlinedTextField(value = saltLK2, onValueChange = { saltLK2 = it }, label = { Text("LK2 Salt (DS1 / genAuthKey)") }, singleLine = true)
                OutlinedTextField(value = saltK2, onValueChange = { saltK2 = it }, label = { Text("K2 Salt (DS1)") }, singleLine = true)
                OutlinedTextField(value = salt4X, onValueChange = { salt4X = it }, label = { Text("4X Salt (DS2 / 战绩)") }, singleLine = true)
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onSave(
                        initial.copy(
                            appVersion = appVersion.trim(),
                            saltK2 = saltK2.trim(),
                            saltLK2 = saltLK2.trim(),
                            salt4X = salt4X.trim()
                        )
                    )
                }
            ) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

private fun formatRecovery(secondsStr: String): String {
    val sec = secondsStr.toLongOrNull() ?: return "已回满"
    if (sec <= 0L) return "已回满"
    val hours = sec / 3600
    val minutes = (sec % 3600) / 60
    return if (hours > 0) "约 ${hours}小时${minutes}分后回满" else "约 ${minutes}分钟后回满"
}
