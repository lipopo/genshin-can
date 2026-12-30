package com.teyvat.companion.core.shizuku

import java.io.File
import kotlinx.serialization.json.Json

/** Per workflow. Never keep recurrent state, open files or unfinished labels across leases. */
internal class CombatRuntime(
    replayPath: String, private val session: String, private val camp: String,
    log: (String) -> Unit
) {
    private val dir = File(replayPath).absoluteFile.parentFile!!
    private val logger = JevCombatReplayLogger(File(dir, "jev_combat_replay.jsonl").path)
    val specialist: JevCombatSpecialist
    private var segment = 0
    private var fighting = false
    private var lastMs = -1L

    init {
        val profile = File(dir, "combat_team.json")
        val team = if (profile.isFile) runCatching {
            require(profile.length() <= 65536)
            Json.decodeFromString<CombatTeam>(profile.readText())
        }.onFailure { log("战斗队伍配置无效，禁用角色专属动作") }.getOrNull() else null
        val net = if (team != null && team.mode != CombatMode.RULES) runCatching {
            val file = File(dir, "jev_combat_policy.json")
            require(file.length() in 1..6000000)
            JevCombatPolicyNet.fromJson(file.readText()).also {
                require(it.inputDim == JevCombatSpecialist.FEATURE_DIM)
            }
        }.onFailure { log("战斗权重缺失或不兼容，已回退规则") }.getOrNull() else null
        specialist = JevCombatSpecialist(team, net, log)
        log("战斗策略 ${if (net == null) CombatMode.RULES else team?.mode} · ${team?.rotation?.size ?: 0} 步连招")
        logger.open()
        if (!logger.isOpen) log("战斗回放无法写入 ${dir.path}")
    }

    // On farmer-pad the burst cut-in can alternate UNKNOWN, WORLD_MAP, LOADING_SCREEN, or bright TITLE_SCREEN.
    // Never allow generic UI dismissal or gather abort to trigger inside this short burst window.
    fun deferBurstUi(s: ScreenStateSnapshot, now: Long): Boolean {
        if (!fighting || !specialist.isInBurstCinematic(now) || s.isGamepadReady) return false
        when (s.state) {
            GenshinScreenState.UNKNOWN, GenshinScreenState.WORLD_MAP,
            GenshinScreenState.LOADING_SCREEN, GenshinScreenState.TITLE_OR_DOOR -> specialist.noteHiddenHud(now)
            else -> return false
        }
        return true
    }

    fun observe(active: Boolean, s: ScreenStateSnapshot, now: Long) {
        if (active && !fighting) {
            specialist.reset()
            segment++
        }
        if (fighting && !active) {
            logger.finishEncounter(CombatObservation.fromSnapshot(s, CombatTerrainContext(), -1f, 0),
                cleared = false, key = s.activeKey())
            specialist.reset()
        }
        fighting = active
        if (!active) return
        if (!s.isGamepadReady || s.activeHpRatio <= 0f) {
            if (s.state == GenshinScreenState.DEATH_REVIVE) {
                logger.finishEncounter(CombatObservation.fromSnapshot(s.copy(activeHpRatio = 0f),
                    CombatTerrainContext(), -1f, 0), cleared = false)
                interrupt()
            } else if (s.state == GenshinScreenState.UNKNOWN && specialist.isInBurstCinematic(now)) {
                // 5-star Burst animations hide the HUD briefly (~1.8s); keep pendingCast & transition intact.
                specialist.noteHiddenHud(now)
                return
            } else {
                interrupt()
            }
        } else if (lastMs >= 0 && now - lastMs > 2800 && !specialist.isInBurstCinematic(now)) {
            interrupt()
        } else if (!s.combatEngaged) {
            specialist.checkCast(s, now)
        }
    }

    fun record(now: Long, s: ScreenStateSnapshot, d: CombatDecision) {
        // A during a freeze is a UI response outside the 11-action policy.
        if (d.action == CombatActionType.BREAK_FREE) {
            if (lastMs >= 0) {
                logger.discardPending()
                segment++
                lastMs = -1L
            }
            return
        }
        logger.recordStep(session, camp, now, specialist.observation, d, features = specialist.features,
            encounter = segment, prediction = specialist.prediction, source = specialist.source, key = s.activeKey())
        lastMs = now
    }

    fun interrupt() {
        specialist.cancelPendingSwap()
        logger.discardPending()
        lastMs = -1
        segment++
    }

    fun close() = logger.close()
}
