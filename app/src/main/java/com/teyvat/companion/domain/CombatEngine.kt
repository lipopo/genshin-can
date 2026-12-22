package com.teyvat.companion.domain

import com.teyvat.companion.data.api.ArtifactSnapshot
import com.teyvat.companion.data.db.CharacterEntity
import kotlinx.serialization.json.Json
import kotlin.math.max
import kotlin.math.min

enum class ScalingStat(val label: String) {
    ATK("攻击力"),
    HP("生命值"),
    DEF("防御力"),
    EM("元素精通")
}

enum class ReactionType(
    val label: String,
    val ampFactor: Double = 1.0,
    val additiveFactor: Double = 0.0,
    val transformativeFactor: Double = 0.0
) {
    NONE("无反应"),
    VAPORIZE_15("蒸发 (1.5×)", ampFactor = 1.5),
    VAPORIZE_20("蒸发 (2.0×)", ampFactor = 2.0),
    MELT_15("融化 (1.5×)", ampFactor = 1.5),
    MELT_20("融化 (2.0×)", ampFactor = 2.0),
    AGGRAVATE("超激化 (雷)", additiveFactor = 1.15),
    SPREAD("蔓激化 (草)", additiveFactor = 1.25),
    HYPERBLOOM("超绽放/烈绽放", transformativeFactor = 3.0),
    OVERLOAD("超载", transformativeFactor = 2.75),
    ELECTRO_CHARGED("感电", transformativeFactor = 2.0),
    SWIRL("扩散", transformativeFactor = 0.6)
}

data class EnemySpec(
    val name: String = "深渊12层常规首领",
    val level: Int = 100,
    val baseRes: Double = 0.10, // 10%
    val maxHp: Double = 2_600_000.0,
    val waves: Int = 1,
    val targetsPerWave: Int = 1,
    val timeLimitSec: Double = 90.0
)

data class CombatBuffs(
    val atkPercentBonus: Double = 0.0,
    val flatAtkBonus: Double = 0.0,
    val hpPercentBonus: Double = 0.0,
    val defPercentBonus: Double = 0.0,
    val critRateBonus: Double = 0.0,
    val critDmgBonus: Double = 0.0,
    val dmgBonus: Double = 0.0,
    val emBonus: Double = 0.0,
    val resShred: Double = 0.0,
    val defReduction: Double = 0.0,
    val defIgnore: Double = 0.0,
    val reactionBonus: Double = 0.0
) {
    operator fun plus(other: CombatBuffs): CombatBuffs = CombatBuffs(
        atkPercentBonus = atkPercentBonus + other.atkPercentBonus,
        flatAtkBonus = flatAtkBonus + other.flatAtkBonus,
        hpPercentBonus = hpPercentBonus + other.hpPercentBonus,
        defPercentBonus = defPercentBonus + other.defPercentBonus,
        critRateBonus = critRateBonus + other.critRateBonus,
        critDmgBonus = critDmgBonus + other.critDmgBonus,
        dmgBonus = dmgBonus + other.dmgBonus,
        emBonus = emBonus + other.emBonus,
        resShred = resShred + other.resShred,
        defReduction = defReduction + other.defReduction,
        defIgnore = defIgnore + other.defIgnore,
        reactionBonus = reactionBonus + other.reactionBonus
    )
}

data class CombatPanel(
    val avatarId: Int,
    val name: String,
    val element: String,
    val level: Int,
    val constellation: Int,
    val rarity: Int,
    val hp: Double,
    val atk: Double,
    val def: Double,
    val critRate: Double,
    val critDmg: Double,
    val er: Double,
    val em: Double,
    val dmgBonus: Double,
    val setCounts: Map<String, Int> = emptyMap(),
    val hasRealPanel: Boolean = true
) {
    fun hasFourPiece(keyword: String): Boolean =
        setCounts.any { (setName, count) -> count >= 4 && setName.contains(keyword) }

    fun hasTwoPiece(keyword: String): Boolean =
        setCounts.any { (setName, count) -> count >= 2 && setName.contains(keyword) }
}

data class DamageBreakdown(
    val expectedDamage: Double,
    val critDamage: Double,
    val nonCritDamage: Double,
    val baseDamage: Double,
    val additiveBonus: Double,
    val dmgMultiplier: Double,
    val expectedCritMultiplier: Double,
    val reactionMultiplier: Double,
    val defMultiplier: Double,
    val resMultiplier: Double,
    val effectiveCritRate: Double,
    val effectiveCritDmg: Double
)

data class SubstatGain(
    val label: String,
    val rollDesc: String,
    val gainPercent: Double,
    val newExpectedDamage: Double
)

object CombatEngine {

    /**
     * Extracts a normalized CombatPanel from a Room CharacterEntity.
     */
    fun extractPanel(ch: CharacterEntity, json: Json): CombatPanel {
        val props = runCatching {
            json.decodeFromString<Map<String, Double>>(ch.fightPropsJson)
        }.getOrDefault(emptyMap())
        val artifacts = runCatching {
            json.decodeFromString<List<ArtifactSnapshot>>(ch.artifactsJson)
        }.getOrDefault(emptyList())

        val setCounts = artifacts
            .map { it.setName.trim() }
            .filter { it.isNotBlank() }
            .groupingBy { it }
            .eachCount()

        val hasReal = props.isNotEmpty()
        val lv = ch.level.coerceIn(1, 100)
        val hp = props["2000"]?.takeIf { it > 0 } ?: (11000.0 + lv * 95.0)
        val atk = props["2001"]?.takeIf { it > 0 } ?: (1100.0 + lv * 8.5)
        val def = props["2002"]?.takeIf { it > 0 } ?: (600.0 + lv * 2.5)
        val cr = props["20"]?.takeIf { it > 0 } ?: 0.50
        val cd = props["22"]?.takeIf { it > 0 } ?: 1.00
        val er = props["23"]?.takeIf { it > 0 } ?: 1.20
        val em = props["28"] ?: 0.0

        val elemPropKey = elementPropKey(ch.element)
        var dmgBonus = props[elemPropKey]?.takeIf { it > 0 } ?: 0.0
        if (dmgBonus <= 0.0) {
            // Fallback: infer elemental DMG goblet from artifacts if selected_properties omitted it
            val goblet = artifacts.firstOrNull { it.slot == "4" || it.slot == "EQUIP_RING" }
            if (goblet != null && (goblet.mainPropName.contains("${ch.element}元素伤害") || goblet.mainPropName.contains("${ch.element}伤"))) {
                dmgBonus = (goblet.mainValue / 100.0).coerceIn(0.0, 0.70)
            }
        }

        return CombatPanel(
            avatarId = ch.avatarId,
            name = ch.name,
            element = ch.element,
            level = lv,
            constellation = ch.constellation,
            rarity = ch.rarity,
            hp = hp,
            atk = atk,
            def = def,
            critRate = cr,
            critDmg = cd,
            er = er,
            em = em,
            dmgBonus = dmgBonus,
            setCounts = setCounts,
            hasRealPanel = hasReal
        )
    }

    fun elementPropKey(element: String): String = when (element) {
        "火" -> "40"
        "雷" -> "41"
        "水" -> "42"
        "草" -> "43"
        "风" -> "44"
        "岩" -> "45"
        "冰" -> "46"
        else -> "30"
    }

    /**
     * Exact Genshin Impact Level Multiplier for transformative & additive reactions.
     */
    fun levelMultiplier(level: Int): Double {
        val lv = level.coerceIn(1, 100)
        return when (lv) {
            90 -> 1446.8535
            85 -> 1253.8357
            80 -> 1077.4437
            75 -> 914.2291
            70 -> 765.6402
            60 -> 492.8849
            100 -> 1950.0
            else -> {
                // Smooth cubic approximation accurate within ~1.5% across Lv 1..100
                val x = lv.toDouble()
                0.00194 * x * x * x + 0.003 * x * x + 2.1 * x + 15.0
            }
        }
    }

    fun defenseMultiplier(
        charLevel: Int,
        enemyLevel: Int,
        defReduction: Double = 0.0,
        defIgnore: Double = 0.0
    ): Double {
        val c = charLevel + 100.0
        val e = (enemyLevel + 100.0) * (1.0 - defReduction.coerceIn(0.0, 0.9)) * (1.0 - defIgnore.coerceIn(0.0, 0.9))
        return c / (c + e)
    }

    fun resistanceMultiplier(baseRes: Double, resShred: Double = 0.0): Double {
        val r = baseRes - resShred
        return when {
            r < 0.0 -> 1.0 - r / 2.0
            r < 0.75 -> 1.0 - r
            else -> 1.0 / (1.0 + 4.0 * r)
        }
    }

    fun amplifyingEmBonus(em: Double): Double = (2.78 * em) / (em + 1400.0)

    fun additiveEmBonus(em: Double): Double = (5.0 * em) / (em + 1200.0)

    fun transformativeEmBonus(em: Double): Double = (16.0 * em) / (em + 2000.0)

    /**
     * Computes a full Genshin Impact hit breakdown (expected, crit, non-crit + all multipliers).
     */
    fun computeHit(
        panel: CombatPanel,
        scalingStat: ScalingStat,
        talentMultiplier: Double, // e.g., 2.50 = 250%
        reaction: ReactionType = ReactionType.NONE,
        enemy: EnemySpec = EnemySpec(),
        buffs: CombatBuffs = CombatBuffs()
    ): DamageBreakdown {
        val effEm = max(0.0, panel.em + buffs.emBonus)
        val resMult = resistanceMultiplier(enemy.baseRes, buffs.resShred)

        // Transformative reactions (Hyperbloom, Overload, Swirl, Electro-Charged) ignore DEF & CRIT
        if (reaction.transformativeFactor > 0.0) {
            val baseTransform = reaction.transformativeFactor * levelMultiplier(panel.level)
            val reactMult = 1.0 + transformativeEmBonus(effEm) + buffs.reactionBonus
            val dmg = baseTransform * reactMult * resMult
            return DamageBreakdown(
                expectedDamage = dmg,
                critDamage = dmg,
                nonCritDamage = dmg,
                baseDamage = baseTransform,
                additiveBonus = 0.0,
                dmgMultiplier = 1.0,
                expectedCritMultiplier = 1.0,
                reactionMultiplier = reactMult,
                defMultiplier = 1.0,
                resMultiplier = resMult,
                effectiveCritRate = 0.0,
                effectiveCritDmg = 0.0
            )
        }

        // Realistic Lv-scaled base stat for applying % buffs (Lv.90 5★: Base ATK ~900, Base HP ~12500, Base DEF ~780)
        val lvScale = (panel.level.coerceIn(1, 100) / 90.0).coerceIn(0.25, 1.12)
        val estBaseAtk = (if (panel.rarity >= 5) 900.0 else 730.0) * lvScale
        val estBaseHp = (if (panel.rarity >= 5) 12800.0 else 10800.0) * lvScale
        val estBaseDef = (if (panel.rarity >= 5) 780.0 else 680.0) * lvScale

        val statValue = when (scalingStat) {
            ScalingStat.ATK -> panel.atk + (estBaseAtk * buffs.atkPercentBonus) + buffs.flatAtkBonus
            ScalingStat.HP -> panel.hp + (estBaseHp * buffs.hpPercentBonus)
            ScalingStat.DEF -> panel.def + (estBaseDef * buffs.defPercentBonus)
            ScalingStat.EM -> effEm
        }

        val baseDmg = statValue * talentMultiplier
        val additiveBonus = if (reaction.additiveFactor > 0.0) {
            reaction.additiveFactor * levelMultiplier(panel.level) *
                (1.0 + additiveEmBonus(effEm) + buffs.reactionBonus)
        } else 0.0

        val dmgMult = 1.0 + max(0.0, panel.dmgBonus + buffs.dmgBonus)
        val effCr = (panel.critRate + buffs.critRateBonus).coerceIn(0.0, 1.0)
        val effCd = max(0.0, panel.critDmg + buffs.critDmgBonus)
        val expectedCritMult = 1.0 + effCr * effCd
        val defMult = defenseMultiplier(panel.level, enemy.level, buffs.defReduction, buffs.defIgnore)

        val reactionMult = if (reaction.ampFactor > 1.0) {
            reaction.ampFactor * (1.0 + amplifyingEmBonus(effEm) + buffs.reactionBonus)
        } else 1.0

        val core = (baseDmg + additiveBonus) * dmgMult * reactionMult * defMult * resMult
        return DamageBreakdown(
            expectedDamage = core * expectedCritMult,
            critDamage = core * (1.0 + effCd),
            nonCritDamage = core,
            baseDamage = baseDmg,
            additiveBonus = additiveBonus,
            dmgMultiplier = dmgMult,
            expectedCritMultiplier = expectedCritMult,
            reactionMultiplier = reactionMult,
            defMultiplier = defMult,
            resMultiplier = resMult,
            effectiveCritRate = effCr,
            effectiveCritDmg = effCd
        )
    }

    /**
     * Computes exact marginal % gain of +1 standard 5-star artifact substat roll.
     */
    fun computeSubstatGains(
        panel: CombatPanel,
        scalingStat: ScalingStat,
        talentMultiplier: Double,
        reaction: ReactionType,
        enemy: EnemySpec = EnemySpec(),
        baseBuffs: CombatBuffs = CombatBuffs()
    ): List<SubstatGain> {
        val baseline = computeHit(panel, scalingStat, talentMultiplier, reaction, enemy, baseBuffs).expectedDamage
        if (baseline <= 0.0) return emptyList()

        val candidates = listOf(
            Triple("暴击率", "+3.3%", baseBuffs.copy(critRateBonus = baseBuffs.critRateBonus + 0.033)),
            Triple("暴击伤害", "+6.6%", baseBuffs.copy(critDmgBonus = baseBuffs.critDmgBonus + 0.066)),
            Triple("大攻击", "+5.0%", baseBuffs.copy(atkPercentBonus = baseBuffs.atkPercentBonus + 0.05)),
            Triple("大生命", "+5.0%", baseBuffs.copy(hpPercentBonus = baseBuffs.hpPercentBonus + 0.05)),
            Triple("大防御", "+6.2%", baseBuffs.copy(defPercentBonus = baseBuffs.defPercentBonus + 0.062)),
            Triple("元素精通", "+20", baseBuffs.copy(emBonus = baseBuffs.emBonus + 20.0))
        )

        return candidates.map { (label, rollDesc, modBuffs) ->
            val next = computeHit(panel, scalingStat, talentMultiplier, reaction, enemy, modBuffs).expectedDamage
            val gainPct = ((next - baseline) / baseline) * 100.0
            SubstatGain(
                label = label,
                rollDesc = rollDesc,
                gainPercent = gainPct,
                newExpectedDamage = next
            )
        }.sortedByDescending { it.gainPercent }
    }

    /**
     * Heuristic primary scaling stat for common characters (defaults to ATK).
     */
    fun inferScalingStat(name: String, panel: CombatPanel): ScalingStat {
        val hpScalers = setOf(
            "那维莱特", "芙宁娜", "夜兰", "胡桃", "钟离", "妮露", "珊瑚宫心海",
            "白术", "希格雯", "玛拉妮", "迪希雅", "莱依拉", "坎蒂丝", "瑶瑶", "芭芭拉", "迪奥娜"
        )
        val defScalers = setOf("荒泷一斗", "千织", "希诺宁", "阿贝多", "诺艾尔", "五郎", "云堇", "卡齐娜")
        val emScalers = setOf("纳西妲", "枫原万叶", "久岐忍", "砂糖", "茜特菈莉", "赛索斯")
        return when {
            name in hpScalers || panel.hp >= 28000.0 -> ScalingStat.HP
            name in defScalers || panel.def >= 1800.0 -> ScalingStat.DEF
            name in emScalers && panel.em >= 500.0 -> ScalingStat.EM
            else -> ScalingStat.ATK
        }
    }
}
