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
 * - Adventurer Handbook daily reward check (`冒险之证`)
 *
 * Calibrated for Genshin Impact CN Android Xbox Controller layout:
 * - In UI dialogs: `BTN_B` = Confirm / Claim, `BTN_A` = Cancel / Back
 * - In Open World: `BTN_X` = Interact / Pickup, `BTN_B` = Attack, `BTN_A` = Jump,
 *   `BTN_Y` = Burst Q, `BTN_RT` = Skill E, `BTN_RB` = Sprint/Dodge
 */
class UiInteractionSpecialist(
    private val executor: ShizukuExecutor,
    private val screenWidthProvider: () -> Int = { 2560 },
    private val screenHeightProvider: () -> Int = { 1600 }
) {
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
                if (gamepadConnected) {
                    tapGamepadButton(UhidVirtualGamepad.BTN_B, holdMs = 140L)
                    delay(1000L)
                    tapGamepadButton(UhidVirtualGamepad.BTN_B, holdMs = 140L)
                } else {
                    tapScreenRatio(0.50f, 0.89f)
                    delay(1000L)
                    tapScreenRatio(0.50f, 0.89f)
                }
                delay(700L)
                "已领取「空月祝福」今日原石奖励"
            }

            GenshinScreenState.TITLE_OR_DOOR -> {
                if (gamepadConnected) {
                    tapGamepadButton(UhidVirtualGamepad.BTN_B, holdMs = 160L)
                }
                tapScreenRatio(0.50f, 0.62f)
                delay(2200L)
                "点击登录开门进入提瓦特"
            }

            GenshinScreenState.DEATH_REVIVE -> {
                if (gamepadConnected) {
                    tapGamepadButton(UhidVirtualGamepad.BTN_B, holdMs = 180L)
                    delay(700L)
                    tapGamepadButton(UhidVirtualGamepad.BTN_B, holdMs = 180L)
                } else {
                    tapScreenRatio(0.50f, 0.78f)
                }
                delay(2500L)
                "触发队伍全灭自动「复苏」"
            }

            GenshinScreenState.REWARD_POPUP -> {
                if (gamepadConnected) {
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
                if (gamepadConnected) {
                    tapGamepadButton(UhidVirtualGamepad.BTN_A, holdMs = 140L)
                } else {
                    tapScreenRatio(0.955f, 0.055f)
                }
                delay(650L)
                "退出「${snapshot.state.labelZh}」返回大世界"
            }

            GenshinScreenState.UNKNOWN -> {
                if (gamepadConnected) {
                    tapGamepadButton(UhidVirtualGamepad.BTN_B, holdMs = 120L)
                    delay(350L)
                    tapGamepadButton(UhidVirtualGamepad.BTN_A, holdMs = 120L)
                } else {
                    tapScreenRatio(0.50f, 0.80f)
                }
                delay(550L)
                "尝试退出未知/过渡弹窗"
            }

            else -> "当前状态无需阻塞处理"
        }
    }

    /**
     * Automatically switches Genshin Impact from Touch Mode (`触屏`) to Xbox Controller Mode (`手柄`)
     * via calibrated ratio taps through Shizuku shell `input tap`:
     * Paimon Icon -> Settings Gear -> Control Tab -> Control Type Dropdown -> Controller -> Close.
     */
    suspend fun switchTouchToGamepadSequence(
        onProgress: (String) -> Unit = {}
    ): Boolean {
        onProgress("检测到触屏模式：打开派蒙菜单 → 设置 → 控制 → 切换「手柄」")
        // 1. Open Paimon Menu (top-left icon)
        tapScreenRatio(0.040f, 0.055f)
        delay(1100L)
        // 2. Tap Settings gear icon on left vertical strip
        tapScreenRatio(0.028f, 0.725f)
        delay(1100L)
        // 3. Select Control (`控制`) category (top category in Settings left list)
        tapScreenRatio(0.145f, 0.145f)
        delay(700L)
        // 4. Open Control Device (`控制设备`) dropdown (top-right first row)
        tapScreenRatio(0.785f, 0.155f)
        delay(650L)
        // 5. Choose Controller (`手柄`) option in dropdown
        tapScreenRatio(0.785f, 0.255f)
        delay(850L)
        // 6. Confirm popup if shown, then close Settings + Paimon menu
        tapScreenRatio(0.615f, 0.655f)
        delay(650L)
        tapGamepadButton(UhidVirtualGamepad.BTN_B, holdMs = 140L)
        delay(500L)
        tapGamepadButton(UhidVirtualGamepad.BTN_A, holdMs = 140L)
        delay(600L)
        tapGamepadButton(UhidVirtualGamepad.BTN_A, holdMs = 140L)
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

    /**
     * Opens the Adventurer Handbook (`冒险之证`), attempts to claim available Daily Commission /
     * Encounter Points rewards, then cleanly returns to Open World.
     */
    suspend fun tryClaimAdventurerHandbookDaily(
        gamepadConnected: Boolean,
        onProgress: (String) -> Unit = {}
    ): String {
        onProgress("打开「冒险之证」检查每日委托与历练点奖励")
        if (gamepadConnected) {
            // Hold LB + D-pad UP opens Adventurer Handbook shortcut wheel in Xbox controller mode
            executor.gamepadSetState(
                dpad = UhidVirtualGamepad.DPAD_UP,
                buttonsMask = UhidVirtualGamepad.BTN_LB
            )
            delay(260L)
            executor.gamepadReset()
        } else {
            // Top-right book icon
            tapScreenRatio(0.855f, 0.055f)
        }
        delay(1200L)
        // Switch to Commission (`委托`) tab via RB/R-bumper or tap
        if (gamepadConnected) {
            tapGamepadButton(UhidVirtualGamepad.BTN_RB, holdMs = 120L)
            delay(650L)
            // Attempt to claim encounter point / commission reward via X / B
            tapGamepadButton(UhidVirtualGamepad.BTN_X, holdMs = 140L)
            delay(500L)
            tapGamepadButton(UhidVirtualGamepad.BTN_B, holdMs = 140L)
            delay(500L)
            // Exit Handbook back to Open World
            tapGamepadButton(UhidVirtualGamepad.BTN_A, holdMs = 140L)
            delay(550L)
            tapGamepadButton(UhidVirtualGamepad.BTN_A, holdMs = 140L)
        } else {
            tapScreenRatio(0.945f, 0.065f)
        }
        delay(700L)
        return "完成「冒险之证」每日历练点巡检"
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
