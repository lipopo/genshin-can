package com.teyvat.companion.core.shizuku

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UiRouteGraphTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun snap(
        state: GenshinScreenState,
        mode: GenshinControlMode = GenshinControlMode.XBOX_GAMEPAD
    ) = ScreenStateSnapshot(
        state = state,
        controlMode = mode,
        confidence = 0.92f
    )

    @Test
    fun verifierClassifiesAllSixTransitionVerdictsAccurately() {
        val before = snap(GenshinScreenState.SETTINGS_SCREEN, GenshinControlMode.TOUCH_SCREEN)

        val ok = UiTransitionVerifier.evaluate(
            UiRouteId.SETTINGS_SWITCH_TO_GAMEPAD,
            before,
            snap(GenshinScreenState.SETTINGS_SCREEN, GenshinControlMode.XBOX_GAMEPAD),
            foregroundAfter = true,
            latencyMs = 950L
        )
        assertEquals(TransitionVerdict.VERIFIED_SUCCESS, ok.verdict)

        val noChange = UiTransitionVerifier.evaluate(
            UiRouteId.SETTINGS_SWITCH_TO_GAMEPAD,
            before,
            snap(GenshinScreenState.SETTINGS_SCREEN, GenshinControlMode.TOUCH_SCREEN),
            foregroundAfter = true,
            latencyMs = 950L
        )
        assertEquals(TransitionVerdict.NO_STATE_CHANGE, noChange.verdict)

        val loading = UiTransitionVerifier.evaluate(
            UiRouteId.TITLE_TO_OPEN_WORLD,
            snap(GenshinScreenState.TITLE_OR_DOOR),
            snap(GenshinScreenState.LOADING_SCREEN),
            foregroundAfter = true,
            latencyMs = 1200L
        )
        assertEquals(TransitionVerdict.VERIFIED_SUCCESS, loading.verdict)

        val inProg = UiTransitionVerifier.evaluate(
            UiRouteId.PAIMON_OPEN_SETTINGS,
            snap(GenshinScreenState.PAIMON_MENU, GenshinControlMode.TOUCH_SCREEN),
            snap(GenshinScreenState.RECONNECTING_SERVER),
            foregroundAfter = true,
            latencyMs = 400L
        )
        assertEquals(TransitionVerdict.IN_PROGRESS_TRANSITION, inProg.verdict)

        val unexpected = UiTransitionVerifier.evaluate(
            UiRouteId.PAIMON_OPEN_SETTINGS,
            snap(GenshinScreenState.PAIMON_MENU, GenshinControlMode.TOUCH_SCREEN),
            snap(GenshinScreenState.REWARD_POPUP, GenshinControlMode.TOUCH_SCREEN),
            foregroundAfter = true,
            latencyMs = 600L
        )
        assertEquals(TransitionVerdict.UNEXPECTED_STATE, unexpected.verdict)

        val lostFg = UiTransitionVerifier.evaluate(
            UiRouteId.WELKIN_DISMISS,
            snap(GenshinScreenState.WELKIN_MOON),
            null,
            foregroundAfter = false,
            latencyMs = 300L
        )
        assertEquals(TransitionVerdict.LOST_FOREGROUND, lostFg.verdict)

        val capFail = UiTransitionVerifier.evaluate(
            UiRouteId.WELKIN_DISMISS,
            snap(GenshinScreenState.WELKIN_MOON),
            null,
            foregroundAfter = true,
            latencyMs = 300L
        )
        assertEquals(TransitionVerdict.CAPTURE_FAILED, capFail.verdict)
    }

    @Test
    fun memoryStorePersistsStatsAndTripsDriftCircuitBreaker() {
        val file = tmp.newFile("ui_route_memory.csv")
        file.delete()
        val store = UiRouteMemoryStore(file)
        val before = snap(GenshinScreenState.OPEN_WORLD_TOUCH, GenshinControlMode.TOUCH_SCREEN)
        val same = snap(GenshinScreenState.OPEN_WORLD_TOUCH, GenshinControlMode.TOUCH_SCREEN)
        val paimon = snap(GenshinScreenState.PAIMON_MENU, GenshinControlMode.TOUCH_SCREEN)

        // 3 consecutive NO_STATE_CHANGE failures trip drift for TOUCH_OPEN_PAIMON (threshold=3)
        repeat(3) {
            val audit = UiTransitionVerifier.evaluate(UiRouteId.TOUCH_OPEN_PAIMON, before, same, true, 1000L)
            store.record(audit, "2560x1600", nowEpochMs = 1000L + it)
        }
        assertTrue(store.isDriftTripped(UiRouteId.TOUCH_OPEN_PAIMON, "2560x1600"))
        assertFalse(store.isDriftTripped(UiRouteId.TOUCH_OPEN_PAIMON, "1920x1080"))

        // Reload from CSV disk and confirm persistence
        val reloaded = UiRouteMemoryStore(file)
        val s = reloaded.getStats(UiRouteId.TOUCH_OPEN_PAIMON, "2560x1600")
        assertEquals(3, s.attempts)
        assertEquals(3, s.noChangeCount)
        assertEquals(3, s.consecutiveFailures)
        assertTrue(s.isDriftTripped)

        // A verified success resets consecutiveFailures and clears drift
        val okAudit = UiTransitionVerifier.evaluate(UiRouteId.TOUCH_OPEN_PAIMON, before, paimon, true, 800L)
        reloaded.record(okAudit, "2560x1600", nowEpochMs = 5000L)
        assertFalse(reloaded.isDriftTripped(UiRouteId.TOUCH_OPEN_PAIMON, "2560x1600"))
        assertEquals(4, reloaded.getStats(UiRouteId.TOUCH_OPEN_PAIMON, "2560x1600").attempts)
        assertEquals(1, reloaded.getStats(UiRouteId.TOUCH_OPEN_PAIMON, "2560x1600").verifiedSuccess)
    }

    @Test
    fun touchToGamepadSwitchVerifiesEveryTransitionAndRecordsLedger() = runBlocking {
        val file = tmp.newFile("ui_switch_ledger.csv")
        file.delete()
        val store = UiRouteMemoryStore(file)
        val fakeExec = object : ShizukuExecutor {
            override val status = kotlinx.coroutines.flow.MutableStateFlow(
                ShizukuStatus(availability = ShizukuAvailability.READY_ADB, serviceBound = true)
            )
            override fun refreshStatus() = status.value
            override fun requestPermission() = true
            override fun openShizukuApp() = true
            override suspend fun execShell(command: String, timeoutMs: Long) = ShellResult(0, "", "")
            override suspend fun readTextFile(path: String, maxBytes: Int) = ""
            override suspend fun listDir(path: String) = emptyList<RemoteFileEntry>()
            override suspend fun copyFile(srcPath: String, dstPath: String) = true
            override suspend fun gamepadConnect() = true
            override suspend fun gamepadIsConnected() = true
            override suspend fun gamepadReset() = true
            override suspend fun gamepadSetState(
                lx: Float, ly: Float, rx: Float, ry: Float, lt: Float, rt: Float, dpad: Int, buttonsMask: Int
            ) = true
        }
        val specialist = UiInteractionSpecialist(fakeExec, { 2560 }, { 1600 }, store)
        val frames = ArrayDeque(
            listOf(
                snap(GenshinScreenState.OPEN_WORLD_TOUCH, GenshinControlMode.TOUCH_SCREEN),
                snap(GenshinScreenState.PAIMON_MENU, GenshinControlMode.TOUCH_SCREEN),
                snap(GenshinScreenState.SETTINGS_SCREEN, GenshinControlMode.TOUCH_SCREEN),
                snap(GenshinScreenState.SETTINGS_SCREEN, GenshinControlMode.XBOX_GAMEPAD),
                snap(GenshinScreenState.PAIMON_MENU, GenshinControlMode.XBOX_GAMEPAD),
                snap(GenshinScreenState.OPEN_WORLD_GAMEPAD, GenshinControlMode.XBOX_GAMEPAD)
            )
        )
        val ok = specialist.switchTouchToGamepadVerified(
            captureAndClassify = { frames.removeFirstOrNull() },
            ensureGamepadConnected = { true },
            maxSteps = 8
        )
        assertTrue(ok)
        assertEquals(1, store.getStats(UiRouteId.TOUCH_OPEN_PAIMON, "2560x1600").verifiedSuccess)
        assertEquals(1, store.getStats(UiRouteId.PAIMON_OPEN_SETTINGS, "2560x1600").verifiedSuccess)
        assertEquals(1, store.getStats(UiRouteId.SETTINGS_SWITCH_TO_GAMEPAD, "2560x1600").verifiedSuccess)
        assertEquals(1, store.getStats(UiRouteId.SETTINGS_EXIT_TO_PAIMON, "2560x1600").verifiedSuccess)
        assertEquals(1, store.getStats(UiRouteId.PAIMON_EXIT_TO_GAMEPAD, "2560x1600").verifiedSuccess)
    }
}
