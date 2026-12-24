package com.teyvat.companion.data.repository

import android.content.Context
import android.content.SharedPreferences
import com.teyvat.companion.core.shizuku.RemoteFileEntry
import com.teyvat.companion.core.shizuku.ShizukuExecutor
import com.teyvat.companion.core.shizuku.ShizukuStatus
import com.teyvat.companion.data.api.GachaAuthParams
import com.teyvat.companion.data.api.GachaUrlParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class GenshinClientInfo(
    val packageName: String,
    val displayName: String,
    val serverLabel: String,
    val installed: Boolean = false,
    val versionName: String = ""
)

data class AutomationLogEntry(
    val id: Long,
    val timeText: String,
    val action: String,
    val success: Boolean,
    val detail: String
)

data class ExtractedGachaLink(
    val packageName: String,
    val sourcePath: String,
    val rawUrl: String,
    val params: GachaAuthParams
)

data class ModelCollectResult(
    val scannedDirs: Int,
    val copiedFiles: List<String>,
    val boundCount: Int
)

data class ScreenshotBackupResult(
    val scannedFiles: Int,
    val copiedCount: Int,
    val destinationDir: String
)

data class TurboLaunchOptions(
    val packageName: String,
    val enablePerformanceMode: Boolean = true,
    val trimBackgroundApps: Boolean = true,
    val extendScreenTimeout: Boolean = true,
    val enableDnd: Boolean = false
)

data class StoryTapConfig(
    val tapCount: Int = 30,
    val intervalMs: Long = 1200L,
    val xRatio: Float = 0.85f,
    val yRatio: Float = 0.78f,
    val alsoTapChoiceArea: Boolean = true,
    val landscapeMode: Boolean = true
)

data class DeviceDiagnostics(
    val batteryLevel: Int = -1,
    val batteryTempC: Float = -1f,
    val isCharging: Boolean = false,
    val screenWidth: Int = 0,
    val screenHeight: Int = 0,
    val foregroundPackage: String = "",
    val genshinRunningMemMb: Int = 0,
    val installedClients: List<GenshinClientInfo> = emptyList()
)

data class CacheCleanResult(
    val packageName: String,
    val freedKb: Long,
    val cleanedPaths: List<String>
)

interface AutomationStateStore {
    fun getInt(key: String, defaultValue: Int): Int
    fun putInt(key: String, value: Int)
    fun getBoolean(key: String, defaultValue: Boolean): Boolean
    fun putBoolean(key: String, value: Boolean)
}

class SharedPrefsAutomationStateStore(private val prefs: SharedPreferences) : AutomationStateStore {
    override fun getInt(key: String, defaultValue: Int): Int = prefs.getInt(key, defaultValue)
    override fun putInt(key: String, value: Int) { prefs.edit().putInt(key, value).apply() }
    override fun getBoolean(key: String, defaultValue: Boolean): Boolean = prefs.getBoolean(key, defaultValue)
    override fun putBoolean(key: String, value: Boolean) { prefs.edit().putBoolean(key, value).apply() }
}

class InMemoryAutomationStateStore : AutomationStateStore {
    private val ints = mutableMapOf<String, Int>()
    private val bools = mutableMapOf<String, Boolean>()
    override fun getInt(key: String, defaultValue: Int): Int = ints[key] ?: defaultValue
    override fun putInt(key: String, value: Int) { ints[key] = value }
    override fun getBoolean(key: String, defaultValue: Boolean): Boolean = bools[key] ?: defaultValue
    override fun putBoolean(key: String, value: Boolean) { bools[key] = value }
}

class ShizukuAutomationRepository(
    val executor: ShizukuExecutor,
    private val ownPackageName: String,
    private val modelDropDir: File?,
    private val stateStore: AutomationStateStore
) {
    constructor(
        context: Context,
        executor: ShizukuExecutor,
        modelDropDir: File?
    ) : this(
        executor = executor,
        ownPackageName = context.packageName,
        modelDropDir = modelDropDir,
        stateStore = SharedPrefsAutomationStateStore(
            context.getSharedPreferences("teyvat_shizuku_state", Context.MODE_PRIVATE)
        )
    )

    val status: StateFlow<ShizukuStatus> = executor.status

    private val _logs = MutableStateFlow<List<AutomationLogEntry>>(emptyList())
    val logs: StateFlow<List<AutomationLogEntry>> = _logs.asStateFlow()

    private val _detectedClients = MutableStateFlow<List<GenshinClientInfo>>(KNOWN_CLIENTS)
    val detectedClients: StateFlow<List<GenshinClientInfo>> = _detectedClients.asStateFlow()

    private val _turboActive = MutableStateFlow(stateStore.getBoolean(KEY_TURBO_ACTIVE, false))
    val turboActive: StateFlow<Boolean> = _turboActive.asStateFlow()

    private val _keepAliveActive = MutableStateFlow(stateStore.getBoolean(KEY_KEEP_ALIVE_ACTIVE, false))
    val keepAliveActive: StateFlow<Boolean> = _keepAliveActive.asStateFlow()

    private var logSeq = 0L

    fun clearLogs() {
        _logs.value = emptyList()
    }

    private fun recordLog(action: String, success: Boolean, detail: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val entry = AutomationLogEntry(
            id = ++logSeq,
            timeText = time,
            action = action,
            success = success,
            detail = detail.take(600)
        )
        _logs.value = (listOf(entry) + _logs.value).take(60)
    }

    private fun requireReady() {
        val st = executor.refreshStatus()
        if (!st.isReady) {
            error("Shizuku 未就绪（当前状态：${st.badgeLabel}）。请先启动 Shizuku 并授予本应用权限。")
        }
    }

    // -------------------------------------------------------------------------
    // Client Detection
    // -------------------------------------------------------------------------

    suspend fun detectInstalledClients(): Result<List<GenshinClientInfo>> = withContext(Dispatchers.IO) {
        runCatching {
            requireReady()
            val updated = KNOWN_CLIENTS.map { client ->
                val pathRes = executor.execShell("pm path ${shellQuote(client.packageName)}", 5_000L)
                val installed = pathRes.isSuccess && pathRes.stdout.contains("package:")
                val version = if (installed) {
                    val verRes = executor.execShell(
                        "dumpsys package ${shellQuote(client.packageName)} | grep -m1 'versionName='",
                        5_000L
                    )
                    parseVersionName(verRes.stdout)
                } else ""
                client.copy(installed = installed, versionName = version)
            }
            _detectedClients.value = updated
            val installedNames = updated.filter { it.installed }.joinToString("、") {
                if (it.versionName.isNotBlank()) "${it.displayName}(${it.versionName})" else it.displayName
            }
            recordLog(
                action = "扫描原神客户端",
                success = true,
                detail = if (installedNames.isNotBlank()) "已检测到：$installedNames" else "未检测到已安装的原神客户端"
            )
            updated
        }.onFailure {
            recordLog("扫描原神客户端", false, it.message ?: "检测失败")
        }
    }

    // -------------------------------------------------------------------------
    // Capability 1: Auto-extract Gacha authkey URL from /sdcard/Android/data
    // -------------------------------------------------------------------------

    suspend fun extractGachaUrlFromGameCache(
        preferredPackage: String? = null
    ): Result<ExtractedGachaLink> = withContext(Dispatchers.IO) {
        runCatching {
            requireReady()
            val candidates = buildList {
                if (!preferredPackage.isNullOrBlank()) add(preferredPackage)
                KNOWN_CLIENTS
                    .filter { it.packageName != "com.miHoYo.cloudgames.ys" }
                    .map { it.packageName }
                    .forEach { if (it !in this) add(it) }
            }

            var extracted: ExtractedGachaLink? = null
            for (pkg in candidates) {
                val baseDir = "/sdcard/Android/data/$pkg"
                // Discover recently modified webCache / log files inside the app's external data dir
                val findCmd = buildString {
                    append("find ${shellQuote(baseDir)} -maxdepth 6 -type f ")
                    append("\\( -name 'data_2' -o -name 'data_1' -o -name 'output_log.txt' -o -name '*.log' \\) ")
                    append("2>/dev/null | head -n 20")
                }
                val foundFiles = executor.execShell(findCmd, 10_000L)
                    .stdout
                    .lineSequence()
                    .map { it.trim() }
                    .filter { it.isNotBlank() }
                    .toList()

                // Try privileged binary-safe grep first (fast on Chromium data_2 caches)
                for (filePath in foundFiles) {
                    val grepCmd = "grep -aoE 'https?://[^\"<>[:space:]\\x00-\\x1f]+authkey=[^\"<>[:space:]\\x00-\\x1f]+' ${shellQuote(filePath)} 2>/dev/null | tail -n 10"
                    val grepOut = executor.execShell(grepCmd, 8_000L).stdout
                    val parsedFromGrep = extractLatestGachaUrl(grepOut)
                    if (parsedFromGrep != null) {
                        extracted = ExtractedGachaLink(pkg, filePath, parsedFromGrep.first, parsedFromGrep.second)
                        break
                    }
                    // Fallback: read tail text directly via AIDL file stream
                    val rawText = executor.readTextFile(filePath, 300 * 1024)
                    val parsedFromRead = extractLatestGachaUrl(rawText)
                    if (parsedFromRead != null) {
                        extracted = ExtractedGachaLink(pkg, filePath, parsedFromRead.first, parsedFromRead.second)
                        break
                    }
                }
                if (extracted != null) break
            }

            val hit = extracted ?: error(
                "未在原神本地缓存中找到有效抽卡链接。请先打开原神 → 祈愿 → 历史记录并翻页一次，再回到此处点击提取。"
            )
            recordLog(
                action = "自动提取抽卡链接",
                success = true,
                detail = "从 ${hit.packageName} (${File(hit.sourcePath).name}) 成功提取 ${hit.params.gameBiz} authkey"
            )
            hit
        }.onFailure {
            recordLog("自动提取抽卡链接", false, it.message ?: "提取失败")
        }
    }

    // -------------------------------------------------------------------------
    // Capability 2: Cross-directory 3D Model Collector & Screenshot Backup
    // -------------------------------------------------------------------------

    suspend fun collect3DModelsToDropDir(
        model3DRepository: Model3DRepository,
        characterNameById: Map<Int, String>,
        includeAllZips: Boolean = false
    ): Result<ModelCollectResult> = withContext(Dispatchers.IO) {
        runCatching {
            requireReady()
            val dropDir = modelDropDir ?: error("应用外部导入目录不可用")
            dropDir.mkdirs()

            val knownNames = characterNameById.values.map { it.lowercase(Locale.ROOT) }.filter { it.isNotBlank() }
            val knownIds = characterNameById.keys.map { it.toString() }

            var scannedDirs = 0
            val copiedFiles = mutableListOf<String>()
            val seenNames = mutableSetOf<String>()

            for (dirPath in MODEL_SEARCH_DIRS) {
                val entries = executor.listDir(dirPath)
                if (entries.isEmpty()) continue
                scannedDirs++
                for (entry in entries) {
                    if (entry.isDir || entry.size <= 0L) continue
                    if (!isCandidate3DModelFile(entry, knownNames, knownIds, includeAllZips)) continue
                    if (!seenNames.add(entry.name)) continue

                    val target = File(dropDir, entry.name)
                    val copied = executor.copyFile(entry.path, target.absolutePath)
                    if (copied) {
                        copiedFiles += entry.name
                    }
                }
            }

            val boundCount = if (copiedFiles.isNotEmpty() || dropDir.listFiles()?.isNotEmpty() == true) {
                model3DRepository.scanDropFolder(characterNameById).getOrDefault(0)
            } else {
                0
            }

            val summary = if (copiedFiles.isEmpty()) {
                "已扫描 $scannedDirs 个下载/QQ/微信目录，未发现新的 3D 模型文件"
            } else {
                "已归集 ${copiedFiles.size} 个模型文件，自动匹配绑定 $boundCount 个角色"
            }
            recordLog("跨目录归集 3D 模型", true, summary)
            ModelCollectResult(scannedDirs, copiedFiles, boundCount)
        }.onFailure {
            recordLog("跨目录归集 3D 模型", false, it.message ?: "归集失败")
        }
    }

    suspend fun backupGenshinScreenshots(
        preferredPackage: String? = null
    ): Result<ScreenshotBackupResult> = withContext(Dispatchers.IO) {
        runCatching {
            requireReady()
            val destDir = "/sdcard/Pictures/TeyvatCompanion/GenshinShots"
            executor.execShell("mkdir -p ${shellQuote(destDir)}", 5_000L)

            val existing = executor.listDir(destDir).map { it.name }.toSet()
            val sourceDirs = buildList {
                add("/sdcard/DCIM/GenshinImpact")
                val pkgs = buildList {
                    if (!preferredPackage.isNullOrBlank()) add(preferredPackage)
                    KNOWN_CLIENTS.forEach { if (it.packageName !in this) add(it.packageName) }
                }
                pkgs.forEach { pkg ->
                    add("/sdcard/Android/data/$pkg/files/ScreenShot")
                    add("/sdcard/Android/data/$pkg/files/GenshinImpact_Data/ScreenShot")
                }
            }

            var scanned = 0
            var copied = 0
            for (srcDir in sourceDirs) {
                val entries = executor.listDir(srcDir)
                for (entry in entries) {
                    if (entry.isDir) continue
                    val ext = entry.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                    if (ext !in SCREENSHOT_EXTS) continue
                    scanned++
                    if (entry.name in existing) continue
                    val dstPath = "$destDir/${entry.name}"
                    if (executor.copyFile(entry.path, dstPath)) {
                        copied++
                    }
                }
            }

            if (copied > 0) {
                executor.execShell(
                    "am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d ${shellQuote("file://$destDir")}",
                    5_000L
                )
            }

            recordLog(
                action = "备份原神截图",
                success = true,
                detail = "扫描 $scanned 张截图，新归档 $copied 张到 Pictures/TeyvatCompanion/GenshinShots"
            )
            ScreenshotBackupResult(scanned, copied, destDir)
        }.onFailure {
            recordLog("备份原神截图", false, it.message ?: "备份失败")
        }
    }

    // -------------------------------------------------------------------------
    // Capability 3: One-Tap Genshin Turbo Launch & Restore Normal Mode
    // -------------------------------------------------------------------------

    suspend fun launchGenshinTurbo(options: TurboLaunchOptions): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            requireReady()
            val pkg = options.packageName
            val steps = mutableListOf<String>()

            if (options.extendScreenTimeout) {
                if (!stateStore.getBoolean(KEY_TURBO_ACTIVE, false)) {
                    val curTimeout = executor.execShell("settings get system screen_off_timeout", 5_000L)
                        .stdout.trim().toIntOrNull()
                    if (curTimeout != null && curTimeout in 15_000..1_800_000) {
                        stateStore.putInt(KEY_SAVED_SCREEN_TIMEOUT, curTimeout)
                    }
                }
                val res = executor.execShell("settings put system screen_off_timeout 1800000", 5_000L)
                if (res.isSuccess) steps += "息屏延长至30分钟"
            }

            if (options.enablePerformanceMode) {
                val res = executor.execShell("cmd game mode performance ${shellQuote(pkg)}", 5_000L)
                if (res.isSuccess) {
                    steps += "开启系统性能模式"
                } else {
                    steps += "系统不支持 game mode（已跳过）"
                }
            }

            if (options.trimBackgroundApps) {
                val res = executor.execShell("am kill-all", 6_000L)
                if (res.isSuccess) steps += "释放闲置后台缓存"
            }

            if (options.enableDnd) {
                val res = executor.execShell("cmd notification set_dnd priority", 5_000L)
                if (res.isSuccess) steps += "开启优先勿扰"
            }

            stateStore.putBoolean(KEY_TURBO_ACTIVE, true)
            _turboActive.value = true

            val launchRes = executor.execShell(
                "monkey -p ${shellQuote(pkg)} -c android.intent.category.LAUNCHER 1",
                8_000L
            )
            if (!launchRes.isSuccess) {
                error("拉起客户端失败（请确认已安装 $pkg）：${launchRes.combinedOutput}")
            }
            steps += "已启动 ${clientDisplayName(pkg)}"

            val msg = steps.joinToString(" → ")
            recordLog("满血模式启动原神", true, msg)
            msg
        }.onFailure {
            recordLog("满血模式启动原神", false, it.message ?: "启动失败")
        }
    }

    suspend fun restoreNormalMode(
        packageName: String,
        forceStopGame: Boolean = false
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            requireReady()
            val steps = mutableListOf<String>()

            val savedTimeout = stateStore.getInt(KEY_SAVED_SCREEN_TIMEOUT, 60_000)
            val timeoutRes = executor.execShell("settings put system screen_off_timeout $savedTimeout", 5_000L)
            if (timeoutRes.isSuccess) steps += "息屏恢复为 ${savedTimeout / 1000}s"

            val gmRes = executor.execShell("cmd game mode standard ${shellQuote(packageName)}", 5_000L)
            if (gmRes.isSuccess) steps += "游戏模式恢复标准"

            val dndRes = executor.execShell("cmd notification set_dnd off", 5_000L)
            if (dndRes.isSuccess) steps += "关闭勿扰"

            if (forceStopGame) {
                val stopRes = executor.execShell("am force-stop ${shellQuote(packageName)}", 5_000L)
                if (stopRes.isSuccess) steps += "已彻底结束 ${clientDisplayName(packageName)} 进程"
            }

            stateStore.putBoolean(KEY_TURBO_ACTIVE, false)
            _turboActive.value = false

            val msg = steps.joinToString(" · ").ifBlank { "已恢复日常环境" }
            recordLog("恢复日常模式", true, msg)
            msg
        }.onFailure {
            recordLog("恢复日常模式", false, it.message ?: "恢复失败")
        }
    }

    // -------------------------------------------------------------------------
    // Capability 4: Patch Download Keep-Alive & Story Dialogue Auto-Tap Helper
    // -------------------------------------------------------------------------

    suspend fun setUpdateKeepAlive(
        packageName: String,
        enable: Boolean
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            requireReady()
            val msg = if (enable) {
                if (!stateStore.getBoolean(KEY_KEEP_ALIVE_ACTIVE, false)) {
                    val curStayOn = executor.execShell("settings get global stay_on_while_plugged_in", 5_000L)
                        .stdout.trim().toIntOrNull() ?: 0
                    stateStore.putInt(KEY_SAVED_STAY_ON, curStayOn)
                }
                executor.execShell("dumpsys deviceidle whitelist +${shellQuote(packageName)}", 5_000L)
                executor.execShell("dumpsys deviceidle whitelist +${shellQuote(ownPackageName)}", 5_000L)
                executor.execShell("settings put global stay_on_while_plugged_in 3", 5_000L)
                stateStore.putBoolean(KEY_KEEP_ALIVE_ACTIVE, true)
                _keepAliveActive.value = true
                "已开启更新保活：已加入 Doze 白名单并启用充电防息屏"
            } else {
                val savedStayOn = stateStore.getInt(KEY_SAVED_STAY_ON, 0)
                executor.execShell("dumpsys deviceidle whitelist -${shellQuote(packageName)}", 5_000L)
                executor.execShell("dumpsys deviceidle whitelist -${shellQuote(ownPackageName)}", 5_000L)
                executor.execShell("settings put global stay_on_while_plugged_in $savedStayOn", 5_000L)
                stateStore.putBoolean(KEY_KEEP_ALIVE_ACTIVE, false)
                _keepAliveActive.value = false
                "已关闭更新保活：已移出临时白名单并还原充电息屏策略"
            }
            recordLog(if (enable) "开启更新保活" else "关闭更新保活", true, msg)
            msg
        }.onFailure {
            recordLog("更新保活切换", false, it.message ?: "操作失败")
        }
    }

    suspend fun runStoryAutoTap(
        config: StoryTapConfig,
        onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            requireReady()
            val sizeOut = executor.execShell("wm size", 5_000L).stdout
            val (rawW, rawH) = parseWmSize(sizeOut) ?: (1080 to 2400)
            val (screenW, screenH) = if (config.landscapeMode) {
                maxOf(rawW, rawH) to minOf(rawW, rawH)
            } else {
                minOf(rawW, rawH) to maxOf(rawW, rawH)
            }

            val mainX = kotlin.math.round(screenW * config.xRatio.coerceIn(0.05f, 0.95f)).toInt()
            val mainY = kotlin.math.round(screenH * config.yRatio.coerceIn(0.05f, 0.95f)).toInt()
            val choiceX = kotlin.math.round(screenW * 0.68f).toInt()
            val choiceY = kotlin.math.round(screenH * 0.66f).toInt()
            val total = config.tapCount.coerceIn(1, 300)
            val interval = config.intervalMs.coerceIn(400L, 10_000L)

            recordLog(
                action = "启动剧情自动推进",
                success = true,
                detail = "分辨率 ${screenW}x${screenH}，主点击($mainX,$mainY)，共 $total 轮 / 间隔 ${interval}ms"
            )

            var completed = 0
            for (i in 1..total) {
                val (tx, ty) = if (config.alsoTapChoiceArea && i % 3 == 0) {
                    choiceX to choiceY
                } else {
                    mainX to mainY
                }
                val res = executor.execShell("input tap $tx $ty", 5_000L)
                if (!res.isSuccess) {
                    error("触控输入失败：${res.combinedOutput}")
                }
                completed = i
                onProgress(i, total)
                if (i < total) delay(interval)
            }

            recordLog("剧情自动推进完成", true, "已完成 $completed/$total 次系统级触控点击")
            Result.success(completed)
        } catch (ce: CancellationException) {
            recordLog("剧情自动推进已停止", true, "用户主动中止任务")
            throw ce
        } catch (t: Throwable) {
            recordLog("剧情自动推进失败", false, t.message ?: "执行失败")
            Result.failure(t)
        }
    }

    // -------------------------------------------------------------------------
    // Capability 5: System Diagnostics, Safe Temp Cache Cleanup & QR Assist
    // -------------------------------------------------------------------------

    suspend fun collectDiagnostics(targetPackage: String): Result<DeviceDiagnostics> = withContext(Dispatchers.IO) {
        runCatching {
            requireReady()
            val clients = detectInstalledClients().getOrDefault(_detectedClients.value)
            val batteryOut = executor.execShell("dumpsys battery", 5_000L).stdout
            val (level, tempC, charging) = parseBatteryDump(batteryOut)

            val wmOut = executor.execShell("wm size", 5_000L).stdout
            val (w, h) = parseWmSize(wmOut) ?: (0 to 0)

            val focusOut = executor.execShell(
                "dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity' | head -n 2",
                5_000L
            ).stdout
            val fgPkg = parseForegroundPackage(focusOut)

            val memOut = executor.execShell(
                "dumpsys meminfo ${shellQuote(targetPackage)} | grep -m1 'TOTAL PSS:'",
                6_000L
            ).stdout
            val memMb = parseMeminfoTotalPssMb(memOut)

            val diag = DeviceDiagnostics(
                batteryLevel = level,
                batteryTempC = tempC,
                isCharging = charging,
                screenWidth = w,
                screenHeight = h,
                foregroundPackage = fgPkg,
                genshinRunningMemMb = memMb,
                installedClients = clients
            )
            recordLog(
                action = "设备与原神状态诊断",
                success = true,
                detail = "电量 ${level}% (${String.format(Locale.US, "%.1f", tempC)}°C) · 屏幕 ${w}x${h} · 内存 ${memMb}MB"
            )
            diag
        }.onFailure {
            recordLog("设备与原神状态诊断", false, it.message ?: "诊断失败")
        }
    }

    suspend fun cleanSafeTempCache(
        packageName: String,
        includeMiyoushe: Boolean = true
    ): Result<CacheCleanResult> = withContext(Dispatchers.IO) {
        runCatching {
            requireReady()
            val cacheDirs = mutableListOf("/sdcard/Android/data/$packageName/cache")
            if (includeMiyoushe) {
                cacheDirs += "/sdcard/Android/data/com.mihoyo.hyperion/cache"
            }

            var totalFreedKb = 0L
            val cleaned = mutableListOf<String>()
            for (dir in cacheDirs) {
                val duBefore = executor.execShell("du -sk ${shellQuote(dir)} 2>/dev/null", 6_000L)
                    .stdout.trim().split(Regex("\\s+")).firstOrNull()?.toLongOrNull() ?: 0L
                if (duBefore <= 0L) continue
                // Only clear contents inside cache/, never touch files/ game data
                val rmRes = executor.execShell("rm -rf ${shellQuote(dir)}/* 2>/dev/null", 10_000L)
                if (rmRes.isSuccess) {
                    val duAfter = executor.execShell("du -sk ${shellQuote(dir)} 2>/dev/null", 6_000L)
                        .stdout.trim().split(Regex("\\s+")).firstOrNull()?.toLongOrNull() ?: 0L
                    totalFreedKb += (duBefore - duAfter).coerceAtLeast(0L)
                    cleaned += dir
                }
            }

            val freedLabel = formatKb(totalFreedKb)
            recordLog(
                action = "安全清理临时缓存",
                success = true,
                detail = "仅清理 cache/ 临时文件（不触碰游戏资源包），共释放 $freedLabel"
            )
            CacheCleanResult(packageName, totalFreedKb, cleaned)
        }.onFailure {
            recordLog("安全清理临时缓存", false, it.message ?: "清理失败")
        }
    }

    suspend fun assistMiyousheQrLaunch(savedFileName: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            requireReady()
            val fileUri = "file:///sdcard/Pictures/TeyvatCompanion/$savedFileName"
            executor.execShell(
                "am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d ${shellQuote(fileUri)}",
                5_000L
            )
            val launch = executor.execShell(
                "monkey -p com.mihoyo.hyperion -c android.intent.category.LAUNCHER 1",
                6_000L
            )
            if (!launch.isSuccess) {
                error("未能拉起米游社 App：${launch.combinedOutput}")
            }
            val msg = "已刷新系统相册索引并拉起米游社，直接点「扫一扫 → 相册」即可识别最新二维码"
            recordLog("Shizuku 扫码登录辅助", true, msg)
            msg
        }.onFailure {
            recordLog("Shizuku 扫码登录辅助", false, it.message ?: "操作失败")
        }
    }

    companion object {
        private const val KEY_TURBO_ACTIVE = "turbo_active"
        private const val KEY_SAVED_SCREEN_TIMEOUT = "saved_screen_timeout"
        private const val KEY_KEEP_ALIVE_ACTIVE = "keep_alive_active"
        private const val KEY_SAVED_STAY_ON = "saved_stay_on"

        val KNOWN_CLIENTS = listOf(
            GenshinClientInfo("com.miHoYo.Yuanshen", "原神（官服）", "天空岛"),
            GenshinClientInfo("com.miHoYo.ys.bilibili", "原神（B服）", "世界树"),
            GenshinClientInfo("com.miHoYo.GenshinImpact", "Genshin Impact", "国际服"),
            GenshinClientInfo("com.miHoYo.cloudgames.ys", "云·原神", "云游戏")
        )

        val MODEL_SEARCH_DIRS = listOf(
            "/sdcard/Download",
            "/sdcard/Download/QuarkDownloads",
            "/sdcard/Download/Browser",
            "/sdcard/Android/data/com.tencent.mobileqq/Tencent/QQfile_recv",
            "/sdcard/Android/data/com.tencent.mm/MicroMsg/Download",
            "/sdcard/Android/data/org.telegram.messenger/files/Telegram/Telegram Documents"
        )

        private val DIRECT_3D_EXTS = setOf("glb", "gltf", "vrm", "pmx")
        private val SCREENSHOT_EXTS = setOf("png", "jpg", "jpeg", "webp")
        private val MODEL_ZIP_KEYWORDS = listOf("pmx", "mmd", "glb", "vrm", "genshin", "原神", "模型", "aplaybox", "模之屋")

        fun clientDisplayName(pkg: String): String =
            KNOWN_CLIENTS.firstOrNull { it.packageName == pkg }?.displayName ?: pkg

        fun shellQuote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"

        internal fun extractLatestGachaUrl(rawText: String): Pair<String, GachaAuthParams>? {
            if (rawText.isBlank()) return null
            val urlRegex = Regex("""https?://[^\s"'<>\x00-\x1f]+""")
            val matches = urlRegex.findAll(rawText)
                .map { it.value.trimEnd('\\', ',', ';', ')', ']') }
                .filter { it.contains("authkey=") && (it.contains("getGachaLog") || it.contains("hk4e") || it.contains("webview_gacha")) }
                .toList()
            for (candidate in matches.asReversed()) {
                val parsed = GachaUrlParser.parse(candidate)
                if (parsed != null) return candidate to parsed
            }
            return null
        }

        internal fun isCandidate3DModelFile(
            entry: RemoteFileEntry,
            knownNamesLower: List<String>,
            knownIds: List<String>,
            includeAllZips: Boolean
        ): Boolean {
            val ext = entry.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            if (ext in DIRECT_3D_EXTS) return true
            if (ext != "zip") return false
            if (includeAllZips) return true
            val lower = entry.name.lowercase(Locale.ROOT)
            if (MODEL_ZIP_KEYWORDS.any { lower.contains(it) }) return true
            if (knownNamesLower.any { lower.contains(it) }) return true
            if (knownIds.any { lower.contains(it) }) return true
            return false
        }

        internal fun parseWmSize(output: String): Pair<Int, Int>? {
            val overrideMatch = Regex("""Override size:\s*(\d+)x(\d+)""").find(output)
            val match = overrideMatch ?: Regex("""Physical size:\s*(\d+)x(\d+)""").find(output)
                ?: return null
            val w = match.groupValues[1].toIntOrNull() ?: return null
            val h = match.groupValues[2].toIntOrNull() ?: return null
            return w to h
        }

        internal fun parseBatteryDump(output: String): Triple<Int, Float, Boolean> {
            val level = Regex("""(?m)^\s*level:\s*(\d+)""").find(output)
                ?.groupValues?.get(1)?.toIntOrNull() ?: -1
            val tempRaw = Regex("""(?m)^\s*temperature:\s*(\d+)""").find(output)
                ?.groupValues?.get(1)?.toIntOrNull() ?: -1
            val tempC = if (tempRaw >= 0) tempRaw / 10f else -1f
            val status = Regex("""(?m)^\s*status:\s*(\d+)""").find(output)
                ?.groupValues?.get(1)?.toIntOrNull() ?: -1
            val charging = status == 2 || status == 5
            return Triple(level, tempC, charging)
        }

        internal fun parseVersionName(output: String): String {
            return Regex("""versionName=([^\s]+)""").find(output)?.groupValues?.get(1).orEmpty()
        }

        internal fun parseForegroundPackage(output: String): String {
            return Regex("""([a-zA-Z0-9_]+(?:\.[a-zA-Z0-9_]+)+)/""").find(output)
                ?.groupValues?.get(1).orEmpty()
        }

        internal fun parseMeminfoTotalPssMb(output: String): Int {
            val kb = Regex("""TOTAL PSS:\s*(\d+)""").find(output)
                ?.groupValues?.get(1)?.toLongOrNull() ?: return 0
            return (kb / 1024L).toInt()
        }

        internal fun formatKb(kb: Long): String = when {
            kb >= 1024L * 1024L -> String.format(Locale.US, "%.2f GB", kb / (1024.0 * 1024.0))
            kb >= 1024L -> String.format(Locale.US, "%.1f MB", kb / 1024.0)
            else -> "$kb KB"
        }
    }
}
