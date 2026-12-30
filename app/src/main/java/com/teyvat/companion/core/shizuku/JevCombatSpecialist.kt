package com.teyvat.companion.core.shizuku

import kotlinx.coroutines.delay
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Tactical action decided by [JevCombatSpecialist] for one combat tick (~260ms).
 */
enum class CombatActionType(val labelZh: String) {
    SHIELD_OR_HEAL_SKILL("开盾/治疗 E"),
    CAST_BURST_Q("释放元素爆发 Q"),
    CAST_SKILL_E("释放元素战技 E"),
    ROTATE_TEAMMATE("切人打速切循环"),
    EMERGENCY_SWAP("残血紧急切人"),
    DODGE_IFRAME("闪避无敌帧"),
    ATTACK_COMBO("普攻连段追击"),
    FACE_TARGET("朝向目标"),
    HOLD_SKILL_E("长按战技"),
    WAIT_OBSERVE("收手观察"),
    APPROACH_TARGET("短步接近"),
    BREAK_FREE("解除冻结"),
    POST_COMBAT_LOOT("脱战清场拾取")
}

data class CombatDecision(
    val action: CombatActionType,
    val lx: Float = 0f,
    val ly: Float = 0f,
    val rx: Float = 0f,
    val rt: Float = 0f,
    val dpad: Int = UhidVirtualGamepad.DPAD_CENTER,
    val buttonsMask: Int = 0,
    val holdMs: Long = 220L,
    val detail: String = ""
)

/**
 * Dedicated Autonomous Combat Specialist (`专用的自主战斗模块`).
 *
 * Replaces Jev Traversal's naive `EVADE_COMBAT` flee reflex with an active Genshin 4-character
 * combat engine using verified CN Xbox Controller bindings:
 * - `BTN_B`: Normal Attack combo
 * - `BTN_RT`: Elemental Skill (E)
 * - `BTN_Y`: Elemental Burst (Q)
 * - `BTN_RB`: Sprint / I-frame Dodge
 * - `DPAD_UP / DPAD_RIGHT / DPAD_DOWN / DPAD_LEFT`: Party member swap (Slots 1..4)
 */
class JevCombatSpecialist(
    private val team: CombatTeam? = null,
    private val model: JevCombatPolicyNet? = null,
    private val log: (String) -> Unit = {}
) {
    private data class Cast(
        val key: Int, val burst: Boolean, val shield: Boolean, val advance: Boolean,
        val at: Long, val icon: Long?, val recast: Boolean,
        var dimAt: Long = -1L, var hudHidden: Boolean = false
    ) {
        fun report(result: String, now: Long) =
            "cast_check=$result key=$key move=${if (burst) "Q" else if (recast) "recast" else "E"} elapsedMs=${now - at}"
    }
    private var currentIcon: Long? = null
    private var swapDeadline = 0L
    private var nextInputAt = 0L
    private var nextCycleAt = 0L
    private var cycleStarted = false
    private var recastKey = 0
    private var recastUntil = 0L
    private var recastsLeft = 0
    private val eUntil = LongArray(8)
    private val qUntil = LongArray(8)
    private var shieldUntil = 0L
    private var swapUntil = 0L
    private var dodgeUntil = 0L
    private var probeAttackUntil = 0L
    private var noBarFrames = 0
    private var pendingKey = 0
    private var retryKey = 0
    private var lastTurn = 0f
    private var lastTurnMs = -1L
    private var protectionKey = 0
    private var protectionDeadline = 0L
    private val failedSwapUntil = LongArray(8)
    private var activeFrames = 0
    private var pendingCast: Cast? = null
    private var phase = 0
    private var waitingSince = -1L
    private var lastX: Float? = null
    private var lastY: Float? = null
    private var lastAlignedMs = -1L
    private var barFlickerGraceUsed = false
    private var approachY: Float? = null
    private var approaches = 0
    private var advanceAttack = false
    private var stable = 0
    private var previousKey = 0
    private var previousHp = -1f
    private var lastMs = -1L
    private var tick = 0
    private var turns = 0
    private var turnedBarX: Float? = null
    private var stalledTurns = 0
    private var blindSpinCount = 0
    private var scanCooldownTicks = 0
    private var modelDeferrals = 0
    internal lateinit var observation: CombatObservation
        private set
    internal lateinit var features: FloatArray
        private set
    internal var prediction = -1
        private set
    internal var source = "rules"
        private set

    fun reset() {
        // Live cooldowns survive short breaks between encounters.
        cancelPendingSwap()
        tick = 0
        phase = 0
        nextCycleAt = 0L
        cycleStarted = false
        lastMs = -1
    }

    fun isInBurstCinematic(nowMs: Long): Boolean {
        val c = pendingCast ?: return false
        return c.burst && nowMs - c.at in 0L..2500L
    }

    internal fun noteHiddenHud(now: Long) {
        if (isInBurstCinematic(now)) pendingCast?.hudHidden = true
    }

    fun cancelPendingSwap() {
        pendingKey = 0
        retryKey = 0
        lastTurn = 0f
        protectionKey = 0
        activeFrames = 0
        pendingCast = null
        recastKey = 0
        recastsLeft = 0
        lastX = null
        lastY = null
        lastAlignedMs = -1L
        barFlickerGraceUsed = false
        approachY = null
        approaches = 0
        previousKey = 0
        previousHp = -1f
        stable = 0
        turns = 0
        turnedBarX = null
        stalledTurns = 0
        blindSpinCount = 0
        scanCooldownTicks = 0
        noBarFrames = 0
        waitingSince = -1
        modelDeferrals = 0
        model?.reset()
    }

    private fun advance() {
        retryKey = 0
        phase = (phase + 1) % (team?.rotation?.size ?: 1)
        if (phase == 0) cycleStarted = false
        waitingSince = -1
    }

    private fun waitFor(reason: String) = CombatDecision(CombatActionType.WAIT_OBSERVE, holdMs = 110, detail = reason)
    private fun attack(closeIn: Boolean = false) = CombatDecision(CombatActionType.ATTACK_COMBO,
        ly = if (closeIn) -.55f else 0f,
        buttonsMask = UhidVirtualGamepad.BTN_B, holdMs = 65,
        detail = if (closeIn) "前冲三段普攻连段" else "三段普攻连段")
    private fun swap(key: Int, emergency: Boolean) = CombatDecision(
        if (emergency) CombatActionType.EMERGENCY_SWAP else CombatActionType.ROTATE_TEAMMATE,
        dpad = key, holdMs = 100, detail = "切换到 ${team?.member(key)?.name ?: key}，等待 HUD 确认")

    fun decide(
        snapshot: ScreenStateSnapshot,
        terrain: CombatTerrainContext = CombatTerrainContext(),
        nowMs: Long = System.nanoTime() / 1_000_000L
    ): CombatDecision {
        val s = snapshot
        val key = s.activeKey()
        currentIcon = s.skillIcon
        if (key != 0 && key != recastKey) recastKey = 0
        if (lastMs >= 0 && nowMs - lastMs !in 0..2800 && !isInBurstCinematic(nowMs)) cancelPendingSwap()
        lastMs = nowMs
        if (s.isGamepadReady && s.breakFreePrompt && s.activeHpRatio > 0f &&
            s.confidence >= .45f && !terrain.isSwimming) {
            // Input was blocked, so do not count an unconfirmed switch as a completed step.
            pendingKey = 0
            activeFrames = 0
            stable = 0
            waitingSince = -1L
            lastAlignedMs = -1L
            previousHp = -1f
            previousKey = 0
            lastTurn = 0f
            model?.reset()
            prediction = -1
            source = "rules"
            return CombatDecision(CombatActionType.BREAK_FREE, buttonsMask = UhidVirtualGamepad.BTN_A,
                holdMs = 50, detail = "已核验断链和 A 提示，三连点 A 疾速破冰")
        }
        val burstCinematic = !s.isGamepadReady && s.state == GenshinScreenState.UNKNOWN && isInBurstCinematic(nowMs)
        if (burstCinematic) {
            noteHiddenHud(nowMs)
            observation = CombatObservation.fromSnapshot(s, terrain, -1f, ++tick)
            features = encode(s, terrain, previousKey, team?.rotation?.get(phase), nowMs, false)
            prediction = -1
            source = "rules"
            return waitFor("等待元素爆发动画结束")
        }
        val same = key != 0 && key == previousKey
        activeFrames = if (same) activeFrames + 1 else if (key != 0) 1 else 0
        observation = CombatObservation.fromSnapshot(s, terrain, if (same) previousHp else -1f, ++tick)
        val hurt = same && previousHp - s.activeHpRatio > .045f
        previousKey = key
        previousHp = s.activeHpRatio
        advanceAttack = false
        val x = s.targetBarX
        val aimLimit = team?.alignX ?: .26f
        // Only retain lock on the same recently aligned bar, never widen initial acquisition.
        val keepLock = x != null && lastX?.let { abs(x - it) <= .13f } == true &&
            lastAlignedMs >= 0 && nowMs - lastAlignedMs in 0L..650L && stable > 0
        val aligned = x != null && abs(x) <= aimLimit + (if (keepLock) .05f else 0f)
        stable = if (aligned) {
            if (lastX != null && abs(x!! - lastX!!) <= .22f &&
                abs((s.targetBarY ?: 0f) - (lastY ?: 0f)) <= .14f) stable + 1 else 1
        } else 0
        lastX = x
        lastY = s.targetBarY
        if (aligned || s.targetBarX != null || s.enemyLevelX != null) {
            blindSpinCount = 0
        }
        if (aligned) {
            turnedBarX = null
            stalledTurns = 0
            turns = 0
            scanCooldownTicks = 0
            noBarFrames = 0
            lastAlignedMs = nowMs
            barFlickerGraceUsed = false
        }
        val live = s.isGamepadReady && s.confidence >= .45f && s.combatEngaged &&
            s.activeHpRatio > 0 && !terrain.isSwimming
        if (!live) cancelPendingSwap()
        if (pendingKey != 0) {
            if (key == pendingKey && activeFrames >= 1) {
                pendingKey = 0
                retryKey = 0
            } else if (nowMs >= swapDeadline) {
                val planned = team?.rotation?.get(phase)?.key == pendingKey
                if (planned && retryKey != pendingKey) {
                    retryKey = pendingKey
                    swapUntil = maxOf(swapUntil, nowMs + 350)
                } else {
                    failedSwapUntil[pendingKey] = nowMs + 4500
                    if (planned) {
                        val start = phase
                        do { advance() } while (phase != start && phase != 0 &&
                            team?.rotation?.get(phase)?.key == pendingKey)
                    }
                }
                pendingKey = 0
                protectionKey = 0
                activeFrames = 0
            }
        }
        checkCast(s, nowMs)
        val step = team?.rotation?.get(phase)
        features = encode(s, terrain, key, step, nowMs, aligned)
        prediction = -1
        source = "rules"
        if (!live) return waitFor("战斗信号消失或画面不可用")
        return choose(s, terrain, key, step, nowMs, hurt, aligned)
    }

    // Read the HUD even during a short target dropout. This path never sends input.
    internal fun checkCast(s: ScreenStateSnapshot, nowMs: Long) {
        val key = s.activeKey()
        pendingCast?.let { c ->
            val member = team?.member(c.key)
            val elapsed = nowMs - c.at
            // The shield animation can cover the RT cooldown for three capture intervals.
            val timeoutMs = when {
                c.burst -> 2600L
                c.shield -> maxOf(1350L, (member?.holdMs ?: 0L) + 650L)
                else -> maxOf(1100L, (member?.holdMs ?: 0L) + 650L)
            }
            // Some skills replace E with a lit follow-up instead of darkening it.
            val changed = !c.burst && member != null && member.maxRecasts > 0 &&
                c.icon != null && s.skillIcon != null && (c.icon xor s.skillIcon).countOneBits() >= 14
            if (elapsed > timeoutMs || (key != 0 && key != c.key)) {
                log(c.report(if (elapsed > timeoutMs) "timeout" else "slot_changed", nowMs))
                pendingCast = null
                // Skip this step, but do not invent a full cooldown or unlock a follow-up.
                if (c.recast) recastsLeft = 0
                if (!c.burst && !c.recast) eUntil[c.key] = nowMs + 900L
                if (c.advance) advance()
            } else if (key == c.key && elapsed >= 0 && member != null && s.isGamepadReady && s.confidence >= .45f) {
                if (c.burst) {
                    if (s.burstQReady) {
                        c.dimAt = -1
                        return
                    }
                    // A single dark frame amid particles is not evidence of an energy spend.
                    if (!c.hudHidden || elapsed < 900L) {
                        if (c.dimAt < 0L || nowMs - c.dimAt > 750L) c.dimAt = nowMs
                        if (nowMs - c.dimAt < 80L) return
                    }
                    qUntil[key] = c.at + member.qCooldownMs
                } else {
                    if (s.skillEReady && !changed) return
                    if (c.recast) recastsLeft-- else eUntil[key] = c.at + member.eCooldownMs
                }
                log(c.report(if (changed) "glyph" else if (c.burst && c.hudHidden) "hud_return" else "dim", nowMs))
                if (c.shield) shieldUntil = c.at + member.shieldMs
                if (!c.burst && !c.recast && member.maxRecasts > 0) {
                    recastKey = key
                    recastsLeft = member.maxRecasts
                    recastUntil = c.at + member.recastWindowMs
                } else if (c.burst && member.refreshOnBurst && recastKey == key) {
                    recastUntil = c.at + member.recastWindowMs
                }
                if (c.advance) advance()
                pendingCast = null
            }
        }
    }

    private fun choose(s: ScreenStateSnapshot, terrain: CombatTerrainContext, key: Int, step: ComboStep?,
                       nowMs: Long, hurt: Boolean, aligned: Boolean): CombatDecision {
        val pred = if (team != null && team.mode != CombatMode.RULES && model?.inputDim == FEATURE_DIM) {
            model.predict(features).takeIf { it.actionProbs.all(Float::isFinite) && it.rx.isFinite() }
        } else null
        prediction = pred?.actionIndex ?: -1
        val rule = propose(s, terrain, key, step, nowMs, hurt, aligned)
        if (team?.mode != CombatMode.ACTIVE || pred == null) return rule
        // The net may refine a turn or briefly defer a legal offensive cast, never invent a key or duration.
        if (pred.actionProbs[pred.actionIndex] < .55f) return rule
        if (rule.action == CombatActionType.APPROACH_TARGET && pred.action == rule.action && pred.ly < -.2f) {
            source = "model"
            return rule.copy(ly = pred.ly.coerceIn(-.55f, -.3f))
        }
        if (rule.action == CombatActionType.FACE_TARGET && pred.action == rule.action && rule.rx * pred.rx > 0) {
            source = "model"
            return rule.copy(rx = (rule.rx * .6f + pred.rx * .4f).coerceIn(-.72f, .72f))
        }
        val offensive = rule.action in listOf(CombatActionType.CAST_SKILL_E, CombatActionType.HOLD_SKILL_E,
            CombatActionType.CAST_BURST_Q, CombatActionType.ATTACK_COMBO)
        if (offensive && activeFrames >= 1 && nowMs >= shieldUntil) {
            val m = team.member(key)
            if (pred.action == CombatActionType.SHIELD_OR_HEAL_SKILL && m != null && m.shieldMs > 0 &&
                s.skillEReady && nowMs >= eUntil[key] && s.activeHpRatio < .85f) {
                source = "model"
                return shieldCast(m)
            }
            if (pred.action == CombatActionType.DODGE_IFRAME && nowMs >= dodgeUntil &&
                terrain.waterAheadRisk < .45f && terrain.dropoffRisk < .3f && terrain.staminaRatio > .2f &&
                pred.lx.isFinite() && abs(pred.lx) > .3f) {
                source = "model"
                return CombatDecision(CombatActionType.DODGE_IFRAME, lx = pred.lx.coerceIn(-.75f, .75f),
                    buttonsMask = UhidVirtualGamepad.BTN_RB, holdMs = 130, detail = "策略预判侧闪")
            }
        }
        if (offensive && modelDeferrals < 2 && (pred.action == CombatActionType.WAIT_OBSERVE ||
                pred.action == CombatActionType.ATTACK_COMBO && rule.action != pred.action)) {
            modelDeferrals++
            source = "model"
            return if (pred.action == CombatActionType.WAIT_OBSERVE) waitFor("策略等待")
            else attack(closeIn = terrain.waterAheadRisk < .45f && terrain.dropoffRisk < .30f &&
                terrain.verifiedGround && terrain.blockedAhead < .35f)
        }
        modelDeferrals = 0
        return rule
    }

    private fun propose(s: ScreenStateSnapshot, t: CombatTerrainContext, key: Int, step: ComboStep?,
                        now: Long, hurt: Boolean, aligned: Boolean): CombatDecision {
        val edge = t.waterAheadRisk >= .45f || t.dropoffRisk >= .30f
        val safeCloseIn = !edge && t.verifiedGround && t.blockedAhead < .35f
        if (pendingKey != 0) return waitFor("等待切人确认")
        if (now < nextInputAt) return waitFor("等待当前动作结束")
        fun alive(k: Int) = k == key || s.partySlotKeys.indexOf(k).let { (s.partySlotHpRatios.getOrNull(it) ?: 0f) > .25f }
        if (s.activeHpRatio < .38f && now >= swapUntil && !s.partyDimmed) {
            val best = s.partySlotHpRatios.indices.filter {
                s.swapKey(it) in combatKeys && now >= failedSwapUntil[s.swapKey(it)] && s.partySlotKeys.count { k -> k == s.swapKey(it) } == 1 &&
                    s.partySlotHpRatios[it] > maxOf(.32f, s.activeHpRatio + .08f)
            }.maxByOrNull { s.partySlotHpRatios[it] }
            if (best != null) return swap(s.swapKey(best), true)
        }
        if (pendingCast != null) return waitFor("等待技能图标变化")
        val shield = team?.members?.find { it.shieldMs > 0 }
        val urgent = hurt || s.activeHpRatio < (team?.shieldBelow ?: 0f) ||
            (key == protectionKey && now < protectionDeadline)
        val protect = activeFrames >= 1 && shield != null && urgent && now >= failedSwapUntil[shield.key] &&
            now >= shieldUntil && now >= eUntil[shield.key] && alive(shield.key)
        if (protect) {
            if (shield.key != key && now >= swapUntil && !s.partyDimmed) return swap(shield.key, false)
            if (shield.key == key && s.skillEReady) return shieldCast(shield)
        }
        if ((hurt || s.activeHpRatio < .3f) && !edge && t.staminaRatio > .2f && now >= dodgeUntil && now >= shieldUntil) {
            return CombatDecision(CombatActionType.DODGE_IFRAME, lx = if (s.enemyDirectionHint >= 0) -.7f else .7f,
                buttonsMask = UhidVirtualGamepad.BTN_RB, holdMs = 130, detail = "受击侧闪")
        }
        if (!aligned) {
            // 1-frame flicker grace: if a centered target's HP bar disappears for a single frame
            // (particles/rain/hit-flash), hold camera steady for 1 tick instead of whipping away toward a rear chevron.
            if (s.targetBarX == null && !s.bossBarVisible && !barFlickerGraceUsed &&
                lastAlignedMs >= 0L && now - lastAlignedMs in 0L..750L) {
                barFlickerGraceUsed = true
                return waitFor("前帧已对准，短暂防闪烁保持朝向")
            }
            val dx = s.targetBarX ?: s.enemyLevelX ?: if (s.threatChevron) s.enemyDirectionHint else 0f
            if (turns >= 6) {
                if (++scanCooldownTicks >= 2) {
                    turns = 0
                    scanCooldownTicks = 0
                }
            }
            val bearingOnly = s.targetBarX == null && s.enemyLevelX == null
            if (s.targetBarX != null && stalledTurns >= 2 && lastTurn * dx > 0f &&
                abs(dx) <= .55f && now - lastTurnMs in 0L..750L) {
                if (safeCloseIn && t.staminaRatio > .25f && approaches < 3 && key != 0 && !s.bossBarVisible) {
                    return CombatDecision(CombatActionType.APPROACH_TARGET, lx = dx, ly = -.72f,
                        holdMs = 280, detail = "连续转向未缩小偏差，斜向接近后复核")
                }
                return waitFor("转向未收敛，等待画面稳定")
            }
            if (bearingOnly && !s.bossBarVisible && blindSpinCount >= 4 &&
                safeCloseIn && t.staminaRatio > .25f && approaches < 3) {
                blindSpinCount = 0
                turns = 0
                lastTurn = 0f
                return CombatDecision(CombatActionType.APPROACH_TARGET,
                    lx = if (tick % 2 == 0) .45f else -.45f,
                    ly = -.88f,
                    rx = if (dx >= 0f) .40f else -.40f,
                    holdMs = 380,
                    detail = "敌人在遮挡物后或脚下，前冲移位重寻视野")
            }
            val levelCentered = s.targetBarX == null && s.enemyLevelX != null && abs(dx) < .28f
            if (levelCentered && key != 0 && !s.bossBarVisible) {
                if (edge) return waitFor("水边/崖边禁止接近满血目标")
                if (approaches < 3 && t.verifiedGround && t.blockedAhead < .35f && t.staminaRatio > .25f) {
                    return CombatDecision(CombatActionType.APPROACH_TARGET, ly = -.72f, holdMs = 250,
                        detail = "对准敌人等级标记，安全地面快速接近")
                }
                if (now >= probeAttackUntil) {
                    probeAttackUntil = now + 700L
                    return attack(closeIn = safeCloseIn)
                }
                return waitFor("等待敌人显血条")
            }
            if (s.enemyLevelX != null) noBarFrames = 0
            // In a group, a different enemy's Lv. label can replace a flickering HP bar.
            // A direct bar may redirect immediately. Never turn a rejected hint into a blind hit.
            if (s.targetBarX == null && lastTurn * dx < 0f && now - lastTurnMs in 0L..550L) {
                noBarFrames = 0
                if (bearingOnly) blindSpinCount++
                return waitFor("反向弱提示，等待目标复核")
            }
            if (abs(dx) >= (if (bearingOnly) .24f else .05f) && turns < 6) {
                return if (bearingOnly) {
                    blindSpinCount++
                    CombatDecision(CombatActionType.FACE_TARGET,
                        rx = (kotlin.math.sign(dx) * .85f).coerceIn(-.85f, .85f),
                        holdMs = 250, detail = "快速转向敌方方向 x=$dx")
                } else {
                    CombatDecision(CombatActionType.FACE_TARGET,
                        rx = (dx * .90f + .14f * kotlin.math.sign(dx)).coerceIn(-.82f, .82f),
                        holdMs = if (abs(dx) > .45f) 185 else 130, detail = "快速对准目标 x=$dx")
                }
            }
            // Undamaged open-world enemies hide their floating red HP bar until first hit.
            // Never fire blindly on a fixed top boss bar; otherwise allow a responsive probing combo.
            if (team != null && key != 0 && !s.bossBarVisible && s.targetBarX == null && s.combatScore >= .45f && !edge && now >= probeAttackUntil) {
                probeAttackUntil = now + 700L
                return CombatDecision(CombatActionType.ATTACK_COMBO,
                    ly = if (safeCloseIn) -.55f else 0f,
                    buttonsMask = UhidVirtualGamepad.BTN_B,
                    holdMs = 65, detail = "满血未显条试探普攻以暴露目标血条")
            }
            return waitFor("目标不明确，停止扫视")
        }
        if (step != null && step.minBarY > 0 && (s.targetBarY ?: 0f) < step.minBarY) {
            // Optional camera-specific gate. A filled red strip is not a metric range sensor.
            val y = s.targetBarY ?: return waitFor("缺少目标纵坐标")
            val stalled = approachY?.let { y - it < .008f } == true
            if (edge || !t.verifiedGround || t.blockedAhead > .35f || t.staminaRatio < .25f ||
                stalled || approaches >= 3 || key == 0) return waitFor("未进入技能窗口，停止接近")
            return CombatDecision(CombatActionType.APPROACH_TARGET, ly = -.55f, holdMs = 190,
                detail = "短步后复核目标 y=$y")
        }
        approaches = 0
        approachY = null
        if (team == null || key == 0 || step == null) return attack(closeIn = safeCloseIn)
        if (!cycleStarted && now < nextCycleAt) return attack(closeIn = safeCloseIn)
        val member = team.member(step.key)!!
        if (step.recast) {
            if (key != step.key || key != recastKey || now >= recastUntil || recastsLeft <= 0) {
                advance()
                return attack(closeIn = safeCloseIn)
            }
            if (!s.skillEReady) {
                if (waitingSince < 0) waitingSince = now
                if (step.optional || now - waitingSince >= 900) advance()
                return attack(closeIn = safeCloseIn)
            }
            return CombatDecision(CombatActionType.CAST_SKILL_E, rt = 1f, holdMs = 100,
                detail = "${member.name} 派生战技，剩余次数上限 $recastsLeft")
        }
        val burst = step.move == ComboMove.Q
        val normal = step.move == ComboMove.ATTACK
        val shieldStep = !burst && !normal && member.shieldMs > 0
        if (key != step.key && s.partyDimmed) return attack(closeIn = safeCloseIn)
        // A single green-on-grass miss at combat entry must not skip the shield opener.
        if (!alive(step.key) && now >= failedSwapUntil[step.key]) {
            if (waitingSince < 0) waitingSince = now
            if (now - waitingSince < 700L) return attack(closeIn = safeCloseIn)
        }
        if (!alive(step.key) || now < failedSwapUntil[step.key] || (!normal && now < (if (burst) qUntil else eUntil)[step.key]) ||
            (shieldStep && now < shieldUntil)) {
            advance()
            return attack(closeIn = safeCloseIn)
        }
        if (key != step.key) {
            if (now < swapUntil) return attack(closeIn = safeCloseIn)
            return swap(step.key, false)
        }
        if (normal) {
            advanceAttack = true
            return attack(closeIn = safeCloseIn)
        }
        if (if (burst) !s.burstQReady else !s.skillEReady) {
            if (waitingSince < 0) waitingSince = now
            if (step.optional || now - waitingSince >= 900) {
                advance()
                return attack(closeIn = safeCloseIn)
            }
            return attack(closeIn = safeCloseIn)
        }
        if (shieldStep) return shieldCast(member)
        return when (step.move) {
            ComboMove.Q -> CombatDecision(CombatActionType.CAST_BURST_Q, buttonsMask = UhidVirtualGamepad.BTN_Y, holdMs = 100)
            ComboMove.HOLD_E -> CombatDecision(CombatActionType.HOLD_SKILL_E, rt = 1f, holdMs = member.holdMs)
            else -> CombatDecision(CombatActionType.CAST_SKILL_E, rt = 1f, holdMs = 100)
        }.copy(detail = "${member.name} · ${step.move}")
    }

    private fun shieldCast(m: CombatMember) = CombatDecision(CombatActionType.SHIELD_OR_HEAL_SKILL,
        rt = 1f, holdMs = m.holdMs.takeIf { it > 0 } ?: 100, detail = "${m.name} 防护 E")

    internal fun applied(d: CombatDecision, now: Long) {
        val step = team?.rotation?.get(phase)
        val key = previousKey
        when (d.action) {
            CombatActionType.FACE_TARGET -> {
                val prev = turnedBarX
                val x = lastX
                stalledTurns = if (prev != null && x != null && prev * x > 0f &&
                    now - lastTurnMs in 0L..950L && abs(prev) - abs(x) < .04f) stalledTurns + 1 else 0
                turnedBarX = x
                turns++
                lastTurn = d.rx
                lastTurnMs = now
            }
            CombatActionType.DODGE_IFRAME -> dodgeUntil = now + 1300
            CombatActionType.ROTATE_TEAMMATE, CombatActionType.EMERGENCY_SWAP -> {
                pendingKey = d.dpad
                if (team != null && (team.member(d.dpad)?.shieldMs ?: 0) > 0 && (previousHp < team.shieldBelow ||
                        observation.hpDelta < -.045f)) {
                    protectionKey = d.dpad
                    protectionDeadline = now + 3000
                }
                // Swap cooldown and the timeout for a missing acknowledgement are separate.
                swapUntil = now + (team?.swapIntervalMs ?: 1000L)
                swapDeadline = now + 1100L
                recastKey = 0
                pendingCast = null
                waitingSince = -1
            }
            CombatActionType.APPROACH_TARGET -> {
                stalledTurns = 0
                turnedBarX = null
                approachY = lastY
                approaches++
            }
            CombatActionType.ATTACK_COMBO -> if (advanceAttack && step != null) {
                onStepInput(step, now)
                advance()
            }
            CombatActionType.CAST_BURST_Q, CombatActionType.CAST_SKILL_E, CombatActionType.HOLD_SKILL_E,
            CombatActionType.SHIELD_OR_HEAL_SKILL -> {
                team?.member(key) ?: return
                val burst = d.action == CombatActionType.CAST_BURST_Q
                val shield = d.action == CombatActionType.SHIELD_OR_HEAL_SKILL
                if (shield) protectionKey = 0
                val matched = step?.key == key && (!shield || step.move == ComboMove.E || step.move == ComboMove.HOLD_E)
                val recast = matched && step?.recast == true
                if (matched) onStepInput(step, now)
                pendingCast = Cast(key, burst, shield, matched, now, currentIcon, recast)
            }
            else -> Unit
        }
    }

    private fun onStepInput(step: ComboStep, now: Long) {
        if (!cycleStarted) {
            nextCycleAt = now + (team?.cycleMs ?: 0)
            cycleStarted = true
        }
        nextInputAt = now + step.recoveryMs
    }

    suspend fun executeDecision(executor: ShizukuExecutor, decision: CombatDecision) {
        try {
            when (decision.action) {
                CombatActionType.WAIT_OBSERVE -> {
                    check(executor.gamepadReset())
                    delay(decision.holdMs)
                }
                CombatActionType.BREAK_FREE -> {
                    // Rapid 3-tap A burst breaks Cryo Freeze in 1-2 ticks instead of 29 ticks.
                    repeat(3) { i ->
                        check(executor.gamepadSetState(buttonsMask = decision.buttonsMask))
                        delay(decision.holdMs)
                        if (i < 2) {
                            check(executor.gamepadReset())
                            delay(45L)
                        }
                    }
                }
                CombatActionType.ATTACK_COMBO -> {
                    // Real 3-hit normal attack combo while holding forward close-in stick on verified safe ground.
                    val taps = if (decision.buttonsMask == UhidVirtualGamepad.BTN_B) 3 else 1
                    repeat(taps) { i ->
                        check(executor.gamepadSetState(lx = decision.lx, ly = decision.ly, rx = decision.rx,
                            rt = decision.rt, dpad = decision.dpad, buttonsMask = decision.buttonsMask))
                        delay(decision.holdMs)
                        if (i < taps - 1) {
                            check(executor.gamepadSetState(lx = decision.lx, ly = decision.ly, rx = decision.rx))
                            delay(65L)
                        }
                    }
                }
                else -> {
                    check(executor.gamepadSetState(lx = decision.lx, ly = decision.ly, rx = decision.rx,
                        rt = decision.rt, dpad = decision.dpad, buttonsMask = decision.buttonsMask))
                    delay(decision.holdMs)
                }
            }
        } finally {
            withContext(NonCancellable) { check(executor.gamepadReset()) }
        }
        applied(decision, System.nanoTime() / 1_000_000L)
    }

    private fun encode(s: ScreenStateSnapshot, t: CombatTerrainContext, key: Int, step: ComboStep?,
                       now: Long, aligned: Boolean): FloatArray {
        val f = observation.toFloatArray().copyOf(FEATURE_DIM)
        fun flag(b: Boolean) = if (b) 1f else 0f
        fun remaining(end: Long) = ((end - now) / 30000f).coerceIn(0f, 1f)
        combatKeys.forEachIndexed { i, k ->
            f[20 + i] = flag(key == k)
            f[32 + i] = flag(step?.key == k)
            team?.member(k)?.let { m ->
                val j = 48 + i * 4
                f[j] = m.shieldMs / 60000f
                f[j + 1] = m.holdMs / 1500f
                f[j + 2] = remaining(eUntil[k])
                f[j + 3] = remaining(qUntil[k])
            }
        }
        repeat(3) { f[24 + it] = s.swapKey(it) / 7f }
        f[27] = s.targetBarX ?: 0f
        f[28] = s.targetBarSpan
        f[29] = flag(s.targetBarX != null)
        f[30] = flag(s.threatChevron)
        f[31] = flag(aligned)
        f[36] = remaining(shieldUntil)
        f[37] = flag(pendingKey != 0 || pendingCast != null)
        f[38] = phase / 32f
        f[39] = s.targetBarY ?: 0f
        f[40] = step?.minBarY ?: 0f
        f[41] = t.blockedAhead
        f[42] = flag(team != null && key != 0)
        f[43] = stable.coerceAtMost(3) / 3f
        if (step != null) f[44 + step.move.ordinal] = 1f
        return f
    }

    companion object { const val FEATURE_DIM = 64 }
}
