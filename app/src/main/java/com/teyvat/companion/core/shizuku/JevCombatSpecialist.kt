package com.teyvat.companion.core.shizuku

import kotlinx.coroutines.delay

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
class JevCombatSpecialist {

    private var combatTick: Int = 0
    private var lastSwapTick: Int = -10
    private var lastSkillTick: Int = -10
    private var lastBurstTick: Int = -10
    private var nextSwapIdx: Int = 0
    private var castShieldAfterSwap: Boolean = false

    fun reset() {
        combatTick = 0
        lastSwapTick = -10
        lastSkillTick = -10
        lastBurstTick = -10
        nextSwapIdx = 0
        castShieldAfterSwap = false
    }

    /**
     * Pure deterministic tactical policy (100% JVM unit-testable) for a single combat tick.
     * Incorporates interpretable shoreline/cliff hazard restraint and prolonged-shield escalation.
     */
    fun decide(
        snapshot: ScreenStateSnapshot,
        terrain: CombatTerrainContext = CombatTerrainContext()
    ): CombatDecision {
        combatTick++
        val edgeHazard = terrain.waterAheadRisk >= 0.45f || terrain.dropoffRisk >= 0.30f
        val safeStrafeX = if ((combatTick / 2) % 2 == 0) 0.72f else -0.72f
        val safeApproachY = if (edgeHazard) 0.22f else -0.72f
        val safeCastY = if (edgeHazard) 0.15f else -0.40f
        val enemyRx = if (kotlin.math.abs(snapshot.enemyDirectionHint) >= 0.08f) {
            (snapshot.enemyDirectionHint * 0.72f).coerceIn(-0.75f, 0.75f)
        } else if (combatTick % 3 == 0) {
            // Enemy offscreen / behind camera -> sweep smoothly to lock onto slimes/hilichurls
            if ((combatTick / 3) % 2 == 0) 0.52f else -0.52f
        } else {
            0f
        }
        val hp = snapshot.activeHpRatio

        // 0. Right after an emergency swap-in, immediately cast E (pops Noelle shield / support heal!)
        if (castShieldAfterSwap) {
            castShieldAfterSwap = false
            lastSkillTick = combatTick
            return CombatDecision(
                action = CombatActionType.SHIELD_OR_HEAL_SKILL,
                lx = if (edgeHazard) safeStrafeX * 0.5f else 0f,
                ly = if (edgeHazard) 0.20f else -0.25f,
                rx = enemyRx,
                rt = 1f,
                holdMs = 200L,
                detail = "换人进场立即开盾/放战技 [RT]"
            )
        }

        // 1. Critical HP (< 38%): swap to the healthiest alive off-field teammate BEFORE getting one-shot!
        if (hp < 0.38f && (combatTick - lastSwapTick) >= 3) {
            val bestSlot = pickHealthiestOffFieldSlot(snapshot)
            if (bestSlot >= 0) {
                lastSwapTick = combatTick
                castShieldAfterSwap = true
                return CombatDecision(
                    action = CombatActionType.EMERGENCY_SWAP,
                    dpad = snapshot.swapKey(bestSlot),
                    rx = enemyRx,
                    holdMs = 150L,
                    detail = "当前血量 ${(hp * 100).toInt()}% 偏低，切至高血量队友 #${bestSlot + 1} 护盾反打"
                )
            }
        }

        // 2. Low HP (< 62%): prioritize E shield/heal if off cooldown (or opening tick), else i-frame dodge!
        if (hp < 0.62f) {
            if ((snapshot.skillEReady || combatTick == 1) && (combatTick - lastSkillTick) >= 4) {
                lastSkillTick = combatTick
                return CombatDecision(
                    action = CombatActionType.SHIELD_OR_HEAL_SKILL,
                    ly = -0.25f,
                    rx = enemyRx,
                    rt = 1f,
                    holdMs = 200L,
                    detail = "血量 ${(hp * 100).toInt()}% 优先开盾/治疗 [RT]"
                )
            }
            if (combatTick % 3 == 0) {
                return CombatDecision(
                    action = CombatActionType.DODGE_IFRAME,
                    lx = if (combatTick % 6 == 0) 0.85f else -0.85f,
                    ly = -0.35f,
                    rx = enemyRx,
                    buttonsMask = UhidVirtualGamepad.BTN_RB,
                    holdMs = 200L,
                    detail = "低血量侧向闪避拉扯 [RB]"
                )
            }
        }

        // 3. Elemental Burst Q ready (or periodic opportunistic check every 9 ticks) -> unleash immediately!
        if ((snapshot.burstQReady || combatTick % 9 == 2) && (combatTick - lastBurstTick) >= 6) {
            lastBurstTick = combatTick
            return CombatDecision(
                action = CombatActionType.CAST_BURST_Q,
                lx = if (edgeHazard) safeStrafeX * 0.5f else 0f,
                ly = safeCastY,
                rx = enemyRx,
                buttonsMask = UhidVirtualGamepad.BTN_Y,
                holdMs = 180L,
                detail = "释放元素爆发 Q 清场 [Y]"
            )
        }

        // 4. Proactive opening Elemental Skill E on tick 1, ready, OR prolonged-engagement shield break!
        val shieldBreakDue = combatTick >= 5 && (combatTick % 6 == 0) && snapshot.enemyIndicatorVisible
        if ((combatTick == 1 || snapshot.skillEReady || shieldBreakDue || combatTick % 7 == 1) && (combatTick - lastSkillTick) >= 4) {
            lastSkillTick = combatTick
            return CombatDecision(
                action = CombatActionType.CAST_SKILL_E,
                lx = if (edgeHazard) safeStrafeX * 0.5f else 0f,
                ly = safeCastY,
                rx = enemyRx,
                rt = 1f,
                holdMs = 200L,
                detail = if (shieldBreakDue) "破盾/挂元素战技 E [RT]" else "释放元素战技 E 产球挂元素/开盾 [RT]"
            )
        }

        // 5. Periodic 4-character quick-swap rotation every 11 ticks (~3.2s) across alive teammates
        if ((combatTick - lastSwapTick) >= 11 && snapshot.partyAliveCount >= 2) {
            val slot = pickNextAliveSlot(snapshot)
            if (slot >= 0) {
                lastSwapTick = combatTick
                return CombatDecision(
                    action = CombatActionType.ROTATE_TEAMMATE,
                    dpad = snapshot.swapKey(slot),
                    rx = enemyRx,
                    holdMs = 150L,
                    detail = "速切循环：切换队友 #${slot + 1} 放技能"
                )
            }
        }

        // 6. Rhythmic i-frame dodge every 5th tick (or shoreline pullback if facing water/cliff edge!)
        if (combatTick % 5 == 0 || (edgeHazard && combatTick % 2 == 0)) {
            return CombatDecision(
                action = CombatActionType.DODGE_IFRAME,
                lx = if (edgeHazard) safeStrafeX else if ((combatTick / 5) % 2 == 0) 0.65f else -0.65f,
                ly = if (edgeHazard) 0.55f else -0.65f,
                rx = enemyRx,
                buttonsMask = UhidVirtualGamepad.BTN_RB,
                holdMs = 190L,
                detail = if (edgeHazard) "水边/崖边后撤侧闪防落水 [RB]" else "节奏冲刺闪避走位 [RB]"
            )
        }

        // 7. Default: advance toward enemy & execute rapid Normal Attack [B] combo (pulling back at water/cliff edge!)
        return CombatDecision(
            action = CombatActionType.ATTACK_COMBO,
            lx = if (edgeHazard) safeStrafeX else 0f,
            ly = safeApproachY,
            rx = enemyRx,
            buttonsMask = UhidVirtualGamepad.BTN_B,
            holdMs = 150L,
            detail = if (edgeHazard) {
                "水边稳态连击输出 [B] (水险=${String.format(java.util.Locale.US, "%.2f", terrain.waterAheadRisk)})"
            } else {
                "普攻连段输出 [B] (敌方位=${String.format(java.util.Locale.US, "%+.2f", snapshot.enemyDirectionHint)})"
            }
        )
    }

    /**
     * Executes a single [CombatDecision] on the live UHID virtual Xbox controller.
     */
    suspend fun executeDecision(executor: ShizukuExecutor, decision: CombatDecision) {
        if (decision.action == CombatActionType.ATTACK_COMBO) {
            // Crisp 3-hit normal combo burst while steering smoothly toward enemy
            repeat(3) { hit ->
                executor.gamepadSetState(
                    lx = decision.lx,
                    ly = decision.ly,
                    rx = decision.rx,
                    buttonsMask = UhidVirtualGamepad.BTN_B
                )
                delay(75L)
                executor.gamepadSetState(
                    lx = decision.lx,
                    ly = decision.ly,
                    rx = if (hit == 2) 0f else decision.rx * 0.6f,
                    buttonsMask = 0
                )
                if (hit < 2) delay(65L)
            }
            executor.gamepadSetState(lx = 0f, ly = -0.25f, rx = 0f, buttonsMask = 0)
        } else {
            executor.gamepadSetState(
                lx = decision.lx,
                ly = decision.ly,
                rx = decision.rx,
                rt = decision.rt,
                dpad = decision.dpad,
                buttonsMask = decision.buttonsMask
            )
            delay(decision.holdMs)
            executor.gamepadSetState(lx = 0f, ly = 0f, rx = 0f, rt = 0f, buttonsMask = 0)
        }
    }

    private fun pickHealthiestOffFieldSlot(snapshot: ScreenStateSnapshot): Int {
        val hps = snapshot.partySlotHpRatios
        var best = -1
        var bestHp = 0.32f
        for (i in hps.indices) {
            if (hps[i] > bestHp && snapshot.swapKey(i) != 0) {
                bestHp = hps[i]
                best = i
            }
        }
        return best
    }

    private fun pickNextAliveSlot(snapshot: ScreenStateSnapshot): Int {
        val hps = snapshot.partySlotHpRatios
        if (hps.isEmpty()) return -1
        for (offset in hps.indices) {
            val idx = (nextSwapIdx + offset) % hps.size
            if (hps[idx] > 0.25f && snapshot.swapKey(idx) != 0) {
                nextSwapIdx = (idx + 1) % hps.size
                return idx
            }
        }
        return -1
    }

    fun cancelPendingSwap() { castShieldAfterSwap = false }
}
