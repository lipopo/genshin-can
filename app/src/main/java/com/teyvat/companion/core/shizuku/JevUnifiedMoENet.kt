package com.teyvat.companion.core.shizuku

import android.content.Context
import android.graphics.Bitmap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Execution gate for the unified sparse MoE candidate (`JevUnifiedMoENet`).
 * Default is [OFF] so stable production models (`V8/V4/RULES`) remain completely untouched.
 * [SHADOW] runs sparse Top-2 MoE telemetry alongside the active controller without touching gamepad inputs.
 */
enum class UnifiedMoEMode {
    OFF,
    SHADOW,
    ACTIVE_ASSIST;

    companion object {
        fun fromString(raw: String?): UnifiedMoEMode = when (raw?.trim()?.uppercase()) {
            "SHADOW", "MOE_SHADOW" -> SHADOW
            "ACTIVE_ASSIST", "ASSIST", "MOE_ASSIST" -> ACTIVE_ASSIST
            else -> OFF
        }
    }
}

/**
 * Pure-Kotlin Unified Sparse Mixture-of-Experts Embodied Game Model (`JevUnifiedMoENet`, `jev_unified_moe_v1`).
 *
 * Unifies all three embodied game domains into ONE single checkpoint:
 * - `TASK_NAV (0)`: 64D overland state + 8D prev action -> 11 tactical modes, 3 axes `(rx, ly, lx)`, 5 buttons, value
 * - `TASK_COMBAT (1)`: 64D `combat_v2` obs -> 11 combat actions + 3 continuous sticks `(lx, ly, rx)`
 * - `TASK_SPATIAL (2)`: 2-frame 48x28 toast-masked RGB + 24x24 ROI + 8D ego-kinematic -> 3D spatial gather heads
 *
 * Sparse Top-K Execution:
 * - Always runs 1 shared generalist expert (`shared_fc1 -> SiLU -> shared_fc2`).
 * - Routes via `Linear(dModel + 3, numExperts)` and evaluates ONLY the Top-K (`K = 2`) experts per forward step!
 * - Supports FP32, FP16, and symmetric INT8 weights exported by `ml/export_jev_moe_android.py` with `< 1e-4` FP32 parity.
 */
class JevUnifiedMoENet private constructor(
    val version: String,
    val arch: String,
    val quantization: String,
    val dModel: Int,
    val numExperts: Int,
    val topK: Int,
    val spatialTemperature: Float,
    private val combatMean: FloatArray,
    private val combatStd: FloatArray,
    private val taskEmbed: FloatArray, // [3, dModel]
    private val inNorm: LayerNormLayer,
    private val postNorm: LayerNormLayer,
    private val gru: GruLayer,
    private val ctxConv1: ConvLayer,
    private val ctxConv2: ConvLayer,
    private val ctxConv3: ConvLayer,
    private val roiConv1: ConvLayer,
    private val roiConv2: ConvLayer,
    private val visProj: LinearLayer,
    private val navAdapter: LinearLayer,
    private val combatAdapter: LinearLayer,
    private val spatialAdapter: LinearLayer,
    private val sharedFc1: LinearLayer,
    private val sharedFc2: LinearLayer,
    private val router: LinearLayer?,
    private val experts: Array<ExpertFfn>,
    private val navModeHead: LinearLayer,
    private val navCtrlHead: LinearLayer,
    private val navValueHead: LinearLayer,
    private val combatActionHead: LinearLayer,
    private val combatStickHead: LinearLayer,
    private val spatialDetectHead: LinearLayer,
    private val spatialDepthHead: LinearLayer,
    private val spatialHeightHead: LinearLayer,
    private val spatialSurfaceHead: LinearLayer,
    private val spatialStandHead: LinearLayer,
    private val spatialConfHead: LinearLayer,
    private val visToTrunk: LinearLayer? = null,
    private val kinMemProj: LinearLayer? = null,
    private val navTrav12Head: LinearLayer? = null
) {
    val isV2Multimodal: Boolean get() = visToTrunk != null && kinMemProj != null
    val routerBandit: MoERouterBandit = MoERouterBandit(numTasks = 3, numExperts = max(1, numExperts))
    @Volatile
    var onlineBanditEnabled: Boolean = false
    data class RoutingInfo(
        val taskId: Int,
        val topExperts: IntArray,
        val gateWeights: FloatArray,
        val latencyNs: Long
    ) {
        fun formatCompact(): String {
            if (topExperts.isEmpty()) return "dense"
            return topExperts.indices.joinToString("+") { i ->
                "E${topExperts[i]}(${(gateWeights[i] * 100f).toInt()}%)"
            }
        }
    }

    data class NavPrediction(
        val modeIdx: Int,
        val modeProbs: FloatArray,
        val rx: Float,
        val ly: Float,
        val lx: Float,
        val buttonProbs: FloatArray, // [RB, A, X, B, RT]
        val value: Float,
        val routing: RoutingInfo,
        val trav12Probs: FloatArray = FloatArray(0)
    )

    data class CombatPrediction(
        val actionIdx: Int,
        val actionProbs: FloatArray, // 11 combat_v2 actions
        val lx: Float,
        val ly: Float,
        val rx: Float,
        val routing: RoutingInfo
    )

    data class SpatialPrediction(
        val presentProb: Float,
        val anchorU: Float,
        val anchorV: Float,
        val relDepth: Float,
        val approachTrend: Float,
        val heightProbs: FloatArray,
        val surfaceProbs: FloatArray,
        val heightRelation: GatherHeightRelation,
        val attachmentType: GatherAttachmentType,
        val standDx: Float,
        val standDy: Float,
        val clearLength: Float,
        val halfWidth: Float,
        val confidence: Float,
        val routing: RoutingInfo
    )

    private class ConvLayer(
        val outC: Int, val inC: Int, val kH: Int, val kW: Int,
        val stride: Int, val pad: Int, val w: FloatArray, val b: FloatArray
    )

    private class LinearLayer(val outDim: Int, val inDim: Int, val w: FloatArray, val b: FloatArray)
    private class LayerNormLayer(val eps: Float, val w: FloatArray, val b: FloatArray)
    private class GruLayer(val d: Int, val wIh: FloatArray, val bIh: FloatArray, val wHh: FloatArray, val bHh: FloatArray)
    private class ExpertFfn(val fc1: LinearLayer, val fc2: LinearLayer)

    // Isolated recurrent GRU hidden state per task domain
    private val navHidden = FloatArray(dModel)
    private val combatHidden = FloatArray(dModel)

    // Short-term 2-frame spatial context buffer + V2 dual-frequency cached 128D visual token
    private var lastSpatialKey: String = ""
    private var lastSpatialMonoMs: Long = -1L
    private var prevSpatialCtxChw: FloatArray? = null
    private var cachedVisualToken: FloatArray? = null
    private var cachedVisualMonoMs: Long = -1L

    @Synchronized
    fun resetNavigationState() {
        navHidden.fill(0f)
    }

    @Synchronized
    fun resetCombatState() {
        combatHidden.fill(0f)
    }

    @Synchronized
    fun resetSpatialBuffer() {
        lastSpatialKey = ""
        lastSpatialMonoMs = -1L
        prevSpatialCtxChw = null
        cachedVisualToken = null
        cachedVisualMonoMs = -1L
    }

    @Synchronized
    fun resetAllStates() {
        navHidden.fill(0f)
        combatHidden.fill(0f)
        resetSpatialBuffer()
    }

    /** Computes freshness decay gate in `[0, 1]` for the low-frequency cached 3D visual token. */
    @Synchronized
    fun cachedVisualGate(nowMonoMs: Long): Float {
        if (cachedVisualToken == null || cachedVisualMonoMs < 0L) return 0f
        val ageMs = nowMonoMs - cachedVisualMonoMs
        if (ageMs !in 0L..2500L) return 0f
        return exp(-ageMs.toDouble() / 1500.0).toFloat().coerceIn(0f, 1f)
    }

    /** Pure CNN encoder producing the 128D 3D-aware visual token shared across all domains. */
    @Synchronized
    fun encodeVisualTokenRaw(ctxChw: FloatArray, roiChw: FloatArray): FloatArray {
        require(ctxChw.size == 6 * CTX_H * CTX_W) { "Expected ctxChw size ${6 * CTX_H * CTX_W}" }
        require(roiChw.size == 3 * ROI_SIZE * ROI_SIZE) { "Expected roiChw size ${3 * ROI_SIZE * ROI_SIZE}" }
        val (c1, c1H, c1W) = conv2dSilu(ctxChw, 6, CTX_H, CTX_W, ctxConv1)
        val (c2, c2H, c2W) = conv2dSilu(c1, ctxConv1.outC, c1H, c1W, ctxConv2)
        val (c3, c3H, c3W) = conv2dSilu(c2, ctxConv2.outC, c2H, c2W, ctxConv3)
        val ctxFeat = adaptiveAvgPool(c3, ctxConv3.outC, c3H, c3W, 1, 2)

        val (r1, r1H, r1W) = conv2dSilu(roiChw, 3, ROI_SIZE, ROI_SIZE, roiConv1)
        val (r2, r2H, r2W) = conv2dSilu(r1, roiConv1.outC, r1H, r1W, roiConv2)
        val roiFeat = adaptiveAvgPool(r2, roiConv2.outC, r2H, r2W, 1, 1)

        val visConcat = FloatArray(ctxFeat.size + roiFeat.size)
        System.arraycopy(ctxFeat, 0, visConcat, 0, ctxFeat.size)
        System.arraycopy(roiFeat, 0, visConcat, ctxFeat.size, roiFeat.size)
        return siluInPlace(linear(visConcat, visProj))
    }

    /** Low-frequency visual refresh (5-10 Hz) caching the 128D 3D visual token for NAV/COMBAT steps. */
    @Synchronized
    fun updateVisualContextBitmap(
        sessionKey: String,
        frame: Bitmap,
        observedMonoMs: Long,
        roiHintU: Float? = null,
        roiHintV: Float? = null
    ): FloatArray {
        val curBytes = GatherSpatialReplayLogger.maskContext48x28WithoutToast(frame)
        val curChw = GatherSpatialPerception.rgbBytesToNormalizedChw(curBytes, CTX_H, CTX_W)
        val key = "$sessionKey:ctx"
        val prev = if (key == lastSpatialKey && lastSpatialMonoMs >= 0L &&
            observedMonoMs - lastSpatialMonoMs in 0L..3000L && prevSpatialCtxChw != null
        ) prevSpatialCtxChw!! else curChw
        lastSpatialKey = key
        lastSpatialMonoMs = observedMonoMs
        prevSpatialCtxChw = curChw

        val stackedCtx = FloatArray(6 * CTX_H * CTX_W)
        System.arraycopy(prev, 0, stackedCtx, 0, curChw.size)
        System.arraycopy(curChw, 0, stackedCtx, curChw.size, curChw.size)
        val roiChw = if (roiHintU != null && roiHintV != null) {
            val roiBytes = GatherSpatialReplayLogger.extractDesensitizedRoi24x24(frame, roiHintU, roiHintV)
            GatherSpatialPerception.rgbBytesToNormalizedChw(roiBytes, ROI_SIZE, ROI_SIZE)
        } else {
            FloatArray(3 * ROI_SIZE * ROI_SIZE)
        }
        val tok = encodeVisualTokenRaw(stackedCtx, roiChw)
        cachedVisualToken = tok
        cachedVisualMonoMs = observedMonoMs
        return tok
    }

    /** Convenience overload: concatenates 64D state + 8D previous executed action into 72D input. */
    @Synchronized
    fun stepNavigation(
        state64: FloatArray,
        prevAction8: FloatArray,
        kinMem16: FloatArray? = null,
        useCachedVisual: Boolean = false,
        nowMonoMs: Long = 0L
    ): NavPrediction {
        require(state64.size == 64) { "Expected 64-D state" }
        require(prevAction8.size == 8) { "Expected 8-D prev action" }
        val input72 = FloatArray(NAV_INPUT_DIM)
        System.arraycopy(state64, 0, input72, 0, 64)
        System.arraycopy(prevAction8, 0, input72, 64, 8)
        val vTok = if (useCachedVisual) cachedVisualToken else null
        val vGate = if (useCachedVisual) cachedVisualGate(nowMonoMs) else 0f
        return stepNavigation(input72, visToken = vTok, visGate = vGate, kinMem16 = kinMem16)
    }

    /** Stateful single-step Navigation inference (advances `navHidden`, fuses V2 visual token & kinMem16). */
    @Synchronized
    fun stepNavigation(
        navInput72: FloatArray,
        visToken: FloatArray? = null,
        visGate: Float = 0f,
        kinMem16: FloatArray? = null
    ): NavPrediction {
        require(navInput72.size == NAV_INPUT_DIM) { "Expected $NAV_INPUT_DIM-D nav input" }
        val t0 = System.nanoTime()
        val xAdapt = linear(navInput72, navAdapter)
        addTaskEmbedInPlace(xAdapt, TASK_NAV)
        applyMultimodalResidualsInPlace(xAdapt, visToken, visGate, kinMem16)
        val xIn = siluInPlace(layerNorm(xAdapt, inNorm))
        val hNext = gruStep(xIn, navHidden, gru)
        System.arraycopy(hNext, 0, navHidden, 0, dModel)
        val (z, topIdx, topW) = applyMoE(hNext, TASK_NAV)

        val modeProbs = softmax(linear(z, navModeHead), 1f)
        val ctrlIn = FloatArray(dModel + modeProbs.size)
        System.arraycopy(z, 0, ctrlIn, 0, dModel)
        System.arraycopy(modeProbs, 0, ctrlIn, dModel, modeProbs.size)
        val ctrl = linear(ctrlIn, navCtrlHead)
        val btnProbs = FloatArray(5) { i -> sigmoid(ctrl[3 + i]) }
        val value = linear(z, navValueHead)[0]
        val trav12 = navTrav12Head?.let { head ->
            val raw = linear(z, head)
            FloatArray(raw.size) { i -> sigmoid(raw[i]) }
        } ?: FloatArray(0)
        return NavPrediction(
            modeIdx = argmax(modeProbs),
            modeProbs = modeProbs,
            rx = tanh(ctrl[0].toDouble()).toFloat(),
            ly = tanh(ctrl[1].toDouble()).toFloat(),
            lx = tanh(ctrl[2].toDouble()).toFloat(),
            buttonProbs = btnProbs,
            value = value,
            routing = RoutingInfo(TASK_NAV, topIdx, topW, System.nanoTime() - t0),
            trav12Probs = trav12
        )
    }

    /** Stateless sequence Navigation helper (resets hidden state, runs sequence, returns final step). */
    @Synchronized
    fun inferNavigationSequence(
        seq: Array<FloatArray>,
        visToken: FloatArray? = null,
        visGate: Float = 0f,
        kinMem16: FloatArray? = null
    ): NavPrediction {
        resetNavigationState()
        var last: NavPrediction? = null
        for (step in seq) last = stepNavigation(step, visToken = visToken, visGate = visGate, kinMem16 = kinMem16)
        return checkNotNull(last) { "Navigation sequence cannot be empty" }
    }

    /** Stateful single-step Combat V2 inference (auto-standardizes raw 64D obs, advances `combatHidden`). */
    @Synchronized
    fun stepCombat(
        combatObsRaw64: FloatArray,
        visToken: FloatArray? = null,
        visGate: Float = 0f,
        kinMem16: FloatArray? = null
    ): CombatPrediction {
        require(combatObsRaw64.size == COMBAT_INPUT_DIM) { "Expected $COMBAT_INPUT_DIM-D combat input" }
        val t0 = System.nanoTime()
        val stdObs = FloatArray(COMBAT_INPUT_DIM) { i ->
            (combatObsRaw64[i] - combatMean[i]) / combatStd[i]
        }
        val xAdapt = linear(stdObs, combatAdapter)
        addTaskEmbedInPlace(xAdapt, TASK_COMBAT)
        applyMultimodalResidualsInPlace(xAdapt, visToken, visGate, kinMem16)
        val xIn = siluInPlace(layerNorm(xAdapt, inNorm))
        val hNext = gruStep(xIn, combatHidden, gru)
        System.arraycopy(hNext, 0, combatHidden, 0, dModel)
        val (z, topIdx, topW) = applyMoE(hNext, TASK_COMBAT)

        val actProbs = softmax(linear(z, combatActionHead), 1f)
        val stickRaw = linear(z, combatStickHead)
        return CombatPrediction(
            actionIdx = argmax(actProbs),
            actionProbs = actProbs,
            lx = tanh(stickRaw[0].toDouble()).toFloat(),
            ly = tanh(stickRaw[1].toDouble()).toFloat(),
            rx = tanh(stickRaw[2].toDouble()).toFloat(),
            routing = RoutingInfo(TASK_COMBAT, topIdx, topW, System.nanoTime() - t0)
        )
    }

    private fun applyMultimodalResidualsInPlace(
        dst: FloatArray,
        visToken: FloatArray?,
        visGate: Float,
        kinMem16: FloatArray?
    ) {
        val vProj = visToTrunk
        if (vProj != null && visToken != null && visToken.size == dModel && visGate > 0f) {
            val vAdd = linear(visToken, vProj)
            for (i in 0 until dModel) dst[i] += visGate * vAdd[i]
        }
        val kmProj = kinMemProj
        if (kmProj != null && kinMem16 != null && kinMem16.size == KIN_MEM_DIM && kinMem16[15] > 0f) {
            val g = kinMem16[15]
            val kmAdd = linear(kinMem16, kmProj)
            for (i in 0 until dModel) dst[i] += g * kmAdd[i]
        }
    }

    /** Stateless sequence Combat helper (resets hidden state, runs sequence, returns final step). */
    @Synchronized
    fun inferCombatSequence(seqRaw: Array<FloatArray>): CombatPrediction {
        resetCombatState()
        var last: CombatPrediction? = null
        for (step in seqRaw) last = stepCombat(step)
        return checkNotNull(last) { "Combat sequence cannot be empty" }
    }

    /** End-to-end Bitmap-based 3D Spatial Gather inference sharing the unified MoE backbone. */
    @Synchronized
    fun inferSpatialBitmap(
        sessionKey: String,
        trackId: Int,
        frame: Bitmap,
        observedMonoMs: Long,
        catalogDx: Float,
        catalogDy: Float,
        cameraYawRad: Double,
        minimapNcc: Float,
        materialName: String,
        posture: PlayerPosture,
        roiHintU: Float? = null,
        roiHintV: Float? = null
    ): SpatialPrediction {
        val curBytes = GatherSpatialReplayLogger.maskContext48x28WithoutToast(frame)
        val curChw = GatherSpatialPerception.rgbBytesToNormalizedChw(curBytes, CTX_H, CTX_W)
        val key = "$sessionKey:$trackId"
        val prev = if (key == lastSpatialKey && lastSpatialMonoMs >= 0L &&
            observedMonoMs - lastSpatialMonoMs in 0L..3000L && prevSpatialCtxChw != null
        ) prevSpatialCtxChw!! else curChw
        lastSpatialKey = key
        lastSpatialMonoMs = observedMonoMs
        prevSpatialCtxChw = curChw

        val stackedCtx = FloatArray(6 * CTX_H * CTX_W)
        System.arraycopy(prev, 0, stackedCtx, 0, curChw.size)
        System.arraycopy(curChw, 0, stackedCtx, curChw.size, curChw.size)

        val roiChw = if (roiHintU != null && roiHintV != null) {
            val roiBytes = GatherSpatialReplayLogger.extractDesensitizedRoi24x24(frame, roiHintU, roiHintV)
            GatherSpatialPerception.rgbBytesToNormalizedChw(roiBytes, ROI_SIZE, ROI_SIZE)
        } else {
            FloatArray(3 * ROI_SIZE * ROI_SIZE)
        }
        val kin8 = GatherSpatialPerception.buildKinematic8(
            catalogDx, catalogDy, cameraYawRad, minimapNcc, materialName, posture
        )
        return inferSpatialRaw(stackedCtx, roiChw, kin8)
    }

    /** Tensor-level 3D Spatial Gather inference (exact parity with `export_jev_moe_android.py`). */
    @Synchronized
    fun inferSpatialRaw(ctxChw: FloatArray, roiChw: FloatArray, kin8: FloatArray): SpatialPrediction {
        require(ctxChw.size == 6 * CTX_H * CTX_W) { "Expected ctxChw size ${6 * CTX_H * CTX_W}" }
        require(roiChw.size == 3 * ROI_SIZE * ROI_SIZE) { "Expected roiChw size ${3 * ROI_SIZE * ROI_SIZE}" }
        require(kin8.size == SPATIAL_KIN_DIM) { "Expected kin8 size $SPATIAL_KIN_DIM" }
        val t0 = System.nanoTime()

        val (c1, c1H, c1W) = conv2dSilu(ctxChw, 6, CTX_H, CTX_W, ctxConv1)
        val (c2, c2H, c2W) = conv2dSilu(c1, ctxConv1.outC, c1H, c1W, ctxConv2)
        val (c3, c3H, c3W) = conv2dSilu(c2, ctxConv2.outC, c2H, c2W, ctxConv3)
        val ctxFeat = adaptiveAvgPool(c3, ctxConv3.outC, c3H, c3W, 1, 2)

        val (r1, r1H, r1W) = conv2dSilu(roiChw, 3, ROI_SIZE, ROI_SIZE, roiConv1)
        val (r2, r2H, r2W) = conv2dSilu(r1, roiConv1.outC, r1H, r1W, roiConv2)
        val roiFeat = adaptiveAvgPool(r2, roiConv2.outC, r2H, r2W, 1, 1)

        val visConcat = FloatArray(ctxFeat.size + roiFeat.size)
        System.arraycopy(ctxFeat, 0, visConcat, 0, ctxFeat.size)
        System.arraycopy(roiFeat, 0, visConcat, ctxFeat.size, roiFeat.size)
        val vEmb = siluInPlace(linear(visConcat, visProj))

        val kEmb = linear(kin8, spatialAdapter)
        for (i in 0 until dModel) kEmb[i] += vEmb[i]
        addTaskEmbedInPlace(kEmb, TASK_SPATIAL)
        val xIn = siluInPlace(layerNorm(kEmb, inNorm))

        val h = gruStep(xIn, FloatArray(dModel), gru)
        val (z, topIdx, topW) = applyMoE(h, TASK_SPATIAL)

        val temp = spatialTemperature.coerceIn(0.25f, 4.0f)
        val det = linear(z, spatialDetectHead)
        val dep = linear(z, spatialDepthHead)
        val hProbs = softmax(linear(z, spatialHeightHead), temp)
        val sProbs = softmax(linear(z, spatialSurfaceHead), temp)
        val std = linear(z, spatialStandHead)
        val cnf = linear(z, spatialConfHead)[0]
        val unc = ln(1.0 + exp(cnf.toDouble().coerceIn(-20.0, 20.0)))
        val conf = (1.0 / (1.0 + unc)).coerceIn(0.05, 0.99).toFloat()

        return SpatialPrediction(
            presentProb = sigmoid(det[0] / temp),
            anchorU = sigmoid(det[1]),
            anchorV = sigmoid(det[2]),
            relDepth = sigmoid(dep[0]),
            approachTrend = tanh(dep[1].toDouble()).toFloat(),
            heightProbs = hProbs,
            surfaceProbs = sProbs,
            heightRelation = HEIGHT_LABELS.getOrElse(argmax(hProbs)) { GatherHeightRelation.UNKNOWN },
            attachmentType = SURFACE_LABELS.getOrElse(argmax(sProbs)) { GatherAttachmentType.UNKNOWN },
            standDx = tanh(std[0].toDouble()).toFloat() * 12f,
            standDy = tanh(std[1].toDouble()).toFloat() * 12f,
            clearLength = sigmoid(std[2]) * 12f,
            halfWidth = 0.8f + sigmoid(std[3]) * 2.4f,
            confidence = conf,
            routing = RoutingInfo(TASK_SPATIAL, topIdx, topW, System.nanoTime() - t0)
        )
    }

    private fun addTaskEmbedInPlace(dst: FloatArray, taskId: Int) {
        val off = taskId * dModel
        for (i in 0 until dModel) dst[i] += taskEmbed[off + i]
    }

    private fun applyMoE(h: FloatArray, taskId: Int): Triple<FloatArray, IntArray, FloatArray> {
        val yShared = linear(siluInPlace(linear(h, sharedFc1)), sharedFc2)
        val rtr = router
        if (numExperts <= 0 || topK <= 0 || rtr == null) {
            val sum = FloatArray(dModel) { i -> h[i] + yShared[i] }
            return Triple(layerNorm(sum, postNorm), IntArray(0), FloatArray(0))
        }

        val rtrIn = FloatArray(dModel + 3)
        System.arraycopy(h, 0, rtrIn, 0, dModel)
        rtrIn[dModel + taskId] = 1f
        val logits = linear(rtrIn, rtr)
        if (onlineBanditEnabled) {
            for (e in 0 until numExperts) logits[e] += routerBandit.biasFor(taskId, e)
        }
        val probs = softmax(logits, 1f)

        // Select Top-K distinct experts without allocating boxed lists
        val topIdx = IntArray(topK)
        val topRaw = FloatArray(topK)
        val used = BooleanArray(numExperts)
        var wSum = 0f
        for (k in 0 until topK) {
            var best = -1
            var bestVal = Float.NEGATIVE_INFINITY
            for (e in 0 until numExperts) {
                if (!used[e] && probs[e] > bestVal) {
                    bestVal = probs[e]
                    best = e
                }
            }
            used[best] = true
            topIdx[k] = best
            topRaw[k] = bestVal
            wSum += bestVal
        }
        val invSum = 1f / max(wSum, 1e-8f)
        val topW = FloatArray(topK) { k -> topRaw[k] * invSum }

        val out = FloatArray(dModel) { i -> h[i] + yShared[i] }
        // Sparse dispatch: ONLY evaluate the selected Top-K experts!
        for (k in 0 until topK) {
            val exp = experts[topIdx[k]]
            val w = topW[k]
            val eh = linear(siluInPlace(linear(h, exp.fc1)), exp.fc2)
            for (i in 0 until dModel) out[i] += w * eh[i]
        }
        return Triple(layerNorm(out, postNorm), topIdx, topW)
    }

    companion object {
        const val EXPECTED_VERSION = "jev_unified_moe_v1"
        const val EXPECTED_VERSION_V2 = "jev_unified_moe_v2"
        const val DEFAULT_ASSET_INT8 = "models/jev_unified_moe_v1_int8.json"
        const val DEFAULT_ASSET_FP32 = "models/jev_unified_moe_v1.json"

        const val TASK_NAV = 0
        const val TASK_COMBAT = 1
        const val TASK_SPATIAL = 2

        const val NAV_INPUT_DIM = 72
        const val COMBAT_INPUT_DIM = 64
        const val SPATIAL_KIN_DIM = 8
        const val KIN_MEM_DIM = 16
        const val CTX_W = 48
        const val CTX_H = 28
        const val ROI_SIZE = 24

        private val HEIGHT_LABELS = arrayOf(
            GatherHeightRelation.SAME_LEVEL,
            GatherHeightRelation.ABOVE,
            GatherHeightRelation.BELOW,
            GatherHeightRelation.UNKNOWN
        )
        private val SURFACE_LABELS = arrayOf(
            GatherAttachmentType.GROUND,
            GatherAttachmentType.WALL,
            GatherAttachmentType.TREE,
            GatherAttachmentType.ROOF,
            GatherAttachmentType.CLIFF,
            GatherAttachmentType.WATER_EDGE,
            GatherAttachmentType.UNKNOWN
        )

        fun loadFromAssetsOrNull(context: Context): JevUnifiedMoENet? {
            for (assetPath in listOf(DEFAULT_ASSET_INT8, DEFAULT_ASSET_FP32)) {
                val txt = runCatching {
                    context.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { it.readText() }
                }.getOrNull()
                if (!txt.isNullOrBlank()) {
                    loadFromJsonOrNull(txt)?.let { return it }
                }
            }
            return null
        }

        fun loadFromJsonOrNull(jsonText: String): JevUnifiedMoENet? = runCatching {
            val root = Json.parseToJsonElement(jsonText).jsonObject
            val version = root["version"]?.jsonPrimitive?.contentOrNull ?: ""
            if (version != EXPECTED_VERSION && version != EXPECTED_VERSION_V2) return null
            val dModel = root["dModel"]?.jsonPrimitive?.intOrNull ?: return null
            val numExperts = root["numExperts"]?.jsonPrimitive?.intOrNull ?: 0
            val topK = root["topK"]?.jsonPrimitive?.intOrNull ?: 0
            val sharedHidden = root["sharedHidden"]?.jsonPrimitive?.intOrNull ?: return null
            val expertHidden = root["expertHidden"]?.jsonPrimitive?.intOrNull ?: 128

            val convs = root["convs"]!!.jsonObject
            val linears = root["linears"]!!.jsonObject
            val gruObj = root["gru"]!!.jsonObject
            val combatMean = jsonFloatArray(root["combatMean"]!!.jsonArray)
            val combatStd = jsonFloatArray(root["combatStd"]!!.jsonArray)
            require(combatMean.size == COMBAT_INPUT_DIM && combatStd.size == COMBAT_INPUT_DIM)

            val taskEmbed = decodeTensor(root["taskEmbed"]!!.jsonObject)
            require(taskEmbed.size == 3 * dModel)

            val routerEl = root["router"]
            val routerLayer = if (numExperts > 0 && routerEl != null && routerEl !is JsonNull) {
                parseLinear(routerEl.jsonObject, dModel + 3, numExperts)
            } else null

            val expArr = root["experts"]!!.jsonArray
            require(expArr.size == numExperts)
            val experts = Array(numExperts) { idx ->
                val eo = expArr[idx].jsonObject
                ExpertFfn(
                    fc1 = parseLinear(eo["fc1"]!!.jsonObject, dModel, expertHidden),
                    fc2 = parseLinear(eo["fc2"]!!.jsonObject, expertHidden, dModel)
                )
            }

            JevUnifiedMoENet(
                version = version,
                arch = root["arch"]?.jsonPrimitive?.contentOrNull ?: "moe",
                quantization = root["quantization"]?.jsonPrimitive?.contentOrNull ?: "fp32",
                dModel = dModel,
                numExperts = numExperts,
                topK = topK,
                spatialTemperature = (root["spatialTemperature"]?.jsonPrimitive?.doubleOrNull ?: 1.0).toFloat(),
                combatMean = combatMean,
                combatStd = combatStd,
                taskEmbed = taskEmbed,
                inNorm = parseLayerNorm(root["inNorm"]!!.jsonObject, dModel),
                postNorm = parseLayerNorm(root["postNorm"]!!.jsonObject, dModel),
                gru = parseGru(gruObj, dModel),
                ctxConv1 = parseConv(convs["ctx_conv1"]!!.jsonObject, 6, 16),
                ctxConv2 = parseConv(convs["ctx_conv2"]!!.jsonObject, 16, 32),
                ctxConv3 = parseConv(convs["ctx_conv3"]!!.jsonObject, 32, 48),
                roiConv1 = parseConv(convs["roi_conv1"]!!.jsonObject, 3, 16),
                roiConv2 = parseConv(convs["roi_conv2"]!!.jsonObject, 16, 32),
                visProj = parseLinear(linears["vis_proj"]!!.jsonObject, 128, dModel),
                navAdapter = parseLinear(linears["nav_adapter"]!!.jsonObject, NAV_INPUT_DIM, dModel),
                combatAdapter = parseLinear(linears["combat_adapter"]!!.jsonObject, COMBAT_INPUT_DIM, dModel),
                spatialAdapter = parseLinear(linears["spatial_adapter"]!!.jsonObject, SPATIAL_KIN_DIM, dModel),
                sharedFc1 = parseLinear(linears["shared_fc1"]!!.jsonObject, dModel, sharedHidden),
                sharedFc2 = parseLinear(linears["shared_fc2"]!!.jsonObject, sharedHidden, dModel),
                router = routerLayer,
                experts = experts,
                navModeHead = parseLinear(linears["nav_mode"]!!.jsonObject, dModel, 11),
                navCtrlHead = parseLinear(linears["nav_ctrl"]!!.jsonObject, dModel + 11, 8),
                navValueHead = parseLinear(linears["nav_value"]!!.jsonObject, dModel, 1),
                combatActionHead = parseLinear(linears["combat_action"]!!.jsonObject, dModel, 11),
                combatStickHead = parseLinear(linears["combat_stick"]!!.jsonObject, dModel, 3),
                spatialDetectHead = parseLinear(linears["spatial_detect"]!!.jsonObject, dModel, 3),
                spatialDepthHead = parseLinear(linears["spatial_depth"]!!.jsonObject, dModel, 2),
                spatialHeightHead = parseLinear(linears["spatial_height"]!!.jsonObject, dModel, 4),
                spatialSurfaceHead = parseLinear(linears["spatial_surface"]!!.jsonObject, dModel, 7),
                spatialStandHead = parseLinear(linears["spatial_stand"]!!.jsonObject, dModel, 4),
                spatialConfHead = parseLinear(linears["spatial_conf"]!!.jsonObject, dModel, 1),
                visToTrunk = linears["vis_to_trunk"]?.let { parseLinear(it.jsonObject, dModel, dModel) },
                kinMemProj = linears["kin_mem_proj"]?.let { parseLinear(it.jsonObject, KIN_MEM_DIM, dModel) },
                navTrav12Head = linears["nav_trav12"]?.let { parseLinear(it.jsonObject, dModel, 12) }
            )
        }.getOrNull()

        private fun parseConv(obj: JsonObject, expectedInC: Int, expectedOutC: Int): ConvLayer {
            val wSpec = obj["w"]!!.jsonObject
            val shape = jsonIntArray(wSpec["shape"]!!.jsonArray)
            require(shape.size == 4 && shape[0] == expectedOutC && shape[1] == expectedInC)
            val w = decodeTensor(wSpec)
            val b = decodeTensor(obj["b"]!!.jsonObject)
            require(b.size == expectedOutC)
            return ConvLayer(shape[0], shape[1], shape[2], shape[3],
                obj["stride"]!!.jsonPrimitive.intOrNull!!, obj["pad"]!!.jsonPrimitive.intOrNull!!, w, b)
        }

        private fun parseLinear(obj: JsonObject, expectedIn: Int, expectedOut: Int): LinearLayer {
            val wSpec = obj["w"]!!.jsonObject
            val shape = jsonIntArray(wSpec["shape"]!!.jsonArray)
            require(shape.size == 2 && shape[0] == expectedOut && shape[1] == expectedIn)
            val w = decodeTensor(wSpec)
            val b = decodeTensor(obj["b"]!!.jsonObject)
            require(b.size == expectedOut)
            return LinearLayer(expectedOut, expectedIn, w, b)
        }

        private fun parseLayerNorm(obj: JsonObject, d: Int): LayerNormLayer {
            val w = decodeTensor(obj["w"]!!.jsonObject)
            val b = decodeTensor(obj["b"]!!.jsonObject)
            require(w.size == d && b.size == d)
            return LayerNormLayer((obj["eps"]?.jsonPrimitive?.doubleOrNull ?: 1e-5).toFloat(), w, b)
        }

        private fun parseGru(obj: JsonObject, d: Int): GruLayer {
            val wIh = decodeTensor(obj["w_ih"]!!.jsonObject)
            val bIh = decodeTensor(obj["b_ih"]!!.jsonObject)
            val wHh = decodeTensor(obj["w_hh"]!!.jsonObject)
            val bHh = decodeTensor(obj["b_hh"]!!.jsonObject)
            require(wIh.size == 3 * d * d && bIh.size == 3 * d && wHh.size == 3 * d * d && bHh.size == 3 * d)
            return GruLayer(d, wIh, bIh, wHh, bHh)
        }

        private fun jsonIntArray(arr: JsonArray): IntArray =
            IntArray(arr.size) { arr[it].jsonPrimitive.intOrNull!! }

        private fun jsonFloatArray(arr: JsonArray): FloatArray =
            FloatArray(arr.size) { arr[it].jsonPrimitive.doubleOrNull!!.toFloat() }

        private fun decodeTensor(spec: JsonObject): FloatArray {
            val shape = jsonIntArray(spec["shape"]!!.jsonArray)
            var total = 1
            for (d in shape) total *= d
            return when (val dtype = spec["dtype"]!!.jsonPrimitive.content) {
                "fp32" -> {
                    val data = spec["data"]!!.jsonArray
                    require(data.size == total)
                    FloatArray(total) { data[it].jsonPrimitive.doubleOrNull!!.toFloat() }
                }
                "fp16" -> {
                    val raw = java.util.Base64.getDecoder().decode(spec["b64"]!!.jsonPrimitive.content)
                    require(raw.size == total * 2)
                    FloatArray(total) { i ->
                        val lo = raw[2 * i].toInt() and 0xFF
                        val hi = raw[2 * i + 1].toInt() and 0xFF
                        GatherSpatialPerception.halfBitsToFloat((hi shl 8) or lo)
                    }
                }
                "int8" -> {
                    val scale = spec["scale"]!!.jsonPrimitive.doubleOrNull!!.toFloat()
                    val raw = java.util.Base64.getDecoder().decode(spec["b64"]!!.jsonPrimitive.content)
                    require(raw.size == total)
                    FloatArray(total) { i -> raw[i].toFloat() * scale }
                }
                else -> error("Unsupported dtype: $dtype")
            }
        }

        private fun silu(x: Float): Float {
            val c = x.coerceIn(-40f, 40f)
            return c / (1f + exp(-c.toDouble()).toFloat())
        }

        private fun siluInPlace(arr: FloatArray): FloatArray {
            for (i in arr.indices) arr[i] = silu(arr[i])
            return arr
        }

        private fun sigmoid(x: Float): Float {
            val c = x.coerceIn(-40f, 40f)
            return 1f / (1f + exp(-c.toDouble()).toFloat())
        }

        private fun softmax(logits: FloatArray, temp: Float): FloatArray {
            var maxV = Float.NEGATIVE_INFINITY
            for (v in logits) maxV = max(maxV, v / temp)
            val out = FloatArray(logits.size)
            var sum = 0.0
            for (i in logits.indices) {
                val e = exp((logits[i] / temp - maxV).toDouble())
                out[i] = e.toFloat()
                sum += e
            }
            val inv = (1.0 / sum.coerceAtLeast(1e-12)).toFloat()
            for (i in out.indices) out[i] *= inv
            return out
        }

        private fun argmax(arr: FloatArray): Int {
            var best = 0
            for (i in 1 until arr.size) if (arr[i] > arr[best]) best = i
            return best
        }

        private fun layerNorm(x: FloatArray, ln: LayerNormLayer): FloatArray {
            var mean = 0.0
            for (v in x) mean += v
            mean /= x.size
            var variance = 0.0
            for (v in x) {
                val d = v - mean
                variance += d * d
            }
            variance /= x.size
            val invStd = (1.0 / sqrt(variance + ln.eps.toDouble())).toFloat()
            val m = mean.toFloat()
            return FloatArray(x.size) { i -> ((x[i] - m) * invStd) * ln.w[i] + ln.b[i] }
        }

        private fun linear(x: FloatArray, layer: LinearLayer): FloatArray {
            val out = FloatArray(layer.outDim)
            for (o in 0 until layer.outDim) {
                var acc = layer.b[o]
                val base = o * layer.inDim
                for (i in 0 until layer.inDim) acc += layer.w[base + i] * x[i]
                out[o] = acc
            }
            return out
        }

        private fun gruStep(x: FloatArray, h: FloatArray, g: GruLayer): FloatArray {
            val d = g.d
            val gi = FloatArray(3 * d)
            val gh = FloatArray(3 * d)
            for (o in 0 until 3 * d) {
                var si = g.bIh[o]
                var sh = g.bHh[o]
                val base = o * d
                for (i in 0 until d) {
                    si += g.wIh[base + i] * x[i]
                    sh += g.wHh[base + i] * h[i]
                }
                gi[o] = si
                gh[o] = sh
            }
            val out = FloatArray(d)
            for (i in 0 until d) {
                val r = sigmoid(gi[i] + gh[i])
                val z = sigmoid(gi[d + i] + gh[d + i])
                val n = tanh((gi[2 * d + i] + r * gh[2 * d + i]).toDouble()).toFloat()
                out[i] = (1f - z) * n + z * h[i]
            }
            return out
        }

        private fun conv2dSilu(x: FloatArray, inC: Int, h: Int, w: Int, layer: ConvLayer): Triple<FloatArray, Int, Int> {
            val outH = (h + 2 * layer.pad - layer.kH) / layer.stride + 1
            val outW = (w + 2 * layer.pad - layer.kW) / layer.stride + 1
            val out = FloatArray(layer.outC * outH * outW)
            val inPlane = h * w
            val outPlane = outH * outW
            val kArea = layer.kH * layer.kW
            val ocStride = inC * kArea
            for (oc in 0 until layer.outC) {
                val bias = layer.b[oc]
                val wBaseOc = oc * ocStride
                val outBaseOc = oc * outPlane
                for (oy in 0 until outH) {
                    val iy0 = oy * layer.stride - layer.pad
                    for (ox in 0 until outW) {
                        val ix0 = ox * layer.stride - layer.pad
                        var acc = bias
                        for (ic in 0 until inC) {
                            val inBase = ic * inPlane
                            val wBaseIc = wBaseOc + ic * kArea
                            for (ky in 0 until layer.kH) {
                                val iy = iy0 + ky
                                if (iy < 0 || iy >= h) continue
                                val inRow = inBase + iy * w
                                val wRow = wBaseIc + ky * layer.kW
                                for (kx in 0 until layer.kW) {
                                    val ix = ix0 + kx
                                    if (ix < 0 || ix >= w) continue
                                    acc += layer.w[wRow + kx] * x[inRow + ix]
                                }
                            }
                        }
                        out[outBaseOc + oy * outW + ox] = silu(acc)
                    }
                }
            }
            return Triple(out, outH, outW)
        }

        private fun adaptiveAvgPool(x: FloatArray, c: Int, h: Int, w: Int, outH: Int, outW: Int): FloatArray {
            val out = FloatArray(c * outH * outW)
            val inPlane = h * w
            var dst = 0
            for (ch in 0 until c) {
                val base = ch * inPlane
                for (oy in 0 until outH) {
                    val y0 = (oy * h) / outH
                    val y1 = min(h, ((oy + 1) * h + outH - 1) / outH)
                    for (ox in 0 until outW) {
                        val x0 = (ox * w) / outW
                        val x1 = min(w, ((ox + 1) * w + outW - 1) / outW)
                        var sum = 0f
                        var cnt = 0
                        for (iy in y0 until y1) {
                            val row = base + iy * w
                            for (ix in x0 until x1) {
                                sum += x[row + ix]
                                cnt++
                            }
                        }
                        out[dst++] = if (cnt > 0) sum / cnt else 0f
                    }
                }
            }
            return out
        }
    }
}
