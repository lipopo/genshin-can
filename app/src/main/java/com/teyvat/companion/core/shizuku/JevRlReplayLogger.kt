package com.teyvat.companion.core.shizuku

import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.util.Locale
import kotlin.math.abs

/**
 * Pure-local on-device RL Experience Replay Logger (`(s_t, a_t, r_t, s_{t+1}, done)`).
 *
 * Computes dense automatic RL rewards from live [MinimapLocalizer] GPS displacement,
 * [TeyvatTerrainCostGrid] road/water class, and real-device posture/HP/stamina telemetry,
 * streaming compact JSONL transitions for subsequent Colab Offline RL (`IQL`/`AWAC`) iterations.
 */
class JevRlReplayLogger(
    private val outputPath: String = DEFAULT_REPLAY_PATH
) {
    private var writer: BufferedWriter? = null
    private var prevState: FloatArray? = null
    private var prevModeIdx: Int = 0
    private var prevRx: Float = 0f
    private var prevLy: Float = 0f
    private var prevMask: Int = 0
    private var prevDistToGoal: Float = -1f
    private var prevHpRatio: Float = -1f

    var episodeReturn: Float = 0f
        private set
    var loggedTransitions: Int = 0
        private set

    fun open() {
        runCatching {
            val f = File(outputPath)
            f.parentFile?.mkdirs()
            writer = BufferedWriter(FileWriter(f, true))
        }
        prevState = null
        prevDistToGoal = -1f
        prevHpRatio = -1f
        episodeReturn = 0f
        loggedTransitions = 0
    }

    fun recordStep(
        stateVec: FloatArray,
        decision: JevActionDecision,
        outRx: Float,
        outLy: Float,
        outMask: Int,
        estPos: NavPoint,
        distToGoal: Float,
        features: GenshinFrameFeatures,
        terrainGrid: TeyvatTerrainCostGrid?,
        triggeredUnstuck: Boolean = false,
        done: Boolean = false
    ): Float {
        var stepReward = 0f
        val pState = prevState
        if (pState != null && prevDistToGoal >= 0f) {
            val progress = (prevDistToGoal - distToGoal).coerceIn(-18f, 18f)
            stepReward += progress * 0.20f

            val terrainCls = terrainGrid?.classAtWorld(estPos.x, estPos.y) ?: TeyvatTerrainCostGrid.CLASS_PLAINS
            when (terrainCls) {
                TeyvatTerrainCostGrid.CLASS_ROAD -> stepReward += 0.25f
                TeyvatTerrainCostGrid.CLASS_SHALLOW_WATER -> stepReward -= 0.40f
                TeyvatTerrainCostGrid.CLASS_DEEP_WATER -> stepReward -= 1.20f
            }
            if (features.isSwimming && features.staminaRatio < 0.40f) stepReward -= 2.60f
            if (!features.isSwimming && features.v8.waterEntryRisk >= 0.45f && features.staminaRatio < 0.55f && outLy < -0.25f) {
                stepReward -= 2.80f // strongly penalize walking into water with low stamina!
            }
            if (features.v8.wallAheadImmediate >= 0.65f && !features.isSwimming && outLy < -0.25f) {
                stepReward -= 2.40f // strongly penalize ramming forward into a close wall/door/window!
            }
            if (features.v8.flowBlockedWhileFwd >= 0.65f && outLy < -0.25f) {
                stepReward -= 2.00f // strongly penalize pushing forward while physically stuck!
            }
            if (features.isClimbing && (features.v8.staminaClimbFeasible < 0.28f || abs(features.targetBearingNorm) > 0.25f)) {
                stepReward -= 2.20f
            }
            if (features.v8.localRevisitDensity >= 0.50f) {
                stepReward -= 1.25f * features.v8.localRevisitDensity // penalize looping/circling in place!
            }
            // Positive shaping for cleanly braking/turning away from walls or low-stamina water
            if ((features.v8.wallAheadImmediate >= 0.65f || (features.v8.waterEntryRisk >= 0.45f && features.staminaRatio < 0.55f)) &&
                outLy >= -0.15f && abs(outRx) >= 0.35f
            ) {
                stepReward += 0.60f
            }
            if (triggeredUnstuck) stepReward -= 3.0f
            if (prevHpRatio > 0.05f && (prevHpRatio - features.hpRatio) > 0.04f) stepReward -= 5.0f
            // Smoothness & Cruise-Lock RL reward shaping (directly discourages S-curve wobble!)
            val rxDelta = abs(outRx - prevRx)
            stepReward -= rxDelta * 0.45f
            if (outRx * prevRx < -0.06f) stepReward -= 0.60f // penalize left <-> right camera snapping
            val alignedCruise = abs(features.targetBearingNorm) * 180f <= 16f && abs(outRx) <= 0.08f && outLy <= -0.8f
            if (alignedCruise && !features.isSwimming && !features.isClimbing) stepReward += 0.35f
            if (done && distToGoal <= GuidedJevNavigator.ARRIVAL_RADIUS_UNITS * 1.6f) stepReward += 15.0f

            episodeReturn += stepReward
            loggedTransitions++
            writeTransition(pState, prevModeIdx, prevRx, prevLy, prevMask, stepReward, stateVec, done)
        }

        prevState = stateVec.copyOf()
        prevModeIdx = decision.mode.ordinal
        prevRx = outRx
        prevLy = outLy
        prevMask = outMask
        prevDistToGoal = distToGoal
        prevHpRatio = features.hpRatio
        return stepReward
    }

    private fun writeTransition(
        s: FloatArray,
        modeIdx: Int,
        rx: Float,
        ly: Float,
        mask: Int,
        reward: Float,
        s2: FloatArray,
        done: Boolean
    ) {
        val w = writer ?: return
        runCatching {
            val sb = StringBuilder(512)
            sb.append("{\"s\":[")
            for (i in s.indices) {
                if (i > 0) sb.append(',')
                sb.append(String.format(Locale.US, "%.3f", s[i]))
            }
            sb.append("],\"m\":").append(modeIdx)
            sb.append(String.format(Locale.US, ",\"rx\":%.3f,\"ly\":%.3f,\"mask\":%d,\"r\":%.3f,\"s2\":[", rx, ly, mask, reward))
            for (i in s2.indices) {
                if (i > 0) sb.append(',')
                sb.append(String.format(Locale.US, "%.3f", s2[i]))
            }
            sb.append("],\"d\":").append(if (done) 1 else 0).append("}\n")
            w.write(sb.toString())
            if (loggedTransitions % 10 == 0 || done) w.flush()
        }
    }

    fun close() {
        runCatching {
            writer?.flush()
            writer?.close()
        }
        writer = null
    }

    companion object {
        const val DEFAULT_REPLAY_PATH = "/sdcard/Android/data/com.teyvat.companion/files/jev_rl_replay.jsonl"
        const val DEFAULT_REPLAY_44D_PATH = "/sdcard/Android/data/com.teyvat.companion/files/jev_rl_replay_44d.jsonl"
        const val DEFAULT_REPLAY_64D_PATH = "/sdcard/Android/data/com.teyvat.companion/files/jev_rl_replay_64d.jsonl"
    }
}
