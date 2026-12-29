package com.teyvat.companion.core.shizuku

import com.teyvat.companion.BuildConfig

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.FileWriter
import java.util.Locale
import kotlin.math.abs

enum class EpisodeTerminationReason {
    RUNNING,
    NATURAL_TERMINATION,
    TIMEOUT_TRUNCATED,
    USER_CANCELLED,
    ENV_ANOMALY,
    SESSION_SWITCH
}

/**
 * Decomposed multi-component RL reward strictly attributed to transition `(s_t, a_t -> s_{t+1})`.
 * Every component is computed ONLY from `(s_t, a_t, s_{t+1})` and NEVER depends on `a_{t+1}`!
 */
data class RewardBreakdown(
    val progressReward: Float = 0f,
    val terrainReward: Float = 0f,
    val survivalReward: Float = 0f,
    val hazardPenalty: Float = 0f,
    val smoothnessPenalty: Float = 0f,
    val loopPenalty: Float = 0f,
    val completionBonus: Float = 0f,
    val safetyViolationPenalty: Float = 0f
) {
    val total: Float
        get() = progressReward + terrainReward + survivalReward +
            hazardPenalty + smoothnessPenalty + loopPenalty + completionBonus + safetyViolationPenalty
}

/**
 * Snapshot of the action actually executed at step `t`, preserving BOTH the raw policy output
 * and the post-arbiter executed action for faithful off-policy / offline RL learning.
 */
data class ExecutedStepAction(
    val rawModeIdx: Int,
    val rawRx: Float,
    val rawLy: Float,
    val rawLx: Float,
    val rawMask: Int,
    val execRx: Float,
    val execLy: Float,
    val execLx: Float,
    val execMask: Int,
    val actionDurationMs: Long,
    val overriddenByRules: Boolean,
    val execRt: Float = 0f,
    val rawRt: Float = 0f
)

data class ReplayValidationReport(
    val totalLines: Int,
    val validTransitions: Int,
    val malformedLines: Int,
    val nonFiniteValueErrors: Int,
    val timestampOrderErrors: Int,
    val crossSessionStitchErrors: Int,
    val stateDimHistogram: Map<Int, Int>,
    val isValid: Boolean
)

/**
 * Pure-local on-device RL Experience Replay Logger implementing strict MDP transition attribution:
 * `(s_t, a_t, r_t, s_{t+1}, terminated, truncated)`.
 *
 * P0 Fix Guarantees:
 * 1. **Zero future-action leakage**: Reward `r_t` is computed strictly from `(s_t, a_t, s_{t+1})`
 *    and NEVER uses `a_{t+1}` (changing future action `a_{t+1}` cannot mutate `r_t`).
 * 2. **Raw vs Executed separation**: Records both raw policy output and arbiter-executed action,
 *    plus `overriddenByRules`, `actionDurationMs`, and observation timestamps.
 * 3. **Clean episode & specialist boundaries**: Changing `sessionId` or `specialistId` starts a
 *    fresh trajectory and never stitches unrelated transitions together.
 * 4. **Terminal flush & safe close**: `finishEpisode(...)` writes the final transition with explicit
 *    `terminated` vs `truncated` flags, and `close()` is idempotent & exception-safe.
 */
class JevRlReplayLogger(
    private val outputPath: String = DEFAULT_REPLAY_64D_PATH
) : Closeable {
    private var writer: BufferedWriter? = null

    private var prevState: FloatArray? = null
    private var prevFeatures: GenshinFrameFeatures? = null
    private var prevAction: ExecutedStepAction? = null
    private var prevPrevExecRx: Float? = null
    private var prevDistToGoal: Float = -1f
    private var prevHpRatio: Float = -1f
    private var prevObsTimestampMs: Long = 0L
    private var prevSessionId: String = ""
    private var prevSpecialistId: String = ""

    var episodeReturn: Float = 0f
        private set
    var loggedTransitions: Int = 0
        private set
    var lastRewardBreakdown: RewardBreakdown = RewardBreakdown()
        private set
    var isOpen: Boolean = false
        private set

    fun open() {
        runCatching {
            val f = File(outputPath)
            f.parentFile?.mkdirs()
            writer = BufferedWriter(FileWriter(f, true))
            isOpen = true
        }
        resetPendingState()
        episodeReturn = 0f
        loggedTransitions = 0
    }

    fun discardPending() = resetPendingState()

    private fun resetPendingState() {
        prevState = null
        prevFeatures = null
        prevAction = null
        prevPrevExecRx = null
        prevDistToGoal = -1f
        prevHpRatio = -1f
        prevObsTimestampMs = 0L
        prevSessionId = ""
        prevSpecialistId = ""
    }

    /**
     * Backwards-compatible wrapper that delegates to strict MDP transition logging.
     * Note: `outRx/outLy/outMask` represent action `a_{t+1}` chosen AT `stateVec` (`s_{t+1}`);
     * reward `r_t` is computed strictly from the PREVIOUS action `a_t` that caused `s_t -> s_{t+1}`!
     */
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
        done: Boolean = false,
        outLx: Float = decision.lx,
        actionDurationMs: Long = 340L,
        obsTimestampMs: Long = System.currentTimeMillis(),
        sessionId: String = "default",
        specialistId: String = "traversal",
        overriddenByRules: Boolean = false,
        terminated: Boolean = done,
        truncated: Boolean = false,
        terminationReason: EpisodeTerminationReason = if (done) EpisodeTerminationReason.NATURAL_TERMINATION else EpisodeTerminationReason.RUNNING,
        outRt: Float = decision.nativeRtTrigger
    ): Float {
        val curAction = ExecutedStepAction(
            rawModeIdx = decision.mode.ordinal,
            rawRx = decision.rx,
            rawLy = decision.ly,
            rawLx = decision.lx,
            rawMask = decision.nativeButtonsMask,
            execRx = outRx,
            execLy = outLy,
            execLx = outLx,
            execMask = outMask,
            execRt = outRt,
            rawRt = decision.nativeRtTrigger,
            actionDurationMs = actionDurationMs,
            overriddenByRules = overriddenByRules
        )

        // Prevent stitching transitions across different sessions or specialists!
        if (prevState != null && (prevSessionId != sessionId || prevSpecialistId != specialistId)) {
            resetPendingState()
        }

        var stepReward = 0f
        val sT = prevState
        val fT = prevFeatures
        val aT = prevAction
        if (sT != null && fT != null && aT != null && prevDistToGoal >= 0f) {
            val breakdown = computeTransitionReward(
                prevFeatures = fT,
                prevAction = aT,
                prevPrevExecRx = prevPrevExecRx,
                prevDistToGoal = prevDistToGoal,
                prevHpRatio = prevHpRatio,
                nextPos = estPos,
                nextDistToGoal = distToGoal,
                nextFeatures = features,
                terrainGrid = terrainGrid,
                triggeredUnstuck = triggeredUnstuck,
                terminated = terminated,
                safetyViolation = false
            )
            stepReward = breakdown.total
            lastRewardBreakdown = breakdown
            episodeReturn += stepReward
            writeTransition(
                s = sT,
                action = aT,
                reward = stepReward,
                s2 = stateVec,
                terminated = terminated,
                truncated = truncated,
                reason = terminationReason,
                obsTs = prevObsTimestampMs,
                nextObsTs = obsTimestampMs,
                sessionId = sessionId,
                specialistId = specialistId
            )
            prevPrevExecRx = aT.execRx
        }

        if (terminated || truncated) {
            resetPendingState()
        } else {
            prevState = stateVec.copyOf()
            prevFeatures = features
            prevAction = curAction
            prevDistToGoal = distToGoal
            prevHpRatio = features.hpRatio
            prevObsTimestampMs = obsTimestampMs
            prevSessionId = sessionId
            prevSpecialistId = specialistId
        }
        return stepReward
    }

    /**
     * Flushes the final pending `(s_T, a_T, r_T, s_{T+1}, terminated, truncated)` transition on episode end,
     * cancellation, timeout, or anomaly so the terminal experience is never silently dropped.
     */
    fun finishEpisode(
        terminalStateVec: FloatArray,
        terminalPos: NavPoint,
        terminalDistToGoal: Float,
        terminalFeatures: GenshinFrameFeatures,
        terrainGrid: TeyvatTerrainCostGrid?,
        terminated: Boolean,
        truncated: Boolean,
        reason: EpisodeTerminationReason,
        obsTimestampMs: Long = System.currentTimeMillis(),
        safetyViolation: Boolean = false
    ): Float {
        val sT = prevState
        val fT = prevFeatures
        val aT = prevAction
        if (sT == null || fT == null || aT == null || prevDistToGoal < 0f) {
            resetPendingState()
            return 0f
        }
        val breakdown = computeTransitionReward(
            prevFeatures = fT,
            prevAction = aT,
            prevPrevExecRx = prevPrevExecRx,
            prevDistToGoal = prevDistToGoal,
            prevHpRatio = prevHpRatio,
            nextPos = terminalPos,
            nextDistToGoal = terminalDistToGoal,
            nextFeatures = terminalFeatures,
            terrainGrid = terrainGrid,
            triggeredUnstuck = false,
            terminated = terminated,
            safetyViolation = safetyViolation
        )
        val reward = breakdown.total
        lastRewardBreakdown = breakdown
        episodeReturn += reward
        writeTransition(
            s = sT,
            action = aT,
            reward = reward,
            s2 = terminalStateVec,
            terminated = terminated,
            truncated = truncated,
            reason = reason,
            obsTs = prevObsTimestampMs,
            nextObsTs = obsTimestampMs,
            sessionId = prevSessionId,
            specialistId = prevSpecialistId
        )
        runCatching { writer?.flush() }
        resetPendingState()
        return reward
    }

    override fun close() {
        runCatching {
            writer?.flush()
            writer?.close()
        }
        writer = null
        isOpen = false
        resetPendingState()
    }

    private fun writeTransition(
        s: FloatArray,
        action: ExecutedStepAction,
        reward: Float,
        s2: FloatArray,
        terminated: Boolean,
        truncated: Boolean,
        reason: EpisodeTerminationReason,
        obsTs: Long,
        nextObsTs: Long,
        sessionId: String,
        specialistId: String
    ) {
        val w = writer ?: return
        if (s.size != 64 || s2.size != 64 || s.any { !it.isFinite() } || s2.any { !it.isFinite() } ||
            !reward.isFinite() || obsTs <= 0 || nextObsTs <= obsTs || (terminated && truncated)) return
        runCatching {
            val sb = StringBuilder(1024)
            sb.append("{\"s\":[")
            for (i in s.indices) {
                if (i > 0) sb.append(',')
                sb.append(String.format(Locale.US, "%.3f", sanitize(s[i])))
            }
            sb.append("],\"m\":").append(action.rawModeIdx)
            sb.append(",\"rt\":").append(action.execRt)
            sb.append(",\"raw_rt\":").append(action.rawRt)
            sb.append(
                String.format(
                    Locale.US,
                    ",\"rx\":%.3f,\"ly\":%.3f,\"lx\":%.3f,\"mask\":%d",
                    sanitize(action.execRx), sanitize(action.execLy), sanitize(action.execLx), action.execMask
                )
            )
            sb.append(
                String.format(
                    Locale.US,
                    ",\"raw_rx\":%.3f,\"raw_ly\":%.3f,\"raw_lx\":%.3f,\"raw_mask\":%d,\"overridden\":%b,\"dur_ms\":%d",
                    sanitize(action.rawRx), sanitize(action.rawLy), sanitize(action.rawLx), action.rawMask,
                    action.overriddenByRules, action.actionDurationMs
                )
            )
            sb.append(String.format(Locale.US, ",\"r\":%.3f,\"s2\":[", sanitize(reward)))
            for (i in s2.indices) {
                if (i > 0) sb.append(',')
                sb.append(String.format(Locale.US, "%.3f", sanitize(s2[i])))
            }
            val doneFlag = if (terminated || truncated) 1 else 0
            sb.append("],\"d\":").append(doneFlag)
            sb.append(",\"terminated\":").append(terminated)
            sb.append(",\"truncated\":").append(truncated)
            sb.append(",\"reason\":\"").append(reason.name).append("\"")
            sb.append(",\"ts\":").append(obsTs)
            sb.append(",\"ts2\":").append(nextObsTs)
            sb.append(",\"session\":").append(kotlinx.serialization.json.JsonPrimitive(sessionId))
            sb.append(",\"specialist\":").append(kotlinx.serialization.json.JsonPrimitive(specialistId))
            sb.append("}\n")
            w.write(sb.toString())
            loggedTransitions++
            if (loggedTransitions % 10 == 0 || terminated || truncated) w.flush()
        }
    }

    companion object {
        private const val REPLAY_DIR = "/sdcard/Android/data/${BuildConfig.APPLICATION_ID}/files"
        const val DEFAULT_REPLAY_PATH = "$REPLAY_DIR/jev_rl_replay.jsonl"
        const val DEFAULT_REPLAY_44D_PATH = "$REPLAY_DIR/jev_rl_replay_44d.jsonl"
        const val DEFAULT_REPLAY_64D_PATH = "$REPLAY_DIR/jev_rl_replay_64d_v2.jsonl"

        private fun sanitize(v: Float): Float = if (v.isFinite()) v else 0f

        /**
         * Pure, deterministic reward function for `(s_t, a_t -> s_{t+1})`.
         * Strictly depends ONLY on `(prevFeatures, prevAction, prevPrevExecRx, nextFeatures, nextPos)` —
         * guaranteed immune to future-action (`a_{t+1}`) leakage!
         */
        fun computeTransitionReward(
            prevFeatures: GenshinFrameFeatures,
            prevAction: ExecutedStepAction,
            prevPrevExecRx: Float?,
            prevDistToGoal: Float,
            prevHpRatio: Float,
            nextPos: NavPoint,
            nextDistToGoal: Float,
            nextFeatures: GenshinFrameFeatures,
            terrainGrid: TeyvatTerrainCostGrid?,
            triggeredUnstuck: Boolean = false,
            terminated: Boolean = false,
            safetyViolation: Boolean = false
        ): RewardBreakdown {
            val aRx = prevAction.execRx
            val aLy = prevAction.execLy

            // 1. Progress along path (clamped to prevent GPS-jump reward spikes)
            val progressReward = (prevDistToGoal - nextDistToGoal).coerceIn(-18f, 18f) * 0.20f

            // 2. Terrain class reward at resulting state s_{t+1}
            val terrainCls = terrainGrid?.classAtWorld(nextPos.x, nextPos.y) ?: TeyvatTerrainCostGrid.CLASS_PLAINS
            val terrainReward = when (terrainCls) {
                TeyvatTerrainCostGrid.CLASS_ROAD -> 0.25f
                TeyvatTerrainCostGrid.CLASS_SHALLOW_WATER -> -0.40f
                TeyvatTerrainCostGrid.CLASS_DEEP_WATER -> -1.20f
                else -> 0f
            }

            // 3. Survival reward/penalty based on HP transition s_t -> s_{t+1}
            val survivalReward = if (prevHpRatio > 0.05f && (prevHpRatio - nextFeatures.hpRatio) > 0.04f) {
                -5.0f
            } else 0f

            // 4. Hazard & action-appropriateness penalties strictly evaluated on a_t taken at s_t!
            var hazardPenalty = 0f
            if (prevFeatures.isSwimming && prevFeatures.staminaRatio < 0.40f) hazardPenalty -= 2.60f
            if (!prevFeatures.isSwimming && prevFeatures.v8.waterEntryRisk >= 0.45f && prevFeatures.staminaRatio < 0.55f && aLy < -0.25f) {
                hazardPenalty -= 2.80f
            }
            if (prevFeatures.v8.wallAheadImmediate >= 0.65f && !prevFeatures.isSwimming && aLy < -0.25f) {
                hazardPenalty -= 2.40f
            }
            if (prevFeatures.v8.flowBlockedWhileFwd >= 0.65f && aLy < -0.25f) {
                hazardPenalty -= 2.00f
            }
            if (prevFeatures.isClimbing && (prevFeatures.v8.staminaClimbFeasible < 0.28f || abs(prevFeatures.targetBearingNorm) > 0.25f) && aLy < -0.25f) {
                hazardPenalty -= 2.20f
            }
            if (triggeredUnstuck) hazardPenalty -= 3.0f
            // Positive shaping when a_t properly braked & turned away from an obstacle/low-stam water at s_t
            if ((prevFeatures.v8.wallAheadImmediate >= 0.65f ||
                    (prevFeatures.v8.waterEntryRisk >= 0.45f && prevFeatures.staminaRatio < 0.55f)) &&
                aLy >= -0.15f && abs(aRx) >= 0.35f
            ) {
                hazardPenalty += 0.60f
            }

            // 5. Steering smoothness & cruise-lock evaluated strictly on a_t vs a_{t-1}
            var smoothnessPenalty = 0f
            if (prevPrevExecRx != null) {
                smoothnessPenalty -= abs(aRx - prevPrevExecRx) * 0.45f
                if (aRx * prevPrevExecRx < -0.06f) smoothnessPenalty -= 0.60f
            }
            val alignedCruise = abs(prevFeatures.targetBearingNorm) * 180f <= 16f && abs(aRx) <= 0.08f && aLy <= -0.8f
            if (alignedCruise && !prevFeatures.isSwimming && !prevFeatures.isClimbing && prevFeatures.v8.wallAheadImmediate < 0.5f) {
                smoothnessPenalty += 0.35f
            }

            // 6. Revisit / looping penalty at resulting state s_{t+1}
            val loopPenalty = if (nextFeatures.v8.localRevisitDensity >= 0.50f) {
                -1.25f * nextFeatures.v8.localRevisitDensity
            } else 0f

            // 7. Verified terminal completion bonus
            val completionBonus = if (terminated && nextDistToGoal <= GuidedJevNavigator.ARRIVAL_RADIUS_UNITS * 1.2f) {
                15.0f
            } else 0f

            // 8. Safety violation penalty
            val safetyViolationPenalty = if (safetyViolation) -4.0f else 0f

            return RewardBreakdown(
                progressReward = progressReward,
                terrainReward = terrainReward,
                survivalReward = survivalReward,
                hazardPenalty = hazardPenalty,
                smoothnessPenalty = smoothnessPenalty,
                loopPenalty = loopPenalty,
                completionBonus = completionBonus,
                safetyViolationPenalty = safetyViolationPenalty
            )
        }

        /**
         * Offline dataset integrity validator for JSONL replay files.
         */
        fun validateReplayFile(file: File): ReplayValidationReport {
            if (!file.exists()) {
                return ReplayValidationReport(0, 0, 0, 0, 0, 0, emptyMap(), false)
            }
            return validateReplayLines(file.readLines())
        }

        fun validateReplayLines(lines: List<String>): ReplayValidationReport {
            val json = Json { ignoreUnknownKeys = true }
            var total = 0
            var valid = 0
            var malformed = 0
            var nonFinite = 0
            var tsErrors = 0
            var stitchErrors = 0
            val dims = mutableMapOf<Int, Int>()
            var lastSession: String? = null
            var lastTs2: Long = -1L

            for (line in lines) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                total++
                val obj = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull()
                if (obj == null) {
                    malformed++
                    continue
                }
                val s = obj["s"] as? JsonArray
                val s2 = obj["s2"] as? JsonArray
                val r = (obj["r"] as? JsonPrimitive)?.floatOrNull
                val rx = (obj["rx"] as? JsonPrimitive)?.floatOrNull
                val ly = (obj["ly"] as? JsonPrimitive)?.floatOrNull
                if (s == null || s2 == null || s.size != s2.size || s.isEmpty() || r == null || rx == null || ly == null) {
                    malformed++
                    continue
                }
                val allFinite = r.isFinite() && rx.isFinite() && ly.isFinite() &&
                    s.all { (it as? JsonPrimitive)?.floatOrNull?.isFinite() == true } &&
                    s2.all { (it as? JsonPrimitive)?.floatOrNull?.isFinite() == true }
                if (!allFinite) {
                    nonFinite++
                    continue
                }
                val ts = (obj["ts"] as? JsonPrimitive)?.longOrNull
                val ts2 = (obj["ts2"] as? JsonPrimitive)?.longOrNull
                val session = (obj["session"] as? JsonPrimitive)?.content
                if (ts != null && ts2 != null) {
                    if (ts2 <= ts) tsErrors++
                    if (session != null && session == lastSession && lastTs2 > 0L && ts < lastTs2) {
                        tsErrors++
                    }
                    lastTs2 = ts2
                    lastSession = session
                }
                val terminated = (obj["terminated"] as? JsonPrimitive)?.booleanOrNull ?: false
                val truncated = (obj["truncated"] as? JsonPrimitive)?.booleanOrNull ?: false
                if (terminated && truncated) stitchErrors++

                dims[s.size] = (dims[s.size] ?: 0) + 1
                if (terminated && truncated || ts != null && ts2 != null && ts2 <= ts) continue
                if (s.size != 64 || ts == null || ts2 == null || session.isNullOrBlank() ||
                    rx !in -1f..1f || ly !in -1f..1f) {
                    malformed++
                    continue
                }
                valid++
            }
            val ok = valid > 0 && malformed == 0 && nonFinite == 0 && tsErrors == 0 && stitchErrors == 0
            return ReplayValidationReport(total, valid, malformed, nonFinite, tsErrors, stitchErrors, dims, ok)
        }
    }
}
