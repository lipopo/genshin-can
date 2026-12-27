package com.teyvat.companion.core.shizuku

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.exp
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Pure-Kotlin Android runtime for **Jev V9 Temporal Candidate Policies**
 * (`ml/train_jev_v9_temporal.py`: `GRU`, `Causal TCN`, and `MLP` encoders).
 *
 * Exact architectural mirror of `JevV9TemporalNet`:
 * - Input sequence: `[seqLen, stateDim + actDim]` (`64 + 8 = 72D`, left zero-padded)
 *   where `actDim = 8` encodes previous executed `[rx, ly, lx, RB, A, X, B, RT]`.
 * - Input projection: `Linear(72 -> H) -> LayerNorm(H) -> SiLU`
 * - Temporal encoder:
 *   - `gru`: single-layer PyTorch-order (`r, z, n`) GRU cell over the sequence
 *   - `tcn`: 2-layer causal left-padded Conv1D (`k=3, d=1` then `k=3, d=2`) + SiLU
 *   - `mlp`: identity on last timestep
 * - Residual head: `LayerNorm(z + fc2(SiLU(fc1(z))))`
 * - Conditional control head: `mode = softmax(head_mode(z))`,
 *   `ctrl = ctrl_fc2(SiLU(ctrl_fc1(concat(z, mode_probs))))` -> `tanh(rx, ly, lx)` + `sigmoid(RB, A, X, B, RT)`
 * - Value head: `V(s) = head_value(z)[0]`
 *
 * Production V8 weights remain default until a V9 candidate passes parity + A/B gates.
 */
class JevTemporalPolicy private constructor(
    val version: String,
    val encoder: String, // "gru", "tcn", "mlp"
    val seqLen: Int,
    val stateDim: Int,
    val actDim: Int,
    val visualGoalDim: Int,
    val hiddenDim: Int,
    private val inProj: Linear,
    private val inNorm: LayerNorm,
    private val visualProj: Linear?,
    private val gruWeights: GruWeights?,
    private val tcnConv1: Conv1d?,
    private val tcnConv2: Conv1d?,
    private val resFc1: Linear,
    private val resFc2: Linear,
    private val resNorm: LayerNorm,
    private val headMode: Linear,
    private val ctrlFc1: Linear,
    private val ctrlFc2: Linear,
    private val headValue: Linear
) {
    private val history = ArrayDeque<FloatArray>()
    private var prevExecutedAction = FloatArray(actDim)

    private class Linear(val outDim: Int, val inDim: Int, val w: FloatArray, val b: FloatArray) {
        fun forward(x: FloatArray): FloatArray {
            val out = FloatArray(outDim)
            for (o in 0 until outDim) {
                var sum = b[o]
                val off = o * inDim
                for (i in 0 until inDim) sum += w[off + i] * x[i]
                out[o] = sum
            }
            return out
        }
    }

    private class LayerNorm(val g: FloatArray, val b: FloatArray) {
        fun forward(x: FloatArray): FloatArray {
            val n = x.size
            var mean = 0f
            for (i in 0 until n) mean += x[i]
            mean /= n
            var varSum = 0f
            for (i in 0 until n) {
                val d = x[i] - mean
                varSum += d * d
            }
            val invStd = 1f / sqrt(varSum / n + 1e-5f)
            return FloatArray(n) { i -> ((x[i] - mean) * invStd) * g[i] + b[i] }
        }
    }

    private class GruWeights(
        val h: Int,
        val wIh: FloatArray, // [3*h, h]
        val wHh: FloatArray, // [3*h, h]
        val bIh: FloatArray, // [3*h]
        val bHh: FloatArray  // [3*h]
    ) {
        fun forwardSeq(seq: Array<FloatArray>): FloatArray {
            var state = FloatArray(h)
            val gx = FloatArray(3 * h)
            val gh = FloatArray(3 * h)
            for (x in seq) {
                for (o in 0 until 3 * h) {
                    var sx = bIh[o]
                    var sh = bHh[o]
                    val off = o * h
                    for (i in 0 until h) {
                        sx += wIh[off + i] * x[i]
                        sh += wHh[off + i] * state[i]
                    }
                    gx[o] = sx
                    gh[o] = sh
                }
                val next = FloatArray(h)
                for (i in 0 until h) {
                    val r = sigmoid(gx[i] + gh[i])
                    val z = sigmoid(gx[h + i] + gh[h + i])
                    val n = tanh((gx[2 * h + i] + r * gh[2 * h + i]).toDouble()).toFloat()
                    next[i] = (1f - z) * n + z * state[i]
                }
                state = next
            }
            return state
        }
    }

    private class Conv1d(
        val outC: Int,
        val inC: Int,
        val kernel: Int,
        val dilation: Int,
        val w: FloatArray, // [outC, inC, kernel]
        val b: FloatArray
    ) {
        fun forwardCausal(seq: Array<FloatArray>): Array<FloatArray> {
            val tLen = seq.size
            val out = Array(tLen) { FloatArray(outC) }
            val padLeft = (kernel - 1) * dilation
            for (t in 0 until tLen) {
                for (oc in 0 until outC) {
                    var sum = b[oc]
                    val ocOff = oc * inC * kernel
                    for (ic in 0 until inC) {
                        val icOff = ocOff + ic * kernel
                        for (k in 0 until kernel) {
                            val srcT = t - padLeft + k * dilation
                            if (srcT in 0 until tLen) {
                                sum += w[icOff + k] * seq[srcT][ic]
                            }
                        }
                    }
                    out[t][oc] = siluScalar(sum)
                }
            }
            return out
        }
    }

    fun resetHistory() {
        history.clear()
        prevExecutedAction = FloatArray(actDim)
    }

    /** Records the actual executed action from step `t` to feed into step `t+1`. */
    fun recordExecutedAction(rx: Float, ly: Float, lx: Float, buttonsMask: Int, rt: Float) {
        if (actDim < 8) return
        prevExecutedAction = floatArrayOf(
            rx.coerceIn(-1f, 1f),
            ly.coerceIn(-1f, 1f),
            lx.coerceIn(-1f, 1f),
            if ((buttonsMask and UhidVirtualGamepad.BTN_RB) != 0) 1f else 0f,
            if ((buttonsMask and UhidVirtualGamepad.BTN_A) != 0) 1f else 0f,
            if ((buttonsMask and UhidVirtualGamepad.BTN_X) != 0) 1f else 0f,
            if ((buttonsMask and UhidVirtualGamepad.BTN_B) != 0) 1f else 0f,
            if (rt >= 0.5f) 1f else 0f
        )
    }

    /** Stateful streaming inference using the internal `seqLen` history ring buffer. */
    fun decideNext(state64: FloatArray): JevActionDecision {
        val frame = FloatArray(stateDim + actDim)
        for (i in 0 until minOf(stateDim, state64.size)) frame[i] = state64[i]
        for (i in 0 until minOf(actDim, prevExecutedAction.size)) frame[stateDim + i] = prevExecutedAction[i]
        history.addLast(frame)
        while (history.size > seqLen) history.removeFirst()

        val window = Array(seqLen) { FloatArray(stateDim + actDim) }
        val offset = seqLen - history.size
        history.forEachIndexed { idx, f -> window[offset + idx] = f }
        return decideWindow(window)
    }

    val hasVisualGoalBranch: Boolean get() = visualProj != null && visualGoalDim == 10

    /** Stateless exact window inference (`[seqLen, 72]`, left zero-padded) for parity tests & replay. */
    fun decideWindow(window: Array<FloatArray>): JevActionDecision =
        decideWindowWithVisualGoal(window, visualGoals = null, visualEnabled = false)

    /**
     * Stateless exact window inference with optional aligned 10D visual-goal residual branch:
     * `x_t = base_t + enabled_t * W_visual(goal_features_10_t)` where `enabled_t = goal[8]` (`waypointValid`).
     * When `visualEnabled == false` or `visualProj == null`, output is bit-for-bit identical to V9 baseline.
     */
    fun decideWindowWithVisualGoal(
        window: Array<FloatArray>,
        visualGoals: Array<FloatArray>?,
        visualEnabled: Boolean = true
    ): JevActionDecision {
        val t0 = System.nanoTime()
        if (window.isEmpty() || window.any { row -> row.size != stateDim + actDim || row.any { !it.isFinite() } }) {
            return neutralDecision(t0)
        }
        val lastRow = window.last()
        val openWorldIdx = if (stateDim >= 24) 20 else 16
        if (lastRow[openWorldIdx] < 0.5f) {
            return neutralDecision(t0)
        }

        // 1. Input projection: Linear -> LayerNorm -> SiLU (+ optional zero-init gated visual residual)
        val projSeq = Array(window.size) { t ->
            val base = siluVec(inNorm.forward(inProj.forward(window[t])))
            val vp = visualProj
            if (visualEnabled && vp != null && visualGoals != null && t < visualGoals.size &&
                visualGoals[t].size == visualGoalDim && visualGoals[t].all { it.isFinite() }
            ) {
                val gate = visualGoals[t][8].coerceIn(0f, 1f)
                if (gate > 0f) {
                    val delta = vp.forward(visualGoals[t])
                    FloatArray(hiddenDim) { i -> base[i] + gate * delta[i] }
                } else base
            } else base
        }

        // 2. Temporal encoder
        val encLast = when (encoder) {
            "gru" -> gruWeights!!.forwardSeq(projSeq)
            "tcn" -> {
                val c1 = tcnConv1!!.forwardCausal(projSeq)
                val c2 = tcnConv2!!.forwardCausal(c1)
                c2.last()
            }
            else -> projSeq.last()
        }

        // 3. Residual block: LayerNorm(z + fc2(SiLU(fc1(z))))
        val r = resFc2.forward(siluVec(resFc1.forward(encLast)))
        val sumRes = FloatArray(hiddenDim) { i -> encLast[i] + r[i] }
        val z = resNorm.forward(sumRes)

        // 4. Mode distribution + conditional control head
        val modeProbs = softmax(headMode.forward(z))
        var bestIdx = 0
        var bestProb = modeProbs[0]
        for (i in 1 until modeProbs.size) {
            if (modeProbs[i] > bestProb) {
                bestProb = modeProbs[i]
                bestIdx = i
            }
        }
        val mode = TacticalMode.fromIndex(bestIdx)

        val ctrlIn = FloatArray(hiddenDim + modeProbs.size)
        z.copyInto(ctrlIn, 0)
        modeProbs.copyInto(ctrlIn, hiddenDim)
        val ctrlRaw = ctrlFc2.forward(siluVec(ctrlFc1.forward(ctrlIn)))

        val rx = tanh(ctrlRaw[0].toDouble()).toFloat()
        val ly = tanh(ctrlRaw[1].toDouble()).toFloat()
        val lx = tanh(ctrlRaw[2].toDouble()).toFloat()
        val rbProb = sigmoid(ctrlRaw[3])
        val aProb = sigmoid(ctrlRaw[4])
        val xProb = sigmoid(ctrlRaw[5])
        val bProb = sigmoid(ctrlRaw[6])
        val rtProb = sigmoid(ctrlRaw[7])
        val value = headValue.forward(z)[0]

        return JevActionDecision(
            mode = mode,
            modeConfidence = bestProb,
            lx = lx,
            ly = ly,
            rx = rx,
            sprintProb = rbProb,
            jumpOrGlideProb = aProb,
            interactProb = xProb,
            skillProb = rtProb,
            dropOrAttackProb = bProb,
            climbDashProb = 0f,
            stateValue = value,
            inferMicros = (System.nanoTime() - t0) / 1_000L
        )
    }

    private fun neutralDecision(t0: Long) = JevActionDecision(
        mode = TacticalMode.CRUISE_RUN,
        modeConfidence = 1f,
        lx = 0f, ly = 0f, rx = 0f,
        sprintProb = 0f, jumpOrGlideProb = 0f, interactProb = 0f,
        skillProb = 0f, dropOrAttackProb = 0f, climbDashProb = 0f,
        stateValue = 0f,
        inferMicros = (System.nanoTime() - t0) / 1_000L
    )

    companion object {
        private fun siluScalar(v: Float): Float = v / (1f + exp(-v.coerceIn(-40f, 40f)))
        private fun siluVec(x: FloatArray): FloatArray = FloatArray(x.size) { siluScalar(x[it]) }
        private fun sigmoid(v: Float): Float = 1f / (1f + exp(-v.coerceIn(-40f, 40f)))

        private fun softmax(logits: FloatArray): FloatArray {
            var maxV = logits[0]
            for (i in 1 until logits.size) if (logits[i] > maxV) maxV = logits[i]
            val exps = FloatArray(logits.size)
            var sum = 0f
            for (i in logits.indices) {
                val e = exp((logits[i] - maxV).coerceIn(-40f, 0f))
                exps[i] = e
                sum += e
            }
            val inv = if (sum > 0f) 1f / sum else 1f
            for (i in exps.indices) exps[i] *= inv
            return exps
        }

        private fun parseFlatFloats(arr: JsonArray): FloatArray {
            val out = mutableListOf<Float>()
            fun flatten(a: JsonArray) {
                for (el in a) {
                    if (el is JsonArray) flatten(el) else out.add(el.jsonPrimitive.float)
                }
            }
            flatten(arr)
            return out.toFloatArray()
        }

        private fun parseLinear(obj: JsonObject): Linear {
            val b = parseFlatFloats(obj["b"]!!.jsonArray)
            val w = parseFlatFloats(obj["w"]!!.jsonArray)
            val outDim = b.size
            val inDim = w.size / outDim.coerceAtLeast(1)
            return Linear(outDim, inDim, w, b)
        }

        private fun parseLayerNorm(obj: JsonObject): LayerNorm = LayerNorm(
            g = parseFlatFloats((obj["g"] ?: obj["w"])!!.jsonArray),
            b = parseFlatFloats(obj["b"]!!.jsonArray)
        )

        private fun parseConv1d(obj: JsonObject, dilation: Int): Conv1d {
            val b = parseFlatFloats(obj["b"]!!.jsonArray)
            val w = parseFlatFloats(obj["w"]!!.jsonArray)
            val kernel = obj["kernel"]?.jsonPrimitive?.int ?: 3
            val outC = b.size
            val inC = w.size / (outC * kernel).coerceAtLeast(1)
            return Conv1d(outC, inC, kernel, dilation, w, b)
        }

        fun fromJson(rawJson: String): JevTemporalPolicy {
            val root = Json.parseToJsonElement(rawJson).jsonObject
            val version = root["version"]?.jsonPrimitive?.content ?: "jev-v9"
            val encoder = root["encoder"]!!.jsonPrimitive.content
            val seqLen = root["seq_len"]!!.jsonPrimitive.int
            val stateDim = root["state_dim"]?.jsonPrimitive?.int ?: 64
            val actDim = root["act_dim"]?.jsonPrimitive?.int ?: 8
            val visualGoalDim = root["visual_goal_dim"]?.jsonPrimitive?.int ?: 0
            val hiddenDim = root["hidden_dim"]!!.jsonPrimitive.int
            val w = root["weights"]!!.jsonObject
            val visualProj = w["visual_proj"]?.let { parseLinear(it.jsonObject) }

            val gru = if (encoder == "gru") {
                val g = w["gru"]!!.jsonObject
                GruWeights(
                    h = hiddenDim,
                    wIh = parseFlatFloats(g["w_ih"]!!.jsonArray),
                    wHh = parseFlatFloats(g["w_hh"]!!.jsonArray),
                    bIh = parseFlatFloats(g["b_ih"]!!.jsonArray),
                    bHh = parseFlatFloats(g["b_hh"]!!.jsonArray)
                )
            } else null

            val tcn1 = if (encoder == "tcn") parseConv1d(w["tcn_conv1"]!!.jsonObject, dilation = 1) else null
            val tcn2 = if (encoder == "tcn") parseConv1d(w["tcn_conv2"]!!.jsonObject, dilation = 2) else null

            return JevTemporalPolicy(
                version = version,
                encoder = encoder,
                seqLen = seqLen,
                stateDim = stateDim,
                actDim = actDim,
                visualGoalDim = visualGoalDim,
                hiddenDim = hiddenDim,
                inProj = parseLinear(w["in_proj"]!!.jsonObject),
                inNorm = parseLayerNorm(w["in_norm"]!!.jsonObject),
                visualProj = visualProj,
                gruWeights = gru,
                tcnConv1 = tcn1,
                tcnConv2 = tcn2,
                resFc1 = parseLinear(w["res_fc1"]!!.jsonObject),
                resFc2 = parseLinear(w["res_fc2"]!!.jsonObject),
                resNorm = parseLayerNorm(w["res_norm"]!!.jsonObject),
                headMode = parseLinear(w["head_mode"]!!.jsonObject),
                ctrlFc1 = parseLinear(w["ctrl_fc1"]!!.jsonObject),
                ctrlFc2 = parseLinear(w["ctrl_fc2"]!!.jsonObject),
                headValue = parseLinear(w["head_value"]!!.jsonObject)
            )
        }
    }
}
