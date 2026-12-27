package com.teyvat.companion.core.shizuku

import android.graphics.Bitmap
import android.graphics.Color
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

data class VisualTraversabilityV5Prediction(
    val traversability: VisualTraversabilityPrediction,
    val uncertainty: Float,
    val calibratedConfidence: Float
)

/**
 * Pure-Kotlin Android runtime for **Tiny-CNN V5 Multi-Frame 2D Visual Traversability & Calibration**
 * (`ml/train_tiny_cnn_v5.py`).
 *
 * Exact architectural mirror of `TinyVisualTraversabilityV5`:
 * - Input: `stackFrames` oldest-to-newest `48x28` RGB frames normalized to `[-1, 1]` -> `[3*K, 28, 48]` CHW.
 * - `Conv2d(3K -> c1, k=3, s=2, p=1) + BN + SiLU`
 * - `Conv2d(c1 -> c2, k=3, s=2, p=1) + BN + SiLU`
 * - `Conv2d(c2 -> c3, k=3, s=2, p=1) + BN + SiLU`
 * - `AdaptiveAvgPool2d(2, 3)` -> flatten
 * - `FC -> SiLU` -> `head_trav` (temperature-scaled sigmoid, 12D) + `head_log_var` (softplus uncertainty).
 */
class TinyVisualTraversabilityV5Net private constructor(
    val version: String,
    val stackFrames: Int,
    val inW: Int,
    val inH: Int,
    val temperature: Float,
    private val conv1: ConvBn2d,
    private val conv2: ConvBn2d,
    private val conv3: ConvBn2d,
    private val fc: Linear,
    private val headTrav: Linear,
    private val headLogVar: Linear
) {
    private val frameRing = ArrayDeque<FloatArray>()

    private class ConvBn2d(
        val outC: Int,
        val inC: Int,
        val k: Int,
        val stride: Int,
        val pad: Int,
        val w: FloatArray, // [outC, inC, k, k]
        val b: FloatArray,
        val bnWeight: FloatArray,
        val bnBias: FloatArray,
        val bnMean: FloatArray,
        val bnVar: FloatArray
    ) {
        fun forward(input: FloatArray, h: Int, wid: Int): Triple<FloatArray, Int, Int> {
            val outH = (h + 2 * pad - k) / stride + 1
            val outW = (wid + 2 * pad - k) / stride + 1
            val out = FloatArray(outC * outH * outW)
            for (oc in 0 until outC) {
                val scale = bnWeight[oc] / sqrt(bnVar[oc] + 1e-5f)
                val shift = bnBias[oc] - bnMean[oc] * scale
                val ocBase = oc * outH * outW
                val wOcBase = oc * inC * k * k
                for (oy in 0 until outH) {
                    val iyBase = oy * stride - pad
                    for (ox in 0 until outW) {
                        val ixBase = ox * stride - pad
                        var sum = b[oc]
                        for (ic in 0 until inC) {
                            val inBase = ic * h * wid
                            val wIcBase = wOcBase + ic * k * k
                            for (ky in 0 until k) {
                                val iy = iyBase + ky
                                if (iy < 0 || iy >= h) continue
                                val inRow = inBase + iy * wid
                                val wRow = wIcBase + ky * k
                                for (kx in 0 until k) {
                                    val ix = ixBase + kx
                                    if (ix < 0 || ix >= wid) continue
                                    sum += w[wRow + kx] * input[inRow + ix]
                                }
                            }
                        }
                        val bn = sum * scale + shift
                        out[ocBase + oy * outW + ox] = silu(bn)
                    }
                }
            }
            return Triple(out, outH, outW)
        }
    }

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

    fun resetHistory() {
        frameRing.clear()
    }

    /** Stateful live-frame prediction maintaining the rolling `stackFrames` CHW ring buffer. */
    fun predictBitmap(bitmap: Bitmap): VisualTraversabilityV5Prediction {
        val scaled = if (bitmap.width == inW && bitmap.height == inH) {
            bitmap
        } else {
            Bitmap.createScaledBitmap(bitmap, inW, inH, true)
        }
        val frameChw = FloatArray(3 * inH * inW)
        try {
            val px = IntArray(inW * inH)
            scaled.getPixels(px, 0, inW, 0, 0, inW, inH)
            val plane = inH * inW
            for (i in px.indices) {
                val c = px[i]
                frameChw[i] = Color.red(c) / 127.5f - 1f
                frameChw[plane + i] = Color.green(c) / 127.5f - 1f
                frameChw[2 * plane + i] = Color.blue(c) / 127.5f - 1f
            }
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
        frameRing.addLast(frameChw)
        while (frameRing.size > stackFrames) frameRing.removeFirst()

        val plane3 = 3 * inH * inW
        val stacked = FloatArray(stackFrames * plane3)
        // Repeat oldest available frame until buffer fills (no zero-frame black flash on cold start)
        val first = frameRing.first()
        for (fIdx in 0 until stackFrames) {
            val src = if (fIdx < stackFrames - frameRing.size) first else frameRing.elementAt(fIdx - (stackFrames - frameRing.size))
            src.copyInto(stacked, fIdx * plane3)
        }
        return predictStackedChw(stacked)
    }

    /** Stateless exact forward pass on `[3*stackFrames, inH, inW]` CHW float tensor for parity tests. */
    fun predictStackedChw(chw: FloatArray): VisualTraversabilityV5Prediction {
        val t0 = System.currentTimeMillis()
        require(chw.size == stackFrames * 3 * inH * inW) { "Expected ${stackFrames * 3 * inH * inW} floats, got ${chw.size}" }
        val (h1, h1H, h1W) = conv1.forward(chw, inH, inW)
        val (h2, h2H, h2W) = conv2.forward(h1, h1H, h1W)
        val (h3, h3H, h3W) = conv3.forward(h2, h2H, h2W)
        val pooled = adaptiveAvgPool2d(h3, conv3.outC, h3H, h3W, outH = 2, outW = 3)

        val fcRaw = fc.forward(pooled)
        val fcAct = FloatArray(fcRaw.size) { silu(fcRaw[it]) }

        val temp = temperature.coerceIn(0.25f, 4.0f)
        val travRaw = headTrav.forward(fcAct)
        val trav = FloatArray(12) { i -> sigmoid(travRaw[i] / temp) }
        val rawLogVar = headLogVar.forward(fcAct)[0]
        val uncertainty = softplus(rawLogVar)
        val confidence = (1f / (1f + uncertainty)).coerceIn(0.05f, 0.99f)

        val pred = VisualTraversabilityPrediction(
            sectorOpenness = FloatArray(7) { trav[it] },
            groundWalkable = trav[7],
            deadWallRisk = trav[8],
            dropoffRisk = trav[9],
            waterAheadRisk = trav[10],
            climbableLedgeScore = trav[11],
            inferMs = (System.currentTimeMillis() - t0).coerceAtLeast(0L)
        )
        return VisualTraversabilityV5Prediction(pred, uncertainty, confidence)
    }

    companion object {
        private fun silu(v: Float): Float = v / (1f + exp(-v.coerceIn(-40f, 40f)))
        private fun sigmoid(v: Float): Float = 1f / (1f + exp(-v.coerceIn(-40f, 40f)))
        private fun softplus(v: Float): Float = if (v > 20f) v else ln(1f + exp(v.coerceIn(-40f, 20f)))

        private fun adaptiveAvgPool2d(x: FloatArray, channels: Int, inH: Int, inW: Int, outH: Int, outW: Int): FloatArray {
            val out = FloatArray(channels * outH * outW)
            for (c in 0 until channels) {
                val cIn = c * inH * inW
                val cOut = c * outH * outW
                for (oh in 0 until outH) {
                    val hStart = (oh * inH) / outH
                    val hEnd = ((oh + 1) * inH + outH - 1) / outH
                    for (ow in 0 until outW) {
                        val wStart = (ow * inW) / outW
                        val wEnd = ((ow + 1) * inW + outW - 1) / outW
                        var sum = 0f
                        var cnt = 0
                        for (ih in hStart until hEnd) {
                            val row = cIn + ih * inW
                            for (iw in wStart until wEnd) {
                                sum += x[row + iw]
                                cnt++
                            }
                        }
                        out[cOut + oh * outW + ow] = if (cnt > 0) sum / cnt else 0f
                    }
                }
            }
            return out
        }

        private fun parseFlatFloats(arr: JsonArray): FloatArray {
            val out = mutableListOf<Float>()
            fun flatten(a: JsonArray) {
                for (el in a) if (el is JsonArray) flatten(el) else out.add(el.jsonPrimitive.float)
            }
            flatten(arr)
            return out.toFloatArray()
        }

        private fun parseConvBn(obj: JsonObject): ConvBn2d {
            val b = parseFlatFloats(obj["b"]!!.jsonArray)
            val w = parseFlatFloats(obj["w"]!!.jsonArray)
            val k = obj["k"]?.jsonPrimitive?.int ?: 3
            val stride = obj["stride"]?.jsonPrimitive?.int ?: 2
            val pad = obj["pad"]?.jsonPrimitive?.int ?: 1
            val outC = b.size
            val inC = w.size / (outC * k * k).coerceAtLeast(1)
            return ConvBn2d(
                outC = outC, inC = inC, k = k, stride = stride, pad = pad,
                w = w, b = b,
                bnWeight = parseFlatFloats(obj["bn_w"]!!.jsonArray),
                bnBias = parseFlatFloats(obj["bn_b"]!!.jsonArray),
                bnMean = parseFlatFloats(obj["bn_mean"]!!.jsonArray),
                bnVar = parseFlatFloats(obj["bn_var"]!!.jsonArray)
            )
        }

        private fun parseLinear(obj: JsonObject): Linear {
            val b = parseFlatFloats(obj["b"]!!.jsonArray)
            val w = parseFlatFloats(obj["w"]!!.jsonArray)
            val outDim = b.size
            val inDim = w.size / outDim.coerceAtLeast(1)
            return Linear(outDim, inDim, w, b)
        }

        fun fromJson(rawJson: String): TinyVisualTraversabilityV5Net {
            val root = Json.parseToJsonElement(rawJson).jsonObject
            val version = root["version"]?.jsonPrimitive?.content ?: "tiny-cnn-v5"
            val stackFrames = root["stack_frames"]?.jsonPrimitive?.int ?: 3
            val inW = root["in_w"]?.jsonPrimitive?.int ?: 48
            val inH = root["in_h"]?.jsonPrimitive?.int ?: 28
            val temp = root["temperature"]?.jsonPrimitive?.float ?: 1f
            val w = root["weights"]!!.jsonObject
            return TinyVisualTraversabilityV5Net(
                version = version,
                stackFrames = stackFrames,
                inW = inW,
                inH = inH,
                temperature = temp,
                conv1 = parseConvBn(w["conv1"]!!.jsonObject),
                conv2 = parseConvBn(w["conv2"]!!.jsonObject),
                conv3 = parseConvBn(w["conv3"]!!.jsonObject),
                fc = parseLinear(w["fc"]!!.jsonObject),
                headTrav = parseLinear(w["head_trav"]!!.jsonObject),
                headLogVar = parseLinear(w["head_log_var"]!!.jsonObject)
            )
        }
    }
}
