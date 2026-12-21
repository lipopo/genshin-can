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
            maxHp = 1_100_000.0, // per wave total (e.g. 2 elites x 55w)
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
        "迪希雅", "卡齐娜", "玛薇卡"
    )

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
                    val dmg = (member.em * 0.0004).coerceIn(0.24, 0.45)
                    teamBuffs += CombatBuffs(dmgBonus = dmg)
                    synergies += "万叶增伤 (+${(dmg * 100).roundToInt()}%)"
                }
                "芙宁娜" -> {
                    val fanfare = if (member.constellation >= 1) 0.85 else 0.65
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
                    teamBuffs += CombatBuffs(dmgBonus = 0.30)
                    synergies += "夜兰天赋 (+30% 增伤)"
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
                    teamBuffs += CombatBuffs(dmgBonus = 0.50)
                    synergies += "莫娜星异 (+50% 增伤)"
                }
            }
        }

        // 2. ER (Energy Recharge) Check per member
        val erReductionFactor = if (hasDoubleElectro) 0.88 else 1.0
        val erMeta = squad.mapIndexed { idx, p ->
            val sameElemCount = elemCounts[p.element] ?: 1
            val baseReq = when (roles[idx]) {
                SquadRole.MAIN_DPS -> if (sameElemCount >= 2) 1.15 else 1.30
                SquadRole.SUB_DPS -> if (sameElemCount >= 2) 1.50 else 1.75
                SquadRole.SUPPORT -> if (sameElemCount >= 2) 1.65 else 1.90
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
            val aoeMultiplier: Double // multi-target scaling
        )

        val actions = mutableListOf<ScheduledAction>()
        val supportIndices = squad.indices.filter { it != safeMainIdx }
        val aoeScale = 1.0 + (enemy.targetsPerWave - 1).coerceAtLeast(0) * 0.75

        // Phase A: Supports & Sub-DPS setup (0.5s .. 6.0s)
        var tCursor = 0.5
        supportIndices.forEach { idx ->
            val role = roles[idx]
            val eMult = if (role == SquadRole.SUB_DPS) 2.4 else 1.4
            val qMult = if (role == SquadRole.SUB_DPS) 4.2 else 2.2
            actions += ScheduledAction(tCursor, idx, "元素战技 E", eMult, isBurst = false, isSkill = true, aoeMultiplier = aoeScale)
            tCursor += 1.0
            actions += ScheduledAction(tCursor, idx, "元素爆发 Q", qMult, isBurst = true, isSkill = false, aoeMultiplier = aoeScale)
            tCursor += 1.2
        }

        // Phase B: Main DPS on-field burst & combo + off-field coordinated ticks (6.5s .. 17.5s)
        val mainStart = max(tCursor, 6.5)
        actions += ScheduledAction(mainStart, safeMainIdx, "爆发启动 Q", 5.8, isBurst = true, isSkill = false, aoeMultiplier = aoeScale)
        actions += ScheduledAction(mainStart + 1.5, safeMainIdx, "核心战技 E", 3.4, isBurst = false, isSkill = true, aoeMultiplier = aoeScale)
        val comboOffsets = listOf(3.0, 5.0, 7.0, 9.0)
        comboOffsets.forEachIndexed { step, dt ->
            actions += ScheduledAction(
                mainStart + dt,
                safeMainIdx,
                "站场连段 #${step + 1}",
                3.6,
                isBurst = false,
                isSkill = false,
                aoeMultiplier = 1.0 + (enemy.targetsPerWave - 1).coerceAtLeast(0) * 0.65
            )
            // Off-field sub-DPS ticks during main DPS window
            supportIndices.filter { roles[it] == SquadRole.SUB_DPS }.forEach { subIdx ->
                actions += ScheduledAction(
                    mainStart + dt + 0.3,
                    subIdx,
                    "后台协同",
                    2.1,
                    isBurst = false,
                    isSkill = true,
                    aoeMultiplier = 1.0 + (enemy.targetsPerWave - 1).coerceAtLeast(0) * 0.45
                )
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

        var currentAura = "" // tracks elemental aura on target
        val hasHyperbloomCore = (elemCounts["水"] ?: 0) > 0 && (elemCounts["草"] ?: 0) > 0 && (elemCounts["雷"] ?: 0) > 0
        val maxRotations = ((enemy.timeLimitSec + 30.0) / rotationDuration).toInt().coerceIn(1, 10)

        for (rot in 1..maxRotations) {
            val rotStart = (rot - 1) * rotationDuration
            for (act in actions) {
                val absTime = rotStart + act.offsetSec
                if (clearTimeSec != null) break
                if (absTime > enemy.timeLimitSec + 30.0) break

                val p = squad[act.memberIdx]
                val personalBuffs = personalArtifactBuffs(p, act.isSkill, act.isBurst)
                val combinedBuffs = teamBuffs + personalBuffs
                val scaling = CombatEngine.inferScalingStat(p.name, p)

                val reaction = determineReaction(
                    attackerElement = p.element,
                    currentAura = currentAura,
                    hasHyperbloomCore = hasHyperbloomCore
                )
                currentAura = nextAura(p.element, currentAura, reaction)

                val erPenalty = if (rot > 1) erMeta[act.memberIdx].third else 1.0
                val hit = CombatEngine.computeHit(
                    panel = p,
                    scalingStat = scaling,
                    talentMultiplier = act.talentMult,
                    reaction = reaction,
                    enemy = enemy,
                    buffs = combinedBuffs
                )

                // Add Hyperbloom seed bonus when Electro triggers in Hydro+Dendro+Electro squad
                var dmg = hit.expectedDamage * act.aoeMultiplier * erPenalty
                var reactionLabel = if (reaction == ReactionType.NONE) "" else reaction.label
                if (hasHyperbloomCore && p.element == "雷" && !act.isBurst) {
                    val hbHit = CombatEngine.computeHit(
                        panel = p,
                        scalingStat = ScalingStat.EM,
                        talentMultiplier = 1.0,
                        reaction = ReactionType.HYPERBLOOM,
                        enemy = enemy,
                        buffs = combinedBuffs
                    )
                    dmg += hbHit.expectedDamage * 2.0 // 2 seeds per trigger window
                    reactionLabel = "超绽放 ×2"
                }

                // Cap single-hit overkill at wave boundary so excess doesn't unfairly spill into next wave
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
                        currentAura = ""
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

    private fun determineReaction(
        attackerElement: String,
        currentAura: String,
        hasHyperbloomCore: Boolean
    ): ReactionType {
        if (currentAura.isBlank() || attackerElement == currentAura) return ReactionType.NONE
        return when (attackerElement to currentAura) {
            "火" to "水" -> ReactionType.VAPORIZE_15
            "水" to "火" -> ReactionType.VAPORIZE_20
            "火" to "冰" -> ReactionType.MELT_20
            "冰" to "火" -> ReactionType.MELT_15
            "雷" to "草" -> ReactionType.AGGRAVATE
            "草" to "雷" -> ReactionType.SPREAD
            "火" to "雷", "雷" to "火" -> ReactionType.OVERLOAD
            "水" to "雷", "雷" to "水" -> if (hasHyperbloomCore) ReactionType.NONE else ReactionType.ELECTRO_CHARGED
            "风" to "火", "风" to "水", "风" to "雷", "风" to "冰" -> ReactionType.SWIRL
            else -> ReactionType.NONE
        }
    }

    private fun nextAura(attacker: String, currentAura: String, reaction: ReactionType): String {
        if (attacker == "风" || attacker == "岩") return currentAura
        return when (reaction) {
            ReactionType.NONE -> if (currentAura.isBlank()) attacker else currentAura
            ReactionType.AGGRAVATE, ReactionType.SPREAD -> "草" // Quicken aura persists
            else -> attacker
        }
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
