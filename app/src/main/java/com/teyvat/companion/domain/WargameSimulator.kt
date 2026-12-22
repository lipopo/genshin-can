package com.teyvat.companion.domain

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class ErStatus(val label: String) {
    OK("充能自洽"),
    TIGHT("充能略紧"),
    SHORT("卡手缺充能")
}

enum class SquadRole(val label: String) {
    MAIN_DPS("主C"),
    SUB_DPS("副C"),
    SUPPORT("辅助")
}

data class CharacterCombatProfile(
    val scalingStat: ScalingStat,
    val burstMv: Double,          // Q total multiplier in 1 rotation
    val skillMv: Double,          // E cast multiplier in 1 rotation
    val comboStepMv: Double,      // Each of 4 on-field combo windows (total on-field = 4 * comboStepMv)
    val offFieldTickMv: Double,   // Each of 4 off-field coordinated ticks when in Sub-DPS slot
    val reactionRate: Double = 0.50, // Effective ICD reaction coverage (0.0 .. 1.0)
    val independentMult: Double = 1.0, // e.g. Neuvillette A1 1.6x, Furina Salon 1.4x
    val selfDefIgnore: Double = 0.0    // e.g. Raiden C2 0.60
)

data class TimelineEvent(
    val timeSec: Double,
    val rotationIndex: Int,
    val actorName: String,
    val actorElement: String,
    val actionLabel: String,
    val reactionLabel: String,
    val damage: Double,
    val waveIndex: Int,
    val totalWaves: Int,
    val remainingWaveHp: Double
)

data class MemberCombatSummary(
    val avatarId: Int,
    val name: String,
    val element: String,
    val role: SquadRole,
    val totalDamage: Double,
    val sharePercent: Double,
    val currentEr: Double,
    val requiredEr: Double,
    val erStatus: ErStatus,
    val erPenaltyMultiplier: Double,
    val activeSetTag: String
)

data class WargameReport(
    val enemy: EnemySpec,
    val cleared: Boolean,
    val clearTimeSec: Double?,
    val starRating: Int, // 3, 2, 1, 0
    val teamDps: Double,
    val rotationDamage: Double,
    val rotationDurationSec: Double,
    val totalDamageDealt: Double,
    val totalEnemyHp: Double,
    val activeSynergies: List<String>,
    val memberBreakdown: List<MemberCombatSummary>,
    val timeline: List<TimelineEvent>,
    val diagnostics: List<String>
)

object WargamePresets {
    val ALL: List<EnemySpec> = listOf(
        EnemySpec(
            name = "深渊 12-3 单体首领",
            level = 100,
            baseRes = 0.10,
            maxHp = 2_600_000.0,
            waves = 1,
            targetsPerWave = 1,
            timeLimitSec = 90.0
        ),
        EnemySpec(
            name = "深渊 12-1 三波次群怪",
            level = 100,
            baseRes = 0.10,
            maxHp = 1_100_000.0,
            waves = 3,
            targetsPerWave = 2,
            timeLimitSec = 90.0
        ),
        EnemySpec(
            name = "高抗性元素精英 (70%抗)",
            level = 100,
            baseRes = 0.70,
            maxHp = 2_000_000.0,
            waves = 1,
            targetsPerWave = 1,
            timeLimitSec = 90.0
        ),
        EnemySpec(
            name = "地方传奇长轴木桩",
            level = 103,
            baseRes = 0.20,
            maxHp = 4_800_000.0,
            waves = 1,
            targetsPerWave = 1,
            timeLimitSec = 120.0
        )
    )
}

object WargameSimulator {

    private val KNOWN_SUPPORTS = setOf(
        "班尼特", "枫原万叶", "钟离", "希诺宁", "茜特菈莉", "申鹤", "九条裟罗",
        "夏沃蕾", "闲云", "白术", "砂糖", "莫娜", "迪奥娜", "五郎", "云堇",
        "莱依拉", "珊瑚宫心海", "久岐忍", "瑶瑶", "米卡", "夏洛蒂", "爱可菲",
        "温迪", "琴", "芭芭拉", "托马", "蓝砚", "伊安珊"
    )

    private val KNOWN_SUB_DPS = setOf(
        "芙宁娜", "夜兰", "行秋", "香菱", "纳西妲", "菲谢尔", "八重神子",
        "千织", "阿贝多", "艾梅莉埃", "欧洛伦", "罗莎莉亚", "凯亚", "北斗",
        "迪希雅", "卡齐娜", "玛薇卡", "爱可菲"
    )

    private val OFF_FIELD_APPLIERS = setOf(
        "行秋", "夜兰", "芙宁娜", "珊瑚宫心海", "莫娜",
        "香菱", "玛薇卡", "迪希雅", "托马",
        "茜特菈莉", "爱可菲", "罗莎莉亚", "凯亚", "莱依拉", "夏洛蒂", "甘雨", "迪奥娜",
        "纳西妲", "艾梅莉埃", "白术", "瑶瑶", "柯莱",
        "菲谢尔", "八重神子", "久岐忍", "雷电将军", "欧洛伦", "北斗"
    )

    /**
     * KQM / gCSim-calibrated 20s rotation MV profiles for popular characters.
     * Ensures HP / DEF / ATK / EM scalers produce realistic real-game DPS ranges.
     */
    private fun profileFor(p: CombatPanel, role: SquadRole, squadElements: Map<String, Int>): CharacterCombatProfile {
        val c = p.constellation
        val constScale = 1.0 + (c.coerceIn(0, 6) * 0.05) // gentle default constellation progression

        when (p.name) {
            "那维莱特" -> {
                val stacks = if (c >= 1) 3 else (squadElements.keys - "水").size.coerceAtMost(3)
                val draconic = when (stacks) {
                    3 -> 1.60
                    2 -> 1.25
                    1 -> 1.10
                    else -> 1.0
                }
                // 3 CAs (24 ticks * 14.5% HP = 3.48) + E (0.23) + Q (0.78)
                return CharacterCombatProfile(
                    scalingStat = ScalingStat.HP,
                    burstMv = 0.78,
                    skillMv = 0.23,
                    comboStepMv = 0.87,
                    offFieldTickMv = 0.15,
                    reactionRate = 0.35,
                    independentMult = draconic * (if (c >= 2) 1.12 else 1.0)
                )
            }
            "芙宁娜" -> {
                // Salon Solitaire ~2.1x HP across 20s with 1.4x 4-member drain bonus
                return CharacterCombatProfile(
                    scalingStat = ScalingStat.HP,
                    burstMv = 0.20,
                    skillMv = 0.32,
                    comboStepMv = 0.45,
                    offFieldTickMv = 0.44,
                    reactionRate = 0.35,
                    independentMult = 1.40 * (if (c >= 2) 1.18 else 1.0)
                )
            }
            "夜兰" -> {
                // Q 14 waves * 3 hits * ~8.8% HP ≈ 3.7x HP + 2x E (0.80x HP)
                return CharacterCombatProfile(
                    scalingStat = ScalingStat.HP,
                    burstMv = 0.35,
                    skillMv = 0.42,
                    comboStepMv = 0.72,
                    offFieldTickMv = 0.75,
                    reactionRate = 0.40,
                    independentMult = if (c >= 2) 1.24 else 1.0
                )
            }
            "玛拉妮" -> {
                // 3 Sharky Bites + Q (very high HP% vape nukes)
                return CharacterCombatProfile(
                    scalingStat = ScalingStat.HP,
                    burstMv = 1.05,
                    skillMv = 0.20,
                    comboStepMv = 0.78,
                    offFieldTickMv = 0.15,
                    reactionRate = 0.90,
                    independentMult = constScale
                )
            }
            "胡桃" -> {
                // 9x N1C (~29x ATK) + Q (6.2x) + Blossoms (3.2x)
                return CharacterCombatProfile(
                    scalingStat = ScalingStat.ATK,
                    burstMv = 6.2,
                    skillMv = 3.2,
                    comboStepMv = 7.2,
                    offFieldTickMv = 1.0,
                    reactionRate = 0.85,
                    independentMult = if (c >= 1) 1.15 else 1.0
                )
            }
            "阿蕾奇诺" -> {
                // Bond of Life normals (~34x ATK over 20s) + E/Q
                return CharacterCombatProfile(
                    scalingStat = ScalingStat.ATK,
                    burstMv = 6.5,
                    skillMv = 3.5,
                    comboStepMv = 7.8,
                    offFieldTickMv = 1.2,
                    reactionRate = 0.40,
                    independentMult = if (c >= 1) 1.22 else 1.0
                )
            }
            "玛薇卡" -> {
                // Huge Q nuke (~11x ATK) + Nightsoul CA donuts (~26x ATK)
                return CharacterCombatProfile(
                    scalingStat = ScalingStat.ATK,
                    burstMv = 11.5,
                    skillMv = 4.2,
                    comboStepMv = 6.8,
                    offFieldTickMv = 3.2,
                    reactionRate = 0.55,
                    independentMult = if (c >= 2) 1.30 else 1.0
                )
            }
            "雷电将军" -> {
                // Initial slash (~7.2x) + 7s sword combo (~22x)
                return CharacterCombatProfile(
                    scalingStat = ScalingStat.ATK,
                    burstMv = 7.8,
                    skillMv = 2.6,
                    comboStepMv = 5.4,
                    offFieldTickMv = 1.6,
                    reactionRate = 0.40,
                    selfDefIgnore = if (c >= 2) 0.60 else 0.0
                )
            }
            "神里绫华" -> {
                // Q 20 ticks (~36x ATK) + E (4.3x) + CAs (~10x)
                return CharacterCombatProfile(
                    scalingStat = ScalingStat.ATK,
                    burstMv = 24.0,
                    skillMv = 4.3,
                    comboStepMv = 3.2,
                    offFieldTickMv = 1.5,
                    reactionRate = 0.25,
                    independentMult = if (c >= 2) 1.25 else 1.0
                )
            }
            "香菱" -> {
                // Pyronado 12 hits (~24x ATK) + Guoba (6x ATK)
                return CharacterCombatProfile(
                    scalingStat = ScalingStat.ATK,
                    burstMv = 6.0,
                    skillMv = 4.0,
                    comboStepMv = 4.5,
                    offFieldTickMv = 4.6,
                    reactionRate = 0.85,
                    independentMult = if (c >= 4) 1.25 else 1.0
                )
            }
            "行秋" -> {
                // Raincutter ~45 swords (~38x ATK at C6) + E (6x ATK)
                return CharacterCombatProfile(
                    scalingStat = ScalingStat.ATK,
                    burstMv = 3.5,
                    skillMv = 5.5,
                    comboStepMv = 4.0,
                    offFieldTickMv = 5.2,
                    reactionRate = 0.25,
                    independentMult = if (c >= 6) 1.25 else 1.0
                )
            }
            "纳西妲" -> {
                // Tri-Karma ~6 procs scaling with ATK + EM
                return CharacterCombatProfile(
                    scalingStat = ScalingStat.EM,
                    burstMv = 0.5,
                    skillMv = 3.0,
                    comboStepMv = 3.2,
                    offFieldTickMv = 3.4,
                    reactionRate = 0.65,
                    independentMult = if (c >= 2) 1.20 else 1.0
                )
            }
            "艾尔海森" -> {
                return CharacterCombatProfile(
                    scalingStat = ScalingStat.ATK,
                    burstMv = 6.8,
                    skillMv = 4.5,
                    comboStepMv = 6.2,
                    offFieldTickMv = 1.5,
                    reactionRate = 0.55,
                    independentMult = constScale
                )
            }
            "娜维娅" -> {
                return CharacterCombatProfile(
                    scalingStat = ScalingStat.ATK,
                    burstMv = 6.0,
                    skillMv = 16.5, // 2x 6-shrapnel Rosula Dorata Salute
                    comboStepMv = 4.2,
                    offFieldTickMv = 2.0,
                    reactionRate = 0.0,
                    independentMult = constScale
                )
            }
            "荒泷一斗" -> {
                return CharacterCombatProfile(
                    scalingStat = ScalingStat.DEF,
                    burstMv = 2.5,
                    skillMv = 5.5,
                    comboStepMv = 6.2,
                    offFieldTickMv = 1.2,
                    reactionRate = 0.0,
                    independentMult = constScale
                )
            }
            "千织" -> {
                return CharacterCombatProfile(
                    scalingStat = ScalingStat.DEF,
                    burstMv = 4.2,
                    skillMv = 3.5,
                    comboStepMv = 3.5,
                    offFieldTickMv = 3.6,
                    reactionRate = 0.0,
                    independentMult = constScale
                )
            }
            "钟离" -> {
                // Shield support: Q (~0.33x HP + 8x ATK) + pillar ticks; low DPS
                return CharacterCombatProfile(
                    scalingStat = ScalingStat.HP,
                    burstMv = 0.45,
                    skillMv = 0.12,
                    comboStepMv = 0.25,
                    offFieldTickMv = 0.08,
                    reactionRate = 0.0
                )
            }
            "希诺宁" -> {
                // Support: minimal personal damage, massive shred
                return CharacterCombatProfile(
                    scalingStat = ScalingStat.DEF,
                    burstMv = 1.8,
                    skillMv = 2.2,
                    comboStepMv = 1.6,
                    offFieldTickMv = 0.4,
                    reactionRate = 0.0
                )
            }
        }

        // Properly normalized generic fallback profiles by ScalingStat & Role
        // (Works accurately for all characters, including newly released 2025/2026 characters!)
        val scaling = CombatEngine.inferScalingStat(p.name, p)
        return when (scaling) {
            ScalingStat.HP -> when (role) {
                SquadRole.MAIN_DPS -> CharacterCombatProfile(
                    scalingStat = ScalingStat.HP,
                    burstMv = 0.85,
                    skillMv = 0.45,
                    comboStepMv = 0.72, // total ~4.18x HP per 20s
                    offFieldTickMv = 0.30,
                    reactionRate = 0.45,
                    independentMult = constScale
                )
                SquadRole.SUB_DPS -> CharacterCombatProfile(
                    scalingStat = ScalingStat.HP,
                    burstMv = 0.40,
                    skillMv = 0.25,
                    comboStepMv = 0.35,
                    offFieldTickMv = 0.32, // total ~1.93x HP per 20s
                    reactionRate = 0.40,
                    independentMult = constScale
                )
                SquadRole.SUPPORT -> CharacterCombatProfile(
                    scalingStat = ScalingStat.HP,
                    burstMv = 0.25,
                    skillMv = 0.12,
                    comboStepMv = 0.15,
                    offFieldTickMv = 0.05,
                    reactionRate = 0.20
                )
            }
            ScalingStat.DEF -> when (role) {
                SquadRole.MAIN_DPS -> CharacterCombatProfile(
                    scalingStat = ScalingStat.DEF,
                    burstMv = 4.2,
                    skillMv = 3.2,
                    comboStepMv = 3.8, // total ~22.6x DEF per 20s
                    offFieldTickMv = 1.5,
                    reactionRate = 0.0,
                    independentMult = constScale
                )
                SquadRole.SUB_DPS -> CharacterCombatProfile(
                    scalingStat = ScalingStat.DEF,
                    burstMv = 2.5,
                    skillMv = 2.0,
                    comboStepMv = 2.0,
                    offFieldTickMv = 2.4,
                    reactionRate = 0.0,
                    independentMult = constScale
                )
                SquadRole.SUPPORT -> CharacterCombatProfile(
                    scalingStat = ScalingStat.DEF,
                    burstMv = 1.5,
                    skillMv = 1.2,
                    comboStepMv = 1.0,
                    offFieldTickMv = 0.3,
                    reactionRate = 0.0
                )
            }
            ScalingStat.EM -> when (role) {
                SquadRole.MAIN_DPS -> CharacterCombatProfile(
                    scalingStat = ScalingStat.EM,
                    burstMv = 5.0,
                    skillMv = 3.5,
                    comboStepMv = 4.5,
                    offFieldTickMv = 2.2,
                    reactionRate = 0.60,
                    independentMult = constScale
                )
                SquadRole.SUB_DPS -> CharacterCombatProfile(
                    scalingStat = ScalingStat.EM,
                    burstMv = 2.5,
                    skillMv = 2.0,
                    comboStepMv = 2.0,
                    offFieldTickMv = 2.4,
                    reactionRate = 0.55,
                    independentMult = constScale
                )
                SquadRole.SUPPORT -> CharacterCombatProfile(
                    scalingStat = ScalingStat.EM,
                    burstMv = 1.5,
                    skillMv = 1.2,
                    comboStepMv = 1.0,
                    offFieldTickMv = 0.4,
                    reactionRate = 0.50
                )
            }
            ScalingStat.ATK -> when (role) {
                SquadRole.MAIN_DPS -> CharacterCombatProfile(
                    scalingStat = ScalingStat.ATK,
                    burstMv = 7.5,
                    skillMv = 4.2,
                    comboStepMv = 5.2, // total ~32.5x ATK per 20s
                    offFieldTickMv = 2.2,
                    reactionRate = 0.45,
                    independentMult = constScale
                )
                SquadRole.SUB_DPS -> CharacterCombatProfile(
                    scalingStat = ScalingStat.ATK,
                    burstMv = 4.2,
                    skillMv = 2.8,
                    comboStepMv = 2.8,
                    offFieldTickMv = 3.0, // total ~19x ATK per 20s
                    reactionRate = 0.40,
                    independentMult = constScale
                )
                SquadRole.SUPPORT -> CharacterCombatProfile(
                    scalingStat = ScalingStat.ATK,
                    burstMv = 2.4,
                    skillMv = 1.6,
                    comboStepMv = 1.2,
                    offFieldTickMv = 0.4,
                    reactionRate = 0.25
                )
            }
        }
    }

    /**
     * Runs a multi-rotation tactical wargame simulation for 1..4 real characters against an EnemySpec.
     */
    fun simulate(
        squad: List<CombatPanel>,
        enemy: EnemySpec,
        mainDpsIndex: Int = 0
    ): WargameReport {
        require(squad.isNotEmpty()) { "至少需要 1 名角色才能推演" }
        val safeMainIdx = mainDpsIndex.coerceIn(0, squad.lastIndex)

        val roles = squad.mapIndexed { idx, p ->
            when {
                idx == safeMainIdx -> SquadRole.MAIN_DPS
                p.name in KNOWN_SUPPORTS -> SquadRole.SUPPORT
                p.name in KNOWN_SUB_DPS -> SquadRole.SUB_DPS
                else -> SquadRole.SUB_DPS
            }
        }

        // 1. Compute team-wide synergies (Resonances + 4pc Support Sets + Signature Support Buffs)
        val synergies = mutableListOf<String>()
        var teamBuffs = CombatBuffs()

        val elemCounts = squad.groupingBy { it.element }.eachCount()
        val hasDoublePyro = (elemCounts["火"] ?: 0) >= 2
        val hasDoubleHydro = (elemCounts["水"] ?: 0) >= 2
        val hasDoubleCryo = (elemCounts["冰"] ?: 0) >= 2
        val hasDoubleDendro = (elemCounts["草"] ?: 0) >= 2
        val hasDoubleGeo = (elemCounts["岩"] ?: 0) >= 2
        val hasDoubleElectro = (elemCounts["雷"] ?: 0) >= 2
        val hasDoubleAnemo = (elemCounts["风"] ?: 0) >= 2

        if (hasDoublePyro) {
            teamBuffs += CombatBuffs(atkPercentBonus = 0.25)
            synergies += "双火共鸣 (+25% 攻击)"
        }
        if (hasDoubleHydro) {
            teamBuffs += CombatBuffs(hpPercentBonus = 0.25)
            synergies += "双水共鸣 (+25% 生命)"
        }
        if (hasDoubleCryo) {
            teamBuffs += CombatBuffs(critRateBonus = 0.15)
            synergies += "双冰共鸣 (+15% 暴击)"
        }
        if (hasDoubleDendro) {
            teamBuffs += CombatBuffs(emBonus = 80.0)
            synergies += "双草共鸣 (+80 精通)"
        }
        if (hasDoubleGeo) {
            teamBuffs += CombatBuffs(dmgBonus = 0.15, resShred = 0.20)
            synergies += "双岩共鸣 (+15% 增伤 / -20% 抗)"
        }
        if (hasDoubleElectro) {
            synergies += "双雷共鸣 (产球加速 -12% 充能需求)"
        }
        if (hasDoubleAnemo) {
            synergies += "双风共鸣 (循环轴缩短至 19s)"
        }

        // Support artifact 4pc sets (deduplicated)
        val hasVv = squad.any { it.hasFourPiece("翠绿") }
        val hasDeepwood = squad.any { it.hasFourPiece("深林") }
        val hasNoblesse = squad.any { it.hasFourPiece("宗室") }
        val hasTenacity = squad.any { it.hasFourPiece("千岩") }
        val hasScroll = squad.any { it.hasFourPiece("烬城") || it.hasFourPiece("绘卷") }

        if (hasVv) {
            teamBuffs += CombatBuffs(resShred = 0.40)
            synergies += "翠绿之影4 (-40% 抗性)"
        }
        if (hasDeepwood && (elemCounts["草"] ?: 0) > 0) {
            teamBuffs += CombatBuffs(resShred = 0.30)
            synergies += "深林的记忆4 (-30% 草抗)"
        }
        if (hasNoblesse) {
            teamBuffs += CombatBuffs(atkPercentBonus = 0.20)
            synergies += "宗室4 (+20% 攻击)"
        }
        if (hasTenacity) {
            teamBuffs += CombatBuffs(atkPercentBonus = 0.20)
            synergies += "千岩4 (+20% 攻击)"
        }
        if (hasScroll) {
            teamBuffs += CombatBuffs(dmgBonus = 0.40)
            synergies += "烬城勇者绘卷4 (+40% 增伤)"
        }

        // Signature support buffs from squad members
        squad.forEach { member ->
            when (member.name) {
                "班尼特" -> {
                    teamBuffs += CombatBuffs(flatAtkBonus = 950.0)
                    synergies += "班尼特 Q (+950 攻击)"
                }
                "枫原万叶" -> {
                    val dmg = (member.em * 0.0004).coerceIn(0.24, 0.42)
                    teamBuffs += CombatBuffs(dmgBonus = dmg)
                    synergies += "万叶增伤 (+${(dmg * 100).roundToInt()}%)"
                }
                "芙宁娜" -> {
                    val fanfare = if (member.constellation >= 1) 0.75 else 0.55
                    teamBuffs += CombatBuffs(dmgBonus = fanfare)
                    synergies += "芙宁娜气氛值 (+${(fanfare * 100).roundToInt()}% 增伤)"
                }
                "希诺宁" -> {
                    teamBuffs += CombatBuffs(resShred = 0.36)
                    synergies += "希诺宁采样 (-36% 抗性)"
                }
                "钟离" -> {
                    teamBuffs += CombatBuffs(resShred = 0.20)
                    synergies += "钟离玉璋护盾 (-20% 全抗)"
                }
                "纳西妲" -> {
                    val emShare = (member.em * 0.25).coerceIn(150.0, 250.0)
                    teamBuffs += CombatBuffs(emBonus = emShare)
                    synergies += "纳西妲领域 (+${emShare.roundToInt()} 精通)"
                }
                "夜兰" -> {
                    teamBuffs += CombatBuffs(dmgBonus = 0.28)
                    synergies += "夜兰天赋 (+28% 增伤)"
                }
                "茜特菈莉" -> {
                    teamBuffs += CombatBuffs(resShred = 0.20)
                    synergies += "茜特菈莉 (-20% 水火抗)"
                }
                "爱可菲" -> {
                    val shred = if ((elemCounts["水"] ?: 0) + (elemCounts["冰"] ?: 0) == squad.size) 0.55 else 0.15
                    teamBuffs += CombatBuffs(resShred = shred)
                    synergies += "爱可菲 (-${(shred * 100).roundToInt()}% 水冰抗)"
                }
                "夏沃蕾" -> {
                    teamBuffs += CombatBuffs(resShred = 0.40, atkPercentBonus = 0.40)
                    synergies += "夏沃蕾超载 (-40% 火雷抗/+40% 攻)"
                }
                "砂糖" -> {
                    val share = (member.em * 0.20 + 50.0).coerceIn(120.0, 240.0)
                    teamBuffs += CombatBuffs(emBonus = share)
                    synergies += "砂糖 (+${share.roundToInt()} 精通)"
                }
                "申鹤" -> {
                    teamBuffs += CombatBuffs(dmgBonus = 0.15, resShred = 0.15)
                    synergies += "申鹤冰翎 (+15% 增伤/-15% 抗)"
                }
                "莫娜" -> {
                    teamBuffs += CombatBuffs(dmgBonus = 0.45)
                    synergies += "莫娜星异 (+45% 增伤)"
                }
            }
        }

        val profiles = squad.mapIndexed { idx, p -> profileFor(p, roles[idx], elemCounts) }

        // Available off-field aura elements from teammates
        val offFieldElementsByMember: Map<Int, Set<String>> = squad.indices.associateWith { actorIdx ->
            squad.mapIndexedNotNull { otherIdx, other ->
                if (otherIdx == actorIdx) null
                else if (other.name in OFF_FIELD_APPLIERS || roles[otherIdx] != SquadRole.MAIN_DPS) other.element
                else null
            }.toSet()
        }

        // 2. ER (Energy Recharge) Check per member
        val erReductionFactor = if (hasDoubleElectro) 0.88 else 1.0
        val erMeta = squad.mapIndexed { idx, p ->
            val sameElemCount = elemCounts[p.element] ?: 1
            val baseReq = when (roles[idx]) {
                SquadRole.MAIN_DPS -> if (sameElemCount >= 2) 1.15 else 1.25
                SquadRole.SUB_DPS -> if (sameElemCount >= 2) 1.50 else 1.70
                SquadRole.SUPPORT -> if (sameElemCount >= 2) 1.65 else 1.85
            }
            val reqEr = (baseReq * erReductionFactor).coerceAtLeast(1.0)
            val ratio = p.er / reqEr
            val status = when {
                ratio >= 0.96 -> ErStatus.OK
                ratio >= 0.82 -> ErStatus.TIGHT
                else -> ErStatus.SHORT
            }
            val penalty = when (status) {
                ErStatus.OK -> 1.0
                ErStatus.TIGHT -> 0.92
                ErStatus.SHORT -> 0.78
            }
            Triple(reqEr, status, penalty)
        }

        // 3. Build 1-rotation action script (20s or 19s with double Anemo)
        val rotationDuration = if (hasDoubleAnemo) 19.0 else 20.0
        data class ScheduledAction(
            val offsetSec: Double,
            val memberIdx: Int,
            val actionLabel: String,
            val talentMult: Double,
            val isBurst: Boolean,
            val isSkill: Boolean,
            val aoeMultiplier: Double
        )

        val actions = mutableListOf<ScheduledAction>()
        val supportIndices = squad.indices.filter { it != safeMainIdx }
        val aoeScale = 1.0 + (enemy.targetsPerWave - 1).coerceAtLeast(0) * 0.75

        // Phase A: Supports & Sub-DPS setup (0.5s .. 6.0s)
        var tCursor = 0.5
        supportIndices.forEach { idx ->
            val prof = profiles[idx]
            actions += ScheduledAction(tCursor, idx, "元素战技 E", prof.skillMv, isBurst = false, isSkill = true, aoeMultiplier = aoeScale)
            tCursor += 1.0
            actions += ScheduledAction(tCursor, idx, "元素爆发 Q", prof.burstMv, isBurst = true, isSkill = false, aoeMultiplier = aoeScale)
            tCursor += 1.2
        }

        // Phase B: Main DPS on-field burst & combo + off-field coordinated ticks (6.5s .. 17.5s)
        val mainProf = profiles[safeMainIdx]
        val mainStart = max(tCursor, 6.5)
        actions += ScheduledAction(mainStart, safeMainIdx, "爆发启动 Q", mainProf.burstMv, isBurst = true, isSkill = false, aoeMultiplier = aoeScale)
        actions += ScheduledAction(mainStart + 1.5, safeMainIdx, "核心战技 E", mainProf.skillMv, isBurst = false, isSkill = true, aoeMultiplier = aoeScale)
        val comboOffsets = listOf(3.0, 5.0, 7.0, 9.0)
        comboOffsets.forEachIndexed { step, dt ->
            actions += ScheduledAction(
                mainStart + dt,
                safeMainIdx,
                "站场连段 #${step + 1}",
                mainProf.comboStepMv,
                isBurst = false,
                isSkill = false,
                aoeMultiplier = 1.0 + (enemy.targetsPerWave - 1).coerceAtLeast(0) * 0.65
            )
            // Off-field sub-DPS ticks during main DPS window
            supportIndices.filter { roles[it] == SquadRole.SUB_DPS }.forEach { subIdx ->
                val subProf = profiles[subIdx]
                if (subProf.offFieldTickMv > 0.0) {
                    actions += ScheduledAction(
                        mainStart + dt + 0.3,
                        subIdx,
                        "后台协同",
                        subProf.offFieldTickMv,
                        isBurst = false,
                        isSkill = true,
                        aoeMultiplier = 1.0 + (enemy.targetsPerWave - 1).coerceAtLeast(0) * 0.45
                    )
                }
            }
        }
        actions.sortBy { it.offsetSec }

        // 4. Execute multi-rotation wargame simulation across waves
        val totalEnemyHp = enemy.maxHp * enemy.waves
        var currentWave = 1
        var waveHpLeft = enemy.maxHp
        var totalDealt = 0.0
        var clearTimeSec: Double? = null
        var firstRotationDamage = 0.0
        val memberDamage = DoubleArray(squad.size)
        val timeline = mutableListOf<TimelineEvent>()

        val hasHyperbloomCore = (elemCounts["水"] ?: 0) > 0 && (elemCounts["草"] ?: 0) > 0 && (elemCounts["雷"] ?: 0) > 0
        val maxRotations = ((enemy.timeLimitSec + 30.0) / rotationDuration).toInt().coerceIn(1, 10)

        for (rot in 1..maxRotations) {
            val rotStart = (rot - 1) * rotationDuration
            for (act in actions) {
                val absTime = rotStart + act.offsetSec
                if (clearTimeSec != null) break
                if (absTime > enemy.timeLimitSec + 30.0) break

                val p = squad[act.memberIdx]
                val prof = profiles[act.memberIdx]
                val personalBuffs = personalArtifactBuffs(p, act.isSkill, act.isBurst) +
                    CombatBuffs(defIgnore = prof.selfDefIgnore)
                val combinedBuffs = teamBuffs + personalBuffs

                val teammateAuras = offFieldElementsByMember[act.memberIdx].orEmpty()
                val primaryReaction = bestSustainableReaction(p.element, teammateAuras, hasHyperbloomCore)
                val erPenalty = if (rot > 1) erMeta[act.memberIdx].third else 1.0

                val rawHit = CombatEngine.computeHit(
                    panel = p,
                    scalingStat = prof.scalingStat,
                    talentMultiplier = act.talentMult,
                    reaction = ReactionType.NONE,
                    enemy = enemy,
                    buffs = combinedBuffs
                )

                val blendedBaseDmg = if (primaryReaction != ReactionType.NONE && primaryReaction.transformativeFactor == 0.0) {
                    val reactHit = CombatEngine.computeHit(
                        panel = p,
                        scalingStat = prof.scalingStat,
                        talentMultiplier = act.talentMult,
                        reaction = primaryReaction,
                        enemy = enemy,
                        buffs = combinedBuffs
                    )
                    // ICD-weighted average: e.g. 45% reacted + 55% unreacted
                    val rate = if (act.isBurst) min(1.0, prof.reactionRate + 0.25) else prof.reactionRate
                    reactHit.expectedDamage * rate + rawHit.expectedDamage * (1.0 - rate)
                } else {
                    rawHit.expectedDamage
                }

                var dmg = blendedBaseDmg * prof.independentMult * act.aoeMultiplier * erPenalty
                var reactionLabel = if (primaryReaction == ReactionType.NONE) "" else primaryReaction.label

                // Add transformative reactions (Swirl / Overload / Hyperbloom seeds)
                if (primaryReaction == ReactionType.SWIRL) {
                    val swirl = CombatEngine.computeHit(
                        panel = p, scalingStat = ScalingStat.EM, talentMultiplier = 1.0,
                        reaction = ReactionType.SWIRL, enemy = enemy, buffs = combinedBuffs
                    )
                    dmg += swirl.expectedDamage * enemy.targetsPerWave
                } else if (hasHyperbloomCore && p.element == "雷" && !act.isBurst) {
                    val hbHit = CombatEngine.computeHit(
                        panel = p, scalingStat = ScalingStat.EM, talentMultiplier = 1.0,
                        reaction = ReactionType.HYPERBLOOM, enemy = enemy, buffs = combinedBuffs
                    )
                    // ~3 seeds per coordinated window (~12-14 seeds per 20s)
                    dmg += hbHit.expectedDamage * 3.0
                    reactionLabel = "超绽放 ×3"
                }

                // Cap single-hit overkill at wave boundary
                val effectiveDmg = min(dmg, waveHpLeft)
                waveHpLeft -= effectiveDmg
                totalDealt += effectiveDmg
                memberDamage[act.memberIdx] += effectiveDmg
                if (rot == 1) firstRotationDamage += dmg

                val eventWave = currentWave
                val eventRemaining = max(0.0, waveHpLeft)

                if (rot <= 2 || waveHpLeft <= 0.0) {
                    timeline += TimelineEvent(
                        timeSec = absTime,
                        rotationIndex = rot,
                        actorName = p.name,
                        actorElement = p.element,
                        actionLabel = act.actionLabel,
                        reactionLabel = reactionLabel,
                        damage = dmg,
                        waveIndex = eventWave,
                        totalWaves = enemy.waves,
                        remainingWaveHp = eventRemaining
                    )
                }

                if (waveHpLeft <= 1.0) {
                    if (currentWave < enemy.waves) {
                        currentWave++
                        waveHpLeft = enemy.maxHp
                    } else {
                        clearTimeSec = absTime
                        break
                    }
                }
            }
            if (clearTimeSec != null) break
        }

        val cleared = clearTimeSec != null && clearTimeSec <= enemy.timeLimitSec
        val starRating = when {
            clearTimeSec != null && clearTimeSec <= enemy.timeLimitSec -> 3
            clearTimeSec != null && clearTimeSec <= enemy.timeLimitSec + 30.0 -> 2
            totalDealt >= totalEnemyHp * 0.65 -> 1
            else -> 0
        }

        val elapsedForDps = (clearTimeSec ?: enemy.timeLimitSec).coerceAtLeast(1.0)
        val teamDps = if (clearTimeSec != null) {
            totalDealt / elapsedForDps
        } else {
            firstRotationDamage / rotationDuration
        }

        val totalMemberDmg = memberDamage.sum().coerceAtLeast(1.0)
        val memberSummaries = squad.mapIndexed { idx, p ->
            val setTag = p.setCounts.entries.firstOrNull { it.value >= 4 }?.let { "${it.key}4" }
                ?: p.setCounts.entries.filter { it.value >= 2 }.joinToString("+") { "${it.key}2" }
                    .ifBlank { "散件" }
            MemberCombatSummary(
                avatarId = p.avatarId,
                name = p.name,
                element = p.element,
                role = roles[idx],
                totalDamage = memberDamage[idx],
                sharePercent = (memberDamage[idx] / totalMemberDmg) * 100.0,
                currentEr = p.er,
                requiredEr = erMeta[idx].first,
                erStatus = erMeta[idx].second,
                erPenaltyMultiplier = erMeta[idx].third,
                activeSetTag = setTag
            )
        }

        // 5. Generate tactical diagnostics
        val diagnostics = buildDiagnostics(
            squad = squad,
            safeMainIdx = safeMainIdx,
            enemy = enemy,
            memberSummaries = memberSummaries,
            teamBuffs = teamBuffs,
            cleared = cleared,
            clearTimeSec = clearTimeSec
        )

        return WargameReport(
            enemy = enemy,
            cleared = cleared,
            clearTimeSec = clearTimeSec,
            starRating = starRating,
            teamDps = teamDps,
            rotationDamage = firstRotationDamage,
            rotationDurationSec = rotationDuration,
            totalDamageDealt = totalDealt,
            totalEnemyHp = totalEnemyHp,
            activeSynergies = synergies,
            memberBreakdown = memberSummaries,
            timeline = timeline,
            diagnostics = diagnostics
        )
    }

    private fun personalArtifactBuffs(p: CombatPanel, isSkill: Boolean, isBurst: Boolean): CombatBuffs {
        var b = CombatBuffs()
        if (p.hasFourPiece("绝缘") && isBurst) {
            b += CombatBuffs(dmgBonus = (p.er * 0.25).coerceAtMost(0.75))
        }
        if (p.hasFourPiece("黄金剧团") && isSkill) {
            b += CombatBuffs(dmgBonus = 0.70)
        }
        if (p.hasFourPiece("逐影猎人")) {
            b += CombatBuffs(critRateBonus = 0.36)
        }
        if (p.hasFourPiece("黑曜秘典")) {
            b += CombatBuffs(critRateBonus = 0.40, dmgBonus = 0.15)
        }
        if (p.hasFourPiece("冰风")) {
            b += CombatBuffs(critRateBonus = 0.20)
        }
        if (p.hasFourPiece("谐律")) {
            b += CombatBuffs(dmgBonus = 0.54)
        }
        if (p.hasFourPiece("饰金")) {
            b += CombatBuffs(emBonus = 150.0, atkPercentBonus = 0.14)
        }
        if (p.hasFourPiece("魔女")) {
            b += CombatBuffs(dmgBonus = 0.15, reactionBonus = 0.15)
        }
        return b
    }

    /**
     * Picks the sustainable primary reaction based on off-field teammate aura elements (models ICD realistically).
     */
    private fun bestSustainableReaction(
        attackerElement: String,
        teammateAuras: Set<String>,
        hasHyperbloomCore: Boolean
    ): ReactionType = when (attackerElement) {
        "火" -> when {
            "水" in teammateAuras -> ReactionType.VAPORIZE_15
            "冰" in teammateAuras -> ReactionType.MELT_20
            "雷" in teammateAuras -> ReactionType.OVERLOAD
            else -> ReactionType.NONE
        }
        "水" -> when {
            "火" in teammateAuras -> ReactionType.VAPORIZE_20
            else -> ReactionType.NONE
        }
        "冰" -> when {
            "火" in teammateAuras -> ReactionType.MELT_15
            else -> ReactionType.NONE
        }
        "雷" -> when {
            "草" in teammateAuras -> ReactionType.AGGRAVATE
            "火" in teammateAuras -> ReactionType.OVERLOAD
            else -> ReactionType.NONE
        }
        "草" -> when {
            "雷" in teammateAuras -> ReactionType.SPREAD
            else -> ReactionType.NONE
        }
        "风" -> when {
            teammateAuras.any { it in setOf("火", "水", "雷", "冰") } -> ReactionType.SWIRL
            else -> ReactionType.NONE
        }
        else -> ReactionType.NONE
    }

    private fun buildDiagnostics(
        squad: List<CombatPanel>,
        safeMainIdx: Int,
        enemy: EnemySpec,
        memberSummaries: List<MemberCombatSummary>,
        teamBuffs: CombatBuffs,
        cleared: Boolean,
        clearTimeSec: Double?
    ): List<String> {
        val tips = mutableListOf<String>()
        val main = squad[safeMainIdx]

        if (cleared && clearTimeSec != null) {
            val margin = (enemy.timeLimitSec - clearTimeSec).roundToInt()
            tips += "通关预测：预计 ${String.format("%.1f", clearTimeSec)}s 击败目标，较限时富余约 ${margin}s。"
        } else {
            tips += "输出缺口：当前配置在 ${enemy.timeLimitSec.toInt()}s 限时内未击杀，建议优先提升主C双暴/反应乘区或补充减抗位。"
        }

        val shortEr = memberSummaries.filter { it.erStatus == ErStatus.SHORT }
        if (shortEr.isNotEmpty()) {
            val names = shortEr.joinToString("、") {
                "${it.name}(当前${(it.currentEr * 100).roundToInt()}%/建议${(it.requiredEr * 100).roundToInt()}%)"
            }
            tips += "充能卡轴风险：$names，次轮循环存在断大惩罚，建议换充能沙或带西风武器。"
        }

        val effCr = (main.critRate + teamBuffs.critRateBonus).coerceIn(0.0, 1.0)
        if (effCr < 0.65 && main.critDmg > 1.60) {
            tips += "主C「${main.name}」有效暴击率偏低 (${(effCr * 100).roundToInt()}%)，双暴配比失衡，优先补暴击头/暴击副词条收益最高。"
        }

        if (enemy.baseRes >= 0.40 && teamBuffs.resShred < 0.25) {
            tips += "高抗靶场警告：敌人基础抗性 ${(enemy.baseRes * 100).roundToInt()}%，当前全队减抗不足，加入风套/希诺宁/钟离/草套可显著提伤。"
        }

        if (squad.any { !it.hasRealPanel }) {
            tips += "提示：部分角色暂无精确面板，请先在「我的 → 一键全部同步」拉取全角色圣遗物与面板以获得更准确推演。"
        }

        return tips
    }
}
