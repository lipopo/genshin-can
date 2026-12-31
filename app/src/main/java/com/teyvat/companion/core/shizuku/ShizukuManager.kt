package com.teyvat.companion.core.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import com.teyvat.companion.BuildConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import rikka.shizuku.Shizuku

enum class ShizukuAvailability {
    NOT_INSTALLED,
    NOT_RUNNING,
    UNSUPPORTED_VERSION,
    UNAUTHORIZED,
    READY_ADB,
    READY_ROOT
}

data class ShizukuStatus(
    val availability: ShizukuAvailability = ShizukuAvailability.NOT_RUNNING,
    val privilegeUid: Int = -1,
    val shizukuVersion: Int = -1,
    val serviceBound: Boolean = false,
    val detail: String = "尚未检测到 Shizuku 服务"
) {
    val isReady: Boolean
        get() = availability == ShizukuAvailability.READY_ADB || availability == ShizukuAvailability.READY_ROOT

    val badgeLabel: String
        get() = when (availability) {
            ShizukuAvailability.READY_ROOT -> "已授权 · Root (UID 0)"
            ShizukuAvailability.READY_ADB -> "已授权 · ADB Shell (UID 2000)"
            ShizukuAvailability.UNAUTHORIZED -> "待授权"
            ShizukuAvailability.NOT_RUNNING -> "未运行"
            ShizukuAvailability.NOT_INSTALLED -> "未安装"
            ShizukuAvailability.UNSUPPORTED_VERSION -> "版本过低"
        }
}

data class ShellResult(
    val exitCode: Int,
    val stdout: String = "",
    val stderr: String = "",
    val durationMs: Long = 0L
) {
    val isSuccess: Boolean get() = exitCode == 0
    val combinedOutput: String
        get() = buildString {
            if (stdout.isNotBlank()) append(stdout.trim())
            if (stderr.isNotBlank()) {
                if (isNotEmpty()) append('\n')
                append(stderr.trim())
            }
        }
}

data class RemoteFileEntry(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val size: Long,
    val lastModified: Long
)

interface ShizukuExecutor {
    val status: StateFlow<ShizukuStatus>
    fun refreshStatus(): ShizukuStatus
    fun requestPermission(): Boolean
    fun openShizukuApp(): Boolean
    suspend fun execShell(command: String, timeoutMs: Long = 15_000L): ShellResult
    suspend fun readTextFile(path: String, maxBytes: Int = 256 * 1024): String
    suspend fun listDir(path: String): List<RemoteFileEntry>
    suspend fun copyFile(srcPath: String, dstPath: String): Boolean
    suspend fun gamepadConnect(): Boolean = false
    suspend fun gamepadDisconnect() {}
    suspend fun gamepadIsConnected(): Boolean = false
    suspend fun gamepadSetState(
        lx: Float = 0f,
        ly: Float = 0f,
        rx: Float = 0f,
        ry: Float = 0f,
        lt: Float = 0f,
        rt: Float = 0f,
        dpad: Int = UhidVirtualGamepad.DPAD_CENTER,
        buttonsMask: Int = 0
    ): Boolean = false
    suspend fun gamepadReset(): Boolean = false
    suspend fun captureScreenBase64Jpeg(maxWidth: Int = 960, quality: Int = 78): String = ""
}

class ShizukuManager(private val context: Context) : ShizukuExecutor {

    private val _status = MutableStateFlow(ShizukuStatus())
    override val status: StateFlow<ShizukuStatus> = _status.asStateFlow()

    private val bindMutex = Mutex()
    @Volatile
    private var boundService: IShizukuShellService? = null
    @Volatile
    private var pendingConnection: CompletableDeferred<IShizukuShellService?>? = null

    private val userServiceArgs: Shizuku.UserServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(context.packageName, ShizukuShellUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("shizuku_shell")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
            .tag("teyvat_shizuku_shell_v1")
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val iface = if (service != null && service.pingBinder()) {
                IShizukuShellService.Stub.asInterface(service)
            } else {
                null
            }
            boundService = iface
            pendingConnection?.complete(iface)
            pendingConnection = null
            refreshStatus()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            boundService = null
            pendingConnection?.complete(null)
            pendingConnection = null
            refreshStatus()
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshStatus()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        boundService = null
        pendingConnection?.complete(null)
        pendingConnection = null
        refreshStatus()
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, _ ->
        if (requestCode == SHIZUKU_PERMISSION_REQUEST_CODE) {
            refreshStatus()
        }
    }

    init {
        runCatching {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionResultListener)
        }
        refreshStatus()
    }

    override fun refreshStatus(): ShizukuStatus {
        val computed = computeStatus()
        _status.value = computed
        return computed
    }

    private fun computeStatus(): ShizukuStatus {
        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!binderAlive) {
            val installed = isShizukuInstalled()
            return if (installed) {
                ShizukuStatus(
                    availability = ShizukuAvailability.NOT_RUNNING,
                    detail = "已安装 Shizuku，但后台服务尚未启动（请先在 Shizuku App 中通过无线调试或 Root 启动）"
                )
            } else {
                ShizukuStatus(
                    availability = ShizukuAvailability.NOT_INSTALLED,
                    detail = "未检测到 Shizuku / Sui。安装并启动 Shizuku 后可解锁免 Root 系统级自动化能力"
                )
            }
        }

        val preV11 = runCatching { Shizuku.isPreV11() }.getOrDefault(true)
        val version = runCatching { Shizuku.getVersion() }.getOrDefault(-1)
        if (preV11) {
            return ShizukuStatus(
                availability = ShizukuAvailability.UNSUPPORTED_VERSION,
                shizukuVersion = version,
                detail = "当前 Shizuku 版本过旧（API v$version），请升级至 Shizuku v11+"
            )
        }

        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        val uid = runCatching { Shizuku.getUid() }.getOrDefault(-1)

        if (!granted) {
            return ShizukuStatus(
                availability = ShizukuAvailability.UNAUTHORIZED,
                privilegeUid = uid,
                shizukuVersion = version,
                detail = "Shizuku 正在运行（API v$version），点击「申请授权」后即可启用全部自动化功能"
            )
        }

        val isRoot = uid == 0
        return ShizukuStatus(
            availability = if (isRoot) ShizukuAvailability.READY_ROOT else ShizukuAvailability.READY_ADB,
            privilegeUid = uid,
            shizukuVersion = version,
            serviceBound = boundService?.asBinder()?.pingBinder() == true,
            detail = if (isRoot) {
                "Shizuku Root 特权就绪（UID 0 · API v$version）"
            } else {
                "Shizuku ADB Shell 特权就绪（UID $uid · API v$version）"
            }
        )
    }

    private fun isShizukuInstalled(): Boolean {
        return runCatching {
            context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            true
        }.getOrDefault(false)
    }

    override fun requestPermission(): Boolean {
        val current = refreshStatus()
        if (current.isReady) return true
        if (current.availability != ShizukuAvailability.UNAUTHORIZED) return false
        return runCatching {
            Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
            true
        }.getOrDefault(false)
    }

    override fun openShizukuApp(): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    private suspend fun ensureService(): IShizukuShellService? = withContext(Dispatchers.IO) {
        val existing = boundService
        if (existing != null && runCatching { existing.asBinder().pingBinder() }.getOrDefault(false)) {
            return@withContext existing
        }
        val st = refreshStatus()
        if (!st.isReady) return@withContext null

        bindMutex.withLock {
            val recheck = boundService
            if (recheck != null && runCatching { recheck.asBinder().pingBinder() }.getOrDefault(false)) {
                return@withLock recheck
            }
            // A package update can leave a service record with no live binder. Recreate only
            // our own non-daemon service, once, without restarting the device-wide server.
            repeat(2) { attempt ->
                val deferred = CompletableDeferred<IShizukuShellService?>()
                pendingConnection = deferred
                val service = try {
                    if (runCatching { Shizuku.bindUserService(userServiceArgs, serviceConnection) }.isFailure)
                        return@withLock null
                    withTimeoutOrNull(4_000L) { deferred.await() }
                } finally {
                    if (pendingConnection === deferred) pendingConnection = null
                }
                val live = service ?: boundService
                if (live != null && runCatching { live.asBinder().pingBinder() }.getOrDefault(false))
                    return@withLock live
                if (attempt == 0) {
                    android.util.Log.w("TeyvatBrain", "shizuku_rebind: 服务绑定超时，重建本应用连接")
                    runCatching { Shizuku.unbindUserService(userServiceArgs, serviceConnection, true) }
                    kotlinx.coroutines.delay(300)
                }
            }
            null
        }
    }

    override suspend fun execShell(command: String, timeoutMs: Long): ShellResult = withContext(Dispatchers.IO) {
        val svc = ensureService()
            ?: return@withContext ShellResult(
                exitCode = -1,
                stderr = "Shizuku 特权服务未就绪，请确认 Shizuku 已运行并授予本应用权限"
            )
        runCatching {
            val raw = svc.execShell(command, timeoutMs)
            parseShellResult(raw)
        }.getOrElse { err ->
            ShellResult(exitCode = -1, stderr = "执行异常: ${err.message}")
        }
    }

    override suspend fun readTextFile(path: String, maxBytes: Int): String = withContext(Dispatchers.IO) {
        val svc = ensureService() ?: return@withContext ""
        runCatching { svc.readTextFile(path, maxBytes).orEmpty() }.getOrDefault("")
    }

    override suspend fun listDir(path: String): List<RemoteFileEntry> = withContext(Dispatchers.IO) {
        val svc = ensureService() ?: return@withContext emptyList()
        val raw = runCatching { svc.listDir(path).orEmpty() }.getOrDefault("[]")
        parseRemoteFileList(raw)
    }

    override suspend fun copyFile(srcPath: String, dstPath: String): Boolean = withContext(Dispatchers.IO) {
        val svc = ensureService() ?: return@withContext false
        runCatching { svc.copyFile(srcPath, dstPath) }.getOrDefault(false)
    }

    override suspend fun gamepadConnect(): Boolean = withContext(Dispatchers.IO) {
        val svc = ensureService() ?: return@withContext false
        runCatching { svc.gamepadConnect() }.getOrDefault(false)
    }

    override suspend fun gamepadDisconnect() = withContext(Dispatchers.IO) {
        val svc = ensureService() ?: return@withContext
        runCatching { svc.gamepadDisconnect() }
        Unit
    }

    override suspend fun gamepadIsConnected(): Boolean = withContext(Dispatchers.IO) {
        val svc = ensureService() ?: return@withContext false
        runCatching { svc.gamepadIsConnected() }.getOrDefault(false)
    }

    override suspend fun gamepadSetState(
        lx: Float,
        ly: Float,
        rx: Float,
        ry: Float,
        lt: Float,
        rt: Float,
        dpad: Int,
        buttonsMask: Int
    ): Boolean = withContext(Dispatchers.IO) {
        val svc = ensureService() ?: return@withContext false
        runCatching { svc.gamepadSetState(lx, ly, rx, ry, lt, rt, dpad, buttonsMask) }.getOrDefault(false)
    }

    override suspend fun gamepadReset(): Boolean = withContext(Dispatchers.IO) {
        val svc = ensureService() ?: return@withContext false
        runCatching { svc.gamepadReset() }.getOrDefault(false)
    }

    override suspend fun captureScreenBase64Jpeg(maxWidth: Int, quality: Int): String = withContext(Dispatchers.IO) {
        val svc = ensureService() ?: return@withContext ""
        runCatching { svc.captureScreenBase64Jpeg(maxWidth, quality).orEmpty() }.getOrDefault("")
    }

    fun shutdown() {
        runCatching {
            Shizuku.unbindUserService(userServiceArgs, serviceConnection, true)
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
            Shizuku.removeRequestPermissionResultListener(permissionResultListener)
        }
        boundService = null
    }

    companion object {
        const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        const val SHIZUKU_PERMISSION_REQUEST_CODE = 0x5459

        internal fun parseShellResult(rawJson: String?): ShellResult {
            if (rawJson.isNullOrBlank()) return ShellResult(exitCode = -1, stderr = "空响应")
            return runCatching {
                val obj = Json.parseToJsonElement(rawJson).jsonObject
                ShellResult(
                    exitCode = obj["exitCode"]?.jsonPrimitive?.intOrNull ?: -1,
                    stdout = obj["stdout"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    stderr = obj["stderr"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    durationMs = obj["durationMs"]?.jsonPrimitive?.longOrNull ?: 0L
                )
            }.getOrElse {
                ShellResult(exitCode = -1, stderr = "结果解析失败: ${it.message}")
            }
        }

        internal fun parseRemoteFileList(rawJson: String?): List<RemoteFileEntry> {
            if (rawJson.isNullOrBlank()) return emptyList()
            return runCatching {
                val arr = Json.parseToJsonElement(rawJson).jsonArray
                arr.mapNotNull { elem ->
                    runCatching {
                        val o = elem.jsonObject
                        RemoteFileEntry(
                            name = o["name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            path = o["path"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            isDir = o["isDir"]?.jsonPrimitive?.booleanOrNull ?: false,
                            size = o["size"]?.jsonPrimitive?.longOrNull ?: 0L,
                            lastModified = o["lastModified"]?.jsonPrimitive?.longOrNull ?: 0L
                        )
                    }.getOrNull()
                }
            }.getOrDefault(emptyList())
        }
    }
}
