package com.teyvat.companion

import com.teyvat.companion.core.shizuku.RemoteFileEntry
import com.teyvat.companion.core.shizuku.ScriptedMapTeleporter
import com.teyvat.companion.core.shizuku.ShellResult
import com.teyvat.companion.core.shizuku.ShizukuAvailability
import com.teyvat.companion.core.shizuku.ShizukuExecutor
import com.teyvat.companion.core.shizuku.ShizukuManager
import com.teyvat.companion.core.shizuku.GenshinFrameFeatures
import com.teyvat.companion.core.shizuku.GuidedJevNavigator
import com.teyvat.companion.core.shizuku.JevActionDecision
import com.teyvat.companion.core.shizuku.JevRlReplayLogger
import com.teyvat.companion.core.shizuku.JevTraversalPolicy
import com.teyvat.companion.core.shizuku.NavPoint
import com.teyvat.companion.core.shizuku.ShizukuStatus
import com.teyvat.companion.core.shizuku.TacticalMode
import com.teyvat.companion.core.shizuku.TeyvatNavigationPlanner
import com.teyvat.companion.core.shizuku.TeyvatTerrainCostGrid
import com.teyvat.companion.core.shizuku.TraversalHelperNode
import com.teyvat.companion.core.shizuku.UhidVirtualGamepad
import com.teyvat.companion.core.shizuku.WaypointTraversalHint
import com.teyvat.companion.data.repository.GamepadActionStep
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

    @Test
    fun encodesUhidXboxGamepadDescriptorAndReportsAccurately() {
        val create2 = UhidVirtualGamepad.buildCreate2Event()
        val buf = java.nio.ByteBuffer.wrap(create2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(11, buf.int) // UHID_CREATE2
        val nameBytes = ByteArray(128).also { buf.get(it) }
        assertTrue(String(nameBytes).startsWith("Xbox Wireless Controller"))
        buf.position(4 + 128 + 64 + 64)
        assertEquals(UhidVirtualGamepad.XBOX_HID_REPORT_DESCRIPTOR.size, buf.short.toInt() and 0xFFFF)
        assertEquals(0x0005, buf.short.toInt() and 0xFFFF) // BUS_BLUETOOTH
        assertEquals(0x045E, buf.int) // Microsoft VID
        assertEquals(0x02FD, buf.int) // Xbox One S BT PID

        // Neutral report
        val neutral = UhidVirtualGamepad.encodeInputReport(0f, 0f, 0f, 0f, 0f, 0f, 0, 0)
        assertEquals(17, neutral.size)
        assertEquals(0x01.toByte(), neutral[0])
        val nBuf = java.nio.ByteBuffer.wrap(neutral).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        nBuf.get() // reportId
        assertEquals(32768, nBuf.short.toInt() and 0xFFFF) // LX center
        assertEquals(32768, nBuf.short.toInt() and 0xFFFF) // LY center
        assertEquals(32768, nBuf.short.toInt() and 0xFFFF) // RX center
        assertEquals(32768, nBuf.short.toInt() and 0xFFFF) // RY center
        assertEquals(0, nBuf.short.toInt() and 0xFFFF)     // LT
        assertEquals(0, nBuf.short.toInt() and 0xFFFF)     // RT
        assertEquals(0, nBuf.get().toInt() and 0xFF)       // D-Pad center
        assertEquals(0, nBuf.short.toInt() and 0xFFFF)     // Buttons
        assertEquals(0, nBuf.get().toInt() and 0xFF)       // AC Back

        // Active movement + camera + triggers + buttons + SELECT (AC Back)
        val mask = UhidVirtualGamepad.BTN_A or UhidVirtualGamepad.BTN_RB or UhidVirtualGamepad.BTN_SELECT
        val active = UhidVirtualGamepad.encodeInputReport(
            lx = -1f, ly = -1f, rx = 1f, ry = 0.5f, lt = 0.5f, rt = 1f,
            dpad = UhidVirtualGamepad.DPAD_UP, buttonsMask = mask
        )
        val aBuf = java.nio.ByteBuffer.wrap(active).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        aBuf.get()
        assertEquals(1, aBuf.short.toInt() and 0xFFFF)     // LX -1.0 -> 1
        assertEquals(1, aBuf.short.toInt() and 0xFFFF)     // LY -1.0 -> 1
        assertEquals(65535, aBuf.short.toInt() and 0xFFFF) // RX +1.0 -> 65535
        assertTrue((aBuf.short.toInt() and 0xFFFF) > 48000) // RY +0.5
        assertTrue((aBuf.short.toInt() and 0xFFFF) in 510..514) // LT 0.5 -> ~512
        assertEquals(1023, aBuf.short.toInt() and 0xFFFF)  // RT 1.0 -> 1023
        assertEquals(UhidVirtualGamepad.DPAD_UP, aBuf.get().toInt() and 0xFF)
        assertEquals(UhidVirtualGamepad.BTN_A or UhidVirtualGamepad.BTN_RB, aBuf.short.toInt() and 0xFFFF)
        assertEquals(1, aBuf.get().toInt() and 0xFF)       // AC Back bit
    }

    @Test
    fun executesGamepadSequenceAndCapturesFrameViaShizuku() = runTest {
        var connected = false
        val states = mutableListOf<String>()
        val fake = object : ShizukuExecutor {
            override val status = MutableStateFlow(ShizukuStatus(ShizukuAvailability.READY_ADB, 2000, 13, true))
            override fun refreshStatus() = status.value
            override fun requestPermission() = true
            override fun openShizukuApp() = true
            override suspend fun execShell(command: String, timeoutMs: Long) = ShellResult(0)
            override suspend fun readTextFile(path: String, maxBytes: Int) = ""
            override suspend fun listDir(path: String) = emptyList<RemoteFileEntry>()
            override suspend fun copyFile(srcPath: String, dstPath: String) = false
            override suspend fun gamepadConnect(): Boolean { connected = true; return true }
            override suspend fun gamepadDisconnect() { connected = false }
            override suspend fun gamepadIsConnected(): Boolean = connected
            override suspend fun gamepadSetState(
                lx: Float, ly: Float, rx: Float, ry: Float, lt: Float, rt: Float, dpad: Int, buttonsMask: Int
            ): Boolean {
                states += "$lx,$ly,$rx,$ry,$buttonsMask"
                return true
            }
            override suspend fun gamepadReset(): Boolean {
                states += "RESET"
                return true
            }
            override suspend fun captureScreenBase64Jpeg(maxWidth: Int, quality: Int): String = "AAAA"
        }

        val repo = ShizukuAutomationRepository(
            executor = fake,
            ownPackageName = "com.teyvat.companion",
            modelDropDir = tempFolder.newFolder("drop_pad"),
            stateStore = InMemoryAutomationStateStore()
        )

        assertTrue(repo.connectVirtualGamepad().isSuccess)
        assertTrue(repo.gamepadConnected.value)

        val steps = listOf(
            GamepadActionStep(lx = 0f, ly = -1f, rx = 0.5f, buttonsMask = UhidVirtualGamepad.BTN_A, durationMs = 40L),
            GamepadActionStep(lx = 0f, ly = -1f, rx = 0f, buttonsMask = UhidVirtualGamepad.BTN_X, durationMs = 40L)
        )
        assertEquals(2, repo.executeGamepadSequence("测试跑图", steps).getOrThrow())
        assertEquals(listOf("0.0,-1.0,0.5,0.0,1", "0.0,-1.0,0.0,0.0,8", "RESET"), states)

        val frame = repo.captureLiveFrame(960, 80).getOrThrow()
        assertEquals("AAAA", frame.base64Jpeg)
        assertTrue(repo.disconnectVirtualGamepad().isSuccess)
        assertFalse(repo.gamepadConnected.value)
    }

    @Test
    fun colabTrainedJevPolicyRunsQuantitativeDecisionsAndSafetyGate() {
        val assetFile = File("src/main/assets/${JevTraversalPolicy.ASSET_PATH}")
        assertTrue("Expected trained Jev v2 policy asset at ${assetFile.absolutePath}", assetFile.exists())
        val policy = JevTraversalPolicy.fromJson(assetFile.readText())
        assertTrue("Expected >= 32D policy (v7.0 is 44D), got ${policy.inDim}", policy.inDim >= 32)

        fun make32(
            bearing: Float = 0f,
            clear: FloatArray = floatArrayOf(0.9f, 0.9f, 0.92f, 0.9f, 0.9f),
            upperWall: Float = 0.05f,
            dropoff: Float = 0.02f,
            wind: Float = 0f,
            water: Float = 0f,
            flow: Float = 0.45f,
            vflow: Float = 0f,
            stuck: Float = 0f,
            interact: Float = 0f,
            stamina: Float = 0.9f,
            eReady: Float = 0f,
            hp: Float = 0.95f,
            openWorld: Float = 1f,
            airborne: Float = 0f,
            gliding: Float = 0f,
            climbing: Float = 0f,
            swimming: Float = 0f,
            combatDanger: Float = 0f,
            glint: Float = 0f,
            undergroundVis: Float = 0f,
            roadL: Float = 0f,
            roadC: Float = 0f,
            roadR: Float = 0f,
            diving: Float = 0f
        ) = floatArrayOf(
            0f, 1f, bearing,
            clear[0], clear[1], clear[2], clear[3], clear[4],
            upperWall, dropoff, wind, 0.2f, water,
            flow, vflow, stuck, interact, stamina, eReady, hp,
            openWorld, airborne, gliding, climbing,
            swimming, combatDanger, glint, undergroundVis,
            roadL, roadC, roadR, diving,
            // 44D v7.0 derived defaults consistent with visual clearance & wall cues
            0f, -1f, 0f, 0f, 0.7f, 0f, 0f,
            0f, 0.5f * (clear[0] + clear[1]), 0.5f * (clear[3] + clear[4]), 0f, 0f,
            // 64D v8.0 derived defaults matching real-device extractor
            upperWall.coerceIn(0f, 1f),
            if (diving >= 0.5f || swimming >= 0.5f) 0.10f else ((1f - upperWall) * clear[2]).coerceIn(0f, 1f),
            clear[2],
            dropoff,
            (((clear[3] + clear[4]) - (clear[0] + clear[1])) * 0.5f).coerceIn(-1f, 1f),
            (1f - 0.5f * (clear[0] + clear[1])).coerceIn(0f, 1f),
            upperWall.coerceIn(0f, 1f),
            (1f - 0.5f * (clear[3] + clear[4])).coerceIn(0f, 1f),
            (0.65f * upperWall + 0.35f * upperWall - 0.30f * clear[2]).coerceIn(0f, 1f),
            0f, 0f, 0f, 0.45f, 0f,
            ((stamina - 0.35f) / 0.45f).coerceIn(0f, 1f),
            (((stamina - 0.30f) / 0.45f).coerceIn(0f, 1f) * (1f - 0.65f * upperWall)).coerceIn(0f, 1f),
            maxOf(upperWall, if (climbing >= 0.5f) 0.90f else 0f).coerceIn(0f, 1f),
            (water * 0.85f).coerceIn(0f, 1f),
            if (diving >= 0.5f || swimming >= 0.5f) 0f else (1f - upperWall).coerceIn(0f, 1f),
            if (hp < 0.30f) 1f else 0f
        )

        // 1. Safety gate when not in open world
        val menuDec = policy.decide(make32(openWorld = 0f, hp = 0f))
        assertEquals(0f, menuDec.rx, 0.001f)
        assertEquals(0f, menuDec.ly, 0.001f)
        assertEquals(0, menuDec.nativeButtonsMask)

        // 2. Open grassland cruising with E-skill ready -> CRUISE_RUN + RB sprint + positive RL Critic stateValue
        val openDec = policy.decide(make32(eReady = 1f))
        assertEquals(TacticalMode.CRUISE_RUN, openDec.mode)
        assertTrue("Expected forward movement ly < -0.7, got ${openDec.ly}", openDec.ly < -0.7f)
        assertTrue("Expected RB sprint active", openDec.sprintRb)
        assertTrue("Expected positive RL Critic V(s) on open road, got ${openDec.stateValue}", openDec.stateValue > 0f)

        // 3. Airborne over cliff drop-off -> DEPLOY_GLIDER + tap A + NO RT skill / NO RB sprint!
        val fallDec = policy.decide(make32(dropoff = 0.45f, airborne = 1f, eReady = 1f))
        assertEquals(TacticalMode.DEPLOY_GLIDER, fallDec.mode)
        assertTrue("Expected A button to deploy Wind Glider", fallDec.jumpA)
        assertFalse("Must NOT fire RT skill while airborne", fallDec.skillRt)
        assertFalse("Must NOT sprint while airborne", fallDec.sprintRb)

        // 4. Already GLIDING -> GLIDE_CRUISE + MUST NOT press A (don't cancel Wind Glider mid-air!)
        val glideDec = policy.decide(make32(bearing = 0.4f, dropoff = 0.5f, gliding = 1f))
        assertEquals(TacticalMode.GLIDE_CRUISE, glideDec.mode)
        assertFalse("Must NOT press A while already gliding", glideDec.jumpA)
        assertTrue("Expected positive steering toward right target while gliding, got ${glideDec.rx}", glideDec.rx > 0.2f)

        // 5. Short climbable ledge (upperWall = 0.18, center blocked, good stamina) -> CLIMB_WALL or jump!
        val shortLedgeDec = policy.decide(
            make32(clear = floatArrayOf(0.35f, 0.35f, 0.30f, 0.35f, 0.35f), upperWall = 0.18f, stamina = 0.85f, climbing = 1f)
        )
        assertEquals(TacticalMode.CLIMB_WALL, shortLedgeDec.mode)

        // 6. Tall sheer cliff (upperWall = 0.80, open on right) -> DETOUR_RIGHT (NOT climb!)
        val tallCliffDec = policy.decide(
            make32(clear = floatArrayOf(0.35f, 0.30f, 0.25f, 0.85f, 0.92f), upperWall = 0.80f, stamina = 0.85f)
        )
        assertEquals(TacticalMode.DETOUR_RIGHT, tallCliffDec.mode)
        assertTrue("Expected strong right detour rx > 0.4, got ${tallCliffDec.rx}", tallCliffDec.rx > 0.4f)

        // 6b. v6.0 Symmetry check: Left vs Right tall cliff detours must be symmetric!
        val tallCliffLeft = policy.decide(
            make32(clear = floatArrayOf(0.92f, 0.85f, 0.25f, 0.30f, 0.35f), upperWall = 0.80f, stamina = 0.85f)
        )
        assertEquals(TacticalMode.DETOUR_LEFT, tallCliffLeft.mode)
        assertTrue("Expected symmetric left detour rx < -0.4, got ${tallCliffLeft.rx}", tallCliffLeft.rx < -0.4f)

        // 6c. v8.0 Climb-Summit vs Tall-Cliff Stamina Gate:
        // Climbing a short ledge at 75% stamina continues climbing; tall cliff at 40% or critical 12% stamina ABORTS!
        val midStamClimb = policy.decide(
            make32(clear = floatArrayOf(0.35f, 0.35f, 0.35f, 0.35f, 0.35f), upperWall = 0.28f, stamina = 0.75f, climbing = 1f)
        )
        assertEquals(TacticalMode.CLIMB_WALL, midStamClimb.mode)
        assertFalse("Must NOT prematurely press B drop on short climb at 75% stamina!", midStamClimb.dropOrAttackB)

        // 7. Climbing with critical low stamina (0.12) -> CLIMB_ABORT_DROP + B drop!
        val lowStamClimb = policy.decide(
            make32(clear = floatArrayOf(0.35f, 0.35f, 0.30f, 0.35f, 0.35f), upperWall = 0.65f, stamina = 0.12f, climbing = 1f)
        )
        assertEquals(TacticalMode.CLIMB_ABORT_DROP, lowStamClimb.mode)
        assertTrue("Expected B button to safely drop off cliff", lowStamClimb.dropOrAttackB)

        // 8. Wind current updraft visible -> RIDE_WIND_CURRENT + tap A!
        val windDec = policy.decide(make32(wind = 0.85f))
        assertEquals(TacticalMode.RIDE_WIND_CURRENT, windDec.mode)
        assertTrue("Expected A button to open glider in Wind Current", windDec.jumpA)

        // 9. Deep-water SWIM_SAFE with low stamina -> SWIM_SAFE + MUST NOT sprint-swim (anti-drowning)!
        val swimLowStam = policy.decide(make32(water = 0.85f, stamina = 0.22f, swimming = 1f))
        assertEquals(TacticalMode.SWIM_SAFE, swimLowStam.mode)
        assertFalse("Must NOT RB fast-swim at low stamina to avoid drowning", swimLowStam.sprintRb)

        // 10. Combat aggro danger -> EVADE_COMBAT + RB sprint evasion!
        val combatDec = policy.decide(make32(combatDanger = 0.85f, stamina = 0.75f))
        assertEquals(TacticalMode.EVADE_COMBAT, combatDec.mode)
        assertTrue("Expected RB sprint active during combat evasion", combatDec.sprintRb)

        // 11. v4 Fontaine DIVE_UNDERWATER with upward depth target (vflow < -0.25) -> DIVE_UNDERWATER + A ascend!
        val diveUp = policy.decide(make32(water = 0.95f, vflow = -0.35f, stamina = 0.75f, diving = 1f))
        assertEquals(TacticalMode.DIVE_UNDERWATER, diveUp.mode)
        assertTrue("Expected A button to ascend underwater", diveUp.jumpA)
        val diveDown = policy.decide(make32(water = 0.95f, vflow = 0.35f, stamina = 0.75f, diving = 1f))
        assertEquals(TacticalMode.DIVE_UNDERWATER, diveDown.mode)
        assertTrue("Expected B button to descend underwater", diveDown.dropOrAttackB)

        // 11. Verify pre-crawled Teyvat v2 multi-layer world map metadata (5 maps, 934 anchors, 596 portals, 750 helpers)
        val mapFile = File("src/main/assets/map/teyvat_world_meta.json")
        assertTrue("Expected pre-crawled Teyvat map metadata asset", mapFile.exists())
        val mapRepo = ShizukuAutomationRepository(
            executor = FakeShizukuExecutor(),
            ownPackageName = "com.teyvat.companion",
            modelDropDir = tempFolder.newFolder("drop_map"),
            stateStore = InMemoryAutomationStateStore(),
            assetTextLoader = { path -> File("src/main/assets/$path").takeIf { it.exists() }?.readText() }
        )
        val summary = mapRepo.loadMapMetaSummary()
        assertTrue("Expected >= 900 nav anchors across 5 maps, got ${summary.navAnchors}", summary.navAnchors >= 900)
        assertTrue("Expected >= 200 underground/submap anchors, got ${summary.undergroundAnchors}", summary.undergroundAnchors >= 200)
        assertTrue("Expected >= 500 layer portals (cave entrances), got ${summary.layerPortals}", summary.layerPortals >= 500)
        assertTrue("Expected >= 500 traversalNodes, got ${summary.traversalNodes}", summary.traversalNodes >= 500)
        assertEquals(5, summary.subMaps)
    }

    @Test
    fun gridAStarPlannerDecidesTeleportVsDirectRunAndHandlesLockedAnchors() {
        val mapFile = File("src/main/assets/${TeyvatNavigationPlanner.ASSET_PATH}")
        assertTrue(mapFile.exists())
        val planner = TeyvatNavigationPlanner.fromJson(mapFile.readText())
        assertTrue("Expected >= 900 anchors, got ${planner.anchors.size}", planner.anchors.size >= 900)
        assertTrue("Expected >= 500 layer portals, got ${planner.layerPortals.size}", planner.layerPortals.size >= 500)

        val dawnWineryStatue = planner.findAnchorById(19)!! // (-173.5, 475.5)
        val falconCoastWp = planner.findAnchorById(15)!!    // (783.0, 353.5)
        val windriseStatue = planner.findAnchorById(13)!!   // (516.5, 404.0)

        // 1. Long distance (Dawn Winery -> wild spot near Windrise Statue, ~690 units): should teleport to Windrise Statue (13)
        val wildNearWindrise = NavPoint(windriseStatue.x + 80f, windriseStatue.y - 40f)
        val farPlan = planner.planRoute(dawnWineryStatue.point, wildNearWindrise, "风起地野外点")
        assertTrue("Expected teleport for 750+ unit route", farPlan.shouldTeleport)
        assertEquals(13, farPlan.teleportAnchor?.id)
        assertTrue(farPlan.waypoints.isNotEmpty())
        assertEquals(wildNearWindrise, farPlan.waypoints.last())

        // 2. Locked nearest anchor fallback: lock Windrise Statue (13) -> planner falls back to next nearest unlocked anchor & A* routes to target!
        val fallbackPlan = planner.planRoute(
            currentPos = dawnWineryStatue.point,
            targetPos = wildNearWindrise,
            targetLabel = "风起地野外点",
            lockedAnchorIds = setOf(13)
        )
        assertTrue("Expected fallback teleport to another unlocked anchor", fallbackPlan.shouldTeleport)
        assertEquals(13, fallbackPlan.skippedLockedNearest?.id)
        assertTrue("Fallback anchor must not be locked 13", fallbackPlan.teleportAnchor?.id != 13)
        assertTrue("Fallback A* path must still end at target", fallbackPlan.waypoints.last() == wildNearWindrise)

        // 3. Short nearby distance (Falcon Coast WP -> Windrise Statue, 271 units <= 280 threshold): direct ground run, no teleport!
        val nearPlan = planner.planRoute(falconCoastWp.point, windriseStatue.point, windriseStatue.displayName)
        assertFalse("Expected direct run without teleport for 271 unit nearby target", nearPlan.shouldTeleport)
        assertEquals(falconCoastWp.point, nearPlan.runOrigin)
        assertTrue(nearPlan.waypoints.isNotEmpty())

        // 4. 3D Multi-Layer Underground Anchor Routing: targeting Fontaine underwater resource -> picks SAME-LAYER underwater anchor!
        val underwaterLumitoile = NavPoint(-4355f, -540f, mapId = 2, layer = 2, z = 2)
        val uwPlan = planner.planRoute(dawnWineryStatue.point, underwaterLumitoile, "莫尔泰区水下幽光星星")
        assertTrue(uwPlan.shouldTeleport)
        assertEquals(2, uwPlan.teleportAnchor?.layer)
        assertTrue("Expected layer switch flag in map", uwPlan.requiresLayerSwitchInMap)

        // 5. 3D Multi-Layer Cross-Layer Cave Portal Routing: if ALL underground anchors are locked, routes Surface -> Cave Portal -> Underground!
        val allUndergroundIds = planner.anchors.filter { it.layer > 0 }.map { it.id }.toSet()
        val undergroundJade = NavPoint(-542f, 906f, mapId = 2, layer = 1)
        val portalPlan = planner.planRoute(
            currentPos = dawnWineryStatue.point,
            targetPos = undergroundJade,
            targetLabel = "地下矿洞夜泊石",
            lockedAnchorIds = allUndergroundIds
        )
        assertNotNull("Expected planner to route via an official cave/passage portal when underground anchors are locked", portalPlan.viaPortal)
        assertTrue(
            "Expected CAVE_PORTAL waypoint in cross-layer path",
            portalPlan.waypoints.any { it.hint == WaypointTraversalHint.CAVE_PORTAL }
        )
        assertEquals(undergroundJade, portalPlan.waypoints.last())

        // 6. Cross-SubMap Routing: Teyvat Surface -> Chasm Underground Mines (mapId=9)!
        val chasmTarget = NavPoint(85f, 118f, mapId = 9, layer = 1)
        val subMapPlan = planner.planRoute(dawnWineryStatue.point, chasmTarget, "层岩地下晶矿")
        assertTrue("Expected sub-map switch flag", subMapPlan.requiresSubMapSwitch)
        assertEquals("层岩巨渊·地下矿区", subMapPlan.targetSubMapName)
        assertEquals(9, subMapPlan.teleportAnchor?.mapId)

        // 7. Multi-Stop Resource Farming Route Planner (风车菊 & 地下夜泊石)
        val windwheelRoute = planner.planMultiStopFarmingRoute("风车菊", windriseStatue.point, maxStops = 4)
        assertEquals(4, windwheelRoute.size)
        val ugJadeRoute = planner.planMultiStopFarmingRoute("夜泊石", dawnWineryStatue.point, maxStops = 3, preferUnderground = true)
        assertEquals(3, ugJadeRoute.size)
        assertTrue("Expected underground Noctilucous Jade stops", ugJadeRoute.any { it.targetPos.layer > 0 })

        // 8. Grid A* detours cleanly around a wall of blocked cells!
        val start = NavPoint(0f, 0f)
        val goal = NavPoint(360f, 0f)
        val wall = (-2..2).map { gy -> 3 to gy }.toSet() // vertical wall at gx=3
        val (detourPath, explored) = planner.runGridAStar(start, goal, blockedCells = wall, cellSize = 60f)
        assertTrue("Expected A* to explore grid cells around wall", explored > 5)
        assertTrue("Expected A* detour to avoid y=0 wall", detourPath.any { kotlin.math.abs(it.y) >= 120f })
        assertEquals(goal, detourPath.last())

        // 9. 2.5D A* actively routes through a Wind Current shortcut across a steep cliff ridge!
        val windPlanner = TeyvatNavigationPlanner(
            anchors = emptyList(),
            traversalNodes = listOf(TraversalHelperNode("wind_current", 180f, 60f))
        )
        val cliffRidge = (-2..2).filter { it != 1 }.map { gy -> 3 to gy }.toSet() // steep cliff ridge everywhere except wind current at (3, 1)
        val (windPath, _) = windPlanner.runGridAStar(start, goal, steepCliffCells = cliffRidge, cellSize = 60f)
        assertTrue(
            "Expected 2.5D A* to select Wind Current vertical shortcut",
            windPath.any { it.hint == WaypointTraversalHint.WIND_CURRENT }
        )

        // 10. World-Map Anchor Constellation GPS Re-Localization accuracy test (simulated Dawn Winery -> Dihua Marsh observation)
        val truePos = NavPoint(-620f, 680f) // Somewhere between Dawn Winery and Stone Gate
        val visibleAnchors = planner.anchors.filter {
            it.isTeleportable && it.mapId == 2 && it.layer == 0 &&
                kotlin.math.hypot(it.x - truePos.x, it.y - truePos.y) in 90f..750f
        }.take(6)
        assertTrue("Expected >= 3 visible anchors for constellation test", visibleAnchors.size >= 3)
        val observedPx = visibleAnchors.map { a ->
            ((a.x - truePos.x) * ScriptedMapTeleporter.DEFAULT_MAP_PX_PER_UNIT_AT_1280 + 3.5f) to
                ((a.y - truePos.y) * ScriptedMapTeleporter.DEFAULT_MAP_PX_PER_UNIT_AT_1280 - 2.0f)
        }
        val driftedPrior = NavPoint(truePos.x + 240f, truePos.y - 180f)
        val gpsFix = ScriptedMapTeleporter.matchConstellationToPosition(observedPx, driftedPrior, planner.anchors)
        assertNotNull("Expected constellation GPS fix", gpsFix)
        assertTrue(
            "Expected GPS fix within 15 units of true position, got err=${gpsFix!!.distanceTo(truePos)}",
            gpsFix.distanceTo(truePos) <= 15f
        )

        // 11. Offline Baked Road/Water Terrain Cost Grid A*: Mondstadt Statue -> Sumeru Statue avoids Dawn Winery Lake & follows Roads!
        val gridFile = File("src/main/assets/${TeyvatTerrainCostGrid.ASSET_PATH}")
        assertTrue("Expected baked terrain cost grid at ${gridFile.absolutePath}", gridFile.exists())
        val terrainGrid = TeyvatTerrainCostGrid.fromBytes(gridFile.readBytes())
        assertNotNull("Expected valid TNAV binary terrain grid", terrainGrid)
        val roadPlanner = TeyvatNavigationPlanner.fromJson(mapFile.readText(), terrainGrid)
        val sumeruStatue = roadPlanner.findAnchorById(28700)!!
        val roadMarathonPlan = roadPlanner.planRoute(
            currentPos = dawnWineryStatue.point,
            targetPos = sumeruStatue.point,
            targetLabel = sumeruStatue.displayName,
            teleportThresholdUnits = 1_000_000f
        )
        assertFalse(roadMarathonPlan.shouldTeleport)
        assertTrue("Expected >= 40 road-aware waypoints, got ${roadMarathonPlan.waypoints.size}", roadMarathonPlan.waypoints.size >= 40)
        val deepWaterHits = roadMarathonPlan.waypoints.count { terrainGrid!!.isDeepWaterAt(it.x, it.y) }
        assertEquals("Road-aware A* must NOT route through deep lakes!", 0, deepWaterHits)
        val roadWaypoints = roadMarathonPlan.waypoints.count { it.hint == WaypointTraversalHint.ROAD_FOLLOW }
        assertTrue("Expected >= 65% waypoints on official roads/bridges, got $roadWaypoints/${roadMarathonPlan.waypoints.size}", roadWaypoints * 100 >= roadMarathonPlan.waypoints.size * 65)
        // Verify route naturally traverses the flat Stone Gate -> Dihua Marsh -> Wangshu Inn Royal Highway corridor!
        val passesWangshuCorridor = roadMarathonPlan.waypoints.any { it.x in -1180f..-880f && it.y in 1050f..1650f }
        assertTrue("Expected Royal Highway A* to pass through Stone Gate / Dihua Marsh / Wangshu Inn corridor!", passesWangshuCorridor)

        // 12. Grid-guided emergency dry-shore bearing from inside Dawn Winery Lake
        val shoreRad = terrainGrid!!.bearingToNearestDryLand(-620f, 520f)
        assertNotNull("Expected valid dry-shore escape bearing from Dawn Winery Lake", shoreRad)

        // 13. On-device RL Replay Logger dense reward + JSONL persistence check
        val tmpReplay = File.createTempFile("jev_rl_test_", ".jsonl")
        tmpReplay.deleteOnExit()
        val logger = JevRlReplayLogger(tmpReplay.absolutePath)
        logger.open()
        val dummyFeat = GenshinFrameFeatures(
            0f, 1f, 0f, 0.85f, 0.85f, 0.88f, 0.85f, 0.85f, 0.05f, 0.02f, 0f, 0.6f, 0.05f,
            0.7f, 0f, 0f, 0f, 0.85f, 1f, 0.9f, 1f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0.4f, 0.8f, 0.4f, 0f
        )
        val dummyDec = JevActionDecision(TacticalMode.CRUISE_RUN, 0.95f, 0f, -1f, 0f, 0.9f, 0f, 0f, 0f, 0f, 0f, 20f, 400L)
        logger.recordStep(dummyFeat.toFloatArray(), dummyDec, 0f, -1f, UhidVirtualGamepad.BTN_RB, NavPoint(-340f, 480f), 3200f, dummyFeat, terrainGrid, obsTimestampMs = 1_000L)
        val rStep = logger.recordStep(dummyFeat.toFloatArray(), dummyDec, 0f, -1f, UhidVirtualGamepad.BTN_RB, NavPoint(-352f, 480f), 3188f, dummyFeat, terrainGrid, obsTimestampMs = 1_350L)
        logger.close()
        assertTrue("Expected positive RL reward for forward progress on road, got $rStep", rStep > 1.0f)
        assertEquals(1, logger.loggedTransitions)
        assertTrue("Expected JSONL transition written to disk", tmpReplay.readText().contains("\"r\":"))

        // 14. Angle wrapping helper check
        assertEquals(Math.PI / 2, GuidedJevNavigator.normalizeAnglePi(Math.PI / 2), 1e-4)
        assertEquals(-Math.PI / 2, GuidedJevNavigator.normalizeAnglePi(3 * Math.PI / 2), 1e-4)
    }

    @Test
    fun tinyVisualTraversabilityNetLoadsAndRunsFastOnJvm() {
        val cnnFile = File("src/main/assets/${com.teyvat.companion.core.shizuku.TinyVisualTraversabilityNet.ASSET_PATH}")
        assertTrue("Expected Colab-distilled Tiny-CNN weights at ${cnnFile.absolutePath}", cnnFile.exists())
        val net = com.teyvat.companion.core.shizuku.TinyVisualTraversabilityNet.fromJson(cnnFile.readText())
        assertNotNull("Expected valid TinyVisualTraversabilityNet JSON", net)
        assertTrue("Expected val_mae < 0.20, got ${net!!.valMae}", net.valMae in 0.01f..0.20f)

        // Synthetic open-sky + warm ground road tensor (3 x 20 x 32)
        val openTensor = FloatArray(3 * 20 * 32)
        val plane = 20 * 32
        for (y in 0 until 20) {
            for (x in 0 until 32) {
                val idx = y * 32 + x
                if (y < 9) { // bright blue sky
                    openTensor[idx] = 0.2f
                    openTensor[plane + idx] = 0.55f
                    openTensor[2 * plane + idx] = 0.90f
                } else { // grassy plains + warm center road
                    val isRoad = x in 12..19
                    openTensor[idx] = if (isRoad) 0.45f else -0.35f
                    openTensor[plane + idx] = if (isRoad) 0.35f else 0.30f
                    openTensor[2 * plane + idx] = if (isRoad) 0.05f else -0.45f
                }
            }
        }
        val predOpen = net.predictFromTensor(openTensor)
        assertEquals(7, predOpen.sectorOpenness.size)
        assertTrue("Expected all predictions in [0, 1]", predOpen.sectorOpenness.all { it in 0f..1f })
        assertTrue("Expected fast JVM inference (< 50ms), got ${predOpen.inferMs}ms", predOpen.inferMs < 50L)

        // Synthetic rock-wall tensor with vertical cliff striations
        val wallTensor = FloatArray(3 * 20 * 32) { i ->
            val x = i % 32
            if ((x % 4) < 2) -0.55f else -0.25f
        }
        val predWall = net.predictFromTensor(wallTensor)
        assertTrue("Expected valid deadWallRisk in [0, 1], got ${predWall.deadWallRisk}", predWall.deadWallRisk in 0f..1f)
        assertTrue("Expected valid groundWalkable in [0, 1], got ${predWall.groundWalkable}", predWall.groundWalkable in 0f..1f)
        assertTrue("Expected open sky+road scene to have good groundWalkable (> 0.45), got ${predOpen.groundWalkable}", predOpen.groundWalkable > 0.45f)
        assertTrue("Expected valid v2 waterAheadRisk in [0, 1], got ${predOpen.waterAheadRisk}", predOpen.waterAheadRisk in 0f..1f)
        assertTrue("Expected valid v2 climbableLedgeScore in [0, 1], got ${predOpen.climbableLedgeScore}", predOpen.climbableLedgeScore in 0f..1f)
        assertTrue("Expected 5-sector mapping length == 5", predOpen.toFiveSectors().size == 5)
    }

    @Test
    fun screenStateClassifierDetectsLoadingReconnectWelkinXboxTouchAndCombat() {
        val classifier = com.teyvat.companion.core.shizuku.GenshinScreenStateClassifier()
        val w = 320
        val h = 200
        fun rgb(r: Int, g: Int, b: Int): Int = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        fun fillRect(buf: IntArray, fx0: Float, fx1: Float, fy0: Float, fy1: Float, color: Int) {
            for (y in (h * fy0).toInt() until (h * fy1).toInt()) {
                for (x in (w * fx0).toInt() until (w * fx1).toInt()) {
                    buf[y * w + x] = color
                }
            }
        }

        // 1. White Loading Screen
        val whiteBuf = IntArray(w * h) { rgb(250, 250, 250) }
        assertEquals(
            com.teyvat.companion.core.shizuku.GenshinScreenState.LOADING_SCREEN,
            classifier.classifyPixels(whiteBuf, w, h).state
        )

        // 2. Reconnecting Server Modal ("重新连接服务器")
        val reconBuf = IntArray(w * h) { rgb(25, 28, 34) }
        fillRect(reconBuf, 0.30f, 0.70f, 0.44f, 0.56f, rgb(48, 56, 72))
        fillRect(reconBuf, 0.43f, 0.57f, 0.49f, 0.515f, rgb(240, 240, 240))
        assertEquals(
            com.teyvat.companion.core.shizuku.GenshinScreenState.RECONNECTING_SERVER,
            classifier.classifyPixels(reconBuf, w, h).state
        )

        // 3. Welkin Moon Daily Reward Screen
        val welkinBuf = IntArray(w * h) { rgb(22, 24, 30) }
        fillRect(welkinBuf, 0.38f, 0.62f, 0.22f, 0.62f, rgb(120, 160, 235))
        fillRect(welkinBuf, 0.44f, 0.56f, 0.82f, 0.86f, rgb(225, 190, 95))
        assertEquals(
            com.teyvat.companion.core.shizuku.GenshinScreenState.WELKIN_MOON,
            classifier.classifyPixels(welkinBuf, w, h).state
        )

        // 4. Open World Touch Mode (minimap cyan arrow + Paimon portrait, NO Xbox RB/RT pills)
        val touchBuf = IntArray(w * h) { rgb(75, 130, 75) }
        fillRect(touchBuf, 0.098f, 0.118f, 0.118f, 0.145f, rgb(40, 220, 245)) // cyan arrow
        fillRect(touchBuf, 0.020f, 0.055f, 0.020f, 0.085f, rgb(245, 240, 235)) // Paimon icon
        val touchSnap = classifier.classifyPixels(touchBuf, w, h)
        assertEquals(com.teyvat.companion.core.shizuku.GenshinScreenState.OPEN_WORLD_TOUCH, touchSnap.state)
        assertTrue(touchSnap.needsSwitchToGamepad)

        // A narrow red sliver can lie entirely to the left of the old single-row HP scan.
        val critical = touchBuf.copyOf()
        fillRect(critical, 0.400f, 0.407f, 0.922f, 0.934f, rgb(220, 55, 55))
        assertTrue(classifier.classifyPixels(critical, w, h).activeHpRatio in 0.025f..0.07f)

        // 5. Open World Xbox Gamepad Mode + Combat Enemy HP Bar on Right!
        val xboxBuf = touchBuf.copyOf()
        fillRect(xboxBuf, 0.956f, 0.990f, 0.602f, 0.645f, rgb(245, 245, 245)) // RB pill
        fillRect(xboxBuf, 0.956f, 0.990f, 0.690f, 0.733f, rgb(245, 245, 245)) // RT pill
        fillRect(xboxBuf, 0.885f, 0.925f, 0.805f, 0.875f, rgb(210, 60, 60))   // B button badge
        fillRect(xboxBuf, 0.62f, 0.76f, 0.22f, 0.229f, rgb(235, 65, 65))       // Crimson enemy HP bar on right
        val xboxSnap = classifier.classifyPixels(xboxBuf, w, h)
        assertEquals(com.teyvat.companion.core.shizuku.GenshinScreenState.OPEN_WORLD_GAMEPAD, xboxSnap.state)
        assertTrue("Expected combat engaged from crimson enemy HP bar", xboxSnap.combatEngaged)
        assertTrue("Expected positive right enemy direction hint, got ${xboxSnap.enemyDirectionHint}", xboxSnap.enemyDirectionHint in .35f.. .41f)
        fillRect(xboxBuf, 0.24f, 0.38f, 0.22f, 0.229f, rgb(235, 65, 65))
        val flanked = classifier.classifyPixels(xboxBuf, w, h)
        assertTrue(kotlin.math.abs(flanked.targetBarX!!) > .3f)
    }

    @Test
    fun combatSpecialistAndWorkflowBrainRouterBehaveDeterministically() {
        val combat = com.teyvat.companion.core.shizuku.JevCombatSpecialist()

        // 1. Critical HP (< 28%) -> Emergency swap to healthiest off-field slot #2 (index 1 -> DPAD_RIGHT)
        val critSnap = com.teyvat.companion.core.shizuku.ScreenStateSnapshot(
            state = com.teyvat.companion.core.shizuku.GenshinScreenState.OPEN_WORLD_GAMEPAD,
            confidence = 0.95f,
            controlMode = com.teyvat.companion.core.shizuku.GenshinControlMode.XBOX_GAMEPAD,
            combatEngaged = true,
            combatScore = 0.85f,
            enemyDirectionHint = 0.4f,
            activeHpRatio = 0.18f,
            partySlotHpRatios = floatArrayOf(0.45f, 0.92f, 0.0f),
            partySlotKeys = intArrayOf(UhidVirtualGamepad.DPAD_UP, UhidVirtualGamepad.DPAD_RIGHT, 0),
            partyAliveCount = 3
        )
        val d1 = combat.decide(critSnap)
        assertEquals(com.teyvat.companion.core.shizuku.CombatActionType.EMERGENCY_SWAP, d1.action)
        assertEquals(UhidVirtualGamepad.DPAD_RIGHT, d1.dpad)

        // Ready icons without a known team or a target do not authorize E/Q.
        val lowHpSnap = critSnap.copy(activeHpRatio = 0.48f, skillEReady = true)
        val d2 = combat.decide(lowHpSnap)
        assertEquals(com.teyvat.companion.core.shizuku.CombatActionType.WAIT_OBSERVE, d2.action)
        assertEquals(0f, d2.rt, 0.01f)
        val burstSnap = critSnap.copy(activeHpRatio = 0.88f, burstQReady = true, skillEReady = true,
            targetBarX = .01f, enemyIndicatorVisible = true)
        val d3 = combat.decide(burstSnap)
        assertEquals(0, d3.buttonsMask and UhidVirtualGamepad.BTN_Y)
        assertEquals(0f, d3.rt, 0.01f)
        assertEquals(com.teyvat.companion.core.shizuku.CombatActionType.ATTACK_COMBO, d3.action)
        val atkSnap = burstSnap.copy(burstQReady = false, skillEReady = false)
        val d4 = combat.decide(atkSnap)
        assertEquals(com.teyvat.companion.core.shizuku.CombatActionType.ATTACK_COMBO, d4.action)
        assertEquals(UhidVirtualGamepad.BTN_B, d4.buttonsMask)
        assertEquals(0f, d4.ly, .001f)

        // 5. WorkflowBrainRouter priority order tests
        val router = com.teyvat.companion.core.shizuku.WorkflowBrainRouter
        val daily = com.teyvat.companion.core.shizuku.AgentMissionType.DAILY_FULL_ROUTINE
        assertEquals(
            com.teyvat.companion.core.shizuku.WorkflowBrainRouter.RouteAction.WAIT_RECONNECT_OR_LOAD,
            router.decideRoute(critSnap.copy(state = com.teyvat.companion.core.shizuku.GenshinScreenState.RECONNECTING_SERVER), daily, true, true)
        )
        assertEquals(
            com.teyvat.companion.core.shizuku.WorkflowBrainRouter.RouteAction.HANDLE_BLOCKING_UI,
            router.decideRoute(critSnap.copy(state = com.teyvat.companion.core.shizuku.GenshinScreenState.WELKIN_MOON), daily, true, true)
        )
        assertEquals(
            com.teyvat.companion.core.shizuku.WorkflowBrainRouter.RouteAction.SWITCH_TOUCH_TO_GAMEPAD,
            router.decideRoute(critSnap.copy(state = com.teyvat.companion.core.shizuku.GenshinScreenState.OPEN_WORLD_TOUCH), daily, true, true)
        )
        assertEquals(
            com.teyvat.companion.core.shizuku.WorkflowBrainRouter.RouteAction.ENGAGE_COMBAT,
            router.decideRoute(critSnap.copy(activeHpRatio = 0.85f, combatEngaged = true, lootInteractPrompt = true), daily, true, true)
        )
        assertEquals(
            com.teyvat.companion.core.shizuku.WorkflowBrainRouter.RouteAction.RUN_TRAVERSAL_STEP,
            router.decideRoute(critSnap.copy(activeHpRatio = 0.18f, combatEngaged = true, lootInteractPrompt = false), com.teyvat.companion.core.shizuku.AgentMissionType.SMART_NAVIGATE, true, true)
        )
        assertEquals(
            com.teyvat.companion.core.shizuku.WorkflowBrainRouter.RouteAction.COLLECT_LOOT,
            router.decideRoute(critSnap.copy(combatEngaged = false, lootInteractPrompt = true), daily, true, true)
        )
        assertEquals(
            com.teyvat.companion.core.shizuku.WorkflowBrainRouter.RouteAction.RUN_TRAVERSAL_STEP,
            router.decideRoute(critSnap.copy(combatEngaged = false, lootInteractPrompt = false), daily, true, true)
        )
    }

    @Test
    fun combatSpecialistRespectsCooldownAndDoesNotAssumeShieldAfterEmergencySwap() {
        val combat = com.teyvat.companion.core.shizuku.JevCombatSpecialist()
        val healthySnap = com.teyvat.companion.core.shizuku.ScreenStateSnapshot(
            state = com.teyvat.companion.core.shizuku.GenshinScreenState.OPEN_WORLD_GAMEPAD,
            confidence = 0.95f,
            controlMode = com.teyvat.companion.core.shizuku.GenshinControlMode.XBOX_GAMEPAD,
            combatEngaged = true,
            combatScore = 0.75f,
            enemyDirectionHint = 0.1f,
            activeHpRatio = 0.85f,
            partySlotHpRatios = floatArrayOf(0.95f, 0.80f, 0.60f),
            partySlotKeys = intArrayOf(UhidVirtualGamepad.DPAD_UP, UhidVirtualGamepad.DPAD_RIGHT, 0),
            partyAliveCount = 4,
            skillEReady = false,
            burstQReady = false
        )
        val open = combat.decide(healthySnap)
        assertEquals(com.teyvat.companion.core.shizuku.CombatActionType.WAIT_OBSERVE, open.action)
        assertEquals(0f, open.rt, 0.01f)

        val lowSnap = healthySnap.copy(activeHpRatio = 0.35f)
        val swap = combat.decide(lowSnap)
        assertEquals(com.teyvat.companion.core.shizuku.CombatActionType.EMERGENCY_SWAP, swap.action)
        assertEquals(UhidVirtualGamepad.DPAD_UP, swap.dpad)

        val shieldAfterSwap = combat.decide(healthySnap.copy(activeHpRatio = 0.95f))
        assertEquals(com.teyvat.companion.core.shizuku.CombatActionType.WAIT_OBSERVE, shieldAfterSwap.action)
        assertEquals(0f, shieldAfterSwap.rt, 0.01f)

        // CLEAR_CAMP routing: always survives at <30% HP, always engages combat when enemies present,
        // loots when calm, and traverses/patrols otherwise.
        val router = com.teyvat.companion.core.shizuku.WorkflowBrainRouter
        val clearCamp = com.teyvat.companion.core.shizuku.AgentMissionType.CLEAR_CAMP
        assertEquals(
            com.teyvat.companion.core.shizuku.WorkflowBrainRouter.RouteAction.SURVIVAL_EVADE,
            router.decideRoute(healthySnap.copy(activeHpRatio = 0.22f, combatEngaged = true), clearCamp, autoCombatEnabled = false, autoLootEnabled = true)
        )
        assertEquals(
            com.teyvat.companion.core.shizuku.WorkflowBrainRouter.RouteAction.ENGAGE_COMBAT,
            router.decideRoute(healthySnap.copy(activeHpRatio = 0.80f, combatEngaged = true), clearCamp, autoCombatEnabled = false, autoLootEnabled = true)
        )
        assertEquals(
            com.teyvat.companion.core.shizuku.WorkflowBrainRouter.RouteAction.COLLECT_LOOT,
            router.decideRoute(healthySnap.copy(combatEngaged = false, lootInteractPrompt = true), clearCamp, autoCombatEnabled = true, autoLootEnabled = true)
        )
        assertEquals(
            com.teyvat.companion.core.shizuku.WorkflowBrainRouter.RouteAction.RUN_TRAVERSAL_STEP,
            router.decideRoute(healthySnap.copy(combatEngaged = false, lootInteractPrompt = false), clearCamp, autoCombatEnabled = true, autoLootEnabled = true)
        )
    }

    @Test
    fun jevV864DPolicyWallBrakeStaminaGatesAntiLoopCruiseLockAndPdDampingWork() {
        // 1. Verify 64D feature vector packing from JevV7MotionContext + JevV8TacticalContext
        val feat64 = com.teyvat.companion.core.shizuku.GenshinFrameFeatures(
            headingSin = 0f, headingCos = 1f, targetBearingNorm = 0.05f,
            clearFarLeft = 0.85f, clearLeft = 0.85f, clearCenter = 0.85f, clearRight = 0.85f, clearFarRight = 0.85f,
            upperWallRatio = 0.05f, lowerDropoffRisk = 0f, windCurrentScore = 0f,
            minimapRoad = 0.9f, minimapWater = 0f, motionFlow = 0.4f, verticalFlow = 0f, stuckScore = 0f,
            interactScore = 0f, staminaRatio = 0.85f, skillEReady = 1f, hpRatio = 0.9f, openWorld = 1f,
            postureAirborne = 0f, postureGliding = 0f, postureClimbing = 0f,
            v7 = com.teyvat.companion.core.shizuku.JevV7MotionContext(
                prevRx = 0.1f, prevLy = -1f, yawRateNorm = 0.2f, cruiseLockRatio = 0.6f,
                distToLookaheadNorm = 0.7f, nextTurnAngleNorm = 0.05f, crossTrackErrorNorm = -0.1f,
                gridAheadWater = 0.0f, gridLeftSafe = 0.9f, gridRightSafe = 0.9f,
                cnnWaterAheadRisk = 0.05f, cnnClimbableLedgeScore = 0.1f
            ),
            v8 = com.teyvat.companion.core.shizuku.JevV8TacticalContext(
                cnnDeadWallRisk = 0.10f, cnnGroundWalkable = 0.88f, cnnCenterOpenness = 0.86f,
                wallAheadImmediate = 0.10f, waterEntryRisk = 0.05f, gridForwardSafe = 0.95f
            )
        )
        val vec = feat64.toFloatArray()
        assertEquals(64, vec.size)
        assertEquals(0.6f, vec[35], 0.001f)
        assertEquals(0.9f, vec[40], 0.001f)
        assertEquals(0.88f, vec[45], 0.001f)
        assertEquals(0.95f, vec[62], 0.001f)

        // 2. Verify TinyVisualTraversabilityNet Soft-Centroid does NOT flip -1 <-> +1 on 0.01 noise!
        val predA = com.teyvat.companion.core.shizuku.VisualTraversabilityPrediction(
            sectorOpenness = floatArrayOf(0.82f, 0.55f, 0.50f, 0.52f, 0.50f, 0.55f, 0.81f),
            groundWalkable = 0.8f, deadWallRisk = 0.1f, dropoffRisk = 0.0f
        )
        val predB = predA.copy(sectorOpenness = floatArrayOf(0.81f, 0.55f, 0.50f, 0.52f, 0.50f, 0.55f, 0.82f))
        assertTrue(
            "Expected smooth Soft-Centroid transition (< 0.15 delta), got ${predA.bestCorridorSteerNorm()} vs ${predB.bestCorridorSteerNorm()}",
            kotlin.math.abs(predA.bestCorridorSteerNorm(0f) - predB.bestCorridorSteerNorm(0f)) < 0.15f
        )

        // 3. Verify Jev v8.0-RL (64D IQL+AWR) Wall-Brake, Door/Window Unstick, Low-Stamina Water Refusal,
        //    Anti-Loop, Cruise-Lock, PD yaw-rate damping, and proactive water avoidance
        val modelFile = File("src/main/assets/${JevTraversalPolicy.ASSET_PATH}")
        val policy = JevTraversalPolicy.fromJson(modelFile.readText())
        assertEquals("Expected Jev v8.0-RL 64D inDim", 64, policy.inDim)

        fun make64(
            bearing: Float = 0f,
            road: Float = 0.85f,
            stam: Float = 0.85f,
            yawRate: Float = 0f,
            prevRx: Float = 0f,
            cruiseLock: Float = 0f,
            gWater: Float = 0f,
            gLeft: Float = 0.85f,
            gRight: Float = 0.85f,
            cWater: Float = 0f,
            wall: Float = 0.05f,
            clear: FloatArray = floatArrayOf(0.85f, 0.85f, 0.85f, 0.85f, 0.85f),
            flow: Float = 0.45f,
            flowBlk: Float = 0f,
            consecBlk: Float = 0f,
            revisit: Float = 0f,
            netProg: Float = 0.45f,
            climb: Float = 0f,
            gridFwd: Float = 0.85f
        ): FloatArray {
            val a = FloatArray(64)
            a[1] = 1f; a[2] = bearing
            a[3] = clear[0]; a[4] = clear[1]; a[5] = clear[2]; a[6] = clear[3]; a[7] = clear[4]
            a[8] = wall; a[11] = road; a[12] = gWater * 0.8f; a[13] = flow; a[15] = flowBlk
            a[17] = stam; a[19] = 0.9f; a[20] = 1f; a[23] = climb
            a[32] = prevRx; a[33] = -1f; a[34] = yawRate; a[35] = cruiseLock; a[36] = 0.7f
            a[39] = gWater; a[40] = gLeft; a[41] = gRight; a[42] = cWater
            a[44] = wall; a[45] = ((1f - wall) * clear[2]).coerceIn(0f, 1f); a[46] = clear[2]
            a[48] = (((clear[3] + clear[4]) - (clear[0] + clear[1])) * 0.5f).coerceIn(-1f, 1f)
            a[49] = (1f - 0.5f * (clear[0] + clear[1])).coerceIn(0f, 1f)
            a[50] = wall; a[51] = (1f - 0.5f * (clear[3] + clear[4])).coerceIn(0f, 1f)
            a[52] = (wall * 0.85f).coerceIn(0f, 1f)
            a[53] = flowBlk; a[54] = consecBlk; a[55] = revisit; a[56] = netProg
            a[58] = ((stam - 0.35f) / 0.45f).coerceIn(0f, 1f)
            a[59] = (((stam - 0.30f) / 0.45f).coerceIn(0f, 1f) * (1f - 0.65f * wall)).coerceIn(0f, 1f)
            a[60] = maxOf(wall, if (climb >= 0.5f) 0.90f else 0f).coerceIn(0f, 1f)
            a[61] = maxOf(cWater, gWater).coerceIn(0f, 1f)
            a[62] = gridFwd
            return a
        }

        // Cruise-Lock straight sprint -> |rx| < 0.10 (ZERO S-curve wobble!)
        val lockDec = policy.decide(make64(bearing = 0.05f, road = 0.9f, cruiseLock = 0.6f))
        assertEquals(TacticalMode.CRUISE_RUN, lockDec.mode)
        assertTrue("Expected locked straight rx near 0, got ${lockDec.rx}", kotlin.math.abs(lockDec.rx) < 0.10f)
        assertTrue("Expected RB sprint during straight cruise lock", lockDec.sprintRb)

        // PD yaw-rate damping -> smaller rx when already swinging toward target!
        val noDamp = policy.decide(make64(bearing = 0.18f, yawRate = 0f))
        val damped = policy.decide(make64(bearing = 0.18f, yawRate = 0.55f, prevRx = 0.45f))
        assertTrue("Expected PD yaw-rate damping (${damped.rx} < ${noDamp.rx})", damped.rx < noDamp.rx - 0.05f)

        // Close-up blue wall / door ahead -> MUST STOP forward ramming (ly >= 0.05, NO sprint) & turn to open flank!
        val wallL = policy.decide(
            make64(
                road = 0f, wall = 0.90f, clear = floatArrayOf(0.85f, 0.80f, 0.15f, 0.18f, 0.20f),
                gLeft = 0.90f, gRight = 0.10f, flowBlk = 0.85f, consecBlk = 0.6f, gridFwd = 0.08f
            )
        )
        assertEquals(TacticalMode.DETOUR_LEFT, wallL.mode)
        assertTrue("Must NOT ram forward into wall (ly=${wallL.ly})", wallL.ly >= 0.05f)
        assertFalse("Must NOT sprint into wall", wallL.sprintRb)
        assertTrue("Expected strong left turn away from wall, got ${wallL.rx}", wallL.rx < -0.45f)

        // Low-stamina water ahead -> MUST REFUSE entering water (ly >= 0.05) & steer toward dry shore!
        val lowStamWater = policy.decide(
            make64(road = 0f, stam = 0.28f, gWater = 0.85f, cWater = 0.80f, gLeft = 0.90f, gRight = 0.10f, gridFwd = 0f)
        )
        assertEquals(TacticalMode.DETOUR_LEFT, lowStamWater.mode)
        assertTrue("Must refuse entering water with low stamina (ly=${lowStamWater.ly})", lowStamWater.ly >= 0.05f)
        assertFalse("Must NOT sprint into water with low stamina", lowStamWater.sprintRb)

        // Tall cliff climb with insufficient stamina (40%) -> MUST ABORT BEFORE FALLING!
        val tallClimbAbort = policy.decide(
            make64(
                road = 0f, wall = 0.88f, stam = 0.40f, climb = 1f,
                clear = floatArrayOf(0.2f, 0.2f, 0.2f, 0.2f, 0.2f), gLeft = 0.85f, gRight = 0.20f, gridFwd = 0.08f
            )
        )
        assertEquals(TacticalMode.CLIMB_ABORT_DROP, tallClimbAbort.mode)
        assertTrue("Expected B detach on tall cliff with insufficient stamina", tallClimbAbort.dropOrAttackB)

        // Anti-loop revisit density -> breaks circle toward open side!
        val loopBreak = policy.decide(
            make64(
                road = 0f, revisit = 0.85f, netProg = -0.10f,
                clear = floatArrayOf(0.85f, 0.78f, 0.52f, 0.35f, 0.30f), gLeft = 0.90f, gRight = 0.15f
            )
        )
        assertEquals(TacticalMode.DETOUR_LEFT, loopBreak.mode)
        assertTrue("Expected decisive loop-break turn rx < -0.40, got ${loopBreak.rx}", loopBreak.rx < -0.40f)
    }
}
