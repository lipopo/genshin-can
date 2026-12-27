package com.teyvat.companion.core.shizuku

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.exp
import kotlin.math.sqrt

enum class TacticalMode(val zhLabel: String) {
    CRUISE_RUN("平地疾跑"),
    DETOUR_LEFT("左绕避障"),
    DETOUR_RIGHT("右绕避障"),
    CLIMB_WALL("攀爬矮崖"),
    CLIMB_ABORT_DROP("省体松手"),
    DEPLOY_GLIDER("开翼防摔"),
    GLIDE_CRUISE("滑翔巡航"),
    RIDE_WIND_CURRENT("乘风场升空"),
    SWIM_SAFE("安全游泳"),
    EVADE_COMBAT("遇怪脱战"),
    DIVE_UNDERWATER("水下潜游");

    companion object {
        fun fromIndex(idx: Int): TacticalMode = entries.getOrElse(idx) { CRUISE_RUN }
    }
}

/**
 * Quantitative single-pass 2.5D decision output from [JevTraversalPolicy] v2, mapped directly
 * to Genshin Impact's Native Xbox Controller layout:
 * - TacticalMode: explicit visual Climb vs Detour vs Glide vs Wind-Current decision
 * - Left Stick (lx, ly): 360° analog walk/run/climb/glide
 * - Right Stick (rx): quantitative continuous camera yaw velocity in [-1, 1] via 9-bin Soft-Argmax
 * - Buttons: RB (Sprint), A (Jump / Deploy Glider / Climb-Dash), X (Dynamic Interact),
 *   RT (Elemental Skill), B (Climb Let-Go / Attack)
 */
data class JevActionDecision(
    val mode: TacticalMode,
    val modeConfidence: Float,
    val lx: Float,
    val ly: Float,
    val rx: Float,
    val sprintProb: Float,
    val jumpOrGlideProb: Float,
    val interactProb: Float,
    val skillProb: Float,
    val dropOrAttackProb: Float,
    val climbDashProb: Float = 0f,
    val stateValue: Float = 0f,
    val inferMicros: Long = 0L
) {
    val sprintRb: Boolean get() = sprintProb >= 0.5f
    val jumpA: Boolean get() = jumpOrGlideProb >= 0.5f || climbDashProb >= 0.5f
    val interactX: Boolean get() = interactProb >= 0.5f
    val skillRt: Boolean get() = skillProb >= 0.5f
    val dropOrAttackB: Boolean get() = dropOrAttackProb >= 0.5f

    val nativeButtonsMask: Int
        get() {
            var m = 0
            if (sprintRb) m = m or UhidVirtualGamepad.BTN_RB
            if (jumpA) m = m or UhidVirtualGamepad.BTN_A
            if (interactX) m = m or UhidVirtualGamepad.BTN_X
            if (dropOrAttackB) m = m or UhidVirtualGamepad.BTN_B
            return m
        }

    val nativeRtTrigger: Float
        get() = if (skillRt) 1f else 0f

    fun summary(): String {
        val btns = buildList {
            if (sprintRb) add("RB疾跑")
            if (jumpA) add(if (mode == TacticalMode.DEPLOY_GLIDER || mode == TacticalMode.RIDE_WIND_CURRENT) "A开翼" else "A跳")
            if (interactX) add("X交互")
            if (skillRt) add("RT战技")
            if (dropOrAttackB) add(if (mode == TacticalMode.CLIMB_ABORT_DROP) "B松手" else "B攻")
        }.joinToString("+").ifBlank { "无" }
        return String.format(
            java.util.Locale.US,
            "[%s] rx=%+.2f ly=%+.2f [%s] (%dµs)",
            mode.zhLabel, rx, ly, btns, inferMicros
        )
    }
}

/**
 * Pure-Kotlin Jev v2 single-pass System-1 2.5D quantitative decision network trained on Colab Tesla T4 GPU.
 *
 * Executes Residual SiLU FFN + LayerNorm + Tactical Mode Classification + HL-Gauss Soft-Argmax
 * continuous stick heads + 6 concurrent multi-label button heads in < 0.6ms on-device.
 */
class JevTraversalPolicy private constructor(
    val version: String,
    val inDim: Int,
    val dim: Int,
    private val rxAnchors: FloatArray,
    private val lyAnchors: FloatArray,
    private val lxAnchors: FloatArray,
    private val inProj: LinearLayer,
    private val inNorm: LayerNormLayer,
    private val block1Fc1: LinearLayer,
    private val block1Fc2: LinearLayer,
    private val block1Norm: LayerNormLayer,
    private val block2Fc1: LinearLayer,
    private val block2Fc2: LinearLayer,
    private val block2Norm: LayerNormLayer,
    private val headMode: LinearLayer?,
    private val headRx: LinearLayer,
    private val headLy: LinearLayer,
    private val headLx: LinearLayer,
    private val headBtn: LinearLayer,
    private val headValue: LinearLayer? = null
) {

    private class LinearLayer(val outDim: Int, val inDim: Int, val weights: FloatArray, val bias: FloatArray) {
        fun forward(x: FloatArray): FloatArray {
            val out = FloatArray(outDim)
            for (o in 0 until outDim) {
                var sum = bias[o]
                val rowOff = o * inDim
                for (i in 0 until inDim) {
                    sum += weights[rowOff + i] * x[i]
                }
                out[o] = sum
            }
            return out
        }
    }

    private class LayerNormLayer(val gamma: FloatArray, val beta: FloatArray) {
        fun forward(x: FloatArray): FloatArray {
            val n = x.size
            var mean = 0f
            for (i in 0 until n) mean += x[i]
            mean /= n
            var variance = 0f
            for (i in 0 until n) {
                val d = x[i] - mean
                variance += d * d
            }
            variance /= n
            val invStd = 1f / sqrt(variance + 1e-5f)
            val out = FloatArray(n)
            for (i in 0 until n) {
                out[i] = ((x[i] - mean) * invStd) * gamma[i] + beta[i]
            }
            return out
        }
    }

    fun decide(features: GenshinFrameFeatures): JevActionDecision = decide(features.toFloatArray())

    fun decide(rawX: FloatArray): JevActionDecision {
        val t0 = System.nanoTime()
        require(rawX.size == inDim || (inDim == 64 && rawX.size in setOf(32, 44))) {
            "Unexpected feature dimension ${rawX.size} for policy input $inDim"
        }
        val x = if (rawX.size == inDim) rawX else FloatArray(inDim) { i -> if (i < rawX.size) rawX[i] else 0f }

        // Open-world safety gate (index 20 in 24D/28D schema, index 16 in 18D v1 schema)
        val openWorldIdx = if (inDim >= 24) 20 else 16
        if (x[openWorldIdx] < 0.5f || x.any { !it.isFinite() }) {
            return JevActionDecision(
                mode = TacticalMode.CRUISE_RUN,
                modeConfidence = 0f,
                lx = 0f, ly = 0f, rx = 0f,
                sprintProb = 0f, jumpOrGlideProb = 0f, interactProb = 0f,
                skillProb = 0f, dropOrAttackProb = 0f, climbDashProb = 0f,
                inferMicros = (System.nanoTime() - t0) / 1000L
            )
        }

        var h = silu(inNorm.forward(inProj.forward(x)))
        h = resBlock(h, block1Fc1, block1Fc2, block1Norm)
        h = resBlock(h, block2Fc1, block2Fc2, block2Norm)

        val (mode, modeConf) = if (headMode != null) {
            softmaxArgmax(headMode.forward(h))
        } else {
            TacticalMode.CRUISE_RUN to 1f
        }

        val rx = softArgmaxExpected(headRx.forward(h), rxAnchors).coerceIn(-1f, 1f)
        val ly = softArgmaxExpected(headLy.forward(h), lyAnchors).coerceIn(-1f, 1f)
        val lx = softArgmaxExpected(headLx.forward(h), lxAnchors).coerceIn(-1f, 1f)
        val btnLogits = headBtn.forward(h)
        val vEst = headValue?.forward(h)?.firstOrNull() ?: 0f

        val dtUs = (System.nanoTime() - t0) / 1000L
        return JevActionDecision(
            mode = mode,
            modeConfidence = modeConf,
            lx = lx,
            ly = ly,
            rx = rx,
            sprintProb = sigmoid(btnLogits[0]),
            jumpOrGlideProb = sigmoid(btnLogits[1]),
            interactProb = sigmoid(btnLogits[2]),
            skillProb = sigmoid(btnLogits[3]),
            dropOrAttackProb = sigmoid(btnLogits[4]),
            climbDashProb = if (btnLogits.size > 5) sigmoid(btnLogits[5]) else 0f,
            stateValue = vEst,
            inferMicros = dtUs
        )
    }

    private fun resBlock(x: FloatArray, fc1: LinearLayer, fc2: LinearLayer, norm: LayerNormLayer): FloatArray {
        val mid = silu(fc1.forward(x))
        val delta = fc2.forward(mid)
        val sum = FloatArray(x.size) { x[it] + delta[it] }
        return norm.forward(sum)
    }

    private fun silu(v: FloatArray): FloatArray = FloatArray(v.size) { i ->
        val x = v[i]
        x / (1f + exp(-x.coerceIn(-20f, 20f)))
    }

    private fun sigmoid(x: Float): Float = 1f / (1f + exp(-x.coerceIn(-20f, 20f)))

    private fun softmaxArgmax(logits: FloatArray): Pair<TacticalMode, Float> {
        var maxVal = Float.NEGATIVE_INFINITY
        var bestIdx = 0
        for (i in logits.indices) {
            if (logits[i] > maxVal) {
                maxVal = logits[i]
                bestIdx = i
            }
        }
        var sumExp = 0f
        for (v in logits) sumExp += exp((v - maxVal).coerceIn(-30f, 0f))
        val conf = if (sumExp > 0f) 1f / sumExp else 0f
        return TacticalMode.fromIndex(bestIdx) to conf
    }

    private fun softArgmaxExpected(logits: FloatArray, anchors: FloatArray): Float {
        var maxVal = Float.NEGATIVE_INFINITY
        for (v in logits) if (v > maxVal) maxVal = v
        var sumExp = 0f
        val probs = FloatArray(logits.size)
        for (i in logits.indices) {
            val e = exp((logits[i] - maxVal).coerceIn(-30f, 0f))
            probs[i] = e
            sumExp += e
        }
        var expected = 0f
        val inv = if (sumExp > 0f) 1f / sumExp else 0f
        for (i in probs.indices) expected += (probs[i] * inv) * anchors[i]
        return expected
    }

    companion object {
        const val ASSET_PATH = "models/jev_traversal_policy.json"

        fun fromJson(rawJson: String): JevTraversalPolicy {
            val root = Json.parseToJsonElement(rawJson).jsonObject
            val version = root["version"]?.jsonPrimitive?.content ?: "jev-v2"
            val inDim = root["inDim"]!!.jsonPrimitive.int
            val dim = root["dim"]!!.jsonPrimitive.int
            val rxAnchors = parseFloatArray(root["rxAnchors"]!!.jsonArray)
            val lyAnchors = parseFloatArray(root["lyAnchors"]!!.jsonArray)
            val lxAnchors = parseFloatArray(root["lxAnchors"]!!.jsonArray)
            val w = (root["weights"] ?: root["layers"])!!.jsonObject
            fun pick(snake: String, camel: String) = (w[snake] ?: w[camel])!!.jsonObject
            fun pickOpt(snake: String, camel: String) = (w[snake] ?: w[camel])?.jsonObject

            return JevTraversalPolicy(
                version = version,
                inDim = inDim,
                dim = dim,
                rxAnchors = rxAnchors,
                lyAnchors = lyAnchors,
                lxAnchors = lxAnchors,
                inProj = parseLinear(pick("in_proj", "inProj")),
                inNorm = parseNorm(pick("in_norm", "inNorm")),
                block1Fc1 = parseLinear(pick("block1_fc1", "block1Fc1")),
                block1Fc2 = parseLinear(pick("block1_fc2", "block1Fc2")),
                block1Norm = parseNorm(pick("block1_norm", "block1Norm")),
                block2Fc1 = parseLinear(pick("block2_fc1", "block2Fc1")),
                block2Fc2 = parseLinear(pick("block2_fc2", "block2Fc2")),
                block2Norm = parseNorm(pick("block2_norm", "block2Norm")),
                headMode = pickOpt("head_mode", "headMode")?.let { parseLinear(it) },
                headRx = parseLinear(pick("head_rx", "headRx")),
                headLy = parseLinear(pick("head_ly", "headLy")),
                headLx = parseLinear(pick("head_lx", "headLx")),
                headBtn = parseLinear(pick("head_btn", "headBtn")),
                headValue = pickOpt("head_value", "headValue")?.let { parseLinear(it) }
            )
        }

        private fun parseFloatArray(arr: kotlinx.serialization.json.JsonArray): FloatArray =
            FloatArray(arr.size) { arr[it].jsonPrimitive.float }

        private fun parseLinear(obj: kotlinx.serialization.json.JsonObject): LinearLayer {
            val wArr = obj["w"]!!.jsonArray
            val bias = parseFloatArray(obj["b"]!!.jsonArray)
            return if (wArr.isNotEmpty() && wArr[0] is kotlinx.serialization.json.JsonArray) {
                val outDim = wArr.size
                val inDim = wArr[0].jsonArray.size
                val flat = FloatArray(outDim * inDim)
                for (r in 0 until outDim) {
                    val row = wArr[r].jsonArray
                    val off = r * inDim
                    for (c in 0 until inDim) flat[off + c] = row[c].jsonPrimitive.float
                }
                LinearLayer(outDim, inDim, flat, bias)
            } else {
                val outDim = obj["outDim"]?.jsonPrimitive?.int ?: bias.size
                val inDim = obj["inDim"]?.jsonPrimitive?.int ?: (wArr.size / outDim.coerceAtLeast(1))
                LinearLayer(outDim, inDim, parseFloatArray(wArr), bias)
            }
        }

        private fun parseNorm(obj: kotlinx.serialization.json.JsonObject): LayerNormLayer =
            LayerNormLayer(
                gamma = parseFloatArray((obj["g"] ?: obj["gamma"])!!.jsonArray),
                beta = parseFloatArray((obj["b"] ?: obj["beta"])!!.jsonArray)
            )
    }
}
