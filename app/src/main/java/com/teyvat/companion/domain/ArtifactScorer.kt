package com.teyvat.companion.domain

import com.teyvat.companion.data.api.ArtifactSnapshot
import com.teyvat.companion.data.api.StatEntry

enum class ScorePreset(val label: String, val weights: Map<String, Double>) {
    CRIT_ATK(
        label = "双暴攻",
        weights = mapOf(
            "FIGHT_PROP_CRITICAL" to 2.0,
            "FIGHT_PROP_CRITICAL_HURT" to 1.0,
            "FIGHT_PROP_ATTACK_PERCENT" to 1.33,
            "FIGHT_PROP_ATTACK" to 0.1
        )
    ),
    CRIT_HP(
        label = "双暴生",
        weights = mapOf(
            "FIGHT_PROP_CRITICAL" to 2.0,
            "FIGHT_PROP_CRITICAL_HURT" to 1.0,
            "FIGHT_PROP_HP_PERCENT" to 1.33,
            "FIGHT_PROP_HP" to 0.0066
        )
    ),
    CRIT_DEF(
        label = "双暴防",
        weights = mapOf(
            "FIGHT_PROP_CRITICAL" to 2.0,
            "FIGHT_PROP_CRITICAL_HURT" to 1.0,
            "FIGHT_PROP_DEFENSE_PERCENT" to 1.06,
            "FIGHT_PROP_DEFENSE" to 0.08
        )
    ),
    CRIT_EM(
        label = "双暴精通",
        weights = mapOf(
            "FIGHT_PROP_CRITICAL" to 2.0,
            "FIGHT_PROP_CRITICAL_HURT" to 1.0,
            "FIGHT_PROP_ELEMENT_MASTERY" to 0.33,
            "FIGHT_PROP_ATTACK_PERCENT" to 0.7
        )
    ),
    ER_SUPPORT(
        label = "充能辅助",
        weights = mapOf(
            "FIGHT_PROP_CHARGE_EFFICIENCY" to 1.2,
            "FIGHT_PROP_CRITICAL" to 2.0,
            "FIGHT_PROP_CRITICAL_HURT" to 1.0,
            "FIGHT_PROP_HP_PERCENT" to 1.0,
            "FIGHT_PROP_ELEMENT_MASTERY" to 0.25
        )
    )
}

data class ArtifactScoreResult(
    val totalScore: Double,
    val totalCv: Double,
    val grade: String,
    val pieceScores: List<Double>
)

object ArtifactScorer {
    fun scoreSubstatsCv(substats: List<StatEntry>): Double {
        var critRate = 0.0
        var critDmg = 0.0
        for (s in substats) {
            when (s.propId) {
                "FIGHT_PROP_CRITICAL" -> critRate += s.value
                "FIGHT_PROP_CRITICAL_HURT" -> critDmg += s.value
            }
        }
        return critRate * 2.0 + critDmg
    }

    fun scorePiece(substats: List<StatEntry>, preset: ScorePreset = ScorePreset.CRIT_ATK): Double {
        var total = 0.0
        for (s in substats) {
            val weight = preset.weights[s.propId] ?: continue
            total += s.value * weight
        }
        return kotlin.math.round(total * 10.0) / 10.0
    }

    fun scoreSet(
        artifacts: List<ArtifactSnapshot>,
        preset: ScorePreset = ScorePreset.CRIT_ATK
    ): ArtifactScoreResult {
        val pieceScores = artifacts.map { scorePiece(it.substats, preset) }
        val totalScore = kotlin.math.round(pieceScores.sum() * 10.0) / 10.0
        val totalCv = kotlin.math.round(artifacts.sumOf { scoreSubstatsCv(it.substats) } * 10.0) / 10.0
        return ArtifactScoreResult(
            totalScore = totalScore,
            totalCv = totalCv,
            grade = gradeForTotal(totalScore),
            pieceScores = pieceScores
        )
    }

    fun gradeForTotal(totalScore: Double): String = when {
        totalScore >= 240.0 -> "ACE"
        totalScore >= 210.0 -> "SS"
        totalScore >= 180.0 -> "S"
        totalScore >= 150.0 -> "A"
        totalScore >= 110.0 -> "B"
        else -> "C"
    }

    fun gradeForPiece(score: Double): String = when {
        score >= 50.0 -> "ACE"
        score >= 42.0 -> "SS"
        score >= 35.0 -> "S"
        score >= 28.0 -> "A"
        score >= 20.0 -> "B"
        else -> "C"
    }
}
