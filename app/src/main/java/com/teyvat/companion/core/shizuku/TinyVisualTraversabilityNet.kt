package com.teyvat.companion.core.shizuku

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.exp

/**
 * Output of [TinyVisualTraversabilityNet] (distilled from Depth-Anything-V2-Small on Colab T4
 * across real Genshin Impact gameplay screenshots).
 *
 * Gives Jev genuine 3D geometric perception (7-sector forward corridor depth, walkable ground
 * slope, vertical dead-wall risk, and cliff drop-off risk) in < 4ms on Android CPU.
 */
data class VisualTraversabilityPrediction(
    /** 7 horizontal azimuth sectors (-55°, -37°, -18°, 0°, +18°, +37°, +55°): 0 = close wall, 1 = deep open corridor. */
    val sectorOpenness: FloatArray,
    /** 0..1 score for smooth walkable ground/trail immediately ahead of character. */
    val groundWalkable: Float,
    /** 0..1 probability of facing a close vertical rock wall / cliff / obstacle (globally depth-calibrated in v2!). */
    val deadWallRisk: Float,
    /** 0..1 probability of a steep downward cliff edge immediately ahead. */
    val dropoffRisk: Float,
    /** 0..1 probability of open lake/bay water immediately ahead (v2 head #10 — prevents stepping into lakes!). */
    val waterAheadRisk: Float = 0f,
    /** 0..1 score for a short climbable/jumpable ledge ahead (v2 head #11). */
    val climbableLedgeScore: Float = 0f,
    val inferMs: Long = 0L
) {
    val centerOpenness: Float
        get() = (sectorOpenness[2] + sectorOpenness[3] + sectorOpenness[4]) / 3f

    val leftOpenness: Float
        get() = (sectorOpenness[0] + sectorOpenness[1] + sectorOpenness[2]) / 3f

    val rightOpenness: Float
        get() = (sectorOpenness[4] + sectorOpenness[5] + sectorOpenness[6]) / 3f

    /**
     * Returns the index (0..6) of the clearest 3D navigable corridor.
     */
    fun bestCorridorSector(): Int {
        var bestIdx = 3
        var bestVal = Float.NEGATIVE_INFINITY
        for (i in 0 until 7) {
            if (sectorOpenness[i] > bestVal) {
                bestVal = sectorOpenness[i]
                bestIdx = i
            }
        }
        return bestIdx
    }

    /**
     * Smooth, continuous goal-weighted Soft-Centroid steering azimuth in [-1, +1]
     * (-1 = far left -55°, 0 = straight ahead, +1 = far right +55°).
     *
     * Replaces hard argmax so nearly-equal left/right openness NEVER causes violent -1 <-> +1
     * camera flipping (S-curve wobble).
     */
    fun bestCorridorSteerNorm(preferredAzimuthNorm: Float = 0f): Float {
        val pref = preferredAzimuthNorm.coerceIn(-1f, 1f)
        val logits = FloatArray(7)
        var maxLogit = Float.NEGATIVE_INFINITY
        for (i in 0 until 7) {
            val az = (i - 3) / 3f
            val score = sectorOpenness[i] * 5.0f - 0.85f * kotlin.math.abs(az - pref)
            logits[i] = score
            if (score > maxLogit) maxLogit = score
        }
        var sumW = 0f
        var weightedAz = 0f
        for (i in 0 until 7) {
            val w = exp((logits[i] - maxLogit).coerceIn(-20f, 0f))
            sumW += w
            weightedAz += w * ((i - 3) / 3f)
        }
        val steer = if (sumW > 1e-6f) (weightedAz / sumW).coerceIn(-1f, 1f) else 0f
        // Do not steer into a closed gap between two open corridors.
        if (kotlin.math.abs(steer) < 0.25f && sectorOpenness[3] < 0.25f) {
            val best = logits.indices.maxByOrNull { logits[it] } ?: 3
            if (sectorOpenness[best] >= 0.50f) return (best - 3) / 3f
        }
        return steer
    }

    /**
     * Maps 7 CNN sectors onto the 5 legacy clear-sector slots [farL, L, C, R, farR].
     */
    fun toFiveSectors(): FloatArray = floatArrayOf(
        sectorOpenness[0],
        0.5f * (sectorOpenness[1] + sectorOpenness[2]),
        sectorOpenness[3],
        0.5f * (sectorOpenness[4] + sectorOpenness[5]),
        sectorOpenness[6]
    )

    fun summary(): String = String.format(
        java.util.Locale.US,
        "3D-CNN open=[%.2f,%.2f,%.2f,%.2f,%.2f,%.2f,%.2f] walk=%.2f wall=%.2f drop=%.2f (%dms)",
        sectorOpenness[0], sectorOpenness[1], sectorOpenness[2], sectorOpenness[3],
        sectorOpenness[4], sectorOpenness[5], sectorOpenness[6],
        groundWalkable, deadWallRisk, dropoffRisk, inferMs
    )
}

/**
 * Pure-Kotlin Conv2D Tiny-CNN (~17.8k params, ~0.5M MACs, < 4ms on Android CPU) distilled from
 * Depth-Anything-V2-Small on Colab Tesla T4 GPU.
 *
 * Replaces fragile RGB-only sky/dirt heuristics with learned 3D traversability perception so
 * Jev can see unmapped ground trails, shaded stone paths, narrow passes, and vertical rock walls.
 */
class TinyVisualTraversabilityNet private constructor(
    val version: String,
    val valMae: Float,
    val corridorAccPm1: Float,
    private val conv1W: FloatArray,
    private val conv1B: FloatArray,
    private val conv2W: FloatArray,
    private val conv2B: FloatArray,
    private val conv3W: FloatArray,
    private val conv3B: FloatArray,
    private val projW: FloatArray,
    private val projB: FloatArray,
    private val fc1W: FloatArray,
    private val fc1B: FloatArray,
    private val fc2W: FloatArray,
    private val fc2B: FloatArray
) {
    /**
     * Predicts 3D traversability directly from an Android [Bitmap] (playable 3D viewport crop).
     */
    fun predict(bitmap: Bitmap): VisualTraversabilityPrediction {
        val t0 = System.currentTimeMillis()
        val w = bitmap.width
        val h = bitmap.height
        val x0 = (w * 0.12f).toInt().coerceIn(0, w - 1)
        val x1 = (w * 0.88f).toInt().coerceIn(x0 + 1, w)
        val y0 = (h * 0.10f).toInt().coerceIn(0, h - 1)
        val y1 = (h * 0.88f).toInt().coerceIn(y0 + 1, h)
        val cw = (x1 - x0).coerceAtLeast(1)
        val ch = (y1 - y0).coerceAtLeast(1)

        // Sample 32x20 CHW tensor normalized to [-1, 1] directly without intermediate Bitmap alloc
        val input = FloatArray(3 * IN_H * IN_W)
        val planeSize = IN_H * IN_W
        for (iy in 0 until IN_H) {
            val sy = (y0 + ((iy + 0.5f) * ch / IN_H).toInt()).coerceIn(0, h - 1)
            val rowBase = iy * IN_W
            for (ix in 0 until IN_W) {
                val sx = (x0 + ((ix + 0.5f) * cw / IN_W).toInt()).coerceIn(0, w - 1)
                val c = bitmap.getPixel(sx, sy)
                val idx = rowBase + ix
                input[idx] = (Color.red(c) / 127.5f) - 1f
                input[planeSize + idx] = (Color.green(c) / 127.5f) - 1f
                input[2 * planeSize + idx] = (Color.blue(c) / 127.5f) - 1f
            }
        }
        return predictFromTensor(input, t0)
    }

    /**
     * Predicts directly from a pre-extracted [3 x 20 x 32] CHW float array in [-1, 1]
     * (useful for fast pure-JVM unit tests without Android Bitmap).
     */
    fun predictFromTensor(
        inputChw: FloatArray,
        startMs: Long = System.currentTimeMillis()
    ): VisualTraversabilityPrediction {
        require(inputChw.size == 3 * IN_H * IN_W) {
            "Expected ${3 * IN_H * IN_W} floats, got ${inputChw.size}"
        }
        val h1 = conv2dRelu(inputChw, 3, IN_H, IN_W, conv1W, conv1B, 16, stride = 2) // 16 x 10 x 16
        val h2 = conv2dRelu(h1, 16, 10, 16, conv2W, conv2B, 24, stride = 2)           // 24 x 5 x 8
        val h3 = conv2dRelu(h2, 24, 5, 8, conv3W, conv3B, 32, stride = 1)             // 32 x 5 x 8
        val hp = conv1x1Relu(h3, 32, 5, 8, projW, projB, 8)                           // 8 x 5 x 8

        // Pool vertically into 2 bands: top-mid (rows 0..2) and ground (rows 3..4) -> 128 floats
        val pooled = FloatArray(128)
        for (c in 0 until 8) {
            val cOff = c * 40
            for (x in 0 until 8) {
                val topAvg = (hp[cOff + x] + hp[cOff + 8 + x] + hp[cOff + 16 + x]) / 3f
                val botAvg = (hp[cOff + 24 + x] + hp[cOff + 32 + x]) * 0.5f
                pooled[c * 8 + x] = topAvg
                pooled[64 + c * 8 + x] = botAvg
            }
        }

        // fc1: 128 -> 48 + SiLU
        val fc1Out = FloatArray(48)
        for (o in 0 until 48) {
            var acc = fc1B[o]
            val wOff = o * 128
            for (i in 0 until 128) acc += fc1W[wOff + i] * pooled[i]
            fc1Out[o] = acc / (1f + exp(-acc))
        }

        // fc2: 48 -> outDim (10 in v1, 12 in v2) + Sigmoid
        val outDim = fc2B.size.coerceAtLeast(10)
        val out = FloatArray(outDim)
        for (o in 0 until outDim) {
            var acc = fc2B[o]
            val wOff = o * 48
            for (i in 0 until 48) acc += fc2W[wOff + i] * fc1Out[i]
            out[o] = (1f / (1f + exp(-acc))).coerceIn(0f, 1f)
        }

        val sectors = FloatArray(7) { out[it] }
        return VisualTraversabilityPrediction(
            sectorOpenness = sectors,
            groundWalkable = out[7],
            deadWallRisk = out[8],
            dropoffRisk = out[9],
            waterAheadRisk = if (outDim > 10) out[10] else 0f,
            climbableLedgeScore = if (outDim > 11) out[11] else 0f,
            inferMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
        )
    }

    private fun conv2dRelu(
        inp: FloatArray,
        inC: Int,
        inH: Int,
        inW: Int,
        w: FloatArray,
        b: FloatArray,
        outC: Int,
        stride: Int
    ): FloatArray {
        val outH = (inH + stride - 1) / stride
        val outW = (inW + stride - 1) / stride
        val out = FloatArray(outC * outH * outW)
        val inPlane = inH * inW
        val outPlane = outH * outW
        val ocStrideW = inC * 9

        for (oc in 0 until outC) {
            val bias = b[oc]
            val wOcBase = oc * ocStrideW
            val outOcBase = oc * outPlane
            for (oy in 0 until outH) {
                val iyCenter = oy * stride
                val outRowBase = outOcBase + oy * outW
                for (ox in 0 until outW) {
                    val ixCenter = ox * stride
                    var acc = bias
                    for (ic in 0 until inC) {
                        val inIcBase = ic * inPlane
                        val wIcBase = wOcBase + ic * 9
                        for (ky in -1..1) {
                            val iy = iyCenter + ky
                            if (iy < 0 || iy >= inH) continue
                            val inRow = inIcBase + iy * inW
                            val wRow = wIcBase + (ky + 1) * 3
                            for (kx in -1..1) {
                                val ix = ixCenter + kx
                                if (ix < 0 || ix >= inW) continue
                                acc += inp[inRow + ix] * w[wRow + kx + 1]
                            }
                        }
                    }
                    out[outRowBase + ox] = if (acc > 0f) acc else 0f
                }
            }
        }
        return out
    }

    private fun conv1x1Relu(
        inp: FloatArray,
        inC: Int,
        h: Int,
        w: Int,
        weights: FloatArray,
        bias: FloatArray,
        outC: Int
    ): FloatArray {
        val plane = h * w
        val out = FloatArray(outC * plane)
        for (oc in 0 until outC) {
            val bVal = bias[oc]
            val wBase = oc * inC
            val oBase = oc * plane
            for (p in 0 until plane) {
                var acc = bVal
                for (ic in 0 until inC) {
                    acc += inp[ic * plane + p] * weights[wBase + ic]
                }
                out[oBase + p] = if (acc > 0f) acc else 0f
            }
        }
        return out
    }

    companion object {
        const val ASSET_PATH = "models/jev_visual_traversability_cnn.json"
        const val IN_W = 32
        const val IN_H = 20

        private val parser = Json { ignoreUnknownKeys = true }

        fun loadFromAssets(context: Context): TinyVisualTraversabilityNet? {
            return runCatching {
                context.assets.open(ASSET_PATH).bufferedReader().use { it.readText() }
            }.getOrNull()?.let { fromJson(it) }
        }

        fun fromJson(jsonText: String): TinyVisualTraversabilityNet? = runCatching {
            val root = parser.parseToJsonElement(jsonText).jsonObject
            val version = root["version"]?.jsonPrimitive?.content ?: "jev-visual-3d-cnn-v1"
            val valMae = root["val_mae"]?.jsonPrimitive?.floatOrNull ?: 0f
            val acc = root["corridor_acc_pm1"]?.jsonPrimitive?.floatOrNull ?: 0f
            val layers = root["layers"]?.jsonObject ?: return null

            fun arr(key: String): FloatArray {
                val ja = layers[key]?.jsonArray ?: error("Missing $key")
                return FloatArray(ja.size) { i -> ja[i].jsonPrimitive.doubleOrNull?.toFloat() ?: 0f }
            }

            TinyVisualTraversabilityNet(
                version = version,
                valMae = valMae,
                corridorAccPm1 = acc,
                conv1W = arr("conv1_w"),
                conv1B = arr("conv1_b"),
                conv2W = arr("conv2_w"),
                conv2B = arr("conv2_b"),
                conv3W = arr("conv3_w"),
                conv3B = arr("conv3_b"),
                projW = arr("proj_w"),
                projB = arr("proj_b"),
                fc1W = arr("fc1_w"),
                fc1B = arr("fc1_b"),
                fc2W = arr("fc2_w"),
                fc2B = arr("fc2_b")
            )
        }.getOrNull()
    }
}
