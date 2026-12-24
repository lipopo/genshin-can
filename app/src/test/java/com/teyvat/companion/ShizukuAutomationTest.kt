package com.teyvat.companion

import com.teyvat.companion.core.shizuku.RemoteFileEntry
import com.teyvat.companion.core.shizuku.ShellResult
import com.teyvat.companion.core.shizuku.ShizukuAvailability
import com.teyvat.companion.core.shizuku.ShizukuExecutor
import com.teyvat.companion.core.shizuku.ShizukuManager
import com.teyvat.companion.core.shizuku.ShizukuStatus
import com.teyvat.companion.data.repository.InMemoryAutomationStateStore
import com.teyvat.companion.data.repository.Model3DRepository
import com.teyvat.companion.data.repository.ShizukuAutomationRepository
import com.teyvat.companion.data.repository.StoryTapConfig
import com.teyvat.companion.data.repository.TurboLaunchOptions
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

private class FakeShizukuExecutor(
    initialStatus: ShizukuStatus = ShizukuStatus(
        availability = ShizukuAvailability.READY_ADB,
        privilegeUid = 2000,
        shizukuVersion = 13,
        serviceBound = true,
        detail = "Test ADB ready"
    )
) : ShizukuExecutor {

    private val _status = MutableStateFlow(initialStatus)
    override val status: StateFlow<ShizukuStatus> = _status

    val executedCommands = mutableListOf<String>()
    val copiedPairs = mutableListOf<Pair<String, String>>()

    var shellHandler: (String) -> ShellResult = { ShellResult(0, "") }
    var fileTextMap = mutableMapOf<String, String>()
    var dirListingMap = mutableMapOf<String, List<RemoteFileEntry>>()
    var copyHandler: (String, String) -> Boolean = { src, dst ->
        val srcFile = File(src)
        val dstFile = File(dst)
        dstFile.parentFile?.mkdirs()
        if (srcFile.exists()) {
            srcFile.copyTo(dstFile, overwrite = true)
        } else {
            dstFile.writeBytes(byteArrayOf(0x67, 0x6C, 0x54, 0x46)) // "glTF" magic
        }
        true
    }

    override fun refreshStatus(): ShizukuStatus = _status.value
    override fun requestPermission(): Boolean = _status.value.isReady
    override fun openShizukuApp(): Boolean = true

    override suspend fun execShell(command: String, timeoutMs: Long): ShellResult {
        executedCommands += command
        return shellHandler(command)
    }

    override suspend fun readTextFile(path: String, maxBytes: Int): String {
        return fileTextMap[path].orEmpty()
    }

    override suspend fun listDir(path: String): List<RemoteFileEntry> {
        return dirListingMap[path].orEmpty()
    }

    override suspend fun copyFile(srcPath: String, dstPath: String): Boolean {
        copiedPairs += (srcPath to dstPath)
        return copyHandler(srcPath, dstPath)
    }
}

class ShizukuAutomationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun extractsLatestGachaAuthUrlFromBinaryMixedGameCache() = runTest {
        val fake = FakeShizukuExecutor()
        val cachePath = "/sdcard/Android/data/com.miHoYo.Yuanshen/files/webCaches/Cache/Cache_Data/data_2"
        val oldUrl = "https://public-operation-hk4e.mihoyo.com/gacha_info/api/getGachaLog?authkey_ver=1&sign_type=2&game_biz=hk4e_cn&authkey=OLD_KEY_111"
        val newUrl = "https://public-operation-hk4e.mihoyo.com/gacha_info/api/getGachaLog?authkey_ver=1&sign_type=2&game_biz=hk4e_cn&authkey=NEW_KEY_999&lang=zh-cn"

        fake.shellHandler = { cmd ->
            when {
                cmd.startsWith("find ") && cmd.contains("com.miHoYo.Yuanshen") -> ShellResult(0, "$cachePath\n")
                cmd.startsWith("grep ") -> ShellResult(0, "") // force fallback to readTextFile
                else -> ShellResult(0, "")
            }
        }
        fake.fileTextMap[cachePath] = "\u0000noise\u0001$oldUrl\u0000morebinary\u0002$newUrl\u0000tail"

        val repo = ShizukuAutomationRepository(
            executor = fake,
            ownPackageName = "com.teyvat.companion",
            modelDropDir = tempFolder.newFolder("drop"),
            stateStore = InMemoryAutomationStateStore()
        )

        val result = repo.extractGachaUrlFromGameCache("com.miHoYo.Yuanshen")
        assertTrue(result.isSuccess)
        val extracted = result.getOrThrow()
        assertEquals("com.miHoYo.Yuanshen", extracted.packageName)
        assertEquals("NEW_KEY_999", extracted.params.authkey)
        assertEquals("hk4e_cn", extracted.params.gameBiz)
        assertTrue(repo.logs.value.first().success)
    }

    @Test
    fun rejectsAutomationWhenShizukuUnauthorized() = runTest {
        val fake = FakeShizukuExecutor(
            ShizukuStatus(
                availability = ShizukuAvailability.UNAUTHORIZED,
                detail = "待授权"
            )
        )
        val repo = ShizukuAutomationRepository(
            executor = fake,
            ownPackageName = "com.teyvat.companion",
            modelDropDir = tempFolder.newFolder("drop_unauth"),
            stateStore = InMemoryAutomationStateStore()
        )

        val result = repo.extractGachaUrlFromGameCache()
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("Shizuku 未就绪"))
    }

    @Test
    fun collects3DModelsFromQqAndDownloadAndAutoBindsCharacter() = runTest {
        val fake = FakeShizukuExecutor()
        val dropDir = tempFolder.newFolder("models_drop")
        val modelsRoot = tempFolder.newFolder("models_root")

        val qqDir = "/sdcard/Android/data/com.tencent.mobileqq/Tencent/QQfile_recv"
        fake.dirListingMap[qqDir] = listOf(
            RemoteFileEntry("芙宁娜.glb", "$qqDir/芙宁娜.glb", isDir = false, size = 1024L, lastModified = 1000L),
            RemoteFileEntry("notes.txt", "$qqDir/notes.txt", isDir = false, size = 128L, lastModified = 1000L),
            RemoteFileEntry("random_archive.zip", "$qqDir/random_archive.zip", isDir = false, size = 2048L, lastModified = 1000L)
        )

        val modelRepo = Model3DRepository(
            modelsRootDir = modelsRoot,
            dropImportDir = dropDir,
            httpClient = OkHttpClient(),
            json = Json { ignoreUnknownKeys = true }
        )
        val shizukuRepo = ShizukuAutomationRepository(
            executor = fake,
            ownPackageName = "com.teyvat.companion",
            modelDropDir = dropDir,
            stateStore = InMemoryAutomationStateStore()
        )

        val res = shizukuRepo.collect3DModelsToDropDir(
            model3DRepository = modelRepo,
            characterNameById = mapOf(10000089 to "芙宁娜"),
            includeAllZips = false
        )
        assertTrue(res.isSuccess)
        val summary = res.getOrThrow()
        assertEquals(listOf("芙宁娜.glb"), summary.copiedFiles)
        assertEquals(1, summary.boundCount)
        assertNotNull(modelRepo.getBoundModel(10000089))
        assertEquals("glb", modelRepo.getBoundModel(10000089)?.format)
    }

    @Test
    fun turboLaunchSavesOriginalTimeoutAndRestoreRevertsAllSettings() = runTest {
        val fake = FakeShizukuExecutor()
        fake.shellHandler = { cmd ->
            when {
                cmd == "settings get system screen_off_timeout" -> ShellResult(0, "120000\n")
                else -> ShellResult(0, "ok")
            }
        }
        val stateStore = InMemoryAutomationStateStore()
        val repo = ShizukuAutomationRepository(
            executor = fake,
            ownPackageName = "com.teyvat.companion",
            modelDropDir = tempFolder.newFolder("drop_turbo"),
            stateStore = stateStore
        )

        val launch = repo.launchGenshinTurbo(
            TurboLaunchOptions(
                packageName = "com.miHoYo.Yuanshen",
                enablePerformanceMode = true,
                trimBackgroundApps = true,
                extendScreenTimeout = true,
                enableDnd = true
            )
        )
        assertTrue(launch.isSuccess)
        assertTrue(repo.turboActive.value)
        assertTrue(fake.executedCommands.any { it.contains("settings put system screen_off_timeout 1800000") })
        assertTrue(fake.executedCommands.any { it.contains("cmd game mode performance 'com.miHoYo.Yuanshen'") })
        assertTrue(fake.executedCommands.any { it == "am kill-all" })
        assertTrue(fake.executedCommands.any { it == "cmd notification set_dnd priority" })
        assertTrue(fake.executedCommands.any { it.contains("monkey -p 'com.miHoYo.Yuanshen'") })

        fake.executedCommands.clear()
        val restore = repo.restoreNormalMode("com.miHoYo.Yuanshen", forceStopGame = true)
        assertTrue(restore.isSuccess)
        assertFalse(repo.turboActive.value)
        assertTrue(fake.executedCommands.any { it == "settings put system screen_off_timeout 120000" })
        assertTrue(fake.executedCommands.any { it.contains("cmd game mode standard 'com.miHoYo.Yuanshen'") })
        assertTrue(fake.executedCommands.any { it == "cmd notification set_dnd off" })
        assertTrue(fake.executedCommands.any { it.contains("am force-stop 'com.miHoYo.Yuanshen'") })
    }

    @Test
    fun keepAliveAndStoryAutoTapUseParsedScreenDimensions() = runTest {
        val fake = FakeShizukuExecutor()
        fake.shellHandler = { cmd ->
            when (cmd) {
                "settings get global stay_on_while_plugged_in" -> ShellResult(0, "0\n")
                "wm size" -> ShellResult(0, "Physical size: 1080x2400\nOverride size: 1200x2600\n")
                else -> ShellResult(0, "")
            }
        }
        val repo = ShizukuAutomationRepository(
            executor = fake,
            ownPackageName = "com.teyvat.companion",
            modelDropDir = tempFolder.newFolder("drop_story"),
            stateStore = InMemoryAutomationStateStore()
        )

        // Enable & disable keep-alive
        assertTrue(repo.setUpdateKeepAlive("com.miHoYo.Yuanshen", true).isSuccess)
        assertTrue(repo.keepAliveActive.value)
        assertTrue(fake.executedCommands.any { it.contains("dumpsys deviceidle whitelist +'com.miHoYo.Yuanshen'") })
        assertTrue(fake.executedCommands.any { it == "settings put global stay_on_while_plugged_in 3" })

        assertTrue(repo.setUpdateKeepAlive("com.miHoYo.Yuanshen", false).isSuccess)
        assertFalse(repo.keepAliveActive.value)
        assertTrue(fake.executedCommands.any { it == "settings put global stay_on_while_plugged_in 0" })

        // Story auto-tap: landscape 2600x1200 -> main (2210, 936), choice (1768, 792) on tap #3
        fake.executedCommands.clear()
        val progress = mutableListOf<Pair<Int, Int>>()
        val tapRes = repo.runStoryAutoTap(
            StoryTapConfig(
                tapCount = 3,
                intervalMs = 400L,
                xRatio = 0.85f,
                yRatio = 0.78f,
                alsoTapChoiceArea = true,
                landscapeMode = true
            )
        ) { cur, total -> progress += (cur to total) }

        assertTrue(tapRes.isSuccess)
        assertEquals(3, tapRes.getOrThrow())
        assertEquals(listOf(1 to 3, 2 to 3, 3 to 3), progress)
        val taps = fake.executedCommands.filter { it.startsWith("input tap ") }
        assertEquals(listOf("input tap 2210 936", "input tap 2210 936", "input tap 1768 792"), taps)
    }

    @Test
    fun parsesDiagnosticsAndCleansOnlySafeCacheDirectory() = runTest {
        val fake = FakeShizukuExecutor()
        var cleaned = false
        fake.shellHandler = { cmd ->
            when {
                cmd.startsWith("pm path 'com.miHoYo.Yuanshen'") -> ShellResult(0, "package:/data/app/base.apk")
                cmd.startsWith("dumpsys package 'com.miHoYo.Yuanshen'") -> ShellResult(0, "    versionName=5.4.0_31000\n")
                cmd == "dumpsys battery" -> ShellResult(0, "  level: 82\n  temperature: 365\n  status: 2\n")
                cmd == "wm size" -> ShellResult(0, "Physical size: 1080x2400\n")
                cmd.contains("mResumedActivity") -> ShellResult(0, "  mResumedActivity: ActivityRecord{abc u0 com.miHoYo.Yuanshen/com.miHoYo.GetMobileInfo.MainActivity t42}")
                cmd.contains("dumpsys meminfo") -> ShellResult(0, "        TOTAL PSS:  3145728            TOTAL RSS:  3500000")
                cmd.startsWith("du -sk ") && !cleaned -> ShellResult(0, "51200\t/sdcard/Android/data/com.miHoYo.Yuanshen/cache\n")
                cmd.startsWith("rm -rf ") -> {
                    cleaned = true
                    ShellResult(0, "")
                }
                cmd.startsWith("du -sk ") && cleaned -> ShellResult(0, "1024\t/sdcard/Android/data/com.miHoYo.Yuanshen/cache\n")
                else -> ShellResult(1, "")
            }
        }
        val repo = ShizukuAutomationRepository(
            executor = fake,
            ownPackageName = "com.teyvat.companion",
            modelDropDir = tempFolder.newFolder("drop_diag"),
            stateStore = InMemoryAutomationStateStore()
        )

        val diag = repo.collectDiagnostics("com.miHoYo.Yuanshen").getOrThrow()
        assertEquals(82, diag.batteryLevel)
        assertEquals(36.5f, diag.batteryTempC, 0.01f)
        assertTrue(diag.isCharging)
        assertEquals(1080, diag.screenWidth)
        assertEquals(2400, diag.screenHeight)
        assertEquals("com.miHoYo.Yuanshen", diag.foregroundPackage)
        assertEquals(3072, diag.genshinRunningMemMb)
        assertTrue(diag.installedClients.first { it.packageName == "com.miHoYo.Yuanshen" }.installed)
        assertEquals("5.4.0_31000", diag.installedClients.first { it.packageName == "com.miHoYo.Yuanshen" }.versionName)

        val cleanRes = repo.cleanSafeTempCache("com.miHoYo.Yuanshen", includeMiyoushe = false).getOrThrow()
        assertEquals(50176L, cleanRes.freedKb)
        assertTrue(fake.executedCommands.none { it.contains("/files") && it.startsWith("rm -rf") })
    }

    @Test
    fun parsesShizukuShellResultJsonSafely() {
        val parsed = ShizukuManager.parseShellResult("""{"exitCode":0,"stdout":"hello","stderr":"","durationMs":42}""")
        assertTrue(parsed.isSuccess)
        assertEquals("hello", parsed.stdout)
        assertEquals(42L, parsed.durationMs)
        assertEquals("'a'\"'\"'b'", ShizukuAutomationRepository.shellQuote("a'b"))
    }
}
