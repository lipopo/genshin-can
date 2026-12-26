package com.teyvat.companion.ui

import android.content.ContentResolver
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.teyvat.companion.AppContainer
import com.teyvat.companion.core.crypto.SaltConfig
import com.teyvat.companion.core.shizuku.CuratedResourceSpot
import com.teyvat.companion.core.shizuku.GuidedNavigationProgress
import com.teyvat.companion.core.shizuku.NavPoint
import com.teyvat.companion.core.shizuku.NavigationPlan
import com.teyvat.companion.core.shizuku.ShizukuStatus
import com.teyvat.companion.core.shizuku.TeyvatNavAnchor
import com.teyvat.companion.data.api.CaptchaRequiredException
import com.teyvat.companion.data.api.DailyNoteData
import com.teyvat.companion.data.api.QrPollResult
import com.teyvat.companion.data.db.AbyssRecordEntity
import com.teyvat.companion.data.db.AccountEntity
import com.teyvat.companion.data.db.CharacterEntity
import com.teyvat.companion.data.db.GachaItemEntity
import com.teyvat.companion.data.repository.AutomationLogEntry
import com.teyvat.companion.data.repository.BoundModel3D
import com.teyvat.companion.data.repository.DeviceDiagnostics
import com.teyvat.companion.data.repository.GenshinClientInfo
import com.teyvat.companion.data.repository.JevTraversalStepReport
import com.teyvat.companion.data.repository.ShizukuAutomationRepository
import com.teyvat.companion.data.repository.StoryTapConfig
import com.teyvat.companion.data.repository.TeyvatMapMetaSummary
import com.teyvat.companion.data.repository.TurboLaunchOptions
import com.teyvat.companion.domain.BannerSummary
import com.teyvat.companion.domain.GachaAnalyzer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

sealed class QrLoginUiState {
    data object Idle : QrLoginUiState()
    data object Loading : QrLoginUiState()
    data class Waiting(val url: String, val ticket: String, val statusText: String) : QrLoginUiState()
    data class Success(val message: String) : QrLoginUiState()
    data class Error(val message: String) : QrLoginUiState()
}

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModel(val container: AppContainer) : ViewModel() {

    val accounts: StateFlow<List<AccountEntity>> = container.authRepository.observeAccounts()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val activeAccount: StateFlow<AccountEntity?> = container.authRepository.observeActiveAccount()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val gachaItems: StateFlow<List<GachaItemEntity>> = activeAccount
        .flatMapLatest { acct -> if (acct == null) flowOf(emptyList()) else container.gachaRepository.observeItems(acct.uid) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val bannerSummaries: StateFlow<Map<String, BannerSummary>> = gachaItems
        .map { items ->
            GachaAnalyzer.TRACKED_BANNERS.associateWith { banner ->
                GachaAnalyzer.analyzeBanner(banner, items)
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    val characters: StateFlow<List<CharacterEntity>> = activeAccount
        .flatMapLatest { acct -> if (acct == null) flowOf(emptyList()) else container.characterRepository.observeCharacters(acct.uid) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val abyssRecords: StateFlow<List<AbyssRecordEntity>> = activeAccount
        .flatMapLatest { acct -> if (acct == null) flowOf(emptyList()) else container.abyssRepository.observeRecords(acct.uid) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val boundModels3D: StateFlow<Map<Int, BoundModel3D>> = container.model3DRepository.boundModels

    val shizukuStatus: StateFlow<ShizukuStatus> = container.shizukuRepository.status
    val shizukuLogs: StateFlow<List<AutomationLogEntry>> = container.shizukuRepository.logs
    val detectedGenshinClients: StateFlow<List<GenshinClientInfo>> = container.shizukuRepository.detectedClients
    val shizukuTurboActive: StateFlow<Boolean> = container.shizukuRepository.turboActive
    val shizukuKeepAliveActive: StateFlow<Boolean> = container.shizukuRepository.keepAliveActive
    val shizukuGamepadConnected: StateFlow<Boolean> = container.shizukuRepository.gamepadConnected

    private val _deviceDiagnostics = MutableStateFlow<DeviceDiagnostics?>(null)
    val deviceDiagnostics: StateFlow<DeviceDiagnostics?> = _deviceDiagnostics.asStateFlow()

    private val _storyTapProgress = MutableStateFlow<Pair<Int, Int>?>(null)
    val storyTapProgress: StateFlow<Pair<Int, Int>?> = _storyTapProgress.asStateFlow()

    private val _jevTraversalReport = MutableStateFlow<JevTraversalStepReport?>(null)
    val jevTraversalReport: StateFlow<JevTraversalStepReport?> = _jevTraversalReport.asStateFlow()

    private val _guidedNavProgress = MutableStateFlow<GuidedNavigationProgress?>(null)
    val guidedNavProgress: StateFlow<GuidedNavigationProgress?> = _guidedNavProgress.asStateFlow()

    val navAnchorPresets: List<TeyvatNavAnchor> by lazy {
        container.shizukuRepository.getOrLoadNavigationPlanner().featuredPresets()
    }

    val teyvatMapMetaSummary: TeyvatMapMetaSummary by lazy {
        container.shizukuRepository.loadMapMetaSummary()
    }

    private val _selectedBanner = MutableStateFlow("301")
    val selectedBanner: StateFlow<String> = _selectedBanner.asStateFlow()

    private val _isBusy = MutableStateFlow(false)
    val isBusy: StateFlow<Boolean> = _isBusy.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    private val _dailyNote = MutableStateFlow<DailyNoteData?>(null)
    val dailyNote: StateFlow<DailyNoteData?> = _dailyNote.asStateFlow()

    private val _showCaptchaDialog = MutableStateFlow(false)
    val showCaptchaDialog: StateFlow<Boolean> = _showCaptchaDialog.asStateFlow()

    private val _qrState = MutableStateFlow<QrLoginUiState>(QrLoginUiState.Idle)
    val qrState: StateFlow<QrLoginUiState> = _qrState.asStateFlow()

    private val _saltConfig = MutableStateFlow(container.tokenVault.getSaltConfig())
    val saltConfig: StateFlow<SaltConfig> = _saltConfig.asStateFlow()

    private val _toastEvent = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val toastEvent = _toastEvent.asSharedFlow()

    private var qrPollJob: Job? = null
    private var storyTapJob: Job? = null
    private var jevTraversalJob: Job? = null
    private var guidedNavJob: Job? = null
    private var autoRefreshedUid: String? = null

    init {
        viewModelScope.launch {
            activeAccount.collect { acct ->
                if (acct != null && acct.authMode != "UID_ONLY" && acct.authMode != "URL_OS" && autoRefreshedUid != acct.uid) {
                    autoRefreshedUid = acct.uid
                    runCatching {
                        container.abyssRepository.fetchDailyNote(acct).onSuccess { note ->
                            _dailyNote.value = note
                        }
                    }
                }
            }
        }
    }

    fun selectBanner(uigfType: String) {
        _selectedBanner.value = uigfType
    }

    fun dismissCaptchaDialog() {
        _showCaptchaDialog.value = false
    }

    fun notify(message: String) {
        _toastEvent.tryEmit(message)
    }

    // --- QR Login ---
    fun startQrLogin() {
        qrPollJob?.cancel()
        _qrState.value = QrLoginUiState.Loading
        qrPollJob = viewModelScope.launch {
            val session = runCatching { container.authRepository.startQrLogin() }
                .getOrElse {
                    _qrState.value = QrLoginUiState.Error("获取二维码失败: ${it.message}")
                    return@launch
                }
            _qrState.value = QrLoginUiState.Waiting(
                url = session.url,
                ticket = session.ticket,
                statusText = "请保存二维码并用米游社 App 扫码（单机可截图/保存后相册识别）"
            )
            while (isActive) {
                delay(2000L)
                when (val poll = runCatching { container.authRepository.pollQrOnce(session.ticket) }
                    .getOrElse { QrPollResult.Failed(it.message ?: "网络异常") }) {
                    is QrPollResult.Init -> Unit
                    is QrPollResult.Scanned -> {
                        _qrState.value = QrLoginUiState.Waiting(
                            url = session.url,
                            ticket = session.ticket,
                            statusText = "已扫码，请在米游社 App 中点击「确认登录」"
                        )
                    }
                    is QrPollResult.Confirmed -> {
                        _qrState.value = QrLoginUiState.Waiting(
                            url = session.url,
                            ticket = session.ticket,
                            statusText = "正在换取 SToken v2 与绑定角色..."
                        )
                        container.authRepository.completeLoginWithConfirmed(
                            aid = poll.aid,
                            mid = poll.mid,
                            stoken = poll.stoken,
                            gameToken = poll.gameToken
                        )
                            .onSuccess { list ->
                                val first = list.first()
                                _qrState.value = QrLoginUiState.Success(
                                    "登录成功：${first.nickname} (UID ${first.uid})，共绑定 ${list.size} 个角色"
                                )
                                notify("已绑定 ${first.nickname} (UID ${first.uid})")
                            }
                            .onFailure {
                                _qrState.value = QrLoginUiState.Error(it.message ?: "换票失败")
                            }
                        break
                    }
                    is QrPollResult.Expired -> {
                        _qrState.value = QrLoginUiState.Error("二维码已过期，请点击重新生成")
                        break
                    }
                    is QrPollResult.Failed -> {
                        _qrState.value = QrLoginUiState.Error("扫码失败：${poll.message}")
                        break
                    }
                }
            }
        }
    }

    fun cancelQrLogin() {
        qrPollJob?.cancel()
        _qrState.value = QrLoginUiState.Idle
    }

    fun importWebCookies(rawCookie: String) {
        runBusy("正在读取米游社绑定角色...") {
            container.authRepository.importWebCookies(rawCookie)
                .onSuccess { list ->
                    notify("网页登录成功：${list.first().nickname} (${list.first().uid})")
                }
                .onFailure { notify("登录失败：${it.message}") }
        }
    }

    fun addUidOnly(uid: String) {
        runBusy("正在添加 UID...") {
            container.authRepository.addUidOnly(uid)
                .onSuccess { acct ->
                    notify("已添加 UID ${acct.uid}，可前往角色页刷新展柜")
                }
                .onFailure { notify(it.message ?: "UID 无效") }
        }
    }

    fun switchAccount(uid: String) {
        viewModelScope.launch {
            _dailyNote.value = null
            container.authRepository.switchAccount(uid)
            notify("已切换到 UID $uid")
        }
    }

    fun removeAccount(uid: String) {
        viewModelScope.launch {
            _dailyNote.value = null
            container.authRepository.removeAccount(uid)
            notify("已移除账号 $uid")
        }
    }

    // --- Gacha ---
    fun syncGachaViaStoken() {
        val acct = activeAccount.value ?: return notify("请先添加或登录账号")
        runBusy("准备同步抽卡记录...") {
            container.gachaRepository.syncViaStoken(acct) { progress ->
                _statusMessage.value = progress
            }.onSuccess { sum ->
                notify("同步完成，新增 ${sum.addedCount} 条抽卡记录")
            }.onFailure {
                notify("同步失败：${it.message}")
            }
        }
    }

    fun syncGachaViaUrl(rawUrl: String) {
        val acct = activeAccount.value
        runBusy("解析抽卡链接...") {
            container.gachaRepository.syncViaUrl(
                rawInput = rawUrl,
                fallbackUid = acct?.uid.orEmpty()
            ) { progress ->
                _statusMessage.value = progress
            }.onSuccess { sum ->
                if (sum.uid.isNotBlank()) {
                    container.authRepository.switchAccount(sum.uid)
                }
                notify("链接导入完成，新增 ${sum.addedCount} 条记录")
            }.onFailure {
                notify("导入失败：${it.message}")
            }
        }
    }

    suspend fun buildUigfExport(): String? {
        val acct = activeAccount.value ?: return null
        return container.gachaRepository.exportUigfJson(acct.uid)
    }

    fun importUigfJson(raw: String) {
        runBusy("正在导入 UIGF v4 数据...") {
            container.gachaRepository.importUigfJson(raw)
                .onSuccess { count -> notify("UIGF 导入成功，新增 $count 条记录") }
                .onFailure { notify("UIGF 导入失败：${it.message}") }
        }
    }

    // --- Characters & Enka ---
    fun refreshEnkaShowcase() {
        val acct = activeAccount.value ?: return notify("请先添加 UID 或登录账号")
        runBusy("正在请求 Enka.Network 展柜...") {
            container.characterRepository.syncEnkaShowcase(acct.uid)
                .onSuccess { count -> notify("展柜更新成功，共 $count 名角色") }
                .onFailure { notify("展柜刷新失败：${it.message}") }
        }
    }

    fun syncMiyousheCharacters() {
        val acct = activeAccount.value ?: return notify("请先登录米游社")
        runBusy("正在同步米游社全角色与圣遗物...") {
            container.characterRepository.syncMiyousheCharacters(acct) { progress ->
                _statusMessage.value = progress
            }
                .onSuccess { count -> notify("已同步 $count 名角色与圣遗物") }
                .onFailure { err ->
                    if (err is CaptchaRequiredException) _showCaptchaDialog.value = true
                    notify("同步失败：${err.message}")
                }
        }
    }

    fun syncAll() {
        val acct = activeAccount.value ?: return notify("请先登录米游社账号")
        runBusy("开始一键全部同步...") {
            val summary = mutableListOf<String>()
            var hitCaptcha = false

            // 1. 实时便笺（树脂）
            _statusMessage.value = "1/4 正在刷新实时树脂便笺..."
            container.abyssRepository.fetchDailyNote(acct)
                .onSuccess { note ->
                    _dailyNote.value = note
                    summary += "树脂 ${note.currentResin}/${note.maxResin}"
                }
                .onFailure { err ->
                    if (err is CaptchaRequiredException) hitCaptcha = true
                }

            // 2. 米游社全角色与圣遗物详情
            if (!hitCaptcha) {
                _statusMessage.value = "2/4 正在同步全角色与圣遗物..."
                container.characterRepository.syncMiyousheCharacters(acct) { p ->
                    _statusMessage.value = "2/4 $p"
                }
                    .onSuccess { count -> summary += "角色 $count 名" }
                    .onFailure { err ->
                        if (err is CaptchaRequiredException) hitCaptcha = true
                    }
            }

            // 3. 深境螺旋
            if (!hitCaptcha) {
                _statusMessage.value = "3/4 正在同步深境螺旋..."
                container.abyssRepository.syncSpiralAbyss(acct)
                    .onSuccess { count -> summary += "深渊 $count 期" }
                    .onFailure { err ->
                        if (err is CaptchaRequiredException) hitCaptcha = true
                    }
            }

            // 4. 抽卡记录增量同步（SToken）
            if (!hitCaptcha && acct.authMode == "STOKEN") {
                _statusMessage.value = "4/4 正在增量同步抽卡记录..."
                container.gachaRepository.syncViaStoken(acct) { p ->
                    _statusMessage.value = "4/4 $p"
                }
                    .onSuccess { sum -> summary += "抽卡+${sum.addedCount}" }
                    .onFailure { /* ignore optional gacha error in batch */ }
            }

            if (hitCaptcha) {
                _showCaptchaDialog.value = true
                notify("触发米游社人机验证 (1034)，请完成验证后再点一次「一键全部同步」")
            } else if (summary.isNotEmpty()) {
                notify("一键同步完成：${summary.joinToString(" · ")}")
            } else {
                notify("一键同步未获取到数据，请检查登录状态")
            }
        }
    }

    // --- Abyss & Daily Note ---
    fun syncSpiralAbyss() {
        val acct = activeAccount.value ?: return notify("请先登录米游社")
        runBusy("正在同步当期与上期深境螺旋...") {
            container.abyssRepository.syncSpiralAbyss(acct)
                .onSuccess { count -> notify("已保存 $count 期深渊战绩") }
                .onFailure { err ->
                    if (err is CaptchaRequiredException) _showCaptchaDialog.value = true
                    notify("深渊同步失败：${err.message}")
                }
        }
    }

    fun refreshDailyNote() {
        val acct = activeAccount.value ?: return notify("请先登录米游社")
        runBusy("正在查询实时便笺...") {
            container.abyssRepository.fetchDailyNote(acct)
                .onSuccess { note ->
                    _dailyNote.value = note
                    notify("实时便笺已更新")
                }
                .onFailure { err ->
                    if (err is CaptchaRequiredException) _showCaptchaDialog.value = true
                    notify("便笺查询失败：${err.message}")
                }
        }
    }

    // --- 3D Models ---
    fun importModel3DFromUri(avatarId: Int, avatarName: String, contentResolver: ContentResolver, uri: Uri) {
        runBusy("正在导入 ${avatarName.ifBlank { "#$avatarId" }} 的 3D 模型...") {
            container.model3DRepository.importFromUri(avatarId, avatarName, contentResolver, uri)
                .onSuccess { bound ->
                    notify("已绑定 3D 模型：${bound.displayFileName} (${bound.format.uppercase()})")
                }
                .onFailure { notify("3D 模型导入失败：${it.message}") }
        }
    }

    fun importModel3DFromUrl(avatarId: Int, avatarName: String, url: String) {
        runBusy("正在下载 3D 模型...") {
            container.model3DRepository.importFromUrl(avatarId, avatarName, url)
                .onSuccess { bound ->
                    notify("已下载并绑定 3D 模型：${bound.displayFileName}")
                }
                .onFailure { notify("下载失败：${it.message}") }
        }
    }

    fun bindBuiltInDemoModel3D(avatarId: Int, avatarName: String) {
        viewModelScope.launch {
            container.model3DRepository.bindBuiltInDemo(avatarId, avatarName)
            notify("已绑定内置示例 GLB（神之眼 3D 晶石）")
        }
    }

    fun unbindModel3D(avatarId: Int, avatarName: String) {
        viewModelScope.launch {
            container.model3DRepository.unbindModel(avatarId)
            notify("已移除 ${avatarName.ifBlank { "#$avatarId" }} 的本地 3D 模型")
        }
    }

    fun scanModel3DDropFolder() {
        runBusy("正在扫描本地批量导入目录...") {
            val lookup = characters.value.associate { it.avatarId to it.name }
            container.model3DRepository.scanDropFolder(lookup)
                .onSuccess { count ->
                    if (count > 0) notify("批量导入成功：共绑定 $count 个角色 3D 模型")
                    else notify("目录中未找到可匹配的角色模型（请按 角色ID.glb 或 角色名.zip 命名）")
                }
                .onFailure { notify("扫描失败：${it.message}") }
        }
    }

    // --- Shizuku Automation ---
    fun refreshShizukuStatus() {
        val st = container.shizukuRepository.executor.refreshStatus()
        if (st.isReady) {
            viewModelScope.launch {
                container.shizukuRepository.detectInstalledClients()
            }
        }
    }

    fun requestShizukuPermission() {
        val ok = container.shizukuRepository.executor.requestPermission()
        if (!ok) {
            val st = container.shizukuRepository.executor.refreshStatus()
            notify(st.detail)
        }
    }

    fun openShizukuApp() {
        val launched = container.shizukuRepository.executor.openShizukuApp()
        if (!launched) {
            notify("未检测到 Shizuku App，请先前往 shizuku.rikka.app 安装并启动")
        }
    }

    fun detectGenshinClients() {
        runBusy("正在通过 Shizuku 扫描已安装的原神客户端...") {
            container.shizukuRepository.detectInstalledClients()
                .onSuccess { list ->
                    val count = list.count { it.installed }
                    notify(if (count > 0) "检测到 $count 个已安装的原神客户端" else "未检测到原神客户端")
                }
                .onFailure { notify(it.message ?: "扫描失败") }
        }
    }

    fun extractAndSyncGachaViaShizuku(preferredPackage: String? = null) {
        val fallbackUid = activeAccount.value?.uid.orEmpty()
        runBusy("正在通过 Shizuku 提取原神本地抽卡链接...") {
            container.shizukuRepository.extractGachaUrlFromGameCache(preferredPackage)
                .onSuccess { extracted ->
                    _statusMessage.value = "已提取 ${extracted.params.gameBiz} authkey，开始增量同步..."
                    container.gachaRepository.syncViaUrl(
                        rawInput = extracted.rawUrl,
                        fallbackUid = fallbackUid
                    ) { progress ->
                        _statusMessage.value = progress
                    }.onSuccess { sum ->
                        if (sum.uid.isNotBlank()) {
                            container.authRepository.switchAccount(sum.uid)
                        }
                        notify("Shizuku 抽卡同步完成，新增 ${sum.addedCount} 条记录")
                    }.onFailure { err ->
                        notify("抽卡记录拉取失败：${err.message}")
                    }
                }
                .onFailure { err ->
                    notify(err.message ?: "未能提取到抽卡链接")
                }
        }
    }

    fun collect3DModelsViaShizuku(includeAllZips: Boolean = false) {
        runBusy("正在通过 Shizuku 扫描下载/QQ/微信目录中的 3D 模型...") {
            val lookup = characters.value.associate { it.avatarId to it.name }
            container.shizukuRepository.collect3DModelsToDropDir(
                model3DRepository = container.model3DRepository,
                characterNameById = lookup,
                includeAllZips = includeAllZips
            ).onSuccess { res ->
                notify(
                    if (res.copiedFiles.isEmpty()) {
                        "已扫描 ${res.scannedDirs} 个目录，未发现新的 3D 模型文件"
                    } else {
                        "已归集 ${res.copiedFiles.size} 个模型文件，并自动绑定 ${res.boundCount} 个角色"
                    }
                )
            }.onFailure { err ->
                notify("模型归集失败：${err.message}")
            }
        }
    }

    fun backupGenshinScreenshotsViaShizuku(preferredPackage: String? = null) {
        runBusy("正在通过 Shizuku 备份原神游戏截图...") {
            container.shizukuRepository.backupGenshinScreenshots(preferredPackage)
                .onSuccess { res ->
                    notify("扫描 ${res.scannedFiles} 张截图，新备份 ${res.copiedCount} 张到相册")
                }
                .onFailure { err ->
                    notify("截图备份失败：${err.message}")
                }
        }
    }

    fun launchGenshinTurboViaShizuku(options: TurboLaunchOptions) {
        runBusy("正在应用性能配置并启动 ${ShizukuAutomationRepository.clientDisplayName(options.packageName)}...") {
            container.shizukuRepository.launchGenshinTurbo(options)
                .onSuccess { msg -> notify(msg) }
                .onFailure { err -> notify("启动失败：${err.message}") }
        }
    }

    fun restoreNormalModeViaShizuku(packageName: String, forceStopGame: Boolean) {
        runBusy("正在通过 Shizuku 恢复日常系统环境...") {
            container.shizukuRepository.restoreNormalMode(packageName, forceStopGame)
                .onSuccess { msg -> notify(msg) }
                .onFailure { err -> notify("恢复失败：${err.message}") }
        }
    }

    fun toggleUpdateKeepAliveViaShizuku(packageName: String, enable: Boolean) {
        runBusy(if (enable) "正在开启大更新防杀后台保活..." else "正在关闭更新保活...") {
            container.shizukuRepository.setUpdateKeepAlive(packageName, enable)
                .onSuccess { msg -> notify(msg) }
                .onFailure { err -> notify("操作失败：${err.message}") }
        }
    }

    fun startStoryAutoTapViaShizuku(config: StoryTapConfig) {
        storyTapJob?.cancel()
        storyTapJob = viewModelScope.launch {
            _storyTapProgress.value = 0 to config.tapCount
            try {
                container.shizukuRepository.runStoryAutoTap(config) { cur, total ->
                    _storyTapProgress.value = cur to total
                }.onSuccess { done ->
                    notify("剧情自动推进完成（共点击 $done 次）")
                }.onFailure { err ->
                    notify("自动推进失败：${err.message}")
                }
            } catch (ce: CancellationException) {
                notify("已停止剧情自动推进")
                throw ce
            } finally {
                _storyTapProgress.value = null
            }
        }
    }

    fun stopStoryAutoTapViaShizuku() {
        storyTapJob?.cancel()
        storyTapJob = null
        _storyTapProgress.value = null
    }

    fun collectDeviceDiagnosticsViaShizuku(targetPackage: String) {
        runBusy("正在通过 Shizuku 采集设备与原神状态...") {
            container.shizukuRepository.collectDiagnostics(targetPackage)
                .onSuccess { diag ->
                    _deviceDiagnostics.value = diag
                    notify("设备诊断已更新")
                }
                .onFailure { err -> notify("诊断失败：${err.message}") }
        }
    }

    fun cleanSafeTempCacheViaShizuku(packageName: String, includeMiyoushe: Boolean = true) {
        runBusy("正在通过 Shizuku 安全清理临时缓存...") {
            container.shizukuRepository.cleanSafeTempCache(packageName, includeMiyoushe)
                .onSuccess { res ->
                    notify("清理完成，释放 ${ShizukuAutomationRepository.formatKb(res.freedKb)}")
                }
                .onFailure { err -> notify("清理失败：${err.message}") }
        }
    }

    fun assistQrLaunchViaShizuku(savedFileName: String) {
        viewModelScope.launch {
            container.shizukuRepository.assistMiyousheQrLaunch(savedFileName)
                .onSuccess { msg -> notify(msg) }
                .onFailure { err -> notify("Shizuku 辅助启动失败：${err.message}") }
        }
    }

    fun clearShizukuLogs() {
        container.shizukuRepository.clearLogs()
    }

    fun connectVirtualGamepadViaShizuku() {
        runBusy("正在通过 Shizuku /dev/uhid 注册虚拟 Xbox 手柄...") {
            container.shizukuRepository.connectVirtualGamepad()
                .onSuccess { msg -> notify(msg) }
                .onFailure { err -> notify("虚拟手柄连接失败：${err.message}") }
        }
    }

    fun disconnectVirtualGamepadViaShizuku() {
        runBusy("正在断开虚拟 Xbox 手柄...") {
            container.shizukuRepository.disconnectVirtualGamepad()
                .onSuccess { msg -> notify(msg) }
                .onFailure { err -> notify("断开失败：${err.message}") }
        }
    }

    fun benchmarkShizukuScreenCap() {
        runBusy("正在测试视觉闭环高速采帧...") {
            container.shizukuRepository.captureLiveFrame(maxWidth = 1280, quality = 80)
                .onSuccess { sample ->
                    notify("采帧成功：${sample.approxBytes / 1024} KB / ${sample.captureMs}ms")
                }
                .onFailure { err -> notify("采帧失败：${err.message}") }
        }
    }

    fun runGamepadTraversalDemoViaShizuku(packageName: String) {
        runBusy("正在切入原神并执行虚拟手柄跑图演示...") {
            container.shizukuRepository.runGamepadTraversalDemo(packageName)
                .onSuccess { msg -> notify(msg) }
                .onFailure { err -> notify("演示失败：${err.message}") }
        }
    }

    fun startJevAutonomousTraversal(packageName: String, maxSteps: Int = 30) {
        jevTraversalJob?.cancel()
        jevTraversalJob = viewModelScope.launch {
            try {
                container.shizukuRepository.runAutonomousJevTraversal(
                    packageName = packageName,
                    maxSteps = maxSteps
                ) { report ->
                    _jevTraversalReport.value = report
                }.onSuccess { done ->
                    notify("Jev 视觉自主跑图完成（共执行 $done 步）")
                }.onFailure { err ->
                    notify("Jev 自主跑图失败：${err.message}")
                }
            } catch (ce: CancellationException) {
                notify("已停止 Jev 自主跑图")
                throw ce
            } finally {
                _jevTraversalReport.value = null
            }
        }
    }

    fun stopJevAutonomousTraversal() {
        jevTraversalJob?.cancel()
        jevTraversalJob = null
        _jevTraversalReport.value = null
    }

    fun resourceSpotForAnchor(anchor: TeyvatNavAnchor): CuratedResourceSpot {
        return container.shizukuRepository.resourceSpotForAnchor(anchor)
    }

    fun availableResourceTypes(): List<String> = container.shizukuRepository.availableResourceTypes()

    fun previewFarmingRoute(
        resourceName: String,
        startPos: NavPoint,
        maxStops: Int = 3,
        preferUnderground: Boolean = false
    ): List<NavigationPlan> = container.shizukuRepository.previewFarmingRoute(
        resourceName = resourceName,
        startPos = startPos,
        maxStops = maxStops,
        preferUnderground = preferUnderground
    )

    fun previewNavigationPlan(
        startPos: NavPoint,
        targetPos: NavPoint,
        targetLabel: String,
        lockedAnchorIds: Set<Int> = emptySet(),
        pinTargetOnMap: Boolean = false,
        noTeleportOverland: Boolean = false
    ): NavigationPlan {
        return container.shizukuRepository.previewNavigationPlan(
            startPos = startPos,
            targetPos = targetPos,
            targetLabel = targetLabel,
            lockedAnchorIds = lockedAnchorIds,
            pinTargetOnMap = pinTargetOnMap,
            noTeleportOverland = noTeleportOverland
        )
    }

    fun startPointToPointNavigation(
        packageName: String,
        startPos: NavPoint,
        targetPos: NavPoint,
        targetLabel: String,
        lockedAnchorIds: Set<Int> = emptySet(),
        placeMapPinFirst: Boolean = false,
        noTeleportOverland: Boolean = false,
        relocalizeIntervalSteps: Int = 0,
        maxRunSteps: Int = 45
    ) {
        guidedNavJob?.cancel()
        guidedNavJob = viewModelScope.launch {
            try {
                container.shizukuRepository.runPointToPointNavigation(
                    packageName = packageName,
                    currentPos = startPos,
                    targetPos = targetPos,
                    targetLabel = targetLabel,
                    lockedAnchorIds = lockedAnchorIds,
                    placeMapPinFirst = placeMapPinFirst,
                    noTeleportOverland = noTeleportOverland,
                    relocalizeIntervalSteps = relocalizeIntervalSteps,
                    maxRunSteps = maxRunSteps
                ) { prog ->
                    _guidedNavProgress.value = prog
                }.onSuccess { res ->
                    notify(res.detail)
                }.onFailure { err ->
                    notify("定点跑图失败：${err.message}")
                }
            } catch (ce: CancellationException) {
                notify("已停止定点跑图")
                throw ce
            } finally {
                _guidedNavProgress.value = null
            }
        }
    }

    fun stopPointToPointNavigation() {
        guidedNavJob?.cancel()
        guidedNavJob = null
        _guidedNavProgress.value = null
    }

    // --- Settings ---
    fun saveSaltConfig(config: SaltConfig) {
        container.tokenVault.saveSaltConfig(config)
        _saltConfig.value = config
        notify("已保存版本与盐值配置")
    }

    fun refreshMetadata() {
        runBusy("正在从 Enka 仓库更新静态字典...") {
            container.metadataStore.refreshFromEnka()
                .onSuccess { notify("静态资源字典已更新") }
                .onFailure { notify("字典更新失败：${it.message}") }
        }
    }

    override fun onCleared() {
        guidedNavJob?.cancel()
        jevTraversalJob?.cancel()
        storyTapJob?.cancel()
        qrPollJob?.cancel()
        super.onCleared()
    }

    private fun runBusy(initialStatus: String, block: suspend () -> Unit) {
        if (_isBusy.value) return
        viewModelScope.launch {
            _isBusy.value = true
            _statusMessage.value = initialStatus
            try {
                block()
            } finally {
                _isBusy.value = false
                _statusMessage.value = null
            }
        }
    }

    companion object {
        fun factory(container: AppContainer): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return MainViewModel(container) as T
                }
            }
    }
}
