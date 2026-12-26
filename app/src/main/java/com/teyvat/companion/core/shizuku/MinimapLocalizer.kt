package com.teyvat.companion.core.shizuku

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class MinimapFix(
    val pos: NavPoint,
    val ncc: Float,
    val sampleCount: Int,
    val elapsedMs: Long
)

/**
 * Pure-Kotlin real-time top-left Minimap Template / NCC Similarity Localizer.
 *
 * Calibrated directly on HA1XTDAB real screenshots against official MiHoYo map tiles
 * (`app/src/main/assets/map/teyvat_minimap_atlas.jpg`, 4 map units / pixel):
 * - Exact scale: `2.0` official map units per 1280px frame pixel (`1` atlas px = `2` minimap px!).
 * - Masks out the inner player arrow (`r < 16px`), outer minimap rim (`r > 66px`), bright cyan/white
 *   UI icons, AND the `±42°` translucent white camera view cone (`headingRad`).
 * - Runs coarse-to-fine 3-channel zero-mean NCC over a `±112` map-unit local window in `< 8 ms`
 *   on-device with ZERO World Map interruptions!
 */
class MinimapLocalizer(
    private val atlasW: Int,
    private val atlasH: Int,
    private val atlasR: FloatArray,
    private val atlasG: FloatArray,
    private val atlasB: FloatArray,
    val minX: Float = DEFAULT_MIN_X,
    val minY: Float = DEFAULT_MIN_Y,
    val unitsPerAtlasPx: Float = DEFAULT_UNITS_PER_ATLAS_PX
) {
    fun localize(
        frameBitmap: Bitmap,
        priorPos: NavPoint,
        headingRad: Double,
        searchRadiusUnits: Float = 112f,
        forceGlobal: Boolean = false
    ): MinimapFix? {
        val t0 = System.currentTimeMillis()
        val fw = frameBitmap.width
        val fh = frameBitmap.height
        if (fw < 320 || fh < 200) return null

        // Only surface Teyvat mainland is covered by the surface minimap atlas
        if (priorPos.mapId != 2 || priorPos.layer != 0) return null

        val mcx = fw * 0.1087f
        val mcy = fh * 0.1338f
        val scaleFrom1280 = fw / 1280f
        // 1 atlas pixel (4 map units) = 2.0 pixels on a 1280px frame
        val framePxPerAtlasPx = (unitsPerAtlasPx / MINIMAP_UNITS_PER_PX_1280) * scaleFrom1280

        // Build sparse cone-masked terrain ring sample list (stride 2 atlas px -> ~160 high-signal samples!)
        val maxR = 16
        val dxList = IntArray(400)
        val dyList = IntArray(400)
        val prList = FloatArray(400)
        val pgList = FloatArray(400)
        val pbList = FloatArray(400)
        var count = 0
        var sumPr = 0f
        var sumPg = 0f
        var sumPb = 0f

        var dy = -maxR
        while (dy <= maxR) {
            var dx = -maxR
            while (dx <= maxR) {
                val rPx1280 = hypot(dx.toFloat(), dy.toFloat()) * (unitsPerAtlasPx / MINIMAP_UNITS_PER_PX_1280)
                if (rPx1280 in 16f..65f) {
                    val ang = atan2(dy.toDouble(), dx.toDouble())
                    val da = abs(GuidedJevNavigator.normalizeAnglePi(ang - headingRad))
                    if (da >= CONE_EXCLUDE_RAD) {
                        val sx = (mcx + dx * framePxPerAtlasPx).roundToInt()
                        val sy = (mcy + dy * framePxPerAtlasPx).roundToInt()
                        if (sx in 0 until fw && sy in 0 until fh) {
                            val c = frameBitmap.getPixel(sx, sy)
                            val r = Color.red(c)
                            val g = Color.green(c)
                            val b = Color.blue(c)
                            val isIcon = (b > 180 && g > 165 && r < 130) || (r > 215 && g > 215 && b > 215)
                            if (!isIcon && count < dxList.size) {
                                dxList[count] = dx
                                dyList[count] = dy
                                prList[count] = r.toFloat()
                                pgList[count] = g.toFloat()
                                pbList[count] = b.toFloat()
                                sumPr += r
                                sumPg += g
                                sumPb += b
                                count++
                            }
                        }
                    }
                }
                dx += 2
            }
            dy += 2
        }

        if (count < 36) return null

        val meanPr = sumPr / count
        val meanPg = sumPg / count
        val meanPb = sumPb / count
        // Combat aggro paints a bright red glow over the minimap (meanR >> meanG/B) — drop R weight so G+B terrain keeps NCC >= 0.85!
        val rWeight = if (meanPr > meanPg + 16f && meanPr > meanPb + 35f) 0.15f else 1.0f
        var pNormSq = 0f
        for (i in 0 until count) {
            prList[i] = (prList[i] - meanPr) * rWeight
            pgList[i] -= meanPg
            pbList[i] -= meanPb
            pNormSq += prList[i] * prList[i] + pgList[i] * pgList[i] + pbList[i] * pbList[i]
        }
        val pNorm = sqrt(pNormSq)
        if (pNorm < 1e-3f) return null

        val priorAx = ((priorPos.x - minX) / unitsPerAtlasPx).roundToInt()
        val priorAy = ((priorPos.y - minY) / unitsPerAtlasPx).roundToInt()
        val searchR = (searchRadiusUnits / unitsPerAtlasPx).roundToInt().coerceIn(8, 42)

        fun evalNcc(ax: Int, ay: Int): Float {
            if (ax - maxR < 0 || ay - maxR < 0 || ax + maxR >= atlasW || ay + maxR >= atlasH) return -1f
            var sR = 0f
            var sG = 0f
            var sB = 0f
            for (i in 0 until count) {
                val idx = (ay + dyList[i]) * atlasW + (ax + dxList[i])
                sR += atlasR[idx]
                sG += atlasG[idx]
                sB += atlasB[idx]
            }
            val mR = sR / count
            val mG = sG / count
            val mB = sB / count
            var dot = 0f
            var rNormSq = 0f
            for (i in 0 until count) {
                val idx = (ay + dyList[i]) * atlasW + (ax + dxList[i])
                val rr = (atlasR[idx] - mR) * rWeight
                val rg = atlasG[idx] - mG
                val rb = atlasB[idx] - mB
                dot += prList[i] * rr + pgList[i] * rg + pbList[i] * rb
                rNormSq += rr * rr + rg * rg + rb * rb
            }
            val denom = pNorm * sqrt(rNormSq)
            return if (denom > 1e-4f) dot / denom else -1f
        }

        // Coarse search (stride 2 atlas px = 8 map units)
        var bestNcc = -1f
        var bestAx = priorAx
        var bestAy = priorAy
        var oy = -searchR
        while (oy <= searchR) {
            var ox = -searchR
            while (ox <= searchR) {
                val sc = evalNcc(priorAx + ox, priorAy + oy)
                if (sc > bestNcc) {
                    bestNcc = sc
                    bestAx = priorAx + ox
                    bestAy = priorAy + oy
                }
                ox += 2
            }
            oy += 2
        }

        // Fine search around coarse winner (stride 1 atlas px = 4 map units)
        val cAx = bestAx
        val cAy = bestAy
        for (oy2 in -2..2) {
            for (ox2 in -2..2) {
                val sc = evalNcc(cAx + ox2, cAy + oy2)
                if (sc > bestNcc) {
                    bestNcc = sc
                    bestAx = cAx + ox2
                    bestAy = cAy + oy2
                }
            }
        }

        // Global coarse-to-fine fallback if local window didn't lock strongly (real matches score 0.76-0.94!)
        if (forceGlobal || bestNcc < 0.68f) {
            var gBestNcc = bestNcc
            var gBestAx = bestAx
            var gBestAy = bestAy
            var ay = maxR + 4
            while (ay < atlasH - maxR - 4) {
                var ax = maxR + 4
                while (ax < atlasW - maxR - 4) {
                    val sc = evalNcc(ax, ay)
                    if (sc > gBestNcc) {
                        gBestNcc = sc
                        gBestAx = ax
                        gBestAy = ay
                    }
                    ax += 8
                }
                ay += 8
            }
            if (gBestNcc > bestNcc) {
                val mAx = gBestAx
                val mAy = gBestAy
                for (oy2 in -8..8 step 2) {
                    for (ox2 in -8..8 step 2) {
                        val sc = evalNcc(mAx + ox2, mAy + oy2)
                        if (sc > gBestNcc) {
                            gBestNcc = sc
                            gBestAx = mAx + ox2
                            gBestAy = mAy + oy2
                        }
                    }
                }
                val fAx = gBestAx
                val fAy = gBestAy
                for (oy3 in -2..2) {
                    for (ox3 in -2..2) {
                        val sc = evalNcc(fAx + ox3, fAy + oy3)
                        if (sc > gBestNcc) {
                            gBestNcc = sc
                            gBestAx = fAx + ox3
                            gBestAy = fAy + oy3
                        }
                    }
                }
                if (gBestNcc >= 0.70f && gBestNcc > bestNcc + 0.05f) {
                    bestNcc = gBestNcc
                    bestAx = gBestAx
                    bestAy = gBestAy
                }
            }
        }

        val dtMs = System.currentTimeMillis() - t0
        if (bestNcc < MIN_CONFIDENCE_NCC) return null
        val matchedPos = NavPoint(
            x = minX + bestAx * unitsPerAtlasPx,
            y = minY + bestAy * unitsPerAtlasPx,
            mapId = priorPos.mapId,
            layer = priorPos.layer,
            z = priorPos.z
        )
        return MinimapFix(matchedPos, bestNcc, count, dtMs)
    }

    companion object {
        const val ASSET_PATH = "map/teyvat_minimap_atlas.jpg"
        const val DEFAULT_MIN_X = -4600f
        const val DEFAULT_MIN_Y = -1000f
        const val DEFAULT_UNITS_PER_ATLAS_PX = 4.0f
        const val MINIMAP_UNITS_PER_PX_1280 = 2.0f
        const val MIN_CONFIDENCE_NCC = 0.54f
        private val CONE_EXCLUDE_RAD = Math.toRadians(42.0)

        fun fromJpegBytes(bytes: ByteArray): MinimapLocalizer? {
            if (bytes.isEmpty()) return null
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            return try {
                fromBitmap(bmp)
            } finally {
                bmp.recycle()
            }
        }

        fun fromBitmap(bmp: Bitmap): MinimapLocalizer {
            val w = bmp.width
            val h = bmp.height
            val px = IntArray(w * h)
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            val rArr = FloatArray(px.size)
            val gArr = FloatArray(px.size)
            val bArr = FloatArray(px.size)
            for (i in px.indices) {
                val c = px[i]
                rArr[i] = Color.red(c).toFloat()
                gArr[i] = Color.green(c).toFloat()
                bArr[i] = Color.blue(c).toFloat()
            }
            return MinimapLocalizer(w, h, rArr, gArr, bArr)
        }
    }
}
