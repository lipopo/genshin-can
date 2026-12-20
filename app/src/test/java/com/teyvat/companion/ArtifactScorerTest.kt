package com.teyvat.companion

import com.teyvat.companion.data.api.ArtifactSnapshot
import com.teyvat.companion.data.api.StatEntry
import com.teyvat.companion.domain.ArtifactScorer
import com.teyvat.companion.domain.ScorePreset
import org.junit.Assert.assertEquals
import org.junit.Test

class ArtifactScorerTest {

    @Test
    fun calculatesCvAndWeightedPresets() {
        val subs = listOf(
            StatEntry("FIGHT_PROP_CRITICAL", "暴击率", 10.5, true),
            StatEntry("FIGHT_PROP_CRITICAL_HURT", "暴击伤害", 21.0, true),
            StatEntry("FIGHT_PROP_ATTACK_PERCENT", "攻击力%", 9.9, true),
            StatEntry("FIGHT_PROP_HP_PERCENT", "生命值%", 5.3, true)
        )
        // CV = 10.5 * 2 + 21.0 = 42.0
        assertEquals(42.0, ArtifactScorer.scoreSubstatsCv(subs), 0.001)
        // CRIT_ATK = 42.0 + 9.9 * 1.33 = 55.167 -> 55.2
        assertEquals(55.2, ArtifactScorer.scorePiece(subs, ScorePreset.CRIT_ATK), 0.001)
        // CRIT_HP = 42.0 + 5.3 * 1.33 = 49.049 -> 49.0
        assertEquals(49.0, ArtifactScorer.scorePiece(subs, ScorePreset.CRIT_HP), 0.001)
    }

    @Test
    fun gradesFullSetProperly() {
        val piece = ArtifactSnapshot(
            slot = "EQUIP_BRACER",
            slotName = "生之花",
            name = "测试之花",
            substats = listOf(
                StatEntry("FIGHT_PROP_CRITICAL", "暴击率", 10.0, true),
                StatEntry("FIGHT_PROP_CRITICAL_HURT", "暴击伤害", 20.0, true),
                StatEntry("FIGHT_PROP_ATTACK_PERCENT", "攻击力%", 10.0, true)
            )
        )
        val result = ArtifactScorer.scoreSet(List(5) { piece }, ScorePreset.CRIT_ATK)
        assertEquals(266.5, result.totalScore, 0.1)
        assertEquals(200.0, result.totalCv, 0.1)
        assertEquals("ACE", result.grade)
    }
}
