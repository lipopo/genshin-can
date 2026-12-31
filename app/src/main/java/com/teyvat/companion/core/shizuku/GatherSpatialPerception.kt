package com.teyvat.companion.core.shizuku

import android.content.Context
import android.graphics.Bitmap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Pure-Kotlin lightweight multi-task 3D spatial gather student model (`JevSpatialGatherV1Net`).
 *
 * Mirrors `ml/train_gather_spatial_model.py` and `ml/export_gather_spatial_android.py` with
 * exact numerical parity (`< 1e-4` FP32, plus native FP16 and symmetric INT8 weight decoding).
 *
 * Inputs:
 * - 2-frame stacked 48x28 toast-masked RGB context (`[6, 28, 48]`)
 * - 24x24 high-detail desensitized ROI crop (`[3, 24, 24]`)
 * - 8D leak-free ego-kinematic vector (`[relDx/20, relDy/20, sin(relB), cos(relB), dist/20, ncc, isWallFlora, isClimb]`)
 *
 * Safe fallback: if weights are missing, version-mismatched, or malformed, [loadOrNull] returns
 * `null` and `GatherRuntime` transparently retains heuristic/glint + geometry estimation without crashing.
 */
class GatherSpatialPerception private constructor(
    val version: String,
    val quantization: String,
    val ablation: String,
    val temperature: Float,
    private val ctxConv1: ConvLayer,
    private val ctxConv2: ConvLayer,
    private val ctxConv3: ConvLayer,
    private val roiConv1: ConvLayer,
    private val roiConv2: ConvLayer,
    private val kinFc: LinearLayer,
    private val trunkFc: LinearLayer,
    private val headDetect: LinearLayer,
    private val headDepth: LinearLayer,
    private val headHeight: LinearLayer,
    private val headSurface: LinearLayer,
    private val headStand: LinearLayer,
    private val headConf: LinearLayer
) {
    data class Prediction(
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
        val latencyNs: Long = 0L
    )

    private class ConvLayer(
        val outC: Int,
        val inC: Int,
        val kH: Int,
        val kW: Int,
        val stride: Int,
        val pad: Int,
        val weights: FloatArray,
        val bias: FloatArray
    )

    private class LinearLayer(
        val outDim: Int,
        val inDim: Int,
        val weights: FloatArray,
        val bias: FloatArray
    )

    // Short-term 2-frame rolling context cache keyed by (session, trackId)
    private var lastTrackKey: String = ""
    private var lastFrameMonoMs: Long = -1L
    private var prevCtxChw: FloatArray? = null

    @Synchronized
    fun resetTemporalBuffer() {
        lastTrackKey = ""
        lastFrameMonoMs = -1L
        prevCtxChw = null
    }

    /**
     * Runs end-to-end preprocessing + neural forward pass on an already-captured [Bitmap]
     * without triggering any extra screencap or mutating gamepad state.
     */
    @Synchronized
    fun inferFrame(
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
    ): Prediction {
        val t0 = System.nanoTime()
        val curBytes = GatherSpatialReplayLogger.maskContext48x28WithoutToast(frame)
        val curChw = rgbBytesToNormalizedChw(curBytes, CTX_H, CTX_W)

        val key = "$sessionKey:$trackId"
        val prev = if (key == lastTrackKey && lastFrameMonoMs >= 0L &&
            observedMonoMs - lastFrameMonoMs in 0L..3000L && prevCtxChw != null
        ) {
            prevCtxChw!!
        } else {
            curChw
        }
        lastTrackKey = key
        lastFrameMonoMs = observedMonoMs
        prevCtxChw = curChw

        val stackedCtx = FloatArray(6 * CTX_H * CTX_W)
        System.arraycopy(prev, 0, stackedCtx, 0, curChw.size)
        System.arraycopy(curChw, 0, stackedCtx, curChw.size, curChw.size)

        val roiChw = if (roiHintU != null && roiHintV != null) {
            val roiBytes = GatherSpatialReplayLogger.extractDesensitizedRoi24x24(frame, roiHintU, roiHintV)
            rgbBytesToNormalizedChw(roiBytes, ROI_SIZE, ROI_SIZE)
        } else {
            FloatArray(3 * ROI_SIZE * ROI_SIZE)
        }

        val kin8 = buildKinematic8(
            catalogDx = catalogDx,
            catalogDy = catalogDy,
            cameraYawRad = cameraYawRad,
            minimapNcc = minimapNcc,
            materialName = materialName,
            posture = posture
        )

        val rawPred = forwardRaw(stackedCtx, roiChw, kin8)
        return rawPred.copy(latencyNs = System.nanoTime() - t0)
    }

    /**
     * Exact tensor-level forward pass exposed for Python <-> Kotlin numerical parity tests.
     */
    fun forwardRaw(
        ctxChwInput: FloatArray,
        roiChwInput: FloatArray,
        kin8Input: FloatArray
    ): Prediction {
        require(ctxChwInput.size == 6 * CTX_H * CTX_W) { "Expected ctxChw size ${6 * CTX_H * CTX_W}" }
        require(roiChwInput.size == 3 * ROI_SIZE * ROI_SIZE) { "Expected roiChw size ${3 * ROI_SIZE * ROI_SIZE}" }
        require(kin8Input.size == KIN_DIM) { "Expected kin8 size $KIN_DIM" }

        val ctx = ctxChwInput.copyOf()
        val roi = roiChwInput.copyOf()
        val kin = kin8Input.copyOf()

        when (ablation) {
            "single_frame" -> System.arraycopy(ctx, 3 * CTX_H * CTX_W, ctx, 0, 3 * CTX_H * CTX_W)
            "no_roi" -> roi.fill(0f)
            "no_kinematic" -> kin.fill(0f)
        }

        val (c1, c1H, c1W) = conv2dSilu(ctx, 6, CTX_H, CTX_W, ctxConv1)
        val (c2, c2H, c2W) = conv2dSilu(c1, ctxConv1.outC, c1H, c1W, ctxConv2)
        val (c3, c3H, c3W) = conv2dSilu(c2, ctxConv2.outC, c2H, c2W, ctxConv3)
        val ctxFeat = adaptiveAvgPool(c3, ctxConv3.outC, c3H, c3W, 1, 2)

        val (r1, r1H, r1W) = conv2dSilu(roi, 3, ROI_SIZE, ROI_SIZE, roiConv1)
        val (r2, r2H, r2W) = conv2dSilu(r1, roiConv1.outC, r1H, r1W, roiConv2)
        val roiFeat = adaptiveAvgPool(r2, roiConv2.outC, r2H, r2W, 1, 1)

        val kinFeat = siluInPlace(linear(kin, kinFc))
        val fused = FloatArray(ctxFeat.size + roiFeat.size + kinFeat.size)
        System.arraycopy(ctxFeat, 0, fused, 0, ctxFeat.size)
        System.arraycopy(roiFeat, 0, fused, ctxFeat.size, roiFeat.size)
        System.arraycopy(kinFeat, 0, fused, ctxFeat.size + roiFeat.size, kinFeat.size)

        val trunk = siluInPlace(linear(fused, trunkFc))
        val temp = temperature.coerceIn(0.25f, 4.0f)

        val det = linear(trunk, headDetect)
        val dep = linear(trunk, headDepth)
        val hgt = linear(trunk, headHeight)
        val srf = linear(trunk, headSurface)
        val std = linear(trunk, headStand)
        val cnf = linear(trunk, headConf)[0]

        val presentProb = sigmoid(det[0] / temp)
        val anchorU = sigmoid(det[1])
        val anchorV = sigmoid(det[2])
        val relDepth = sigmoid(dep[0])
        val approachTrend = tanh(dep[1].toDouble()).toFloat()

        val hProbs = softmax(hgt, temp)
        val sProbs = softmax(srf, temp)
        val hIdx = argmax(hProbs)
        val sIdx = argmax(sProbs)

        val standDx = tanh(std[0].toDouble()).toFloat() * 12f
        val standDy = tanh(std[1].toDouble()).toFloat() * 12f
        val clearLen = sigmoid(std[2]) * 12f
        val halfW = 0.8f + sigmoid(std[3]) * 2.4f

        val unc = ln(1.0 + exp(cnf.toDouble().coerceIn(-20.0, 20.0)))
        val conf = (1.0 / (1.0 + unc)).coerceIn(0.05, 0.99).toFloat()

        return Prediction(
            presentProb = presentProb,
            anchorU = anchorU,
            anchorV = anchorV,
            relDepth = relDepth,
            approachTrend = approachTrend,
            heightProbs = hProbs,
            surfaceProbs = sProbs,
            heightRelation = HEIGHT_LABELS.getOrElse(hIdx) { GatherHeightRelation.UNKNOWN },
            attachmentType = SURFACE_LABELS.getOrElse(sIdx) { GatherAttachmentType.UNKNOWN },
            standDx = standDx,
            standDy = standDy,
            clearLength = clearLen,
            halfWidth = halfW,
            confidence = conf
        )
    }

    companion object {
        const val EXPECTED_VERSION = "jev_spatial_gather_v1"
        const val DEFAULT_ASSET_INT8 = "models/jev_spatial_gather_v1_int8.json"
        const val DEFAULT_ASSET_FP32 = "models/jev_spatial_gather_v1.json"
        const val CTX_W = 48
        const val CTX_H = 28
        const val ROI_SIZE = 24
        const val KIN_DIM = 8

        val WALL_FLORA_MATERIALS = setOf("慕风蘑菇", "琉璃袋", "清心", "劫波莲", "石珀", "夜泊石")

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

        fun buildKinematic8(
            catalogDx: Float,
            catalogDy: Float,
            cameraYawRad: Double,
            minimapNcc: Float,
            materialName: String,
            posture: PlayerPosture
        ): FloatArray {
            val dist = hypot(catalogDx.toDouble(), catalogDy.toDouble())
            val relBearing = if (dist > 1e-3) atan2(catalogDy.toDouble(), catalogDx.toDouble()) - cameraYawRad else 0.0
            return floatArrayOf(
                (catalogDx / 20f).coerceIn(-1f, 1f),
                (catalogDy / 20f).coerceIn(-1f, 1f),
                sin(relBearing).toFloat(),
                cos(relBearing).toFloat(),
                (dist.toFloat() / 20f).coerceIn(0f, 1f),
                minimapNcc.coerceIn(0f, 1f),
                if (materialName in WALL_FLORA_MATERIALS) 1f else 0f,
                if (posture == PlayerPosture.CLIMBING) 1f else 0f
            )
        }

        fun rgbBytesToNormalizedChw(rgbHwc: ByteArray, h: Int, w: Int): FloatArray {
            val plane = h * w
            val out = FloatArray(3 * plane)
            if (rgbHwc.size < 3 * plane) return out
            var p = 0
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val idx = y * w + x
                    out[idx] = ((rgbHwc[p].toInt() and 0xFF) / 127.5f) - 1.0f
                    out[plane + idx] = ((rgbHwc[p + 1].toInt() and 0xFF) / 127.5f) - 1.0f
                    out[2 * plane + idx] = ((rgbHwc[p + 2].toInt() and 0xFF) / 127.5f) - 1.0f
                    p += 3
                }
            }
            return out
        }

        fun loadFromAssetsOrNull(context: Context): GatherSpatialPerception? {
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

        fun loadFromJsonOrNull(jsonText: String): GatherSpatialPerception? = runCatching {
            val root = Json.parseToJsonElement(jsonText).jsonObject
            val version = root["version"]?.jsonPrimitive?.contentOrNull ?: ""
            if (version != EXPECTED_VERSION) return null
            if ((root["ctxW"]?.jsonPrimitive?.intOrNull ?: 0) != CTX_W ||
                (root["ctxH"]?.jsonPrimitive?.intOrNull ?: 0) != CTX_H ||
                (root["roiSize"]?.jsonPrimitive?.intOrNull ?: 0) != ROI_SIZE ||
                (root["kinematicDim"]?.jsonPrimitive?.intOrNull ?: 0) != KIN_DIM
            ) {
                return null
            }
            val convs = root["convs"]!!.jsonObject
            val linears = root["linears"]!!.jsonObject
            GatherSpatialPerception(
                version = version,
                quantization = root["quantization"]?.jsonPrimitive?.contentOrNull ?: "fp32",
                ablation = root["ablation"]?.jsonPrimitive?.contentOrNull ?: "full",
                temperature = (root["temperature"]?.jsonPrimitive?.doubleOrNull ?: 1.0).toFloat(),
                ctxConv1 = parseConv(convs["ctx_conv1"]!!.jsonObject, 6, 16),
                ctxConv2 = parseConv(convs["ctx_conv2"]!!.jsonObject, 16, 32),
                ctxConv3 = parseConv(convs["ctx_conv3"]!!.jsonObject, 32, 48),
                roiConv1 = parseConv(convs["roi_conv1"]!!.jsonObject, 3, 16),
                roiConv2 = parseConv(convs["roi_conv2"]!!.jsonObject, 16, 32),
                kinFc = parseLinear(linears["kin_fc"]!!.jsonObject, 8, 16),
                trunkFc = parseLinear(linears["trunk_fc"]!!.jsonObject, 144, 96),
                headDetect = parseLinear(linears["head_detect"]!!.jsonObject, 96, 3),
                headDepth = parseLinear(linears["head_depth"]!!.jsonObject, 96, 2),
                headHeight = parseLinear(linears["head_height"]!!.jsonObject, 96, 4),
                headSurface = parseLinear(linears["head_surface"]!!.jsonObject, 96, 7),
                headStand = parseLinear(linears["head_stand"]!!.jsonObject, 96, 4),
                headConf = parseLinear(linears["head_conf"]!!.jsonObject, 96, 1)
            )
        }.getOrNull()

        private fun parseConv(obj: JsonObject, expectedInC: Int, expectedOutC: Int): ConvLayer {
            val wSpec = obj["w"]!!.jsonObject
            val shape = jsonIntArray(wSpec["shape"]!!.jsonArray)
            require(shape.size == 4 && shape[0] == expectedOutC && shape[1] == expectedInC) {
                "Unexpected conv shape ${shape.toList()}"
            }
            val w = decodeTensor(wSpec)
            val b = decodeTensor(obj["b"]!!.jsonObject)
            require(b.size == expectedOutC)
            return ConvLayer(
                outC = shape[0],
                inC = shape[1],
                kH = shape[2],
                kW = shape[3],
                stride = obj["stride"]!!.jsonPrimitive.intOrNull!!,
                pad = obj["pad"]!!.jsonPrimitive.intOrNull!!,
                weights = w,
                bias = b
            )
        }

        private fun parseLinear(obj: JsonObject, expectedIn: Int, expectedOut: Int): LinearLayer {
            val wSpec = obj["w"]!!.jsonObject
            val shape = jsonIntArray(wSpec["shape"]!!.jsonArray)
            require(shape.size == 2 && shape[0] == expectedOut && shape[1] == expectedIn) {
                "Unexpected linear shape ${shape.toList()}"
            }
            val w = decodeTensor(wSpec)
            val b = decodeTensor(obj["b"]!!.jsonObject)
            require(b.size == expectedOut)
            return LinearLayer(expectedOut, expectedIn, w, b)
        }

        private fun jsonIntArray(arr: JsonArray): IntArray =
            IntArray(arr.size) { arr[it].jsonPrimitive.intOrNull!! }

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
                        halfBitsToFloat((hi shl 8) or lo)
                    }
                }
                "int8" -> {
                    val scale = spec["scale"]!!.jsonPrimitive.doubleOrNull!!.toFloat()
                    val raw = java.util.Base64.getDecoder().decode(spec["b64"]!!.jsonPrimitive.content)
                    require(raw.size == total)
                    FloatArray(total) { i -> raw[i].toFloat() * scale }
                }
                else -> error("Unsupported weight dtype $dtype")
            }
        }

        /** Pure IEEE-754 binary16 -> binary32 conversion (zero Android framework dependency). */
        internal fun halfBitsToFloat(hbits: Int): Float {
            val sign = (hbits and 0x8000) shl 16
            val exp = (hbits ushr 10) and 0x1F
            val mant = hbits and 0x03FF
            val bits = when (exp) {
                0 -> {
                    if (mant == 0) sign
                    else {
                        var m = mant
                        var e = -14 + 127
                        while ((m and 0x0400) == 0) {
                            m = m shl 1
                            e--
                        }
                        m = m and 0x03FF
                        sign or (e shl 23) or (m shl 13)
                    }
                }
                31 -> sign or 0x7F800000 or (mant shl 13)
                else -> sign or ((exp - 15 + 127) shl 23) or (mant shl 13)
            }
            return Float.fromBits(bits)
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

        private fun conv2dSilu(
            x: FloatArray,
            inC: Int,
            h: Int,
            w: Int,
            layer: ConvLayer
        ): Triple<FloatArray, Int, Int> {
            val outH = (h + 2 * layer.pad - layer.kH) / layer.stride + 1
            val outW = (w + 2 * layer.pad - layer.kW) / layer.stride + 1
            val out = FloatArray(layer.outC * outH * outW)
            val inPlane = h * w
            val outPlane = outH * outW
            val kArea = layer.kH * layer.kW
            val ocStride = inC * kArea

            for (oc in 0 until layer.outC) {
                val bias = layer.bias[oc]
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
                                    acc += layer.weights[wRow + kx] * x[inRow + ix]
                                }
                            }
                        }
                        out[outBaseOc + oy * outW + ox] = silu(acc)
                    }
                }
            }
            return Triple(out, outH, outW)
        }

        private fun adaptiveAvgPool(
            x: FloatArray,
            c: Int,
            h: Int,
            w: Int,
            outH: Int,
            outW: Int
        ): FloatArray {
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

        private fun linear(x: FloatArray, layer: LinearLayer): FloatArray {
            val out = FloatArray(layer.outDim)
            for (o in 0 until layer.outDim) {
                var sum = layer.bias[o]
                val base = o * layer.inDim
                for (i in 0 until layer.inDim) {
                    sum += layer.weights[base + i] * x[i]
                }
                out[o] = sum
            }
            return out
        }
    }
}
