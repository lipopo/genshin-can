package com.teyvat.companion

import com.teyvat.companion.domain.CombatBuffs
import com.teyvat.companion.domain.CombatEngine
import com.teyvat.companion.domain.CombatPanel
import com.teyvat.companion.domain.EnemySpec
import com.teyvat.companion.domain.ErStatus
import com.teyvat.companion.domain.ReactionType
import com.teyvat.companion.domain.ScalingStat
import com.teyvat.companion.domain.WargamePresets
import com.teyvat.companion.domain.WargameSimulator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CombatAndWargameTest {

    @Test
    fun defenseAndResistanceFormulasMatchGenshinSpec() {
        // Lv.90 vs Lv.100: 190 / (190 + 200) = 0.487179
        val defMult = CombatEngine.defenseMultiplier(90, 100)
        assertEquals(190.0 / 390.0, defMult, 1e-4)

        // RES < 0: 10% base - 40% VV = -30% -> 1 - (-0.30)/2 = 1.15
        assertEquals(1.15, CombatEngine.resistanceMultiplier(0.10, 0.40), 1e-4)
        // 0 <= RES < 0.75: 10% -> 0.90
        assertEquals(0.90, CombatEngine.resistanceMultiplier(0.10, 0.0), 1e-4)
        // RES >= 0.75: 80% -> 1 / (1 + 3.2) = 1 / 4.2
        assertEquals(1.0 / 4.2, CombatEngine.resistanceMultiplier(0.80, 0.0), 1e-4)
    }

    @Test
    fun amplifyingAdditiveAndTransformativeReactionsComputeCorrectly() {
        val panel = CombatPanel(
            avatarId = 10000046,
            name = "胡桃",
            element = "火",
            level = 90,
            constellation = 1,
            rarity = 5,
            hp = 32000.0,
            atk = 3500.0,
            def = 850.0,
            critRate = 0.75,
            critDmg = 2.20,
            er = 1.10,
            em = 200.0,
            dmgBonus = 0.796
        )
        val enemy = EnemySpec(level = 100, baseRes = 0.10)

        val rawHit = CombatEngine.computeHit(panel, ScalingStat.ATK, 2.4, ReactionType.NONE, enemy)
        val vapeHit = CombatEngine.computeHit(panel, ScalingStat.ATK, 2.4, ReactionType.VAPORIZE_15, enemy)
        assertTrue("Vaporize 1.5x with 200 EM should exceed 2.0x raw damage", vapeHit.expectedDamage > rawHit.expectedDamage * 2.0)

        val aggHit = CombatEngine.computeHit(panel, ScalingStat.ATK, 1.5, ReactionType.AGGRAVATE, enemy)
        assertTrue("Aggravate should add non-zero additive bonus", aggHit.additiveBonus > 1500.0)

        val hbPanel = panel.copy(element = "雷", em = 900.0, critRate = 0.05, critDmg = 0.50)
        val hbHit = CombatEngine.computeHit(hbPanel, ScalingStat.EM, 1.0, ReactionType.HYPERBLOOM, enemy)
        // Lv.90 Hyperbloom with 900 EM vs 10% RES: 3 * 1446.85 * (1 + 16*900/2900) * 0.9 ≈ 23,300
        assertEquals(hbHit.critDamage, hbHit.nonCritDamage, 1e-4)
        assertTrue("Lv.90 900EM Hyperbloom should be > 20,000, got ${hbHit.expectedDamage}", hbHit.expectedDamage > 20_000.0)
    }

    @Test
    fun substatMarginalGainPrioritizesLowCritRate() {
        val unbalanced = CombatPanel(
            avatarId = 10000087,
            name = "那维莱特",
            element = "水",
            level = 90,
            constellation = 1,
            rarity = 5,
            hp = 40000.0,
            atk = 1200.0,
            def = 700.0,
            critRate = 0.35, // low CR
            critDmg = 2.60,  // very high CD
            er = 1.25,
            em = 40.0,
            dmgBonus = 0.466
        )
        val gains = CombatEngine.computeSubstatGains(
            panel = unbalanced,
            scalingStat = ScalingStat.HP,
            talentMultiplier = 0.16,
            reaction = ReactionType.NONE
        )
        assertEquals("暴击率", gains.first().label)
        assertTrue("HP% gain should exceed ATK% gain for HP scaler",
            gains.first { it.label == "大生命" }.gainPercent > gains.first { it.label == "大攻击" }.gainPercent
        )
    }

    @Test
    fun wargameSimulatorHandlesSynergiesWavesAndErDiagnostics() {
        val neuvillette = CombatPanel(
            avatarId = 10000087, name = "那维莱特", element = "水", level = 90, constellation = 1, rarity = 5,
            hp = 39000.0, atk = 1100.0, def = 700.0, critRate = 0.62, critDmg = 2.50, er = 1.22, em = 50.0,
            dmgBonus = 0.466, setCounts = mapOf("逐影猎人" to 4)
        )
        val furina = CombatPanel(
            avatarId = 10000089, name = "芙宁娜", element = "水", level = 90, constellation = 2, rarity = 5,
            hp = 41000.0, atk = 1200.0, def = 700.0, critRate = 0.78, critDmg = 1.90, er = 1.75, em = 40.0,
            dmgBonus = 0.466, setCounts = mapOf("黄金剧团" to 4)
        )
        val kazuha = CombatPanel(
            avatarId = 10000047, name = "枫原万叶", element = "风", level = 90, constellation = 0, rarity = 5,
            hp = 19000.0, atk = 1500.0, def = 800.0, critRate = 0.25, critDmg = 0.70, er = 1.20, // intentionally low ER!
            em = 950.0, dmgBonus = 0.15, setCounts = mapOf("翠绿之影" to 4)
        )
        val xilonen = CombatPanel(
            avatarId = 10000103, name = "希诺宁", element = "岩", level = 90, constellation = 0, rarity = 5,
            hp = 20000.0, atk = 1300.0, def = 3100.0, critRate = 0.40, critDmg = 0.80, er = 1.95, em = 20.0,
            dmgBonus = 0.0, setCounts = mapOf("烬城勇者绘卷" to 4)
        )

        val multiWaveEnemy = WargamePresets.ALL[1] // 3 waves
        val report = WargameSimulator.simulate(
            squad = listOf(neuvillette, furina, kazuha, xilonen),
            enemy = multiWaveEnemy,
            mainDpsIndex = 0
        )

        assertTrue("Should detect Double Hydro resonance", report.activeSynergies.any { it.contains("双水共鸣") })
        assertTrue("Should detect VV 4pc", report.activeSynergies.any { it.contains("翠绿之影4") })
        assertTrue("Should detect Scroll 4pc", report.activeSynergies.any { it.contains("烬城勇者绘卷4") })
        assertTrue("Should detect Furina fanfare", report.activeSynergies.any { it.contains("芙宁娜") })
        assertTrue("Should detect Xilonen shred", report.activeSynergies.any { it.contains("希诺宁") })
        assertTrue("Timeline should be non-empty", report.timeline.isNotEmpty())
        // KQM/gCSim sanity check: C1 Neuvillette premium multi-target team should be in realistic 80k..280k DPS range (not absurd 1M+!)
        assertTrue("Team DPS should be realistic (got ${report.teamDps})", report.teamDps in 70_000.0..300_000.0)

        // Single-target boss check: Neuvillette C1 premium should clear 2.6M boss around 15s..45s
        val bossReport = WargameSimulator.simulate(
            squad = listOf(neuvillette, furina, kazuha, xilonen),
            enemy = WargamePresets.ALL[0],
            mainDpsIndex = 0
        )
        assertTrue("Boss single-target DPS should be realistic (got ${bossReport.teamDps})", bossReport.teamDps in 60_000.0..200_000.0)

        val kazuhaSummary = report.memberBreakdown.first { it.name == "枫原万叶" }
        assertEquals(ErStatus.SHORT, kazuhaSummary.erStatus)
        assertTrue("Diagnostics should flag Kazuha ER shortage", report.diagnostics.any { it.contains("充能卡轴风险") })
    }
}
