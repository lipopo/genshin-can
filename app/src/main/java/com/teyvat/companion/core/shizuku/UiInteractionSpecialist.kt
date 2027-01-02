package com.teyvat.companion.core.shizuku

import kotlinx.coroutines.delay

/**
 * Dedicated specialist for non-traversal / non-combat Genshin UI & interaction flows:
 * - Welkin Moon daily reward claiming (`空月祝福`)
 * - Server reconnect waiting (`重新连接服务器`)
 * - Title / Login door entry & loading wait
 * - Death revive (`[B] 复苏`) & accidental menu/popup dismissal
 * - Automatic Touch -> Xbox Controller mode switching (`派蒙菜单 → 设置 → 控制 → 手柄`)
 * - Opportunistic `[X]` Auto-Loot / Chest / Statue / NPC interaction
 *
 * Calibrated for Genshin Impact CN Android Xbox Controller layout:
 * - In UI dialogs: `BTN_B` = Confirm / Claim, `BTN_A` = Cancel / Back
 * - In Open World: `BTN_X` = Interact / Pickup, `BTN_B` = Attack, `BTN_A` = Jump,
 *   `BTN_Y` = Burst Q, `BTN_RT` = Skill E, `BTN_RB` = Sprint/Dodge
 */
class UiInteractionSpecialist(
    private val executor: ShizukuExecutor,
    private val screenWidthProvider: () -> Int = { 2560 },
    private val screenHeightProvider: () -> Int = { 1600 },
    private val routeStore: UiRouteMemoryStore? = null
) {
    private fun screenProfile(): String = "${screenWidthProvider()}x${screenHeightProvider()}"

    /**
     * Audits a discrete UI action via [UiTransitionVerifier] and records reliability in [routeStore].
     */
    fun verifyAndRecordTransition(
        routeId: UiRouteId,
        before: ScreenStateSnapshot,
        after: ScreenStateSnapshot?,
        foregroundAfter: Boolean,
        latencyMs: Long
    ): UiTransitionAudit {
        val audit = UiTransitionVerifier.evaluate(routeId, before, after, foregroundAfter, latencyMs)
        routeStore?.record(audit, screenProfile())
        return audit
    }

    /**
     * Handles any blocking non-open-world screen state in a single verifiable step.
     * Returns a short human-readable action description for the Brain & Floating Ball log.
     */
    suspend fun handleBlockingState(
        snapshot: ScreenStateSnapshot,
        gamepadConnected: Boolean
    ): String {
        return when (snapshot.state) {
            GenshinScreenState.RECONNECTING_SERVER -> {
                delay(2200L)
                "等待「重新连接服务器」自动恢复"
            }

            GenshinScreenState.LOADING_SCREEN -> {
                delay(1500L)
                "等待游戏过场/加载完成"
            }

            GenshinScreenState.WELKIN_MOON -> {
                // Controller connection alone does not mean the game has left touch mode.
                if (gamepadConnected && snapshot.controlMode == GenshinControlMode.XBOX_GAMEPAD)
                    tapGamepadButton(UhidVirtualGamepad.BTN_B, holdMs = 140L)
                else tapScreenRatio(0.50f, 0.797f)
                delay(1400L)
                "已发送空月领取操作，等待画面确认"
            }

            GenshinScreenState.TITLE_OR_DOOR -> {
                if (gamepadConnected) {
                    tapGamepadButton(UhidVirtualGamepad.BTN_B, holdMs = 160L)
                }
                tapScreenRatio(0.50f, 0.62f)
                delay(2200L)
                "点击登录开门进入提瓦特"
            }

            GenshinScreenState.REVIVE_FOOD -> {
                if (gamepadConnected) {
                    tapGamepadButton(UhidVirtualGamepad.BTN_A)
                    delay(450L)
                    "复苏食物框已请求取消，等待下一帧确认"
                } else "复苏食物框缺少手柄，暂停输入"
            }

            GenshinScreenState.DEATH_REVIVE -> {
                if (gamepadConnected) {
                    tapGamepadButton(UhidVirtualGamepad.BTN_B, holdMs = 180L)
                    delay(700L)
                    tapGamepadButton(UhidVirtualGamepad.BTN_A, holdMs = 180L)
                    delay(700L)
                    tapGamepadButton(UhidVirtualGamepad.BTN_B, holdMs = 180L)
                } else {
                    tapScreenRatio(0.50f, 0.90f)
                    delay(400L)
                    tapScreenRatio(0.50f, 0.78f)
                }
                delay(2800L)
                "触发队伍全灭自动「复苏」"
            }

            GenshinScreenState.REWARD_POPUP -> {
                if (snapshot.controlMode == GenshinControlMode.TOUCH_SCREEN) {
                    tapScreenRatio(.50f, .85f)
                } else if (gamepadConnected) {
                    tapGamepadButton(UhidVirtualGamepad.BTN_B, holdMs = 130L)
                    delay(450L)
                    tapGamepadButton(UhidVirtualGamepad.BTN_A, holdMs = 130L)
                } else {
                    tapScreenRatio(0.50f, 0.86f)
                }
                delay(500L)
                "确认并关闭奖励/系统弹窗"
            }

            GenshinScreenState.DIALOG_NPC -> {
                if (gamepadConnected) {
                    // Advance dialogue or select top dialogue choice
                    tapGamepadButton(UhidVirtualGamepad.BTN_B, holdMs = 110L)
                    delay(320L)
                    tapGamepadButton(UhidVirtualGamepad.BTN_B, holdMs = 110L)
                } else {
                    tapScreenRatio(0.76f, 0.62f)
                    delay(300L)
                    tapScreenRatio(0.55f, 0.84f)
                }
                delay(350L)
                "自动推进剧情 / NPC 对话"
            }

            GenshinScreenState.PAIMON_MENU,
            GenshinScreenState.SETTINGS_SCREEN,
            GenshinScreenState.WORLD_MAP,
            GenshinScreenState.ADVENTURER_HANDBOOK -> {
                // P0-7 Fix: Do NOT confuse UHID gamepad connection with the game's active control mode!
                // When Genshin is still in TOUCH_SCREEN mode, BTN_A is ignored; tap the UI close icon instead.
                if (gamepadConnected && snapshot.controlMode == GenshinControlMode.XBOX_GAMEPAD) {
                    tapGamepadButton(UhidVirtualGamepad.BTN_A, holdMs = 140L)
                } else if (snapshot.state == GenshinScreenState.PAIMON_MENU) {
                    tapScreenRatio(0.031f, 0.055f)
                } else {
                    tapScreenRatio(0.952f, 0.055f)
                }
                delay(if (snapshot.state == GenshinScreenState.WORLD_MAP) 1250L else 650L)
                "退出「${snapshot.state.labelZh}」返回大世界"
            }

            GenshinScreenState.UNKNOWN -> {
                // P0-7 Safety Fix: NEVER press BTN_B (Confirm!) blindly on an UNKNOWN screen,
                // which could accidentally purchase/consume items or confirm destructive prompts!
                executor.gamepadReset()
                delay(600L)
                "未知界面安全保持静止并重新观察（禁止盲目确认）"
            }

            else -> "当前状态无需阻塞处理"
        }
    }

    /**
     * Closed-loop, visually verified Touch (`触屏`) -> Xbox Controller (`手柄`) switching script.
     *
     * Calibrated directly on live 16:10 (2560x1600) Genshin CN Android screenshots:
     * 1. Ensures UHID Xbox Wireless Controller is connected first so Genshin exposes `手柄` in `控制设备`.
     * 2. Observes every screen transition (`OPEN_WORLD_TOUCH` -> `PAIMON_MENU` -> `SETTINGS_SCREEN`
     *    -> `控制` -> `控制设备` -> `手柄` -> verifies `(B) 更换 / (A) 离开` Xbox badges inside Settings
     *    -> exits via `BTN_A` / `KEYCODE_BACK` — NEVER `BTN_B`, which re-opens `更换`!).
     * 3. Returns `true` ONLY when an Open World screenshot explicitly confirms `OPEN_WORLD_GAMEPAD`.
     */
    suspend fun switchTouchToGamepadVerified(
        captureAndClassify: suspend () -> ScreenStateSnapshot?,
        ensureGamepadConnected: suspend () -> Boolean,
        maxSteps: Int = 12,
        onProgress: (String) -> Unit = {}
    ): Boolean {
        val gamepadOk = ensureGamepadConnected()
        if (!gamepadOk) {
            onProgress("⚠ 虚拟 Xbox 手柄未连接，无法在原神内切换为手柄模式")
            return false
        }

        var switchedInSettings = false
        var justTappedGamepadOption = false
        var settingsAttempts = 0
        var consecutiveIgnoredTouchTaps = 0
        var lastRouteAttempt: Triple<UiRouteId, ScreenStateSnapshot, Long>? = null

        for (step in 1..maxSteps) {
            val snap = captureAndClassify()
            if (snap == null) {
                delay(550L)
                continue
            }
            // Pre/post verification of previous UI route transition
            lastRouteAttempt?.let { (prevRoute, beforeSnap, startMs) ->
                val audit = verifyAndRecordTransition(
                    routeId = prevRoute,
                    before = beforeSnap,
                    after = snap,
                    foregroundAfter = true,
                    latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
                )
                if (routeStore?.isDriftTripped(prevRoute, screenProfile()) == true) {
                    onProgress("⚠ UI 路由漂移熔断「${prevRoute.labelZh}」(${screenProfile()})：${audit.reasonZh}")
                    return false
                }
            }
            lastRouteAttempt = null

            when (snap.state) {
                GenshinScreenState.OPEN_WORLD_GAMEPAD -> {
                    onProgress("✓ 已核验进入「大世界 · Xbox 手柄」模式 (step=$step)")
                    return true
                }

                GenshinScreenState.OPEN_WORLD_TOUCH -> {
                    switchedInSettings = false
                    justTappedGamepadOption = false
                    consecutiveIgnoredTouchTaps++
                    if (consecutiveIgnoredTouchTaps >= 3) {
                        onProgress("派蒙菜单无响应，未能确认手柄布局，停止切换")
                        return false
                    }
                    onProgress("检测到「触屏模式」(#$step)：点击左上角派蒙图标打开菜单")
                    lastRouteAttempt = Triple(UiRouteId.TOUCH_OPEN_PAIMON, snap, System.currentTimeMillis())
                    tapScreenRatio(0.036f, 0.055f)
                    delay(1050L)
                }

                GenshinScreenState.PAIMON_MENU -> {
                    consecutiveIgnoredTouchTaps = 0
                    if (switchedInSettings) {
                        onProgress("已切手柄，退出派蒙菜单返回大世界")
                        lastRouteAttempt = Triple(UiRouteId.PAIMON_EXIT_TO_GAMEPAD, snap, System.currentTimeMillis())
                        tapGamepadButton(UhidVirtualGamepad.BTN_A, holdMs = 140L)
                        // A second BACK from open world would immediately reopen this menu.
                        delay(800L)
                    } else {
                        onProgress("已在「派蒙菜单」：点击左侧齿轮图标进入设置")
                        lastRouteAttempt = Triple(UiRouteId.PAIMON_OPEN_SETTINGS, snap, System.currentTimeMillis())
                        // In Touch-mode Paimon Menu, Settings gear sits at y=0.728 (above the bottom Quit icon)
                        tapScreenRatio(0.030f, 0.728f)
                        delay(1050L)
                    }
                }

                GenshinScreenState.SETTINGS_SCREEN -> {
                    if (snap.controlMode == GenshinControlMode.XBOX_GAMEPAD) {
                        switchedInSettings = true
                        justTappedGamepadOption = false
                        onProgress("✓ 设置页已切换为「手柄」(检测到 A 离开/B 更换)，正在退出设置")
                        lastRouteAttempt = Triple(UiRouteId.SETTINGS_EXIT_TO_PAIMON, snap, System.currentTimeMillis())
                        // In Genshin CN Xbox UI, BTN_A = 离开 (NEVER press BTN_B, which triggers 更换!)
                        tapGamepadButton(UhidVirtualGamepad.BTN_A, holdMs = 140L)
                        delay(850L)
                    } else {
                        settingsAttempts++
                        if (settingsAttempts > 3) {
                            // Re-ensure UHID connection in case Android hid the gamepad before Settings opened
                            ensureGamepadConnected()
                            settingsAttempts = 1
                        }
                        onProgress("已在「设置」页(当前触屏)：点「控制」→「控制设备」→ 选择「手柄」")
                        lastRouteAttempt = Triple(UiRouteId.SETTINGS_SWITCH_TO_GAMEPAD, snap, System.currentTimeMillis())
                        // 1. Select `控制` tab on left list
                        tapScreenRatio(0.115f, 0.160f)
                        delay(550L)
                        // 2. Open `控制设备` dropdown on top-right row
                        tapScreenRatio(0.860f, 0.218f)
                        delay(650L)
                        // 3. Pick `手柄` (2nd item in dropdown)
                        tapScreenRatio(0.860f, 0.326f)
                        justTappedGamepadOption = true
                        delay(950L)
                    }
                }

                GenshinScreenState.LOADING_SCREEN,
                GenshinScreenState.RECONNECTING_SERVER -> {
                    delay(1200L)
                }

                GenshinScreenState.WORLD_MAP,
                GenshinScreenState.ADVENTURER_HANDBOOK,
                GenshinScreenState.REWARD_POPUP,
                GenshinScreenState.DIALOG_NPC -> {
                    handleBlockingState(snap, gamepadConnected = true)
                    delay(500L)
                }

                GenshinScreenState.UNKNOWN -> {
                    if (justTappedGamepadOption) {
                        // Some versions display a confirmation dialog after selecting `手柄`
                        onProgress("处理手柄切换确认弹窗")
                        tapScreenRatio(0.615f, 0.655f)
                        justTappedGamepadOption = false
                        delay(750L)
                    } else if (switchedInSettings) {
                        tapGamepadButton(UhidVirtualGamepad.BTN_A, holdMs = 140L)
                        delay(450L)
                        executor.execShell("input keyevent 4", timeoutMs = 3000L)
                        delay(700L)
                    } else {
                        // Close any stray menu safely via top-right X / back
                        executor.execShell("input keyevent 4", timeoutMs = 3000L)
                        delay(700L)
                    }
                }

                else -> {
                    delay(600L)
                }
            }
        }
        val finalSnap = captureAndClassify()
        return finalSnap?.state == GenshinScreenState.OPEN_WORLD_GAMEPAD
    }

    /**
     * Calibrated one-shot Touch -> Xbox Controller sequence (kept for legacy callers; prefer
     * [switchTouchToGamepadVerified] whenever live frame capture is available).
     */
    suspend fun switchTouchToGamepadSequence(
        onProgress: (String) -> Unit = {}
    ): Boolean {
        onProgress("检测到触屏模式：打开派蒙菜单 → 设置 → 控制 → 切换「手柄」")
        // 1. Open Paimon Menu (top-left icon)
        tapScreenRatio(0.036f, 0.055f)
        delay(1100L)
        // 2. Tap Settings gear icon on left vertical strip (Touch-mode Paimon Menu y=0.728f!)
        tapScreenRatio(0.030f, 0.728f)
        delay(1100L)
        // 3. Select Control (`控制`) category (top category in Settings left list)
        tapScreenRatio(0.115f, 0.160f)
        delay(650L)
        // 4. Open Control Device (`控制设备`) dropdown (top-right first row, calibrated 0.860f, 0.218f!)
        tapScreenRatio(0.860f, 0.218f)
        delay(650L)
        // 5. Choose Controller (`手柄`) option in dropdown (calibrated 0.860f, 0.326f!)
        tapScreenRatio(0.860f, 0.326f)
        delay(950L)
        // 6. Close Settings -> Paimon Menu -> Open World via BTN_A (离开) + BACK (NEVER BTN_B = 更换!)
        tapGamepadButton(UhidVirtualGamepad.BTN_A, holdMs = 140L)
        delay(500L)
        executor.execShell("input keyevent 4", timeoutMs = 3000L)
        delay(700L)
        tapGamepadButton(UhidVirtualGamepad.BTN_A, holdMs = 140L)
        delay(500L)
        executor.execShell("input keyevent 4", timeoutMs = 3000L)
        delay(700L)
        return true
    }

    /**
     * Opportunistically picks up nearby loot, opens chests, activates statues, or harvests plants.
     */
    suspend fun collectLootInteract(gamepadConnected: Boolean, burstCount: Int = 3): String {
        repeat(burstCount.coerceIn(1, 5)) {
            if (gamepadConnected) {
                tapGamepadButton(UhidVirtualGamepad.BTN_X, holdMs = 95L)
            } else {
                tapScreenRatio(0.64f, 0.56f)
            }
            delay(160L)
        }
        return "触发自动拾取 / 交互 [X] ×$burstCount"
    }

    suspend fun tapGamepadButton(buttonMask: Int, holdMs: Long = 120L) {
        executor.gamepadSetState(buttonsMask = buttonMask)
        delay(holdMs)
        executor.gamepadReset()
    }

    suspend fun tapScreenRatio(rx: Float, ry: Float) {
        val w = screenWidthProvider().coerceAtLeast(1280)
        val h = screenHeightProvider().coerceAtLeast(720)
        val px = (w * rx.coerceIn(0.01f, 0.99f)).toInt()
        val py = (h * ry.coerceIn(0.01f, 0.99f)).toInt()
        executor.execShell("input tap $px $py", timeoutMs = 4000L)
    }
}
