package com.teyvat.companion.core.shizuku

import kotlinx.serialization.Serializable

internal val combatKeys = listOf(1, 3, 5, 7)

internal fun ScreenStateSnapshot.activeKey(): Int {
    val keys = partySlotKeys.toSet()
    if (partySlotKeys.size != 3 || keys.size != 3 || !combatKeys.containsAll(keys)) return 0
    return combatKeys.single { it !in keys }
}

enum class CombatMode { RULES, SHADOW, ACTIVE }
enum class ComboMove { E, HOLD_E, Q, ATTACK }

@Serializable
data class CombatMember(
    val key: Int, val name: String,
    val eCooldownMs: Long, val qCooldownMs: Long,
    val holdMs: Long = 0, val shieldMs: Long = 0,
    val recastWindowMs: Long = 0, val maxRecasts: Int = 0,
    val refreshOnBurst: Boolean = false
) {
    init {
        require(key in combatKeys && name.isNotBlank())
        require(eCooldownMs in 500..120000 && qCooldownMs in 500..120000)
        require(holdMs == 0L || holdMs in 300..1500)
        require(shieldMs in 0..60000)
        require(recastWindowMs in 0..30000 && maxRecasts in 0..10)
        require((recastWindowMs == 0L) == (maxRecasts == 0))
        require(!refreshOnBurst || maxRecasts > 0)
        require(maxRecasts == 0 || shieldMs == 0L)
    }
}

@Serializable
data class ComboStep(
    val key: Int, val move: ComboMove, val minBarY: Float = 0f,
    val recast: Boolean = false, val optional: Boolean = false,
    val recoveryMs: Long = 0
) {
    init {
        require(minBarY == 0f || minBarY in .1f.. .75f)
        require(!recast || move == ComboMove.E)
        require(recoveryMs in 0..3000)
    }
}

@Serializable
data class CombatTeam(
    val members: List<CombatMember>,
    val rotation: List<ComboStep>,
    val mode: CombatMode = CombatMode.RULES,
    val shieldBelow: Float = .62f,
    val alignX: Float = .16f,
    val swapIntervalMs: Long = 1100,
    val cycleMs: Long = 0
) {
    init {
        require(members.size == 4 && members.map { it.key }.toSet() == combatKeys.toSet())
        require(rotation.size in 1..32 && shieldBelow in .3f..1f && alignX in .05f.. .3f)
        require(members.count { it.shieldMs > 0 } <= 1)
        require(swapIntervalMs in 1000..3000 && cycleMs in 0..60000)
        rotation.forEachIndexed { index, step ->
            val member = members.single { it.key == step.key }
            if (step.move == ComboMove.HOLD_E) require(member.holdMs > 0)
            if (step.recast) {
                require(member.maxRecasts > 0)
                val sameSlot = rotation.take(index).asReversed().takeWhile { it.key == step.key }
                require(sameSlot.any { !it.recast && it.move == ComboMove.E })
                require(sameSlot.count { it.recast } < member.maxRecasts)
            }
            if (step.move == ComboMove.E && member.shieldMs > 0) require(member.holdMs == 0L)
        }
    }

    fun member(key: Int) = members.find { it.key == key }
}
