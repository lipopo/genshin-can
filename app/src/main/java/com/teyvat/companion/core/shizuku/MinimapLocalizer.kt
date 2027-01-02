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
    val elapsedMs: Long,
    /** Optional shadow measurement. Never replaces the authoritative grid fix. */
    val shadowPeak: NavPoint? = null
)

/** Vertex of the parabola through three NCC scores, in atlas pixels. */
internal fun nccPeakOffset(left: Float, center: Float, right: Float): Float? {
    if (center !in .75f..1.001f || left !in -.999f..center || right !in -.999f..center) return null
    val curvature = (center - left) + (center - right)
    if (curvature < .01f) return null
    return ((right - left) / (2f * curvature)).coerceIn(-.5f, .5f)
}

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
    internal val worldMap = WorldMapRegistration(atlasW, atlasH, atlasR, atlasG, atlasB, minX, minY, unitsPerAtlasPx)
    internal var extraTiles: GatherAtlas? = null
    internal fun fillOverview(minColX: Int, minRowY: Int, w: Int, r: FloatArray, g: FloatArray, b: FloatArray) {
        for (j in r.indices) {
            val x = ((minColX + j%w*32 - minX)/unitsPerAtlasPx).roundToInt()
            val y = ((minRowY + j/w*32 - minY)/unitsPerAtlasPx).roundToInt()
            if (x !in 0 until atlasW || y !in 0 until atlasH) continue
            val i = y*atlasW+x
            r[j] = atlasR[i]
            g[j] = atlasG[i]
            b[j] = atlasB[i]
        }
    }
    internal fun region(p: NavPoint): MinimapLocalizer {
        if (p.x in minX+160f..minX+atlasW*unitsPerAtlasPx-160f &&
            p.y in minY+160f..minY+atlasH*unitsPerAtlasPx-160f) return this
        return extraTiles?.around(p, this) ?: this
    }

    internal fun renderExtendedTilePatch(worldX: Float, worldY: Float): GatherAtlas.TilePatch? =
        extraTiles?.renderTilePatch(worldX, worldY)

    fun localize(
        frameBitmap: Bitmap,
        priorPos: NavPoint,
        headingRad: Double,
        searchRadiusUnits: Float = 112f,
        forceGlobal: Boolean = false,
        localOnly: Boolean = false,
        measurePeak: Boolean = false
    ): MinimapFix? {
        val t0 = System.currentTimeMillis()
        val fw = frameBitmap.width
        val fh = frameBitmap.height
        if (fw < 320 || fh < 200) return null

        // Only surface Teyvat mainland is covered by the surface minimap atlas
        if (priorPos.mapId != 2 || priorPos.layer != 0) return null
        val area = region(priorPos)
        if (area !== this) return area.localize(frameBitmap, priorPos, headingRad, searchRadiusUnits, forceGlobal, localOnly, measurePeak)

        // Auto-calibrate exact minimap center from the bright cyan player arrow centroid across
        // 16:9 / 16:10 / 20:9 aspect ratios and Touch vs Gamepad HUD offsets!
        val (mcx, mcy) = detectMinimapCenter(frameBitmap, fw, fh)
        val baseScaleFrom1280 = fw / 1280f
        val heightScaleFrom800 = fh / 800f
        // Primary scale uses calibrated wilderness 1.0x width scale (fast path: < 8ms).
        // If wilderness NCC < 0.72f, probe aspect-ratio fallback and major-city zoom levels
        // (Genshin zooms the minimap ~3.0x inside Mondstadt/Liyue/Inazuma/Sumeru/Fontaine cities
        // and ~2.0x near city gates/villages).
        val secondaryScale = if (abs(baseScaleFrom1280 - heightScaleFrom800) > 0.04f) {
            heightScaleFrom800
        } else {
            baseScaleFrom1280 * 0.92f
        }
        val candidates = if (abs(baseScaleFrom1280 - heightScaleFrom800) > 0.04f || !forceGlobal) {
            arrayOf(
                baseScaleFrom1280 to 1.0f,
                secondaryScale to 1.0f,
                baseScaleFrom1280 to 3.0f,
                baseScaleFrom1280 to 2.0f
            )
        } else {
            arrayOf(
                baseScaleFrom1280 to 1.0f,
                baseScaleFrom1280 to 3.0f,
                baseScaleFrom1280 to 2.0f
            )
        }

        var overallBest: MinimapFix? = null
        for ((idx, cand) in candidates.withIndex()) {
            val (scaleVal, zoomFactor) = cand
            val fix = localizeAtScale(
                frameBitmap = frameBitmap,
                fw = fw,
                fh = fh,
                mcx = mcx,
                mcy = mcy,
                scaleVal = scaleVal,
                zoomFactor = zoomFactor,
                priorPos = priorPos,
                headingRad = headingRad,
                searchRadiusUnits = searchRadiusUnits,
                forceGlobal = forceGlobal,
                localOnly = localOnly,
                measurePeak = measurePeak,
                t0 = t0
            )
            if (fix != null && (overallBest == null || fix.ncc > overallBest.ncc)) {
                overallBest = fix
            }
            // Fast path: strong wilderness lock skips secondary & city-zoom sweeps
            if (zoomFactor == 1.0f && overallBest != null && overallBest.ncc >= 0.72f) break
            if (zoomFactor >= 2.5f && overallBest != null && overallBest.ncc >= 0.78f) break
        }
        // If a nearby cyan Statue of the Seven / Waypoint icon pulled detectMinimapCenter() off-center
        // and degraded NCC < 0.72, probe the canonical uncorrupted HUD center at 1.0x wilderness scale.
        if (overallBest == null || overallBest.ncc < 0.72f) {
            val canonX = fw * 0.1098f
            val canonY = fh * 0.1288f
            if (hypot(mcx - canonX, mcy - canonY) > 2.5f) {
                val canonFix = localizeAtScale(
                    frameBitmap = frameBitmap,
                    fw = fw,
                    fh = fh,
                    mcx = canonX,
                    mcy = canonY,
                    scaleVal = baseScaleFrom1280,
                    zoomFactor = 1.0f,
                    priorPos = priorPos,
                    headingRad = headingRad,
                    searchRadiusUnits = searchRadiusUnits,
                    forceGlobal = forceGlobal,
                    localOnly = localOnly,
                    measurePeak = measurePeak,
                    t0 = t0
                )
                if (canonFix != null && (overallBest == null || canonFix.ncc > overallBest.ncc)) {
                    overallBest = canonFix
                }
            }
        }
        if (forceGlobal && (overallBest == null || overallBest.ncc < 0.65f)) {
            val extFix = extraTiles?.globalSearchMinimap(this, frameBitmap, headingRad)
            if (extFix != null && (overallBest == null || extFix.ncc > overallBest.ncc)) {
                overallBest = extFix
            }
        }
        return overallBest
    }

    private fun detectMinimapCenter(frameBitmap: Bitmap, fw: Int, fh: Int): Pair<Float, Float> {
        val defaultX = fw * 0.1087f
        val defaultY = fh * 0.1338f
        fun scanBox(x0: Int, x1: Int, y0: Int, y1: Int): Pair<Float, Float>? {
            var sumX = 0L
            var sumY = 0L
            var hits = 0
            var y = y0
            while (y < y1) {
                var x = x0
                while (x < x1) {
                    val c = frameBitmap.getPixel(x, y)
                    val r = Color.red(c)
                    val g = Color.green(c)
                    val b = Color.blue(c)
                    if (b > 195 && g > 180 && r < 115 && (b - r) > 90) {
                        sumX += x
                        sumY += y
                        hits++
                    }
                    x += 2
                }
                y += 2
            }
            if (hits < 8) return null
            val cx = sumX.toFloat() / hits
            val cy = sumY.toFloat() / hits
            return if (hypot(cx - defaultX, cy - defaultY) <= fw * 0.032f) cx to cy else null
        }
        // First scan a tight core around the player arrow so nearby cyan Statue/Waypoint icons
        // inside the minimap circle cannot drag the centroid off-center.
        val tight = scanBox(
            (fw * 0.092f).toInt().coerceIn(0, fw - 1),
            (fw * 0.128f).toInt().coerceIn(1, fw),
            (fh * 0.112f).toInt().coerceIn(0, fh - 1),
            (fh * 0.150f).toInt().coerceIn(1, fh)
        )
        if (tight != null) return tight
        return scanBox(
            (fw * 0.065f).toInt().coerceIn(0, fw - 1),
            (fw * 0.155f).toInt().coerceIn(1, fw),
            (fh * 0.080f).toInt().coerceIn(0, fh - 1),
            (fh * 0.200f).toInt().coerceIn(1, fh)
        ) ?: (defaultX to defaultY)
    }

    private fun localizeAtScale(
        frameBitmap: Bitmap,
        fw: Int,
        fh: Int,
        mcx: Float,
        mcy: Float,
        scaleVal: Float,
        zoomFactor: Float,
        priorPos: NavPoint,
        headingRad: Double,
        searchRadiusUnits: Float,
        forceGlobal: Boolean,
        localOnly: Boolean,
        measurePeak: Boolean,
        t0: Long
    ): MinimapFix? {
        // 1 atlas pixel (4 map units) = 2.0 * zoomFactor pixels on a 1280px frame
        val atlasPxTo1280Px = (unitsPerAtlasPx / MINIMAP_UNITS_PER_PX_1280) * zoomFactor
        val framePxPerAtlasPx = atlasPxTo1280Px * scaleVal

        // Build sparse cone-masked terrain ring sample list
        val maxR = kotlin.math.floor(65f / atlasPxTo1280Px).toInt().coerceIn(7, 32)
        val sampleStep = if (zoomFactor >= 1.6f) 1 else 2
        val isCityZoom = zoomFactor >= 1.6f
        val dxList = IntArray(900)
        val dyList = IntArray(900)
        val prList = FloatArray(900)
        val pgList = FloatArray(900)
        val pbList = FloatArray(900)
        val plList = FloatArray(900)
        var count = 0
        var sumPr = 0f
        var sumPg = 0f
        var sumPb = 0f
        var sumPl = 0f

        var dy = -maxR
        while (dy <= maxR) {
            var dx = -maxR
            while (dx <= maxR) {
                val rPx1280 = hypot(dx.toFloat(), dy.toFloat()) * atlasPxTo1280Px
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
                            val cMax = maxOf(r, g, b)
                            val cMin = minOf(r, g, b)
                            fun isBrightIconCore(pxVal: Int): Boolean {
                                val pr = Color.red(pxVal)
                                val pg = Color.green(pxVal)
                                val pb = Color.blue(pxVal)
                                return (pb > 180 && pg > 165 && pr < 130) ||
                                    (pr > 205 && pg > 205 && pb > 205) ||
                                    (pr > 188 && pg > 152 && pb < 112 && (pr - pb) > 75)
                            }
                            // Mask bright cyan/white/gold UI icons, their 5px dark drop-shadow halos
                            // (Statue of the Seven / Waypoint / Boss badges), black rim border, and
                            // dark-grey city shop badges so nearby icons never degrade terrain NCC.
                            val halo = (4.5f * scaleVal).roundToInt().coerceAtLeast(3)
                            val nearIconHalo = (sx - halo >= 0 && isBrightIconCore(frameBitmap.getPixel(sx - halo, sy))) ||
                                (sx + halo < fw && isBrightIconCore(frameBitmap.getPixel(sx + halo, sy))) ||
                                (sy - halo >= 0 && isBrightIconCore(frameBitmap.getPixel(sx, sy - halo))) ||
                                (sy + halo < fh && isBrightIconCore(frameBitmap.getPixel(sx, sy + halo))) ||
                                (sx - halo >= 0 && sy - halo >= 0 && isBrightIconCore(frameBitmap.getPixel(sx - halo, sy - halo))) ||
                                (sx + halo < fw && sy + halo < fh && isBrightIconCore(frameBitmap.getPixel(sx + halo, sy + halo)))
                            val isIcon = isBrightIconCore(c) ||
                                nearIconHalo ||
                                (r < 20 && g < 20 && b < 20) ||
                                (isCityZoom && cMax < 95 && (cMax - cMin) < 18)
                            if (!isIcon && count < dxList.size) {
                                val lum = 0.299f * r + 0.587f * g + 0.114f * b
                                dxList[count] = dx
                                dyList[count] = dy
                                prList[count] = r.toFloat()
                                pgList[count] = g.toFloat()
                                pbList[count] = b.toFloat()
                                plList[count] = lum
                                sumPr += r
                                sumPg += g
                                sumPb += b
                                sumPl += lum
                                count++
                            }
                        }
                    }
                }
                dx += sampleStep
            }
            dy += sampleStep
        }

        if (count < 36) return null

        val meanPr = sumPr / count
        val meanPg = sumPg / count
        val meanPb = sumPb / count
        val meanPl = sumPl / count
        // Combat aggro paints a bright red glow over the minimap (meanR >> meanG/B) — drop R weight so G+B terrain keeps NCC >= 0.85!
        val rWeight = if (meanPr > meanPg + 16f && meanPr > meanPb + 35f) 0.15f else 1.0f
        // Nighttime / indoor dark-blue tint reduces raw RGB color contrast; boost illumination-invariant luma blend when dark!
        val isNightTinted = meanPl < 82f || (meanPb > meanPr + 14f && meanPl < 105f)
        var pNormSq = 0f
        var lNormSq = 0f
        for (i in 0 until count) {
            prList[i] = (prList[i] - meanPr) * rWeight
            pgList[i] -= meanPg
            pbList[i] -= meanPb
            plList[i] -= meanPl
            pNormSq += prList[i] * prList[i] + pgList[i] * pgList[i] + pbList[i] * pbList[i]
            lNormSq += plList[i] * plList[i]
        }
        val pNorm = sqrt(pNormSq)
        val lNorm = sqrt(lNormSq)
        if (pNorm < 1e-3f) return null

        val priorAx = ((priorPos.x - minX) / unitsPerAtlasPx).roundToInt()
        val priorAy = ((priorPos.y - minY) / unitsPerAtlasPx).roundToInt()
        val searchR = (searchRadiusUnits / unitsPerAtlasPx).roundToInt().coerceIn(8, 42)

        fun evalNcc(ax: Int, ay: Int): Float {
            if (ax - maxR < 0 || ay - maxR < 0 || ax + maxR >= atlasW || ay + maxR >= atlasH) return -1f
            var sR = 0f
            var sG = 0f
            var sB = 0f
            var sL = 0f
            for (i in 0 until count) {
                val idx = (ay + dyList[i]) * atlasW + (ax + dxList[i])
                val ar = atlasR[idx]
                val ag = atlasG[idx]
                val ab = atlasB[idx]
                sR += ar
                sG += ag
                sB += ab
                if (isNightTinted) sL += (0.299f * ar + 0.587f * ag + 0.114f * ab)
            }
            val mR = sR / count
            val mG = sG / count
            val mB = sB / count
            val mL = if (isNightTinted) sL / count else 0f
            var dot = 0f
            var rNormSq = 0f
            var dotL = 0f
            var rLNormSq = 0f
            for (i in 0 until count) {
                val idx = (ay + dyList[i]) * atlasW + (ax + dxList[i])
                val ar = atlasR[idx]
                val ag = atlasG[idx]
                val ab = atlasB[idx]
                val rr = (ar - mR) * rWeight
                val rg = ag - mG
                val rb = ab - mB
                dot += prList[i] * rr + pgList[i] * rg + pbList[i] * rb
                rNormSq += rr * rr + rg * rg + rb * rb
                if (isNightTinted) {
                    val rl = (0.299f * ar + 0.587f * ag + 0.114f * ab) - mL
                    dotL += plList[i] * rl
                    rLNormSq += rl * rl
                }
            }
            val denom = pNorm * sqrt(rNormSq)
            val rgbNcc = if (denom > 1e-4f) dot / denom else -1f
            if (!isNightTinted || lNorm < 1e-3f) return rgbNcc
            val denomL = lNorm * sqrt(rLNormSq)
            val lumaNcc = if (denomL > 1e-4f) dotL / denomL else rgbNcc
            return 0.65f * rgbNcc + 0.35f * lumaNcc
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

        // Global coarse-to-fine fallback only when explicitly requested or local window truly lost (< 0.38).
        // Flat featureless Mondstadt meadows lock accurately at NCC 0.40..0.52 and must not be hijacked.
        if (forceGlobal || (!localOnly && bestNcc < 0.38f)) {
            var gBestNcc = if (forceGlobal) -1f else bestNcc
            var gBestAx = bestAx
            var gBestAy = bestAy

            if (isCityZoom) {
                // In 2x-3x zoomed city minimaps, street peaks are only ±1..2 atlas px wide so stride-4
                // can step right over the true 0.86+ peak! Sweep stride-2 around all major Teyvat city/town
                // hubs first (covers 14 cities in ~15k evals -> < 12ms!), or full stride-2 on small test atlases.
                if (atlasW <= 420 && atlasH <= 420) {
                    var ay = maxR + 2
                    while (ay < atlasH - maxR - 2) {
                        var ax = maxR + 2
                        while (ax < atlasW - maxR - 2) {
                            val sc = evalNcc(ax, ay)
                            if (sc > gBestNcc) {
                                gBestNcc = sc
                                gBestAx = ax
                                gBestAy = ay
                            }
                            ax += 2
                        }
                        ay += 2
                    }
                } else {
                    for (hub in CITY_ZOOM_HUBS) {
                        val hx = ((hub.first - minX) / unitsPerAtlasPx).roundToInt()
                        val hy = ((hub.second - minY) / unitsPerAtlasPx).roundToInt()
                        val rHub = 64
                        val yMin = (hy - rHub).coerceAtLeast(maxR + 2)
                        val yMax = (hy + rHub).coerceAtMost(atlasH - maxR - 2)
                        val xMin = (hx - rHub).coerceAtLeast(maxR + 2)
                        val xMax = (hx + rHub).coerceAtMost(atlasW - maxR - 2)
                        var hBestNcc = -1f
                        var hBestAx = hx
                        var hBestAy = hy
                        var ay = yMin
                        while (ay <= yMax) {
                            var ax = xMin
                            while (ax <= xMax) {
                                val sc = evalNcc(ax, ay)
                                if (sc > hBestNcc) {
                                    hBestNcc = sc
                                    hBestAx = ax
                                    hBestAy = ay
                                }
                                ax += 2
                            }
                            ay += 2
                        }
                        // Always fine-refine EVERY city hub's coarse winner (±2 stride-1, only 25 evals/hub!)
                        // so odd/even parity on narrow canals/streets never lets another city steal refinement!
                        if (hBestNcc > 0.35f) {
                            val fAx = hBestAx
                            val fAy = hBestAy
                            for (oy3 in -2..2) {
                                for (ox3 in -2..2) {
                                    val sc = evalNcc(fAx + ox3, fAy + oy3)
                                    if (sc > hBestNcc) {
                                        hBestNcc = sc
                                        hBestAx = fAx + ox3
                                        hBestAy = fAy + oy3
                                    }
                                }
                            }
                            if (hBestNcc > gBestNcc) {
                                gBestNcc = hBestNcc
                                gBestAx = hBestAx
                                gBestAy = hBestAy
                            }
                        }
                    }
                }
            } else {
                // Keep top-6 spatially separated coarse peaks so narrow rivers/roads never lose
                // stride-4 coarse refinement to a slightly flatter false patch elsewhere in Teyvat.
                val topK = 6
                val topScore = FloatArray(topK) { -2f }
                val topAx = IntArray(topK)
                val topAy = IntArray(topK)
                var ay = maxR + 4
                while (ay < atlasH - maxR - 4) {
                    var ax = maxR + 4
                    while (ax < atlasW - maxR - 4) {
                        val sc = evalNcc(ax, ay)
                        if (sc > topScore[topK - 1]) {
                            var merged = false
                            for (k in 0 until topK) {
                                if (topScore[k] > -1.5f && abs(topAx[k] - ax) <= 10 && abs(topAy[k] - ay) <= 10) {
                                    if (sc > topScore[k]) {
                                        topScore[k] = sc; topAx[k] = ax; topAy[k] = ay
                                    }
                                    merged = true
                                    break
                                }
                            }
                            if (!merged) {
                                topScore[topK - 1] = sc; topAx[topK - 1] = ax; topAy[topK - 1] = ay
                            }
                            // Insertion-sort tiny 6-element array descending
                            for (i in 1 until topK) {
                                val ks = topScore[i]; val kx = topAx[i]; val ky = topAy[i]
                                var j = i - 1
                                while (j >= 0 && topScore[j] < ks) {
                                    topScore[j + 1] = topScore[j]; topAx[j + 1] = topAx[j]; topAy[j + 1] = topAy[j]
                                    j--
                                }
                                topScore[j + 1] = ks; topAx[j + 1] = kx; topAy[j + 1] = ky
                            }
                        }
                        ax += 4
                    }
                    ay += 4
                }
                for (k in 0 until topK) {
                    if (topScore[k] < 0.25f) break
                    var pNcc = topScore[k]
                    var pAx = topAx[k]
                    var pAy = topAy[k]
                    val mAx = pAx; val mAy = pAy
                    for (oy2 in -4..4 step 2) {
                        for (ox2 in -4..4 step 2) {
                            val sc = evalNcc(mAx + ox2, mAy + oy2)
                            if (sc > pNcc) { pNcc = sc; pAx = mAx + ox2; pAy = mAy + oy2 }
                        }
                    }
                    val fAx = pAx; val fAy = pAy
                    for (oy3 in -2..2) {
                        for (ox3 in -2..2) {
                            val sc = evalNcc(fAx + ox3, fAy + oy3)
                            if (sc > pNcc) { pNcc = sc; pAx = fAx + ox3; pAy = fAy + oy3 }
                        }
                    }
                    if (pNcc > gBestNcc) {
                        gBestNcc = pNcc; gBestAx = pAx; gBestAy = pAy
                    }
                }
            }

            if (gBestNcc > -1f) {
                val acceptGlobalThreshold = when {
                    isCityZoom -> 0.66f
                    isNightTinted -> 0.56f
                    else -> 0.56f
                }
                if (gBestNcc >= acceptGlobalThreshold && (forceGlobal || gBestNcc > bestNcc + 0.04f)) {
                    bestNcc = gBestNcc
                    bestAx = gBestAx
                    bestAy = gBestAy
                }
            }
        }

        val minAcceptNcc = when {
            isCityZoom -> 0.62f
            !forceGlobal -> 0.38f
            else -> MIN_CONFIDENCE_NCC
        }
        if (bestNcc < minAcceptNcc) return null
        val matchedPos = NavPoint(
            x = minX + bestAx * unitsPerAtlasPx,
            y = minY + bestAy * unitsPerAtlasPx,
            mapId = priorPos.mapId,
            layer = priorPos.layer,
            z = priorPos.z
        )
        val peak = if (measurePeak && localOnly && !forceGlobal && bestNcc >= .75f) {
            val x = nccPeakOffset(evalNcc(bestAx - 1, bestAy), bestNcc, evalNcc(bestAx + 1, bestAy))
            val y = nccPeakOffset(evalNcc(bestAx, bestAy - 1), bestNcc, evalNcc(bestAx, bestAy + 1))
            if (x == null || y == null) null else matchedPos.copy(
                x = matchedPos.x + x * unitsPerAtlasPx, y = matchedPos.y + y * unitsPerAtlasPx)
        } else null
        return MinimapFix(matchedPos, bestNcc, count, System.currentTimeMillis() - t0, peak)
    }

    companion object {
        const val ASSET_PATH = "map/teyvat_minimap_atlas.jpg"
        const val DEFAULT_MIN_X = -4600f
        const val DEFAULT_MIN_Y = -1000f
        const val DEFAULT_UNITS_PER_ATLAS_PX = 4.0f
        const val MINIMAP_UNITS_PER_PX_1280 = 2.0f
        const val MIN_CONFIDENCE_NCC = 0.54f
        private val CONE_EXCLUDE_RAD = Math.toRadians(42.0)

        /** Calibrated world centers of Teyvat cities/towns where Genshin zooms the minimap 2x-3x. */
        private val CITY_ZOOM_HUBS = arrayOf(
            65f to 59f,       // 蒙德城
            -990f to 2818f,   // 璃月港 (北+南)
            -1017f to 2996f,  // 璃月港·吃虎岩
            -3632f to 2683f,  // 须弥城
            -3395f to 3910f,  // 奥摩斯港
            -3042f to 3148f,  // 化城郭
            -4358f to -895f,  // 枫丹廷
            -2397f to 49f,    // 翘英庄
            -3158f to -153f,  // 遗珑埠
            -1075f to 1450f,  // 望舒客栈
            -1572f to 571f,   // 轻策庄
            86f to 537f,      // 清泉镇
            -359f to 467f,    // 晨曦酒庄
            -4394f to 3744f,  // 喀万驿
            -3443f to 3452f   // 维摩庄
        )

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
