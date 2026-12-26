package com.teyvat.companion.ui.model3d

import android.annotation.SuppressLint
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.util.Log
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.AccessibilityNew
import androidx.compose.material.icons.filled.Autorenew
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.material.icons.filled.WbSunny
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import com.teyvat.companion.data.db.CharacterEntity
import com.teyvat.companion.data.repository.BoundModel3D
import com.teyvat.companion.data.repository.CharacterVoiceLine
import com.teyvat.companion.data.repository.Model3DRepository
import com.teyvat.companion.ui.MainViewModel
import com.teyvat.companion.ui.theme.elementColor
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.FileInputStream
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale

private const val TAG_3D = "Teyvat3D"
private const val VIRTUAL_HOST = "appassets.androidplatform.net"

@Serializable
private data class ViewerLoadConfig(
    val mode: String, // "glb", "pmx", "hologram"
    val url: String = "",
    val elementColorHex: String = "#4CC2F1",
    val avatarName: String = "",
    val elementLabel: String = "",
    val iconUrl: String = ""
)

@Serializable
private data class ViewerLoadedStats(
    val format: String = "",
    val vertices: Int = 0,
    val triangles: Int = 0,
    val materials: Int = 0,
    val bones: Int = 0,
    val dynamicChains: Int = 0,
    val dynamicBones: Int = 0,
    val animations: List<String> = emptyList()
)

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun Model3DViewerDialog(
    initialCharacter: CharacterEntity,
    squadCharacters: List<CharacterEntity> = emptyList(),
    vm: MainViewModel,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val boundModels by vm.boundModels3D.collectAsState()
    val json = vm.container.json
    val repo = vm.container.model3DRepository
    val voiceRepo = vm.container.voiceRepository

    var activeChar by remember(initialCharacter.avatarId) { mutableStateOf(initialCharacter) }
    val activeBound = boundModels[activeChar.avatarId]

    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var viewerReady by remember { mutableStateOf(false) }
    var loadedStats by remember { mutableStateOf<ViewerLoadedStats?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }

    var autoRotate by remember { mutableStateOf(true) }
    var wireframe by remember { mutableStateOf(false) }
    var showSkeleton by remember { mutableStateOf(false) }
    var lightingPreset by remember { mutableStateOf("teyvat") }
    var animPlaying by remember { mutableStateOf(true) }
    var activeAnimIdx by remember { mutableIntStateOf(0) }

    var showUrlDialog by remember { mutableStateOf(false) }
    var showGuideDialog by remember { mutableStateOf(false) }
    var showManageDialog by remember { mutableStateOf(false) }
    var showVoiceListDialog by remember { mutableStateOf(false) }

    // Voice playback state
    var voiceLines by remember(activeChar.avatarId) { mutableStateOf<List<CharacterVoiceLine>>(emptyList()) }
    var voiceCursor by remember(activeChar.avatarId) { mutableIntStateOf(0) }
    var voiceLoading by remember { mutableStateOf(false) }
    var voiceError by remember { mutableStateOf<String?>(null) }
    var playingVoice by remember { mutableStateOf<CharacterVoiceLine?>(null) }
    var mediaPlayerRef by remember { mutableStateOf<MediaPlayer?>(null) }

    fun stopVoicePlayback() {
        runCatching {
            mediaPlayerRef?.stop()
            mediaPlayerRef?.release()
        }
        mediaPlayerRef = null
        playingVoice = null
        voiceLoading = false
        webViewRef?.evaluateJavascript("window.TeyvatViewer && window.TeyvatViewer.setSpeaking(false);", null)
    }

    fun playVoiceLine(line: CharacterVoiceLine) {
        stopVoicePlayback()
        voiceError = null
        voiceLoading = true
        playingVoice = line
        scope.launch {
            val fileRes = voiceRepo.ensureAudioFile(activeChar.avatarId, line)
            fileRes.onFailure { e ->
                voiceLoading = false
                playingVoice = null
                voiceError = e.message ?: "语音加载失败"
                webViewRef?.evaluateJavascript("window.TeyvatViewer && window.TeyvatViewer.setSpeaking(false);", null)
            }.onSuccess { audioFile ->
                voiceLoading = false
                runCatching {
                    val mp = MediaPlayer().apply {
                        setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        setDataSource(audioFile.absolutePath)
                        setOnCompletionListener {
                            stopVoicePlayback()
                        }
                        setOnErrorListener { _, _, _ ->
                            voiceError = "语音播放失败"
                            stopVoicePlayback()
                            true
                        }
                        prepare()
                        start()
                    }
                    mediaPlayerRef = mp
                    webViewRef?.evaluateJavascript("window.TeyvatViewer && window.TeyvatViewer.setSpeaking(true);", null)
                }.onFailure { e ->
                    voiceError = "语音解码失败：${e.message}"
                    stopVoicePlayback()
                }
            }
        }
    }

    fun triggerQuickVoice() {
        if (playingVoice != null || voiceLoading) {
            stopVoicePlayback()
            return
        }
        voiceError = null
        if (voiceLines.isNotEmpty()) {
            val line = voiceLines[voiceCursor % voiceLines.size]
            voiceCursor = (voiceCursor + 1) % voiceLines.size
            playVoiceLine(line)
            return
        }
        voiceLoading = true
        scope.launch {
            voiceRepo.getVoiceLines(activeChar.avatarId, activeChar.name)
                .onFailure { e ->
                    voiceLoading = false
                    voiceError = e.message ?: "获取语音目录失败"
                }
                .onSuccess { lines ->
                    voiceLines = lines
                    if (lines.isNotEmpty()) {
                        voiceCursor = 1 % lines.size
                        playVoiceLine(lines.first())
                    } else {
                        voiceLoading = false
                        voiceError = "暂无可用语音"
                    }
                }
        }
    }

    fun openVoiceCatalog() {
        showVoiceListDialog = true
        if (voiceLines.isEmpty() && !voiceLoading) {
            voiceLoading = true
            voiceError = null
            scope.launch {
                voiceRepo.getVoiceLines(activeChar.avatarId, activeChar.name)
                    .onFailure { e ->
                        voiceLoading = false
                        voiceError = e.message ?: "获取语音目录失败"
                    }
                    .onSuccess { lines ->
                        voiceLoading = false
                        voiceLines = lines
                    }
            }
        }
    }

    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            vm.importModel3DFromUri(activeChar.avatarId, activeChar.name, context.contentResolver, uri)
        }
    }

    fun pushModelToWebView(wv: WebView, ch: CharacterEntity, bound: BoundModel3D?) {
        val colorInt = elementColor(ch.element).toArgb()
        val hex = String.format(Locale.US, "#%06X", 0xFFFFFF and colorInt)
        val cfg = when {
            bound == null -> ViewerLoadConfig(
                mode = "hologram",
                elementColorHex = hex,
                avatarName = ch.name,
                elementLabel = ch.element,
                iconUrl = ch.iconUrl
            )
            bound.format == "builtin_demo" -> ViewerLoadConfig(
                mode = "glb",
                url = "https://$VIRTUAL_HOST/assets/${encodePathSegments(bound.entryRelPath)}",
                elementColorHex = hex,
                avatarName = ch.name,
                elementLabel = ch.element
            )
            bound.format == "pmx" -> ViewerLoadConfig(
                mode = "pmx",
                url = "https://$VIRTUAL_HOST/models/${encodePathSegments(bound.entryRelPath)}",
                elementColorHex = hex,
                avatarName = ch.name,
                elementLabel = ch.element
            )
            else -> ViewerLoadConfig(
                mode = "glb",
                url = "https://$VIRTUAL_HOST/models/${encodePathSegments(bound.entryRelPath)}",
                elementColorHex = hex,
                avatarName = ch.name,
                elementLabel = ch.element
            )
        }
        loadError = null
        activeAnimIdx = 0
        val payload = json.encodeToString(cfg)
        val jsLiteral = json.encodeToString(payload)
        wv.evaluateJavascript("window.TeyvatViewer && window.TeyvatViewer.loadModel($jsLiteral);", null)
    }

    LaunchedEffect(viewerReady, activeChar.avatarId, activeBound?.updatedAtMs, activeBound?.entryRelPath) {
        val wv = webViewRef
        if (viewerReady && wv != null) {
            pushModelToWebView(wv, activeChar, activeBound)
        }
    }

    LaunchedEffect(activeChar.avatarId) {
        stopVoicePlayback()
        voiceError = null
    }

    DisposableEffect(Unit) {
        onDispose {
            stopVoicePlayback()
            webViewRef?.destroy()
            webViewRef = null
        }
    }

    val screenHeightDp = LocalConfiguration.current.screenHeightDp.dp
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val safeDialogHeight = (screenHeightDp - statusBarTop - navBarBottom).coerceAtLeast(480.dp)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = true
        )
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .height(safeDialogHeight),
            color = Color(0xFF0D111A)
        ) {
            Column(
                modifier = Modifier.fillMaxSize()
            ) {
                // Top Header (compact, single-row)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF141A28))
                        .padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Default.ViewInAr,
                        contentDescription = null,
                        tint = elementColor(activeChar.element),
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${activeChar.name} · 3D 舞台",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val subtitle = buildString {
                            val s = loadedStats
                            if (s != null && s.triangles > 0) {
                                append("${formatCount(s.triangles)}面")
                                if (s.bones > 0) append(" · ${s.bones}骨")
                                if (s.dynamicBones > 0) append(" · ${s.dynamicBones}动骨")
                            } else {
                                append(activeBound?.let { "${it.sourceLabel} (${it.format.uppercase()})" } ?: "全息 3D 立牌预览")
                            }
                        }
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFFB0BCD4),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(onClick = { openVoiceCatalog() }) {
                        Icon(
                            Icons.Default.RecordVoiceOver,
                            contentDescription = "角色语音列表",
                            tint = if (playingVoice != null) Color(0xFF60A5FA) else Color(0xFFE2E8F0)
                        )
                    }
                    IconButton(onClick = { showManageDialog = true }) {
                        Icon(Icons.Default.FolderOpen, contentDescription = "更换或管理模型", tint = Color(0xFFE2E8F0))
                    }
                    IconButton(onClick = { showGuideDialog = true }) {
                        Icon(Icons.AutoMirrored.Filled.HelpOutline, contentDescription = "获取模型指南", tint = Color(0xFF8CC8FF))
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = "关闭", tint = Color.White)
                    }
                }

                // Optional Squad Switcher Strip (when opened from Wargame Simulator)
                if (squadCharacters.size > 1) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xFF101522))
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        squadCharacters.forEach { member ->
                            val selected = member.avatarId == activeChar.avatarId
                            val hasModel = boundModels.containsKey(member.avatarId)
                            FilterChip(
                                selected = selected,
                                onClick = { activeChar = member },
                                label = {
                                    Text(if (hasModel) "${member.name} [3D]" else member.name)
                                }
                            )
                        }
                    }
                }

                // 3D WebView Canvas
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                ) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            WebView(ctx).apply {
                                layoutParams = ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                )
                                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.allowFileAccess = false
                                settings.allowContentAccess = false

                                addJavascriptInterface(object {
                                    @JavascriptInterface
                                    fun onViewerReady() {
                                        post { viewerReady = true }
                                    }

                                    @JavascriptInterface
                                    fun onModelLoaded(statsJson: String) {
                                        post {
                                            loadedStats = runCatching {
                                                json.decodeFromString<ViewerLoadedStats>(statsJson)
                                            }.getOrNull()
                                            loadError = null
                                        }
                                    }

                                    @JavascriptInterface
                                    fun onModelError(message: String) {
                                        Log.e(TAG_3D, "WebView 3D load error: $message")
                                        post { loadError = message }
                                    }
                                }, "AndroidBridge")

                                webChromeClient = object : WebChromeClient() {
                                    override fun onConsoleMessage(cm: ConsoleMessage): Boolean {
                                        Log.d(TAG_3D, "[JS:${cm.messageLevel()}] ${cm.message()}")
                                        return true
                                    }
                                }

                                webViewClient = object : WebViewClient() {
                                    override fun shouldInterceptRequest(
                                        view: WebView,
                                        request: WebResourceRequest
                                    ): WebResourceResponse? {
                                        val reqUri = request.url ?: return null
                                        if (reqUri.host != VIRTUAL_HOST) return null
                                        val path = reqUri.encodedPath ?: return null
                                        return serveVirtualAsset(ctx, repo, path)
                                    }
                                }

                                loadUrl("https://$VIRTUAL_HOST/assets/viewer3d/index.html")
                                webViewRef = this
                            }
                        }
                    )

                    if (loadError != null) {
                        Card(
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(12.dp),
                            colors = CardDefaults.cardColors(containerColor = Color(0xCC5F1D1D))
                        ) {
                            Text(
                                text = loadError ?: "",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color.White,
                                modifier = Modifier.padding(10.dp)
                            )
                        }
                    }

                    // Translucent Genshin-style Voice Subtitle Card
                    if (playingVoice != null || voiceLoading || voiceError != null) {
                        Card(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            shape = RoundedCornerShape(14.dp),
                            colors = CardDefaults.cardColors(containerColor = Color(0xD9101726))
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Filled.VolumeUp,
                                    contentDescription = null,
                                    tint = elementColor(activeChar.element),
                                    modifier = Modifier.size(18.dp)
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = when {
                                            voiceError != null -> "语音提示"
                                            voiceLoading && playingVoice == null -> "正在获取 ${activeChar.name} 语音目录..."
                                            voiceLoading -> "${playingVoice?.title ?: "语音"}（缓冲中...）"
                                            else -> "${activeChar.name} · ${playingVoice?.title.orEmpty()}"
                                        },
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = elementColor(activeChar.element),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val subText = voiceError ?: playingVoice?.text.orEmpty()
                                    if (subText.isNotBlank()) {
                                        Text(
                                            text = subText,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = Color(0xFFE8EEF8),
                                            maxLines = 3,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = {
                                        voiceError = null
                                        stopVoicePlayback()
                                    },
                                    modifier = Modifier.size(30.dp)
                                ) {
                                    Icon(
                                        Icons.Default.Stop,
                                        contentDescription = "停止语音",
                                        tint = Color(0xFFCBD5E1),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                // Bottom Control Dock (compact animation row + 4 equal-width main controls)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF141A28))
                        .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val animations = loadedStats?.animations.orEmpty()
                    if (animations.isNotEmpty()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val shortLabels = listOf("待机", "挥手", "战姿", "展示")
                            val showCount = minOf(animations.size, 4)
                            for (idx in 0 until showCount) {
                                val label = if ((loadedStats?.bones ?: 0) > 0 && idx < shortLabels.size) {
                                    shortLabels[idx]
                                } else {
                                    animations[idx].take(4)
                                }
                                CompactPosePill(
                                    label = label,
                                    selected = activeAnimIdx == idx && animPlaying,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        activeAnimIdx = idx
                                        animPlaying = true
                                        webViewRef?.evaluateJavascript(
                                            "window.TeyvatViewer && window.TeyvatViewer.playAnimation($idx);",
                                            null
                                        )
                                    }
                                )
                            }
                            if ((loadedStats?.bones ?: 0) > 0) {
                                CompactPosePill(
                                    label = "骨架",
                                    selected = showSkeleton,
                                    modifier = Modifier.weight(0.9f),
                                    onClick = {
                                        showSkeleton = !showSkeleton
                                        webViewRef?.evaluateJavascript(
                                            "window.TeyvatViewer && window.TeyvatViewer.setShowSkeleton($showSkeleton);",
                                            null
                                        )
                                    }
                                )
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        StageControlButton(
                            icon = if (playingVoice != null) Icons.Default.Stop else Icons.AutoMirrored.Filled.VolumeUp,
                            label = if (playingVoice != null) "停止" else "语音",
                            active = playingVoice != null || voiceLoading,
                            modifier = Modifier.weight(1f),
                            onClick = { triggerQuickVoice() }
                        )
                        StageControlButton(
                            icon = Icons.Default.Autorenew,
                            label = "旋转",
                            active = autoRotate,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                autoRotate = !autoRotate
                                webViewRef?.evaluateJavascript(
                                    "window.TeyvatViewer && window.TeyvatViewer.setAutoRotate($autoRotate);",
                                    null
                                )
                            }
                        )
                        StageControlButton(
                            icon = Icons.Default.Refresh,
                            label = "重置",
                            active = false,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                webViewRef?.evaluateJavascript(
                                    "window.TeyvatViewer && window.TeyvatViewer.resetCamera();",
                                    null
                                )
                            }
                        )
                        StageControlButton(
                            icon = Icons.Default.WbSunny,
                            label = when (lightingPreset) {
                                "abyss" -> "深渊"
                                "studio" -> "棚拍"
                                else -> "提瓦特"
                            },
                            active = lightingPreset != "teyvat",
                            modifier = Modifier.weight(1f),
                            onClick = {
                                lightingPreset = when (lightingPreset) {
                                    "teyvat" -> "abyss"
                                    "abyss" -> "studio"
                                    else -> "teyvat"
                                }
                                webViewRef?.evaluateJavascript(
                                    "window.TeyvatViewer && window.TeyvatViewer.setLighting('$lightingPreset');",
                                    null
                                )
                            }
                        )
                    }
                }
            }
        }
    }

    if (showVoiceListDialog) {
        AlertDialog(
            onDismissRequest = { showVoiceListDialog = false },
            title = { Text("${activeChar.name} · 角色语音 (${voiceLines.size})") },
            text = {
                if (voiceLoading && voiceLines.isEmpty()) {
                    Text("正在从公开语音库加载中文语音目录...", style = MaterialTheme.typography.bodySmall)
                } else if (voiceLines.isEmpty()) {
                    Text(voiceError ?: "暂无可用语音", style = MaterialTheme.typography.bodySmall)
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(340.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(voiceLines, key = { it.id }) { line ->
                            val isCurrent = playingVoice?.id == line.id
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        showVoiceListDialog = false
                                        playVoiceLine(line)
                                    },
                                colors = CardDefaults.cardColors(
                                    containerColor = if (isCurrent) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                                    }
                                )
                            ) {
                                Column(
                                    modifier = Modifier.padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(3.dp)
                                ) {
                                    Text(
                                        text = line.title,
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        text = line.text,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showVoiceListDialog = false }) { Text("关闭") }
            }
        )
    }

    if (showManageDialog) {
        AlertDialog(
            onDismissRequest = { showManageDialog = false },
            title = { Text("管理 ${activeChar.name} 的 3D 模型") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = activeBound?.let { "当前已绑定：${it.displayFileName} (${it.format.uppercase()})" }
                            ?: "当前未绑定外部 3D 模型（正在显示全息立牌）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                wireframe = !wireframe
                                webViewRef?.evaluateJavascript(
                                    "window.TeyvatViewer && window.TeyvatViewer.setWireframe($wireframe);",
                                    null
                                )
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.GridOn, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(if (wireframe) "关闭线框" else "线框模式")
                        }
                        OutlinedButton(
                            onClick = {
                                showSkeleton = !showSkeleton
                                webViewRef?.evaluateJavascript(
                                    "window.TeyvatViewer && window.TeyvatViewer.setShowSkeleton($showSkeleton);",
                                    null
                                )
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.AccessibilityNew, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(if (showSkeleton) "隐藏骨骼" else "显示骨骼")
                        }
                    }
                    Button(
                        onClick = {
                            showManageDialog = false
                            filePicker.launch(arrayOf("*/*"))
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.FileUpload, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("导入本地 GLB / PMX / ZIP")
                    }
                    OutlinedButton(
                        onClick = {
                            showManageDialog = false
                            showUrlDialog = true
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.Link, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("从 URL 直链下载")
                    }
                    OutlinedButton(
                        onClick = {
                            showManageDialog = false
                            vm.bindBuiltInDemoModel3D(activeChar.avatarId, activeChar.name)
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.AutoAwesome, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("加载内置示例 GLB")
                    }
                    if (activeBound != null) {
                        OutlinedButton(
                            onClick = {
                                showManageDialog = false
                                vm.unbindModel3D(activeChar.avatarId, activeChar.name)
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.Delete, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("移除当前模型绑定")
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showManageDialog = false }) { Text("关闭") }
            }
        )
    }

    if (showUrlDialog) {
        var urlInput by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showUrlDialog = false },
            title = { Text("从 URL 下载 3D 模型") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "支持 .glb / .gltf / .vrm 或含 .pmx 与贴图的 .zip 压缩包直链，下载后保存在本机离线使用。",
                        style = MaterialTheme.typography.bodySmall
                    )
                    OutlinedTextField(
                        value = urlInput,
                        onValueChange = { urlInput = it },
                        label = { Text("模型文件直链 (https://...)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val trimmed = urlInput.trim()
                        if (trimmed.isNotEmpty()) {
                            vm.importModel3DFromUrl(activeChar.avatarId, activeChar.name, trimmed)
                            showUrlDialog = false
                        }
                    }
                ) { Text("下载并绑定") }
            },
            dismissButton = {
                TextButton(onClick = { showUrlDialog = false }) { Text("取消") }
            }
        )
    }

    if (showGuideDialog) {
        Model3DSourceGuideDialog(
            dropDirPath = repo.dropImportDir?.absolutePath ?: "/sdcard/Android/data/com.teyvat.companion/files/models3d_drop",
            onDismiss = { showGuideDialog = false }
        )
    }
}

@Composable
fun Model3DLibraryDialog(
    vm: MainViewModel,
    onOpenViewer: (CharacterEntity) -> Unit,
    onDismiss: () -> Unit
) {
    val characters by vm.characters.collectAsState()
    val boundModels by vm.boundModels3D.collectAsState()
    val repo = vm.container.model3DRepository
    var showGuide by remember { mutableStateOf(false) }

    val charMap = remember(characters) { characters.associateBy { it.avatarId } }
    val totalMb = remember(boundModels) { repo.totalStorageBytes() / (1024.0 * 1024.0) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 36.dp),
            shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.ViewInAr, null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(8.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("本地 3D 模型库", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        Text(
                            text = "已绑定 ${boundModels.size} 个角色 · 占用 ${String.format(Locale.US, "%.1f", totalMb)} MB（纯本地存储）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = "关闭")
                    }
                }
                HorizontalDivider()

                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    item {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = { showGuide = true },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.AutoMirrored.Filled.HelpOutline, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("从哪儿获取模型")
                            }
                            OutlinedButton(
                                onClick = { vm.scanModel3DDropFolder() },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.FolderOpen, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("扫描批量目录")
                            }
                        }
                    }

                    if (boundModels.isEmpty()) {
                        item {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                                )
                            ) {
                                Column(
                                    modifier = Modifier.padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text("尚未导入外部 3D 模型", fontWeight = FontWeight.SemiBold)
                                    Text(
                                        text = "• 点击任意角色 →「3D 检视」即可直接体验全息 3D 舞台或一键试用内置示例 GLB。\n• 从米哈游官方「模之屋」下载的角色 .zip（含 .pmx 与贴图）或 .glb 文件可直接导入绑定。",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    } else {
                        items(boundModels.values.sortedByDescending { it.updatedAtMs }, key = { it.avatarId }) { bound ->
                            val ch = charMap[bound.avatarId]
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        if (ch != null) {
                                            onDismiss()
                                            onOpenViewer(ch)
                                        }
                                    }
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    if (ch != null && ch.iconUrl.isNotBlank()) {
                                        AsyncImage(
                                            model = ch.iconUrl,
                                            contentDescription = ch.name,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier
                                                .size(44.dp)
                                                .clip(CircleShape)
                                        )
                                    } else {
                                        Box(
                                            modifier = Modifier
                                                .size(44.dp)
                                                .clip(CircleShape)
                                                .background(MaterialTheme.colorScheme.primaryContainer),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(Icons.Default.ViewInAr, null)
                                        }
                                    }
                                    Spacer(Modifier.width(12.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = ch?.name ?: bound.avatarName.ifBlank { "角色 #${bound.avatarId}" },
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                        Text(
                                            text = "${bound.displayFileName} · ${bound.format.uppercase()} · ${bound.sourceLabel}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    IconButton(onClick = { vm.unbindModel3D(bound.avatarId, ch?.name ?: bound.avatarName) }) {
                                        Icon(Icons.Default.Delete, contentDescription = "移除")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showGuide) {
        Model3DSourceGuideDialog(
            dropDirPath = repo.dropImportDir?.absolutePath ?: "/sdcard/Android/data/com.teyvat.companion/files/models3d_drop",
            onDismiss = { showGuide = false }
        )
    }
}

@Composable
fun Model3DSourceGuideDialog(
    dropDirPath: String,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("从哪儿获取原神 3D 模型？") },
        text = {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    GuideCard(
                        title = "1. 米哈游官方「模之屋」 (最推荐 · 免费正版)",
                        body = "米哈游官方在模之屋 (aplaybox.com) 定期发布全角色高精度官方 MMD 模型（.zip 内含 .pmx 与全套贴图）。下载后无需电脑转换，直接在 App 里「导入 GLB / PMX / ZIP」选择压缩包即可 3D 渲染！",
                        actionLabel = "打开模之屋官网",
                        onAction = {
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.aplaybox.com/u/680828836/model")))
                            }
                        }
                    )
                }
                item {
                    GuideCard(
                        title = "2. Sketchfab / 社区公开 GLB / VRM 模型",
                        body = "在 Sketchfab 筛选 Downloadable + glTF/GLB 下载，或使用社区分享的 .glb / .vrm 文件，支持直接本地导入或粘贴直链下载。",
                        actionLabel = "打开 Sketchfab 搜索",
                        onAction = {
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://sketchfab.com/search?q=genshin+impact&type=models&features=downloadable")))
                            }
                        }
                    )
                }
                item {
                    GuideCard(
                        title = "3. 电脑端批量转换 & ADB 一键推送到手机",
                        body = "项目仓库内置 tools/pmx_to_glb.py（Blender 无头批量转换脚本），可将大量模之屋 .pmx 转成轻量 .glb，再用 adb push 推送到手机目录后，点击「扫描批量目录」自动按角色名或角色 ID 匹配绑定：\n$dropDirPath",
                        actionLabel = "复制 ADB 推送命令",
                        onAction = {
                            clipboard.setText(AnnotatedString("adb push ./models_glb/. \"$dropDirPath/\""))
                        }
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("知道了") }
        }
    )
}

@Composable
private fun GuideCard(
    title: String,
    body: String,
    actionLabel: String,
    onAction: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            Text(body, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedButton(
                onClick = onAction,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Icon(Icons.Default.OpenInBrowser, null, Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(actionLabel, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

private fun serveVirtualAsset(
    context: android.content.Context,
    repo: Model3DRepository,
    encodedPath: String
): WebResourceResponse {
    val decoded = runCatching { URLDecoder.decode(encodedPath, "UTF-8") }.getOrDefault(encodedPath)
    val corsHeaders = mapOf(
        "Access-Control-Allow-Origin" to "*",
        "Cache-Control" to "no-cache"
    )
    return try {
        when {
            decoded.startsWith("/assets/") -> {
                val assetRel = decoded.removePrefix("/assets/")
                val stream = context.assets.open(assetRel)
                WebResourceResponse(
                    Model3DRepository.mimeTypeFor(assetRel),
                    if (assetRel.endsWith(".html") || assetRel.endsWith(".js")) "UTF-8" else null,
                    200,
                    "OK",
                    corsHeaders,
                    stream
                )
            }
            decoded.startsWith("/models/") -> {
                val modelRel = decoded.removePrefix("/models/")
                val file = repo.resolveModelFile(modelRel)
                if (file != null && file.isFile) {
                    WebResourceResponse(
                        Model3DRepository.mimeTypeFor(file.name),
                        null,
                        200,
                        "OK",
                        corsHeaders,
                        FileInputStream(file)
                    )
                } else {
                    WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", corsHeaders, "Not Found".byteInputStream())
                }
            }
            else -> WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", corsHeaders, "Not Found".byteInputStream())
        }
    } catch (e: Exception) {
        Log.e(TAG_3D, "Failed to serve $decoded", e)
        WebResourceResponse("text/plain", "UTF-8", 500, "Error", corsHeaders, (e.message ?: "Error").byteInputStream())
    }
}

private fun encodePathSegments(relPath: String): String =
    relPath.split('/').joinToString("/") { seg ->
        URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
    }

@Composable
private fun CompactPosePill(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        modifier = modifier.height(32.dp),
        shape = RoundedCornerShape(8.dp),
        color = if (selected) Color(0xFF335C99) else Color(0xFF192132),
        contentColor = if (selected) Color.White else Color(0xFFA7B5CE)
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun StageControlButton(
    icon: ImageVector,
    label: String,
    active: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        modifier = modifier.height(42.dp),
        shape = RoundedCornerShape(10.dp),
        color = if (active) Color(0xFF2B4C7E) else Color(0xFF1C2436),
        contentColor = if (active) Color(0xFFEBF4FF) else Color(0xFFB8C4DA)
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 6.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(icon, contentDescription = label, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private fun formatCount(n: Int): String = when {
    n >= 1_000_000 -> String.format(Locale.US, "%.1fM", n / 1_000_000.0)
    n >= 1_000 -> String.format(Locale.US, "%.1fK", n / 1_000.0)
    else -> n.toString()
}
