package com.teyvat.companion.core.shizuku

import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.util.Locale

/**
 * Phase C — Unified 4-Tuple Continual RL Experience Logger (`jev_unified_experience.jsonl`).
 *
 * Strictly enforces standard MDP transition temporal alignment `(s_t, a_t, r_t, s_{t+1}, terminated, truncated)`:
 * - Reward `r_t` is NEVER computed using future action `a_{t+1}`.
 * - Records `kin_mem16` (spatial memory + kinematics), `visual_valid`, raw vs executed actions,
 *   self-supervised intrinsic rewards, and verified task evidence (`verified_outcome`).
 * - Feeds directly into `ml/self_supervised_rl.py` and `ml/train_jev_unified_moe.py --rl-algo iql|awr`.
 */
class JevUnifiedExperienceLogger(private val file: File) {
    data class PendingTransition(
        val domain: String,
        val sessionId: String,
        val tsMs: Long,
        val obs: FloatArray,
        val kinMem16: FloatArray,
        val visualValid: Boolean,
        val actionExec: FloatArray,
        val actionRaw: FloatArray,
        val overridden: Boolean,
        val topExperts: IntArray,
        val distToGoalBefore: Float,
        val hpBefore: Float,
        val staminaBefore: Float,
        val climbingBefore: Boolean,
        val swimmingBefore: Boolean
    )

    private var writer: BufferedWriter? = null
    private var pending: PendingTransition? = null
    private var writtenCount = 0

    @Synchronized
    fun open() {
        if (writer != null) return
        runCatching {
            file.parentFile?.mkdirs()
            writer = BufferedWriter(FileWriter(file, true))
        }
    }

    @Synchronized
    fun discardPending() {
        pending = null
    }

    /**
     * Completes the previous pending transition `(s_t, a_t)` using newly observed state `s_{t+1}`
     * and opens a new pending transition for `t+1`.
     */
    @Synchronized
    fun recordStep(
        domain: String,
        sessionId: String,
        tsMs: Long,
        obs: FloatArray,
        kinMem16: FloatArray,
        visualValid: Boolean,
        actionExec: FloatArray,
        actionRaw: FloatArray,
        overridden: Boolean,
        topExperts: IntArray,
        distToGoal: Float,
        hpRatio: Float,
        staminaRatio: Float,
        isClimbing: Boolean,
        isSwimming: Boolean,
        revisitDensity: Float = 0f,
        verifiedOutcome: String = "NONE"
    ): Float {
        var computedReward = 0f
        pending?.let { prev ->
            if (prev.domain == domain && prev.sessionId == sessionId && tsMs > prev.tsMs && tsMs - prev.tsMs <= 10_000L) {
                computedReward = computeIntrinsicReward(
                    prev = prev,
                    nextDist = distToGoal,
                    nextHp = hpRatio,
                    nextStamina = staminaRatio,
                    nextClimbing = isClimbing,
                    nextSwimming = isSwimming,
                    revisitDensity = revisitDensity,
                    verifiedOutcome = verifiedOutcome
                )
                writeLine(
                    prev = prev,
                    nextTsMs = tsMs,
                    nextObs = obs,
                    reward = computedReward,
                    terminated = verifiedOutcome == "VERIFIED_COMPLETE",
                    truncated = false,
                    verifiedOutcome = verifiedOutcome
                )
            }
        }
        pending = PendingTransition(
            domain = domain,
            sessionId = sessionId,
            tsMs = tsMs,
            obs = obs.copyOf(),
            kinMem16 = kinMem16.copyOf(),
            visualValid = visualValid,
            actionExec = actionExec.copyOf(),
            actionRaw = actionRaw.copyOf(),
            overridden = overridden,
            topExperts = topExperts.copyOf(),
            distToGoalBefore = distToGoal,
            hpBefore = hpRatio,
            staminaBefore = staminaRatio,
            climbingBefore = isClimbing,
            swimmingBefore = isSwimming
        )
        return computedReward
    }

    @Synchronized
    fun finishEpisode(
        nextTsMs: Long,
        nextObs: FloatArray,
        distToGoal: Float,
        hpRatio: Float,
        staminaRatio: Float,
        isClimbing: Boolean,
        isSwimming: Boolean,
        terminated: Boolean,
        truncated: Boolean,
        verifiedOutcome: String
    ) {
        val prev = pending ?: return
        pending = null
        val r = computeIntrinsicReward(
            prev = prev,
            nextDist = distToGoal,
            nextHp = hpRatio,
            nextStamina = staminaRatio,
            nextClimbing = isClimbing,
            nextSwimming = isSwimming,
            revisitDensity = 0f,
            verifiedOutcome = verifiedOutcome
        )
        writeLine(prev, nextTsMs, nextObs, r, terminated, truncated, verifiedOutcome)
    }

    @Synchronized
    fun count(): Int = writtenCount

    @Synchronized
    fun close() {
        pending = null
        runCatching {
            writer?.flush()
            writer?.close()
        }
        writer = null
    }

    private fun writeLine(
        prev: PendingTransition,
        nextTsMs: Long,
        nextObs: FloatArray,
        reward: Float,
        terminated: Boolean,
        truncated: Boolean,
        verifiedOutcome: String
    ) {
        val w = writer ?: return
        runCatching {
            val sb = StringBuilder(1024)
            sb.append("{\"schema\":\"jev_unified_exp_v1\"")
            sb.append(",\"domain\":\"").append(prev.domain).append("\"")
            sb.append(",\"session\":\"").append(prev.sessionId).append("\"")
            sb.append(",\"ts\":").append(prev.tsMs)
            sb.append(",\"ts2\":").append(nextTsMs)
            sb.append(",\"vis_valid\":").append(if (prev.visualValid) 1 else 0)
            sb.append(",\"overridden\":").append(prev.overridden)
            sb.append(",\"experts\":").append(intArrayJson(prev.topExperts))
            sb.append(",\"s\":").append(floatArrayJson(prev.obs))
            sb.append(",\"kin_mem16\":").append(floatArrayJson(prev.kinMem16))
            sb.append(",\"a_exec\":").append(floatArrayJson(prev.actionExec))
            sb.append(",\"a_raw\":").append(floatArrayJson(prev.actionRaw))
            sb.append(",\"r\":").append(String.format(Locale.US, "%.4f", reward))
            sb.append(",\"s2\":").append(floatArrayJson(nextObs))
            sb.append(",\"terminated\":").append(terminated)
            sb.append(",\"truncated\":").append(truncated)
            sb.append(",\"outcome\":\"").append(verifiedOutcome).append("\"}\n")
            w.write(sb.toString())
            w.flush()
            writtenCount++
        }
    }

    companion object {
        /**
         * Pure self-supervised intrinsic reward from observable game physics & verified evidence
         * (strictly independent of future actions `a_{t+1}`!).
         */
        fun computeIntrinsicReward(
            prev: PendingTransition,
            nextDist: Float,
            nextHp: Float,
            nextStamina: Float,
            nextClimbing: Boolean,
            nextSwimming: Boolean,
            revisitDensity: Float,
            verifiedOutcome: String
        ): Float {
            var r = 0f
            // 1. Goal progress reward (clamped so GPS noise spikes cannot explode advantage)
            val progress = (prev.distToGoalBefore - nextDist).coerceIn(-12f, 12f)
            r += progress * 0.20f

            // 2. Survival & stamina safety shaping
            val hpDrop = (prev.hpBefore - nextHp).coerceAtLeast(0f)
            if (hpDrop > 0.03f) r -= hpDrop * 4.0f
            if (!prev.swimmingBefore && nextSwimming && nextStamina < 0.45f) r -= 1.2f
            if (nextClimbing && nextStamina < 0.20f) r -= 0.8f

            // 3. Anti-loop / anti-stall shaping
            if (revisitDensity >= 0.70f) r -= 0.5f * revisitDensity

            // 4. Verified task evidence bonus
            when (verifiedOutcome) {
                "VERIFIED_COMPLETE", "VERIFIED_PICKUP", "VERIFIED_DEFEAT" -> r += 3.0f
                "VERIFIED_ESCAPE" -> r += 1.0f
                "STALL_BLOCKED" -> r -= 1.5f
            }
            return r.coerceIn(-6.0f, 6.0f)
        }

        private fun floatArrayJson(arr: FloatArray): String {
            val sb = StringBuilder(arr.size * 7)
            sb.append('[')
            for (i in arr.indices) {
                if (i > 0) sb.append(',')
                sb.append(String.format(Locale.US, "%.4f", arr[i]))
            }
            sb.append(']')
            return sb.toString()
        }

        private fun intArrayJson(arr: IntArray): String {
            val sb = StringBuilder(arr.size * 3 + 2)
            sb.append('[')
            for (i in arr.indices) {
                if (i > 0) sb.append(',')
                sb.append(arr[i])
            }
            sb.append(']')
            return sb.toString()
        }
    }
}
