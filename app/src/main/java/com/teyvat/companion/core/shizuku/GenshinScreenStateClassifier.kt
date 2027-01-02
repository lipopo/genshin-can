package com.teyvat.companion.core.shizuku

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.abs

/**
 * Exhaustive real-time Genshin Impact screen states monitored by the Workflow Decision Brain.
 *
 * Every decision step in [AgentWorkflowBrain] checks the current [GenshinScreenState] before
 * dispatching to a micro-specialist (Traversal, Combat, UI Interaction, or Map Teleport).
 */
enum class GenshinScreenState(val labelZh: String, val isOpenWorldPlayable: Boolean = false) {
    NOT_IN_GENSHIN("未在原神前台", false),
    RECONNECTING_SERVER("重连服务器弹窗", false),
    WELKIN_MOON("空月祝福领取页", false),
    TITLE_OR_DOOR("登录/开门界面", false),
    LOADING_SCREEN("加载界面", false),
    REVIVE_FOOD("使用道具复苏角色", false),
    DEATH_REVIVE("队伍全灭·待复苏", false),
    PAIMON_MENU("派蒙菜单", false),
    SETTINGS_SCREEN("设置界面", false),
    WORLD_MAP("提瓦特大地图", false),
    ADVENTURER_HANDBOOK("冒险之证/手册", false),
    DIALOG_NPC("剧情/NPC对话", false),
    REWARD_POPUP("奖励/系统弹窗", false),
    OPEN_WORLD_GAMEPAD("大世界·Xbox手柄", true),
    OPEN_WORLD_TOUCH("大世界·触屏模式", true),
    UNKNOWN("未知界面", false)
}

enum class GenshinControlMode(val labelZh: String) {
    XBOX_GAMEPAD("Xbox手柄"),
    TOUCH_SCREEN("触屏模式"),
    UNKNOWN("未知")
}

/**
 * Real-time structured perception snapshot produced by [GenshinScreenStateClassifier] in < 6ms.
 */
data class ScreenStateSnapshot(
    val state: GenshinScreenState,
    val confidence: Float,
    val controlMode: GenshinControlMode,
    val combatEngaged: Boolean = false,
    val combatScore: Float = 0f,
    /** -1 (enemy left) .. 0 (center/unknown) .. +1 (enemy right) from red enemy HP bars. */
    val enemyDirectionHint: Float = 0f,
    val lootInteractPrompt: Boolean = false,
    val activeHpRatio: Float = 1f,
    /** Positive only for verified green strips on colored portraits. Zero includes unreadable slots. */
    val partySlotHpRatios: FloatArray = FloatArray(3),
    val partyAliveCount: Int = 1,
    val partySlotKeys: IntArray = IntArray(3),
    val enemyIndicatorVisible: Boolean = false,
    val skillEReady: Boolean = false,
    val burstQReady: Boolean = false,
    val minimapPresent: Boolean = false,
    val detail: String = "",
    val classifyMs: Long = 0L,
    val targetBarX: Float? = null,
    val targetBarSpan: Float = 0f,
    val targetBarY: Float? = null,
    val threatChevron: Boolean = false,
    val skillIcon: Long? = null,
    val bossBarVisible: Boolean = false,
    val breakFreePrompt: Boolean = false,
    val partyDimmed: Boolean = false,
    val enemyLevelX: Float? = null
) {
    fun swapKey(slot: Int): Int = partySlotKeys.getOrNull(slot) ?: UhidVirtualGamepad.DPAD_CENTER
    val isPlayable: Boolean get() = state.isOpenWorldPlayable
    val isGamepadReady: Boolean get() = state == GenshinScreenState.OPEN_WORLD_GAMEPAD
    val needsSwitchToGamepad: Boolean get() = state == GenshinScreenState.OPEN_WORLD_TOUCH
}

/**
 * Pure-Kotlin real-time visual state & HUD monitor (`< 6ms` per frame).
 *
 * Calibrated directly on live Lenovo Y700 (`2560×1600`, 16:10) and standard 16:9 Genshin Impact
 * frames, distinguishing:
 * - Open World Xbox Controller HUD (`RB`/`RT` pills + `Y`/`B`/`A` diamond + D-pad party icons)
 *   vs Touch Screen HUD (no Xbox button badges)
 * - Blocking entry/interrupt screens: Reconnecting server modal, Welkin Moon daily reward,
 *   Loading/Title screens, Death Revive, Paimon Menu, Settings, World Map, Adventurer Handbook,
 *   NPC Dialogue, and Reward Popups
 * - Live in-world tactical triggers: Enemy Combat engagement + enemy bearing, `[X]` Loot/Interact
 *   prompts, active & teammate HP bars, and E/Q skill readiness.
 */
class GenshinScreenStateClassifier {

    private var prevActiveHp: Float = -1f

    fun reset() {
        prevActiveHp = -1f
    }

    fun classify(
        bitmap: Bitmap,
        isGenshinForeground: Boolean = true
    ): ScreenStateSnapshot {
        val t0 = System.currentTimeMillis()
        if (!isGenshinForeground) {
            return ScreenStateSnapshot(
                state = GenshinScreenState.NOT_IN_GENSHIN,
                confidence = 1f,
                controlMode = GenshinControlMode.UNKNOWN,
                detail = "原神未处于前台",
                classifyMs = System.currentTimeMillis() - t0
            )
        }

        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        return classifyPixels(pixels, w, h, t0)
    }

    /**
     * Pure pixel-array entry point (also directly unit-testable on JVM without Android Bitmap!).
     */
    fun classifyPixels(
        pixels: IntArray,
        w: Int,
        h: Int,
        startMs: Long = System.currentTimeMillis()
    ): ScreenStateSnapshot {
        // 1. Global luminance & uniformity (Loading / White / Black screen check)
        var sumLum = 0L
        var brightWhite = 0
        var nearBlack = 0
        var globalCnt = 0
        val stepG = (w / 40).coerceAtLeast(4)
        var gy = (h * 0.08f).toInt()
        while (gy < (h * 0.92f).toInt()) {
            val row = gy * w
            var gx = (w * 0.08f).toInt()
            while (gx < (w * 0.92f).toInt()) {
                val c = pixels[row + gx]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val lum = (299 * r + 587 * g + 114 * b) / 1000
                sumLum += lum
                if (r > 235 && g > 235 && b > 235) brightWhite++
                if (lum < 18) nearBlack++
                globalCnt++
                gx += stepG
            }
            gy += stepG
        }
        val meanLum = if (globalCnt > 0) sumLum.toFloat() / globalCnt else 128f
        val whiteFrac = if (globalCnt > 0) brightWhite.toFloat() / globalCnt else 0f
        val blackFrac = if (globalCnt > 0) nearBlack.toFloat() / globalCnt else 0f
        // Warm cream-white Genshin loading screen (r,g,b >= 218, low chroma) & dark-slate night loading screen (lum 14..48, low chroma)
        val creamWhiteFrac = fracPixels(pixels, w, h, 0.08f, 0.92f, 0.08f, 0.92f, stepG) { r, g, b ->
            r > 218 && g > 212 && b > 200 && abs(r - b) < 28
        }
        val darkSlateLoadFrac = fracPixels(pixels, w, h, 0.08f, 0.92f, 0.08f, 0.92f, stepG) { r, g, b ->
            val lum = (299 * r + 587 * g + 114 * b) / 1000
            val sat = maxOf(r, maxOf(g, b)) - minOf(r, minOf(g, b))
            lum in 12..46 && sat < 22
        }
        val centerElementIcons = fracPixels(pixels, w, h, 0.30f, 0.70f, 0.43f, 0.57f, 3) { r, g, b ->
            val lum = (299 * r + 587 * g + 114 * b) / 1000
            lum in 120..215 && abs(r - b) < 26
        }

        // 2. Minimap cyan player arrow & circular HUD check (Open World primary anchor)
        val cyanArrowCount = countPixels(pixels, w, h, 0.092f, 0.125f, 0.105f, 0.155f, 2) { r, g, b ->
            b > 190 && g > 175 && r < 120 && (b - r) > 85
        }
        // Top-left Paimon white portrait badge presence
        val paimonBright = fracPixels(pixels, w, h, 0.015f, 0.062f, 0.015f, 0.095f, 3) { r, g, b ->
            r > 200 && g > 195 && b > 190
        }
        // In domains the Paimon portrait is replaced by a thinner exit icon.
        val boss = cyanArrowCount >= 8 && hasBossBar(pixels, w, h)
        val minimapPresent = cyanArrowCount >= 8 &&
            (paimonBright > .14f || (boss && paimonBright > .05f && readActiveHpRatio(pixels, w, h) > .02f))

        // A dark cliff can occupy the entire central crop during a night climb.
        // Only override the slate heuristic when the independent Xbox HUD anchors agree.
        val slateCandidate = darkSlateLoadFrac > 0.74f && centerElementIcons > 0.012f
        val visibleParty = if (slateCandidate && minimapPresent) PartyHudReader.read(pixels, w, h) else null
        val keyedWorld = visibleParty != null && visibleParty.keys.all { it != 0 }
        if (whiteFrac > 0.74f || blackFrac > 0.82f || creamWhiteFrac > 0.72f ||
            (slateCandidate && !keyedWorld) || meanLum < 26f || meanLum > 232f
        ) {
            return ScreenStateSnapshot(
                state = GenshinScreenState.LOADING_SCREEN,
                confidence = 0.95f,
                controlMode = GenshinControlMode.UNKNOWN,
                detail = when {
                    whiteFrac > 0.74f || creamWhiteFrac > 0.72f -> "亮色加载界面"
                    darkSlateLoadFrac > 0.74f -> "暗色元素条加载界面"
                    else -> "黑屏过场加载中"
                },
                classifyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            )
        }

        // Check before the world HUD, reward and wipe classifiers. The minimap can show through.
        val foodState = reviveFoodState(pixels, w, h)
        if (foodState != null) {
            val verified = foodState == GenshinScreenState.REVIVE_FOOD
            return ScreenStateSnapshot(
                foodState, if (verified) .86f else .40f,
                if (verified) GenshinControlMode.XBOX_GAMEPAD else GenshinControlMode.UNKNOWN,
                detail = if (verified) "疑似复苏食物选择框，仅允许取消" else "疑似物品弹窗，手柄提示不明",
                classifyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            )
        }

        // 3. Reconnecting Server modal ("重新连接服务器": dark slate rounded box dead-center)
        val centerBoxSlate = fracPixels(pixels, w, h, 0.32f, 0.68f, 0.45f, 0.55f, 4) { r, g, b ->
            r in 32..68 && g in 40..78 && b in 54..96 && (b - r) in 8..34
        }
        val centerBoxWhiteText = fracPixels(pixels, w, h, 0.41f, 0.59f, 0.48f, 0.525f, 2) { r, g, b ->
            r > 205 && g > 205 && b > 205
        }
        val outerDark = fracPixels(pixels, w, h, 0.05f, 0.25f, 0.30f, 0.75f, 6) { r, g, b ->
            (299 * r + 587 * g + 114 * b) / 1000 < 58
        }
        if (!minimapPresent && centerBoxSlate > 0.52f && centerBoxWhiteText > 0.025f && outerDark > 0.70f) {
            return ScreenStateSnapshot(
                state = GenshinScreenState.RECONNECTING_SERVER,
                confidence = 0.94f,
                controlMode = GenshinControlMode.UNKNOWN,
                detail = "检测到「重新连接服务器」弹窗，等待重连",
                classifyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            )
        }

        // 4. Welkin Moon daily reward screen ("领取今日空月祝福奖励": dark/starry backdrop + centered blue/violet/silver moon + bottom cream-gold prompt)
        val welkinMoonBlue = fracPixels(pixels, w, h, 0.34f, 0.66f, 0.16f, 0.68f, 5) { r, g, b ->
            (b > 125 && b > r + 14 && g > 80) || (b > 170 && g > 165 && r > 155 && b >= r)
        }
        val welkinBottomGold = fracPixels(pixels, w, h, 0.36f, 0.64f, 0.76f, 0.90f, 2) { r, g, b ->
            r > 170 && g > 140 && b < 155 && (r - b) > 32
        }
        val welkinTopRightDark = fracPixels(pixels, w, h, 0.76f, 0.96f, 0.12f, 0.48f, 6) { r, g, b ->
            (299 * r + 587 * g + 114 * b) / 1000 < 62
        }
        // The translucent 16:10 variant has a white title and remaining-days line over daylight.
        // Keep the original gold variant separate and require the bilateral moon + central crest.
        fun moonWing(x0: Float, x1: Float) = fracPixels(pixels,w,h,x0,x1,.282f,.431f,3) { r,g,b ->
            b >= 180 && b - r > 20 && g > 112
        }
        fun cream(y0: Float, y1: Float) = fracPixels(pixels,w,h,.381f,.619f,y0,y1,2) { r,g,b ->
            r > 202 && g > 195 && b > 167 && r >= b
        }
        // The right wing shifts from blue to pink, and the day counter can
        // be much dimmer than the main text. OCR still gates the action.
        val silverMoon = !minimapPresent && welkinMoonBlue > .26f &&
            moonWing(.405f,.438f) > .35f && moonWing(.562f,.595f) > .20f &&
            cream(.778f,.815f) > .055f &&
            fracPixels(pixels,w,h,.461f,.539f,.828f,.857f,1) { r,g,b ->
                r > 162 && g > 150 && b > 110 && r >= b
            } > .035f &&
            fracPixels(pixels,w,h,.448f,.552f,.61f,.69f,3) { r,g,b ->
                b >= 100 && b-r > 30 && b-g > 18
            } > .22f
        if (silverMoon || !minimapPresent && outerDark > 0.50f && welkinTopRightDark > 0.55f &&
            welkinMoonBlue > 0.08f && welkinBottomGold > 0.010f
        ) {
            return ScreenStateSnapshot(
                state = GenshinScreenState.WELKIN_MOON,
                confidence = 0.92f,
                controlMode = GenshinControlMode.UNKNOWN,
                detail = "检测到「空月祝福」每日领取界面",
                classifyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            )
        }

        // The single primogem receipt still expects touch even if a controller is attached.
        if (!minimapPresent && cream(.278f,.306f) > .015f &&
            fracPixels(pixels,w,h,.458f,.542f,.36f,.482f,2) { r,g,b ->
                r > 180 && r-b > 52 && g > 100
            } > .32f &&
            fracPixels(pixels,w,h,.48f,.52f,.392f,.465f,2) { r,g,b ->
                b > 180 && b-r > 25 && g > 144
            } > .11f &&
            fracPixels(pixels,w,h,.463f,.537f,.49f,.513f,2) { r,g,b ->
                minOf(r,g,b) > 190
            } > .50f &&
            fracPixels(pixels,w,h,.44f,.56f,.874f,.901f,2) { r,g,b ->
                // Night mode attenuates the "点击空白区域继续" prompt to pale grey.
                r > 128 && g > 125 && b > 116 && r+9 >= b
            } > .04f) {
            return ScreenStateSnapshot(GenshinScreenState.REWARD_POPUP, .94f,
                GenshinControlMode.TOUCH_SCREEN, detail = "原石获得回执，点击空白区域继续")
        }

        // 5. Open World check -> Distinguish Xbox Gamepad Mode vs Touch Screen Mode!
        if (minimapPresent) {
            val xboxScore = computeXboxHudScore(pixels, w, h)
            val isXbox = xboxScore >= 0.42f
            val controlMode = if (isXbox) GenshinControlMode.XBOX_GAMEPAD else GenshinControlMode.TOUCH_SCREEN

            val activeHp = readActiveHpRatio(pixels, w, h)
            val party = visibleParty ?: PartyHudReader.read(pixels, w, h)
            val partyHps = party.hp
            val aliveOffField = partyHps.count { it > 0.04f }
            val partyAliveCount = (if (activeHp > 0.02f) 1 else 0) + aliveOffField

            val signals = detectCombatSignals(pixels, w, h, activeHp)
            val breakFree = isXbox && hasBreakFreePrompt(pixels, w, h)
            val level = if (isXbox && !boss && signals.x == null)
                EnemyLevelReader.closest(pixels, w, h) else null
            val lootPrompt = detectLootInteractPrompt(pixels, w, h, isXbox)
            val hud = if (isXbox) CombatHudLayout.GAMEPAD else CombatHudLayout.TOUCH
            val skillEReady = hud.ready(pixels, w, h, burst = false)
            val burstQReady = hud.ready(pixels, w, h, burst = true)

            prevActiveHp = activeHp

            val state = if (isXbox) GenshinScreenState.OPEN_WORLD_GAMEPAD else GenshinScreenState.OPEN_WORLD_TOUCH
            val detail = buildString {
                append(state.labelZh)
                append(" | HP=").append((activeHp * 100).toInt()).append('%')
                if (signals.engaged || boss) append(" | 遇怪战斗(").append(String.format(java.util.Locale.US, "%.2f", signals.score)).append(')')
                if (lootPrompt) append(" | 可拾取/交互[X]")
                if (burstQReady) append(" | Q就绪")
            }
            return ScreenStateSnapshot(
                state = state,
                confidence = if (isXbox) (0.72f + 0.25f * xboxScore).coerceAtMost(0.99f) else 0.86f,
                controlMode = controlMode,
                combatEngaged = signals.engaged || boss || breakFree,
                breakFreePrompt = breakFree,
                combatScore = if (boss) maxOf(.6f, signals.score) else signals.score,
                bossBarVisible = boss,
                enemyDirectionHint = signals.direction,
                targetBarX = signals.x,
                targetBarSpan = signals.span,
                targetBarY = signals.y,
                threatChevron = signals.chevron,
                lootInteractPrompt = lootPrompt,
                activeHpRatio = activeHp,
                partySlotHpRatios = partyHps,
                partySlotKeys = party.keys,
                partyDimmed = party.dimmed,
                enemyLevelX = level,
                enemyIndicatorVisible = signals.indicator || boss || level != null,
                partyAliveCount = partyAliveCount.coerceIn(0, 4),
                skillEReady = skillEReady,
                skillIcon = if (isXbox && skillEReady) readSkillIcon(pixels, w, h) else null,
                burstQReady = burstQReady,
                minimapPresent = true,
                detail = detail,
                classifyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            )
        }

        // 6. Non-Open-World UI Screens (no minimap)
        // 6a. Settings Screen (`设置`): frosted translucent left list + cream horizontal option pills on right
        // (`x=0.32..0.96, y=0.20..0.90`) + gold Settings gear at top-left (`x=0.02..0.075, y=0.015..0.085`),
        // OR legacy dark-slate sidebar with right settings panel.
        // Also detects live Xbox vs Touch mode INSIDE Settings via bottom-right `(B) 更换 / (A) 离开` badges!
        val leftSidebarDark = fracPixels(pixels, w, h, 0.02f, 0.22f, 0.18f, 0.88f, 5) { r, g, b ->
            r in 36..82 && g in 40..88 && b in 50..104 && abs(b - r) < 35
        }
        val leftSidebarIcons = fracPixels(pixels, w, h, 0.02f, 0.22f, 0.35f, 0.85f, 4) { r, g, b ->
            r > 195 && g > 185 && b > 165
        }
        val settingsRightPills = fracPixels(pixels, w, h, 0.32f, 0.96f, 0.20f, 0.90f, 5) { r, g, b ->
            r in 185..238 && g in 180..232 && b in 165..222 && r >= b - 8
        }
        val settingsTopLeftGearGold = fracPixels(pixels, w, h, 0.02f, 0.075f, 0.015f, 0.085f, 2) { r, g, b ->
            r > 170 && g > 145 && b < 155 && (r - b) > 25
        }
        val settingsLeftFrosted = fracPixels(pixels, w, h, 0.04f, 0.24f, 0.18f, 0.88f, 5) { r, g, b ->
            (299 * r + 587 * g + 114 * b) / 1000 < 185
        }
        val settingsTopRightClose = fracPixels(pixels, w, h, 0.925f, 0.975f, 0.02f, 0.085f, 2) { r, g, b ->
            r > 195 && g > 190 && b > 175
        }
        val settingsXboxBRed = fracPixels(pixels, w, h, 0.785f, 0.825f, 0.920f, 0.975f, 2) { r, g, b ->
            r > 125 && r > g + 35 && r > b + 35
        }
        val settingsXboxAGreen = fracPixels(pixels, w, h, 0.882f, 0.918f, 0.920f, 0.975f, 2) { r, g, b ->
            g > 110 && g > r + 20 && g > b + 20
        }
        val settingsControlMode = if (settingsXboxBRed > 0.015f && settingsXboxAGreen > 0.015f) {
            GenshinControlMode.XBOX_GAMEPAD
        } else {
            GenshinControlMode.TOUCH_SCREEN
        }
        if (settingsRightPills > 0.48f && settingsTopLeftGearGold > 0.12f &&
            (settingsLeftFrosted > 0.40f || settingsTopRightClose > 0.12f)
        ) {
            return ScreenStateSnapshot(
                state = GenshinScreenState.SETTINGS_SCREEN,
                confidence = 0.90f,
                controlMode = settingsControlMode,
                detail = if (settingsControlMode == GenshinControlMode.XBOX_GAMEPAD) {
                    "检测到系统「设置」界面 (当前控制设备=手柄)"
                } else {
                    "检测到系统「设置」界面 (当前控制设备=触屏)"
                },
                classifyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            )
        }

        // 6a-2. Paimon Menu (`派蒙菜单`): narrow dark-slate left icon strip (`x=0.005..0.055`) + translucent
        // beige grid panel (`x=0.07..0.45`), OR legacy dark sidebar. Checked BEFORE Title/Door so bright
        // sky on the right half of Paimon Menu never false-triggers TITLE_OR_DOOR!
        val paimonLeftStrip = fracPixels(pixels, w, h, 0.005f, 0.055f, 0.30f, 0.92f, 4) { r, g, b ->
            r in 45..130 && g in 50..135 && b in 60..150 && b >= r - 6
        }
        val paimonMidPanel = fracPixels(pixels, w, h, 0.07f, 0.45f, 0.36f, 0.86f, 5) { r, g, b ->
            r in 100..220 && g in 100..220 && b in 95..215 && abs(r - b) < 32
        }
        // Xbox Paimon grid has dark slate tiles, unlike the touch menu.
        val xboxTiles = fracPixels(pixels, w, h, .067f, .491f, .368f, .89f, 4) { r, g, b ->
            r in 53..100 && g in 63..109 && b in 78..130 && b-r in 14..44
        }
        val profile = fracPixels(pixels, w, h, .075f, .47f, .06f, .30f, 4) { r, g, b ->
            r > 165 && g > 150 && b > 125 && r-b in 10..70
        }
        // The profile background can be dark and the floating overlay obscures the
        // left rail. Count actual slate tiles separated by bright vertical gutters.
        val xboxGrid = xboxTiles > .46f && w.toFloat()/h in 1.57f..1.63f &&
            listOf(.180f, .280f, .381f).count { center ->
                fracPixels(pixels,w,h,center-.003f,center+.003f,.38f,.875f,1) { r,g,b ->
                    r > 166 && g > 158 && b > 132
                } > .65f
            } >= 2
        if (xboxGrid || (paimonLeftStrip > .60f && xboxTiles > .48f && profile > .32f) ||
            (paimonLeftStrip > 0.65f && paimonMidPanel > 0.62f && settingsRightPills < 0.35f)) {
            return ScreenStateSnapshot(
                state = GenshinScreenState.PAIMON_MENU,
                confidence = 0.88f,
                controlMode = GenshinControlMode.UNKNOWN,
                detail = "检测到「派蒙菜单」",
                classifyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            )
        }

        if (leftSidebarDark > 0.50f && leftSidebarIcons in 0.04f..0.32f) {
            // Distinguish Settings screen (right side has uniform dark-cream/slate list panel) vs Paimon menu
            val rightSettingsPanel = fracPixels(pixels, w, h, 0.28f, 0.94f, 0.14f, 0.88f, 6) { r, g, b ->
                r in 215..250 && g in 205..242 && b in 182..225
            }
            val rightSettingsDark = fracPixels(pixels, w, h, 0.28f, 0.94f, 0.14f, 0.88f, 6) { r, g, b ->
                r in 45..95 && g in 50..102 && b in 62..118
            }
            if (rightSettingsPanel > 0.45f || rightSettingsDark > 0.55f) {
                return ScreenStateSnapshot(
                    state = GenshinScreenState.SETTINGS_SCREEN,
                    confidence = 0.86f,
                    controlMode = settingsControlMode,
                    detail = "检测到系统「设置」界面",
                    classifyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
                )
            }
            return ScreenStateSnapshot(
                state = GenshinScreenState.PAIMON_MENU,
                confidence = 0.85f,
                controlMode = GenshinControlMode.UNKNOWN,
                detail = "检测到「派蒙菜单」",
                classifyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            )
        }

        // 6b. Adventurer Handbook (beige parchment book covering center)
        val parchmentCenter = fracPixels(pixels, w, h, 0.16f, 0.84f, 0.16f, 0.84f, 6) { r, g, b ->
            r in 215..252 && g in 200..240 && b in 168..215 && r >= g && g >= b
        }
        if (parchmentCenter > 0.48f) {
            return ScreenStateSnapshot(
                state = GenshinScreenState.ADVENTURER_HANDBOOK,
                confidence = 0.84f,
                controlMode = GenshinControlMode.UNKNOWN,
                detail = "检测到「冒险之证/手册」界面",
                classifyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            )
        }

        // 6c. World Map (strong map terrain greens/tans/blues + top-right resin bar OR right Teleport/Pin drawer)
        val mapPalette = fracPixels(pixels, w, h, 0.10f, 0.90f, 0.10f, 0.90f, 6) { r, g, b ->
            (g > r + 8 && g > b + 15 && g in 90..195) || // map grass
                (b > r + 25 && g > r + 10 && b in 115..215) || // map water
                (r in 165..225 && g in 148..208 && b in 105..165) // map road/sand
        }
        val topRightResinBar = fracPixels(pixels, w, h, 0.72f, 0.96f, 0.02f, 0.08f, 3) { r, g, b ->
            r in 20..65 && g in 25..75 && b in 35..90
        }
        val rightDrawerParchment = fracPixels(pixels, w, h, 0.70f, 0.96f, 0.16f, 0.84f, 8) { r, g, b ->
            r in 165..248 && g in 160..242 && b in 135..228 && (r - b) in 4..55
        }
        val rightDrawerHeaderDark = fracPixels(pixels, w, h, 0.68f, 0.98f, 0.00f, 0.08f, 4) { r, g, b ->
            r in 26..82 && g in 32..92 && b in 44..108
        }
        val rightDrawerDarkSlate = fracPixels(pixels, w, h, 0.60f, 0.96f, 0.14f, 0.84f, 8) { r, g, b ->
            r in 32..92 && g in 38..102 && b in 46..118 && (b - r) in 2..36
        }
        val mapBottomXboxBRed = fracPixels(pixels, w, h, 0.79f, 0.86f, 0.91f, 0.98f, 2) { r, g, b ->
            r > 125 && r > g + 35 && r > b + 35
        }
        val mapBottomXboxAGreen = fracPixels(pixels, w, h, 0.88f, 0.95f, 0.91f, 0.98f, 2) { r, g, b ->
            g > 110 && g > r + 20 && g > b + 20
        }
        val leftMapPalette = fracPixels(pixels, w, h, 0.08f, 0.68f, 0.10f, 0.90f, 6) { r, g, b ->
            (g > r + 8 && g > b + 15 && g in 90..195) ||
                (b > r + 25 && g > r + 10 && b in 115..215) ||
                (r in 165..225 && g in 148..208 && b in 105..165)
        }
        // On 16:10 the login sky and columns can match map terrain. Verify the five
        // monochrome action icons and the bottom-center prompt before considering a map.
        if (w.toFloat()/h in 1.57f..1.63f && mapBottomXboxBRed < .01f && mapBottomXboxAGreen < .01f) {
            val icons = listOf(324,377,430,483,536).count { y ->
                val top = (y-14)/600f
                val bottom = (y+14)/600f
                val light = fracPixels(pixels,w,h,.923f,.952f,top,bottom,2) { r,g,b -> minOf(r,g,b)>224 }
                val dark = fracPixels(pixels,w,h,.923f,.952f,top,bottom,2) { r,g,b -> maxOf(r,g,b)<95 }
                light > .38f && dark > .08f
            }
            val prompt = fracPixels(pixels,w,h,.469f,.531f,.925f,.951f,2) { r,g,b -> minOf(r,g,b)>215 }
            if (icons >= 4 && prompt in .05f.. .65f) {
                return ScreenStateSnapshot(state=GenshinScreenState.TITLE_OR_DOOR, confidence=.95f,
                    controlMode=GenshinControlMode.UNKNOWN, detail="登录界面右侧图标及进入提示",
                    classifyMs=(System.currentTimeMillis()-startMs).coerceAtLeast(0L))
            }
        }
        // Luhua's ochre terrain can fall just below the generic palette cutoff.
        // Require three independent drawer cues before accepting the narrower case.
        val anchorDrawer = leftMapPalette > .20f && rightDrawerParchment > .65f &&
            rightDrawerHeaderDark > .65f &&
            ScriptedMapTeleporter.hasTeleportHeaderIcon(w, h) { x, y -> pixels[y * w + x] }
        if (anchorDrawer || hasMapReticleAndLayerSelector(pixels, w, h) ||
            (mapPalette > 0.24f && topRightResinBar > 0.24f) ||
            (mapPalette > 0.24f && mapBottomXboxBRed > 0.010f && mapBottomXboxAGreen > 0.010f) ||
            (rightDrawerParchment > 0.26f && leftMapPalette > 0.26f) ||
            (rightDrawerHeaderDark > 0.65f && rightDrawerDarkSlate > 0.45f && leftMapPalette > 0.26f)
        ) {
            return ScreenStateSnapshot(
                state = GenshinScreenState.WORLD_MAP,
                confidence = 0.86f,
                controlMode = GenshinControlMode.UNKNOWN,
                detail = when {
                    rightDrawerParchment > 0.26f -> "检测到「提瓦特大地图·传送/标记抽屉」"
                    rightDrawerDarkSlate > 0.45f -> "检测到「提瓦特大地图·地区切换菜单」"
                    else -> "检测到「提瓦特大地图」界面"
                },
                classifyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            )
        }

        // 6d. Death Revive screen (desaturated dark OR modern crimson-vignette "注意敌人 / 复苏" banner)
        val lowSatDark = fracPixels(pixels, w, h, 0.15f, 0.85f, 0.15f, 0.85f, 6) { r, g, b ->
            val maxC = maxOf(r, maxOf(g, b))
            val minC = minOf(r, minOf(g, b))
            (maxC - minC) < 22 && maxC < 95
        }
        val reviveButtonBright = fracPixels(pixels, w, h, 0.35f, 0.65f, 0.68f, 0.86f, 3) { r, g, b ->
            r > 205 && g > 195 && b > 180
        }
        val deathDarkVignette = fracPixels(pixels, w, h, 0.15f, 0.85f, 0.15f, 0.85f, 6) { r, g, b ->
            (299 * r + 587 * g + 114 * b) / 1000 < 78
        }
        val deathTitleWhite = fracPixels(pixels, w, h, 0.38f, 0.62f, 0.34f, 0.44f, 3) { r, g, b ->
            r > 210 && g > 200 && b > 195
        }
        val deathCoralSubtitle = fracPixels(pixels, w, h, 0.24f, 0.76f, 0.45f, 0.54f, 3) { r, g, b ->
            r > 145 && r > g + 38 && r > b + 38
        }
        val deathBottomPrompt = fracPixels(pixels, w, h, 0.44f, 0.57f, 0.87f, 0.94f, 2) { r, g, b ->
            r > 180 && g > 180 && b > 175
        }
        if ((lowSatDark > 0.62f && reviveButtonBright > 0.02f) ||
            (deathDarkVignette > 0.72f && deathTitleWhite > 0.08f && deathCoralSubtitle > 0.035f && deathBottomPrompt > 0.01f)
        ) {
            return ScreenStateSnapshot(
                state = GenshinScreenState.DEATH_REVIVE,
                confidence = 0.90f,
                controlMode = GenshinControlMode.UNKNOWN,
                detail = "检测到队伍全灭「复苏」提示",
                classifyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            )
        }

        // 6e. NPC Dialog (bottom dark subtitle bar + crisp white dialogue text)
        val dialogDarkBar = fracPixels(pixels, w, h, 0.18f, 0.82f, 0.78f, 0.94f, 4) { r, g, b ->
            (299 * r + 587 * g + 114 * b) / 1000 < 62
        }
        val dialogWhiteText = fracPixels(pixels, w, h, 0.22f, 0.78f, 0.80f, 0.92f, 3) { r, g, b ->
            r > 215 && g > 215 && b > 215
        }
        if (dialogDarkBar > 0.45f && dialogWhiteText > 0.015f) {
            return ScreenStateSnapshot(
                state = GenshinScreenState.DIALOG_NPC,
                confidence = 0.85f,
                controlMode = GenshinControlMode.UNKNOWN,
                detail = "检测到剧情 / NPC 对话框",
                classifyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            )
        }

        // 6f. Reward / Obtain-Item / Notice popup:
        //     Case 1: dark outer backdrop + golden/champagne border or title
        //     Case 2: Genshin "获得物品" dark slate horizontal banner (y=0.26..0.72) + bright item tiles + dimmed top/bottom
        val rewardGoldBorder = fracPixels(pixels, w, h, 0.22f, 0.78f, 0.22f, 0.78f, 4) { r, g, b ->
            r > 185 && g > 152 && b < 145 && (r - b) > 45
        }
        val rewardDarkRibbon = fracPixels(pixels, w, h, 0.12f, 0.88f, 0.28f, 0.68f, 5) { r, g, b ->
            r in 26..78 && g in 32..86 && b in 44..104 && (b - r) in 4..36
        }
        val rewardTopDim = fracPixels(pixels, w, h, 0.10f, 0.90f, 0.04f, 0.18f, 6) { r, g, b ->
            (299 * r + 587 * g + 114 * b) / 1000 < 72
        }
        val rewardBottomDim = fracPixels(pixels, w, h, 0.10f, 0.90f, 0.80f, 0.95f, 6) { r, g, b ->
            (299 * r + 587 * g + 114 * b) / 1000 < 72
        }
        val rewardCenterCards = fracPixels(pixels, w, h, 0.30f, 0.70f, 0.38f, 0.62f, 4) { r, g, b ->
            (299 * r + 587 * g + 114 * b) / 1000 > 135
        }
        if ((outerDark > 0.48f && rewardGoldBorder > 0.018f) ||
            (rewardTopDim > 0.55f && rewardBottomDim > 0.55f && rewardDarkRibbon > 0.35f &&
                (rewardGoldBorder > 0.008f || rewardCenterCards > 0.06f))
        ) {
            return ScreenStateSnapshot(
                state = GenshinScreenState.REWARD_POPUP,
                confidence = 0.84f,
                controlMode = GenshinControlMode.UNKNOWN,
                detail = "检测到奖励/获得物品系统弹窗",
                classifyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            )
        }

        // 6g. Title / Login Door (supports Day bright clouds, Dusk warm peach sky, AND Night starry Celestia bridge!)
        val doorBottomPrompt = fracPixels(pixels, w, h, 0.36f, 0.64f, 0.80f, 0.93f, 3) { r, g, b ->
            r > 205 && g > 200 && b > 185
        }
        val doorCenterBridgeBright = fracPixels(pixels, w, h, 0.38f, 0.62f, 0.35f, 0.78f, 4) { r, g, b ->
            (299 * r + 587 * g + 114 * b) / 1000 > 155
        }
        val doorSkyBlueOrDusk = fracPixels(pixels, w, h, 0.08f, 0.92f, 0.04f, 0.36f, 6) { r, g, b ->
            (b > r + 16 && b > 65) || // Day or starry night sky
                (r > 165 && g > 110 && b > 95 && r > b + 20) // Dusk/sunset sky
        }
        val doorDayMatch = meanLum > 168f && (whiteFrac > 0.22f || creamWhiteFrac > 0.28f)
        val doorTwilightMatch = doorSkyBlueOrDusk > 0.45f && doorCenterBridgeBright > 0.14f && doorBottomPrompt > 0.012f && outerDark < 0.45f
        if (doorDayMatch || doorTwilightMatch) {
            return ScreenStateSnapshot(
                state = GenshinScreenState.TITLE_OR_DOOR,
                confidence = if (doorDayMatch) 0.82f else 0.79f,
                controlMode = GenshinControlMode.UNKNOWN,
                detail = if (doorDayMatch) "检测到启动登录/开门界面(日间)" else "检测到启动登录/开门界面(黄昏/夜间)",
                classifyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            )
        }

        return ScreenStateSnapshot(
            state = GenshinScreenState.UNKNOWN,
            confidence = 0.50f,
            controlMode = GenshinControlMode.UNKNOWN,
            detail = "过渡或未识别界面 (meanLum=${meanLum.toInt()})",
            classifyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
        )
    }

    /**
     * Computes Xbox Controller HUD presence score [0..1] using exact live-calibrated `RB`/`RT`
     * white-grey pills (`RGB ~175..245` depending on dark/bright scene tint), `LB` gadget pill,
     * and colored `Y`/`B`/`A` diamond badges on 16:10 & 16:9 Genshin frames.
     */
    // Dark uncharted edges and the play-time banner can hide both palette and resin bar.
    // Require the centered white ring AND the cyan rim of the right-hand surface selector.
    internal fun hasMapReticleAndLayerSelector(p: IntArray, w: Int, h: Int): Boolean {
        if (h < 240 || w < h) return false
        val rim = (0 until 32).count { i ->
            val a = i*Math.PI/16
            (h*28/1000..h*36/1000).any { r ->
                val x = w - (.08f*h).toInt() + Math.round(r*kotlin.math.cos(a)).toInt()
                val y = (.43f*h).toInt() + Math.round(r*kotlin.math.sin(a)).toInt()
                val c = p[y*w+x]
                val blue = c and 255
                blue >= 155 && blue - (c shr 16 and 255) > 55 && (c shr 8 and 255) > 106
            }
        }
        // Outside a charted region the layer button vanishes. The white diamond
        // on the left zoom rail remains visible at a variable vertical position.
        fun light(x: Int, y: Int): Boolean {
            val c = p[y*w+x]
            return (c shr 16 and 255) > 203 && (c shr 8 and 255) > 201 && (c and 255) > 181
        }
        if (rim < 16) {
            val x = h / 20
            val d = maxOf(2, h / 100)
            fun nearWhite(cx: Int, cy: Int) = (-1..1).any { dx -> (-1..1).any { dy -> light(cx+dx,cy+dy) } }
            if ((h/4..h*3/4).none { y ->
                    !light(x,y) && nearWhite(x-d,y) && nearWhite(x+d,y) &&
                        nearWhite(x,y-d) && nearWhite(x,y+d) &&
                        !light(x,y-2*d) && !light(x,y+2*d)
                }) return false
        }
        val arcs = (0 until 32).count { i ->
            val a = i*Math.PI/16
            fun at(r: Int) = light(w/2+Math.round(r*kotlin.math.cos(a)).toInt(),
                h/2+Math.round(r*kotlin.math.sin(a)).toInt())
            (h*29/1000..h*36/1000).any(::at) && !at(h*23/1000) && !at(h*42/1000)
        }
        return arcs >= 19
    }

    private fun computeXboxHudScore(pixels: IntArray, w: Int, h: Int): Float {
        // On the tablet, a sunlit wooden floor can satisfy the red B / yellow Y tests.
        // Check the paired touch jump and sprint glyphs plus the attack slot first.
        fun touchGlyph(right: Float, y: Float): Float {
            val x = 1f - right * h / w
            val dx = .035f * h / w
            return fracPixels(pixels, w, h, x-dx, x+dx, y-.035f, y+.035f, 2) { r,g,b ->
                r > 193 && g > 190 && b > 185 && abs(r-b) < 34
            }
        }
        if (touchGlyph(.132f, .688f) in .19f.. .66f &&
            touchGlyph(.132f, .866f) in .19f.. .66f &&
            touchGlyph(.278f, .794f) in .07f.. .72f) return 0f
        // RB badge pill: x=0.958..0.994, y=0.604..0.642 (neutral bright grey/white pill >= 165)
        val rbWhite = fracPixels(pixels, w, h, 0.958f, 0.994f, 0.604f, 0.642f, 2) { r, g, b ->
            r > 165 && g > 165 && b > 165 && abs(r - b) < 28
        }
        // RT badge pill: x=0.958..0.996, y=0.696..0.742 (neutral bright grey/white pill >= 165)
        val rtWhite = fracPixels(pixels, w, h, 0.958f, 0.996f, 0.696f, 0.742f, 2) { r, g, b ->
            r > 165 && g > 165 && b > 165 && abs(r - b) < 28
        }
        // Colored Y (yellow), B (red), A (green) letter circles in x=0.870..0.942, y=0.800..0.920
        // (Covers BOTH standing Y/B/A diamond AND dimmed climbing/gliding/swimming A/B dark-circle badges!)
        val diamondColored = fracPixels(pixels, w, h, 0.870f, 0.942f, 0.800f, 0.920f, 2) { r, g, b ->
            (r > 120 && g > 105 && b < 72 && (r - b) > 50) || // yellow Y
                (r > 125 && g < 80 && b < 80 && (r - g) > 45) || // bright red B
                (g > 115 && r < 95 && b < 85 && (g - b) > 35) // bright green A
        }
        // Dimmed climbing/swimming/gliding dark-circle A/B badges (survives 960x600 JPEG downscale over bright water!)
        val climbAbDark = fracPixels(pixels, w, h, 0.880f, 0.942f, 0.815f, 0.885f, 2) { r, g, b ->
            (299 * r + 587 * g + 114 * b) / 1000 < 70
        }
        val climbAbColored = fracPixels(pixels, w, h, 0.880f, 0.942f, 0.815f, 0.885f, 2) { r, g, b ->
            (r > 82 && r > g + 22 && r > b + 22) || // dimmed red B
                (g > 82 && g > r + 18 && g > b + 18) // dimmed green A
        }
        val hasClimbAbBadges = climbAbDark > 0.08f && climbAbColored > 0.012f
        // LB + B gadget badge at bottom-right (ALWAYS visible in ALL postures: standing/climbing/swimming/gliding!)
        val lbWhite = fracPixels(pixels, w, h, 0.755f, 0.785f, 0.942f, 0.975f, 2) { r, g, b ->
            (r + g + b) / 3 > 140
        }
        val lbBDark = fracPixels(pixels, w, h, 0.796f, 0.820f, 0.942f, 0.976f, 2) { r, g, b ->
            (299 * r + 587 * g + 114 * b) / 1000 < 72
        }
        val lbBRed = fracPixels(pixels, w, h, 0.796f, 0.820f, 0.942f, 0.976f, 2) { r, g, b ->
            r > 82 && r > g + 20 && r > b + 20
        }
        val hasLbPlusBBadge = lbWhite > 0.12f && lbBDark > 0.06f && lbBRed > 0.012f
        // Bottom-left Xbox [View/Select] icon (x=0.024..0.046, y=0.940..0.974; 0.38+ on 960x600 in all postures!)
        val selectChatWhite = fracPixels(pixels, w, h, 0.024f, 0.046f, 0.940f, 0.974f, 2) { r, g, b ->
            (r + g + b) / 3 > 150
        }

        // Touch Screen mode ALSO renders a white chat speech bubble at bottom-left (`selectChatWhite`),
        // and sunlit stone floors/snow/sky can light up `lbWhite` even with ZERO Xbox HUD buttons.
        // Therefore `lbWhite` and `selectChatWhite` may only reinforce genuine Xbox-exclusive cues:
        // `RB`/`RT` shoulder pills, `Y`/`B`/`A` diamond, dimmed climbing `A`/`B` dark-circle badges,
        // or the bottom-right `LB + B` gadget badge (present in all postures, 0.000 in Touch mode).
        val hasPrimaryXboxCue = rbWhite > 0.10f || rtWhite > 0.12f || diamondColored > 0.0045f ||
            hasClimbAbBadges || hasLbPlusBBadge
        var score = 0f
        if (rbWhite > 0.10f) score += 0.35f
        if (rtWhite > 0.12f) score += 0.35f
        if (diamondColored > 0.0045f || hasClimbAbBadges) score += 0.28f
        if (hasLbPlusBBadge) score += 0.35f else if (lbWhite > 0.12f) score += 0.25f
        if (selectChatWhite > 0.14f) score += 0.22f
        if (!hasPrimaryXboxCue) {
            score = score.coerceAtMost(0.32f)
        }
        return score.coerceIn(0f, 1f)
    }

    // Conservative Xbox layout heuristic, not OCR. Supports BOTH:
    // 1) Real Android/Xbox dark-slate "使用道具复苏角色" modal (#3D4555 body, food card row y=0.25..0.41,
    //    bottom (B) red confirm + (A) green cancel badges at y=0.73..0.81)
    // 2) Pale parchment modal variant (shaded surround + warm food icon + both Xbox button hints).
    // Never uses a generic bright button as proof.
    private fun reviveFoodState(p: IntArray, w: Int, h: Int): GenshinScreenState? {
        fun dark(x0: Float, x1: Float) = fracPixels(p, w, h, x0, x1, .27f, .73f, 6) { r, g, b ->
            r + g + b < 315
        }
        // Branch A: Real Android/Xbox dark-slate revive-food modal ("使用道具复苏角色")
        val outerDarkL = fracPixels(p, w, h, .02f, .14f, .25f, .75f, 4) { r, g, b -> r + g + b < 240 }
        val outerDarkR = fracPixels(p, w, h, .86f, .98f, .25f, .75f, 4) { r, g, b -> r + g + b < 240 }
        if (outerDarkL >= .65f && outerDarkR >= .65f) {
            val slateBody = fracPixels(p, w, h, .20f, .80f, .44f, .72f, 4) { r, g, b ->
                r in 42..98 && g in 46..105 && b in 58..125 && (b - r) in 6..36
            }
            val cardsBright = fracPixels(p, w, h, .20f, .80f, .25f, .41f, 4) { r, g, b ->
                r > 175 && g > 160 && b > 130
            }
            val cardsWarmFood = fracPixels(p, w, h, .20f, .80f, .25f, .41f, 2) { r, g, b ->
                r > 185 && g in 95..215 && r - g > 18 && g - b > 35
            }
            if (slateBody >= .60f && cardsBright >= .10f && cardsWarmFood in .012f..0.45f) {
                val bConfirm = countPixels(p, w, h, .38f, .48f, .72f, .82f, 2) { r, g, b ->
                    r > 150 && r - g > 45 && r - b > 45
                }
                val aCancel = countPixels(p, w, h, .48f, .58f, .72f, .82f, 2) { r, g, b ->
                    g > 125 && g - r > 20 && g - b > 25
                }
                return if (bConfirm >= 6 && aCancel >= 6) GenshinScreenState.REVIVE_FOOD else GenshinScreenState.UNKNOWN
            }
        }

        // Branch B: Pale parchment dialog variant
        if (dark(.06f, .23f) < .55f || dark(.77f, .94f) < .55f) return null
        val panel = fracPixels(p, w, h, .34f, .66f, .32f, .64f, 4) { r, g, b ->
            r > 180 && g > 170 && b > 145 && r >= b && r - b < 65
        }
        if (panel < .36f) return null
        val food = fracPixels(p, w, h, .38f, .62f, .37f, .60f, 2) { r, g, b ->
            r > 185 && g in 95..210 && r - g > 24 && g - b > 45
        }
        if (food !in .009f..0.35f) return null
        val cancel = countPixels(p, w, h, .28f, .96f, .63f, .97f, 2) { r, g, b ->
            g > 155 && g - r > 34 && g - b > 54
        }
        val confirm = countPixels(p, w, h, .28f, .96f, .63f, .97f, 2) { r, g, b ->
            r > 185 && r - g > 72 && r - b > 62
        }
        return if (cancel >= 3 && confirm >= 3) GenshinScreenState.REVIVE_FOOD else GenshinScreenState.UNKNOWN
    }

    /** Fixed top HUD bar only proves engagement. Its centre is not an aiming coordinate. */
    internal fun hasBossBar(p: IntArray, w: Int, h: Int): Boolean {
        if (h < 240 || w < h) return false
        val x0 = w / 2 - h / 4
        val pad = (.012f * h).toInt()
        fun red(x: Int, y: Int): Boolean {
            val c = p[y * w + x]
            val r = c shr 16 and 255
            val g = c shr 8 and 255
            val b = c and 255
            return r > 212 && g in 54..115 && b in 54..115 && abs(g - b) < 24 && r - g > 105
        }
        var rows = 0
        for (y in (h * .085f).toInt()..(h * .098f).toInt()) {
            if (red(x0 - pad, y)) continue
            var thin = 0
            for (x in x0 + pad..x0 + 4 * pad) {
                if (red(x, y) && !red(x, y - pad) && !red(x, y + pad)) thin++
            }
            if (thin >= pad * 2.5f && ++rows >= maxOf(2, h / 320)) return true
        }
        return false
    }

    // 16:10 Xbox: red broken chain, bright circular border and dark green-letter A prompt below.
    internal fun hasBreakFreePrompt(p: IntArray, w: Int, h: Int): Boolean {
        if (w * 5 != h * 8 || h < 600) return false
        var chain = 0
        var rim = 0
        var letter = 0
        var dark = 0
        for (dy in -33..36) for (dx in -33..33) {
            val d = dx * dx + dy * dy
            val badge = dy in 25..35 && dx in -5..5
            if (!badge && d !in 0..484 && d !in 729..1089) continue
            val x = ((690 + dx) * h + 300) / 600
            val y = ((304 + dy) * h + 300) / 600
            val c = p[y * w + x]
            val r = c shr 16 and 255
            val g = c shr 8 and 255
            val b = c and 255
            if (badge) {
                if (maxOf(r,g,b) < 95) dark++
                if (g > 95 && g-b > 32 && r-b > 10 && g > r-30) letter++
            } else if (d <= 484) {
                if (r > 180 && r-g > 37 && r-b > 40) chain++
            } else if (minOf(r,g,b) > 165) rim++
        }
        return chain >= 50 && rim >= 90 && dark >= 26 && letter >= 10
    }

    internal data class CombatSignals(val engaged: Boolean, val score: Float, val direction: Float, val indicator: Boolean,
                                     val x: Float?, val y: Float?, val span: Float, val chevron: Boolean)

    /**
     * Detects live combat engagement via:
     * 1) Minimap red aggro glow ring
     * 2) Floating crimson enemy HP bars in upper-mid screen (also returns left/right direction!)
     * 3) Sudden active player HP drop
     */
    internal fun detectCombatSignals(
        pixels: IntArray,
        w: Int,
        h: Int,
        activeHp: Float
    ): CombatSignals {
        // 1. Minimap red aggro border (x=0.075..0.18, y=0.05..0.24 — excludes Paimon's red '!' badge at top-left!)
        val mmRed = fracPixels(pixels, w, h, 0.075f, 0.18f, 0.05f, 0.24f, 4) { r, g, b ->
            r > 185 && g < 85 && b < 85 && (r - g) > 105
        }
        // 2. Floating crimson enemy HP bars AND neon-crimson off-screen aggro chevron arrows
        //    (`x=0.14..0.86, y=0.10..0.90`). Extending to y=0.90 catches BOTH low-profile Slimes
        //    and off-screen enemy directional chevrons (`◀`, `▼`, `▶`) when enemies are behind the camera!
        var barX: Float? = null
        var barY: Float? = null
        var barSpan = 0f
        var best = Float.NEGATIVE_INFINITY
        val pad = maxOf(2, h / 110)
        fun crimson(c: Int): Boolean {
            val r = (c shr 16) and 255
            val g = (c shr 8) and 255
            val b = c and 255
            return r >= 174 && g in 42..122 && b in 44..136 && abs(g - b) < 31 &&
                r - g >= 80 && r - b >= 70
        }
        fun thinStrip(cx: Int, cy: Int): Boolean {
            if (crimson(pixels[(cy - pad) * w + cx]) || crimson(pixels[(cy + pad) * w + cx])) return false
            var rows = 0
            val half = maxOf(2, w / 160)
            for (v in cy-pad..cy+pad) {
                var support = 0
                for (u in cx-half..cx+half) if (crimson(pixels[v*w+u])) support++
                if (support > half && ++rows > pad) return false
            }
            return true
        }
        var chevLeft = 0
        var chevRight = 0
        var chevTotal = 0
        var residualBar = false
        // At low HP the red fill can shrink to four pixels. The empty track still
        // extends to the right. This weak cue only vetoes a clear, never aims or casts.
        fun hasEmptyTrack(x: Int, y: Int): Boolean {
            if (w != 960 || h != 600 || y < 105 || y > 425) return false
            fun light(i: Int) = (pixels[i] shr 8) and 255
            val i = y*w + x
            if (!(crimson(pixels[i-w-2]) || crimson(pixels[i+w-2]))) return false
            var trough = 0
            for (u in 4..24 step 2) {
                val g = light(i+u)
                if (g < 98 && g + 22 < maxOf(light(i+u-5*w), light(i+u+5*w))) trough++
            }
            return trough >= 8
        }
        val y0 = (h * 0.10f).toInt()
        val y1 = (h * 0.90f).toInt()
        val yBarMax = (h * 0.78f).toInt()
        val x0 = (w * 0.14f).toInt()
        val x1 = (w * 0.86f).toInt()
        val midX = w / 2
        var y = y0
        while (y < y1) {
            val row = y * w
            var x = x0
            var run = 0
            while (x < x1) {
                val c = pixels[row + x]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val isBar = y < yBarMax && crimson(c)
                if (isBar) run += 2
                if (!isBar || x + 2 >= x1) {
                    // Pick one thin horizontal run. Two flanking enemies must never average to a centre lock.
                    val span = run.toFloat() / w
                    if (!residualBar && run in 4..16 && !isBar && hasEmptyTrack(x, y) &&
                        thinStrip(x - run/2, y)) residualBar = true
                    if (span in .018f.. .18f && run >= 8 && y >= pad && y + pad < h) {
                        val cx = x + (if (isBar) 2 else 0) - run / 2
                        val offset = (cx - midX) * 2f / w
                        val quality = span.coerceAtMost(.06f) - .15f * abs(offset)
                        if (quality > best && thinStrip(cx, y)) {
                            barX = offset
                            barY = y.toFloat() / h
                            barSpan = span
                            best = quality
                        }
                    }
                    run = 0
                }
                if ((y - y0) % 2 == 0 && y >= (h * 0.16f).toInt() && r >= 175 && g in 42..116 &&
                    b in 70..150 && b-g in 9..55 && r-g >= 85 && r-b >= 56 &&
                    !(y < yBarMax && r > 205 && g <= 98 && b <= 98 && b-g < 20 && r-g > 112)) {
                    // JPEG chroma subsampling softens the narrow coral chevrons on dark terrain.
                    chevTotal++
                    if (x < midX) chevLeft++ else chevRight++
                }
                x += 2
            }
            // JPEG often leaves just one strong row. Keep the original chevron sampling density.
            y++
        }
        val hpDrop = if (prevActiveHp > 0.05f && (prevActiveHp - activeHp) > 0.055f) 0.35f else 0f
        val mmScore = (mmRed / 0.045f).coerceIn(0f, 1f)
        val barScore = if (barX != null) 1f else 0f
        val chevScore = if (chevTotal >= 14) (chevTotal / 24f).coerceIn(0f, 1f) else 0f
        val score = (0.45f * mmScore + 0.65f * maxOf(barScore, chevScore) + hpDrop).coerceIn(0f, 1f)
        val chevron = chevTotal >= 14
        // Prevent false combat alarms with zero enemy target: require an actual enemy bar, verified
        // aggro chevron, OR strong simultaneous minimap aggro ring + real HP damage!
        val hasTargetCue = barX != null || chevron || (mmScore >= 0.72f && hpDrop > 0f)
        val dirHint = barX ?: if (chevron) (chevRight - chevLeft).toFloat() / chevTotal else 0f
        return CombatSignals(hasTargetCue && score >= 0.45f, score, dirHint, barX != null || chevron || residualBar,
            barX, barY, barSpan, chevron)
    }

    /**
     * Detects the floating right-center `[X]` / pickup / talk interact prompt pill
     * (`x ≈ 0.58..0.74`, `y ≈ 0.46..0.64`).
     *
     * Guarded against natural dark rock/tree shadows next to sunlit snow/stone:
     * - Pill backdrop must be neutral dark slate (`abs(r-b) < 26`, not brown bark/soil).
     * - White label text must stay within text density (`0.02..0.24`, not a bright ground slab).
     * - In Xbox Controller mode, REQUIRES the saturated blue `(X)` button badge (`b - r > 75`).
     */
    private fun detectLootInteractPrompt(pixels: IntArray, w: Int, h: Int, isXbox: Boolean): Boolean {
        val pillSlate = fracPixels(pixels, w, h, 0.58f, 0.72f, 0.48f, 0.62f, 3) { r, g, b ->
            val lum = (299 * r + 587 * g + 114 * b) / 1000
            lum in 18..68 && abs(r - b) < 26 && abs(r - g) < 22
        }
        val pillWhite = fracPixels(pixels, w, h, 0.58f, 0.72f, 0.48f, 0.62f, 3) { r, g, b ->
            r > 225 && g > 225 && b > 225
        }
        val blueX = if (isXbox) {
            fracPixels(pixels, w, h, 0.57f, 0.63f, 0.48f, 0.62f, 2) { r, g, b ->
                b > 175 && g in 100..205 && r < 90 && (b - r) > 95
            }
        } else 0f
        return if (isXbox) {
            blueX > 0.018f && pillSlate in 0.10f..0.38f && pillWhite in 0.018f..0.22f
        } else {
            pillSlate in 0.14f..0.38f && pillWhite in 0.025f..0.22f
        }
    }

    /** Small Xbox RT glyph descriptor. Exclude the prompt and reject blank or washed-out frames. */
    private fun readSkillIcon(p: IntArray, w: Int, h: Int): Long? {
        val cx = CombatHudLayout.GAMEPAD.skillX(w, h)
        val cy = CombatHudLayout.GAMEPAD.skillY(h)
        val unit = .005f * h
        var bits = 0L
        for (i in 0..63) {
            val x = cx + ((i % 8 - 3.5f) * unit).toInt()
            val y = cy + ((i / 8 - 3.5f) * unit).toInt()
            if (x !in 0 until w || y !in 0 until h) return null
            val c = p[y * w + x]
            if (minOf(c shr 16 and 255, c shr 8 and 255, c and 255) >= 165) bits = bits or (1L shl i)
        }
        return bits.takeIf { it.countOneBits() in 6..52 }
    }

    private inline fun fracPixels(
        pixels: IntArray,
        w: Int,
        h: Int,
        fx0: Float,
        fx1: Float,
        fy0: Float,
        fy1: Float,
        step: Int,
        predicate: (Int, Int, Int) -> Boolean
    ): Float {
        val x0 = (w * fx0).toInt().coerceIn(0, w - 1)
        val x1 = (w * fx1).toInt().coerceIn(x0 + 1, w)
        val y0 = (h * fy0).toInt().coerceIn(0, h - 1)
        val y1 = (h * fy1).toInt().coerceIn(y0 + 1, h)
        var hit = 0
        var tot = 0
        var y = y0
        while (y < y1) {
            val row = y * w
            var x = x0
            while (x < x1) {
                val c = pixels[row + x]
                if (predicate((c shr 16) and 0xFF, (c shr 8) and 0xFF, c and 0xFF)) hit++
                tot++
                x += step
            }
            y += step
        }
        return if (tot > 0) hit.toFloat() / tot else 0f
    }

    private inline fun countPixels(
        pixels: IntArray,
        w: Int,
        h: Int,
        fx0: Float,
        fx1: Float,
        fy0: Float,
        fy1: Float,
        step: Int,
        predicate: (Int, Int, Int) -> Boolean
    ): Int {
        val x0 = (w * fx0).toInt().coerceIn(0, w - 1)
        val x1 = (w * fx1).toInt().coerceIn(x0 + 1, w)
        val y0 = (h * fy0).toInt().coerceIn(0, h - 1)
        val y1 = (h * fy1).toInt().coerceIn(y0 + 1, h)
        var hit = 0
        var y = y0
        while (y < y1) {
            val row = y * w
            var x = x0
            while (x < x1) {
                val c = pixels[row + x]
                if (predicate((c shr 16) and 0xFF, (c shr 8) and 0xFF, c and 0xFF)) hit++
                x += step
            }
            y += step
        }
        return hit
    }
}
