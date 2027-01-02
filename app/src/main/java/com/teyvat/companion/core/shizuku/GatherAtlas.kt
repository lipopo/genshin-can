package com.teyvat.companion.core.shizuku

import android.graphics.Bitmap
import android.graphics.Color
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** 4 units per sample. Keep just one 3x3 tile window decompressed on the device. */
internal class GatherAtlas(private val data: ByteArray) {
    data class TilePatch(
        val bitmap: Bitmap,
        val minX: Float,
        val minY: Float,
        val unitsPerPx: Float
    )

    private val input = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    private val ox = input.int
    private val oy = input.int
    private val count = input.int
    private val chunks = HashMap<Pair<Int, Int>, Pair<Int, Int>>()
    private var last: MinimapLocalizer? = null
    private var overview: WorldMapRegistration? = null

    // Compact 16-units/px RGB888 overview (64x64 per chunk) for cold-start minimap search across all of Teyvat
    private var ov16Left = 0
    private var ov16Top = 0
    private var ov16W = 0
    private var ov16H = 0
    private var ov16Rgb: IntArray? = null

    // Cached 3x3 RGB_565 Bitmap for external HUD rendering outside mainland atlas (Inazuma/Fontaine/Natlan)
    private var cachedPatchKey: Pair<Int, Int>? = null
    private var cachedPatch: TilePatch? = null

    init {
        require(count in 1..4096)
        var pos = 12 + 8 * count
        repeat(count) {
            val key = input.short.toInt() to input.short.toInt()
            val len = input.int
            require(len in 1..200000 && pos + len <= data.size)
            chunks[key] = pos to len
            pos += len
        }
        require(pos == data.size)
    }

    /** One 32-unit preview for cold starts. Only the subsequent full-resolution fix is usable. */
    @Synchronized
    fun recover(base: MinimapLocalizer, pixels: IntArray, width: Int, height: Int): MapFix? {
        val left = chunks.keys.minOf { it.first }
        val top = chunks.keys.minOf { it.second }
        val w = (chunks.keys.maxOf { it.first } - left + 1) * 32
        val h = (chunks.keys.maxOf { it.second } - top + 1) * 32
        val x = left * 1024 - ox
        val y = top * 1024 - oy
        require(w in 1..2048 && h in 1..2048)
        val coarse = overview ?: run {
            val r = FloatArray(w * h)
            val g = FloatArray(w * h)
            val b = FloatArray(w * h)
            for ((key, span) in chunks) {
                val bytes = inflate(span.first, span.second)
                val start = (key.first - left) * 32 + (key.second - top) * 32 * w
                for (j in 0..31) for (i in 0..31)
                    unpack(bytes, (j * 256 + i) * 8, start + j * w + i, r, g, b)
            }
            base.fillOverview(x, y, w, r, g, b)
            WorldMapRegistration(w, h, r, g, b, x.toFloat(), y.toFloat(), 32f).also { overview = it }
        }
        val center = NavPoint((x + w * 16).toFloat(), (y + h * 16).toFloat())
        val seed = coarse.locate(pixels, width, height, center, radius = maxOf(w, h) * 16f) ?: return null
        return base.region(seed.center).worldMap.locate(pixels, width, height, seed.center, radius = 160f)
            ?.takeIf { it.score >= .69f }
    }

    /**
     * Coarse-to-fine cold-start minimap localization across ALL 138 Teyvat chunks (Inazuma,
     * Fontaine, Natlan, Chenyu Vale, etc.) when the mainland atlas alone cannot lock on.
     */
    @Synchronized
    fun globalSearchMinimap(base: MinimapLocalizer, frameBitmap: Bitmap, headingRad: Double): MinimapFix? {
        val fw = frameBitmap.width
        val fh = frameBitmap.height
        if (fw < 320 || fh < 200) return null

        val rgb = ensureOverview16()
        val w = ov16W
        val h = ov16H
        val baseX = (ov16Left * 1024 - ox).toFloat()
        val baseY = (ov16Top * 1024 - oy).toFloat()

        val mcx = fw * 0.1098f
        val mcy = fh * 0.1288f
        val stepFrame = 8f * (fw / 1280f) // 16 map units = 8 frame px at 1280px width

        // Extract circular minimap samples (r in 2..7 -> 32..112 map units), skipping UI markers & view cone
        val offX = IntArray(180)
        val offY = IntArray(180)
        val tR = FloatArray(180)
        val tG = FloatArray(180)
        val tB = FloatArray(180)
        var n = 0
        var sumR = 0f
        var sumG = 0f
        var sumB = 0f
        for (dy in -7..7) {
            for (dx in -7..7) {
                val rr = hypot(dx.toDouble(), dy.toDouble())
                if (rr < 2.0 || rr > 7.2) continue
                val ang = atan2(dy.toDouble(), dx.toDouble())
                var dAng = ang - headingRad
                while (dAng > Math.PI) dAng -= 2.0 * Math.PI
                while (dAng < -Math.PI) dAng += 2.0 * Math.PI
                if (abs(dAng) < 0.72) continue // Mask translucent white camera view cone
                val fx = (mcx + dx * stepFrame).roundToInt()
                val fy = (mcy + dy * stepFrame).roundToInt()
                if (fx !in 0 until fw || fy !in 0 until fh) continue
                val c = frameBitmap.getPixel(fx, fy)
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                if (b > 195 && g > 180 && r < 125 && (b - r) > 80) continue
                if (r > 225 && g > 225 && b > 225) continue
                offX[n] = dx
                offY[n] = dy
                tR[n] = r.toFloat()
                tG[n] = g.toFloat()
                tB[n] = b.toFloat()
                sumR += r
                sumG += g
                sumB += b
                n++
            }
        }
        if (n < 24) return null

        val meanR = sumR / n
        val meanG = sumG / n
        val meanB = sumB / n
        var tNormSq = 0f
        for (i in 0 until n) {
            tR[i] -= meanR
            tG[i] -= meanG
            tB[i] -= meanB
            tNormSq += tR[i] * tR[i] + tG[i] * tG[i] + tB[i] * tB[i]
        }
        val tNorm = sqrt(tNormSq)
        if (tNorm < 1e-3f) return null

        // Keep top 5 spatially distinct peaks (> 220 map units apart) across all valid chunks
        val topScores = FloatArray(5) { -1f }
        val topWx = FloatArray(5)
        val topWy = FloatArray(5)

        for (key in chunks.keys) {
            val cx0 = (key.first - ov16Left) * 64
            val cy0 = (key.second - ov16Top) * 64
            val pyStart = cy0.coerceAtLeast(8)
            val pyEnd = (cy0 + 63).coerceAtMost(h - 9)
            val pxStart = cx0.coerceAtLeast(8)
            val pxEnd = (cx0 + 63).coerceAtMost(w - 9)
            var py = pyStart
            while (py <= pyEnd) {
                var px = pxStart
                while (px <= pxEnd) {
                    var pSumR = 0f
                    var pSumG = 0f
                    var pSumB = 0f
                    for (i in 0 until n) {
                        val pix = rgb[(py + offY[i]) * w + (px + offX[i])]
                        pSumR += ((pix shr 16) and 0xFF)
                        pSumG += ((pix shr 8) and 0xFF)
                        pSumB += (pix and 0xFF)
                    }
                    run {
                        val pmR = pSumR / n
                        val pmG = pSumG / n
                        val pmB = pSumB / n
                        var dot = 0f
                        var pNormSq = 0f
                        for (i in 0 until n) {
                            val pix = rgb[(py + offY[i]) * w + (px + offX[i])]
                            val dr = ((pix shr 16) and 0xFF) - pmR
                            val dg = ((pix shr 8) and 0xFF) - pmG
                            val db = (pix and 0xFF) - pmB
                            dot += dr * tR[i] + dg * tG[i] + db * tB[i]
                            pNormSq += dr * dr + dg * dg + db * db
                        }
                        if (pNormSq > 1f) {
                            val ncc = dot / (sqrt(pNormSq) * tNorm)
                            if (ncc > topScores[4]) {
                                val wx = baseX + px * 16f
                                val wy = baseY + py * 16f
                                // Merge with nearby existing peak or insert
                                var replacedNear = false
                                for (k in 0..4) {
                                    if (topScores[k] > -0.5f && hypot((wx - topWx[k]).toDouble(), (wy - topWy[k]).toDouble()) < 220.0) {
                                        if (ncc > topScores[k]) {
                                            topScores[k] = ncc
                                            topWx[k] = wx
                                            topWy[k] = wy
                                        }
                                        replacedNear = true
                                        break
                                    }
                                }
                                if (!replacedNear) {
                                    topScores[4] = ncc
                                    topWx[4] = wx
                                    topWy[4] = wy
                                }
                                // Bubble-sort 5 elements descending
                                for (a in 0..3) {
                                    for (b in a + 1..4) {
                                        if (topScores[b] > topScores[a]) {
                                            val ts = topScores[a]; topScores[a] = topScores[b]; topScores[b] = ts
                                            val tx = topWx[a]; topWx[a] = topWx[b]; topWx[b] = tx
                                            val ty = topWy[a]; topWy[a] = topWy[b]; topWy[b] = ty
                                        }
                                    }
                                }
                            }
                        }
                    }
                    px += 2
                }
                py += 2
            }
        }

        // Refine top coarse candidates at full 4-units/px resolution inside their 3x3 chunk windows
        var bestFix: MinimapFix? = null
        for (k in 0..4) {
            if (topScores[k] < 0.25f) break
            val seed = NavPoint(topWx[k], topWy[k])
            val regionLoc = around(seed, base)
            if (regionLoc === base) continue
            val refined = regionLoc.localize(
                frameBitmap = frameBitmap,
                priorPos = seed,
                headingRad = headingRad,
                searchRadiusUnits = 96f,
                forceGlobal = false,
                localOnly = true
            )
            if (refined != null && (bestFix == null || refined.ncc > bestFix.ncc)) {
                bestFix = refined
            }
            if (bestFix != null && bestFix.ncc >= 0.72f) break
        }
        return bestFix
    }

    /**
     * Renders (and caches) a 768x768 RGB_565 map bitmap (3072x3072 world units at 4 units/px)
     * around any Teyvat coordinate covered by [gather_tiles.bin] for external HUD rendering.
     */
    @Synchronized
    fun renderTilePatch(worldX: Float, worldY: Float): TilePatch? {
        val col = floor((worldX + ox) / 1024f).toInt()
        val row = floor((worldY + oy) / 1024f).toInt()
        if ((col to row) !in chunks) return null
        cachedPatch?.let { existing ->
            if (cachedPatchKey == (col to row) && !existing.bitmap.isRecycled) {
                return existing
            }
        }
        val w = 768
        val oceanColor = Color.rgb(36, 110, 120)
        val pixels = IntArray(w * w) { oceanColor }
        for (j in 0..2) {
            for (i in 0..2) {
                val (at, len) = chunks[(col + i - 1) to (row + j - 1)] ?: continue
                val bytes = inflate(at, len)
                for (k in 0 until 65536) {
                    val v = (bytes[2 * k].toInt() and 255) or ((bytes[2 * k + 1].toInt() and 255) shl 8)
                    val r = (v shr 11) * 8
                    val g = ((v shr 5) and 63) * 4
                    val b = (v and 31) * 8
                    val index = (j * 256 + k / 256) * w + i * 256 + k % 256
                    pixels[index] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }
        val bmp = Bitmap.createBitmap(w, w, Bitmap.Config.RGB_565)
        bmp.setPixels(pixels, 0, w, 0, 0, w, w)
        val patch = TilePatch(
            bitmap = bmp,
            minX = ((col - 1) * 1024 - ox).toFloat(),
            minY = ((row - 1) * 1024 - oy).toFloat(),
            unitsPerPx = 4f
        )
        cachedPatchKey = col to row
        cachedPatch = patch
        return patch
    }

    private fun ensureOverview16(): IntArray {
        ov16Rgb?.let { return it }
        val left = chunks.keys.minOf { it.first }
        val top = chunks.keys.minOf { it.second }
        val w = (chunks.keys.maxOf { it.first } - left + 1) * 64
        val h = (chunks.keys.maxOf { it.second } - top + 1) * 64
        val oceanRgb = (0xFF shl 24) or (36 shl 16) or (110 shl 8) or 120
        val rgb = IntArray(w * h) { oceanRgb }
        for ((key, span) in chunks) {
            val bytes = inflate(span.first, span.second)
            val x0 = (key.first - left) * 64
            val y0 = (key.second - top) * 64
            for (sy in 0 until 64) {
                val baseRow = sy * 4
                for (sx in 0 until 64) {
                    val baseCol = sx * 4
                    var sr = 0; var sg = 0; var sb = 0
                    for (dy in 0 until 4) {
                        val rowOff = (baseRow + dy) * 256 + baseCol
                        for (dx in 0 until 4) {
                            val k = rowOff + dx
                            val v = (bytes[2 * k].toInt() and 255) or ((bytes[2 * k + 1].toInt() and 255) shl 8)
                            sr += (v shr 11) * 8
                            sg += ((v shr 5) and 63) * 4
                            sb += (v and 31) * 8
                        }
                    }
                    val r = (sr / 16).coerceIn(1, 255)
                    val g = (sg / 16).coerceIn(0, 255)
                    val b = (sb / 16).coerceIn(0, 255)
                    rgb[(y0 + sy) * w + (x0 + sx)] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }
        ov16Left = left
        ov16Top = top
        ov16W = w
        ov16H = h
        ov16Rgb = rgb
        return rgb
    }

    private fun inflate(at: Int, len: Int) =
        GZIPInputStream(ByteArrayInputStream(data, at, len)).use { it.readBytes() }
            .also { check(it.size == 131072) }

    private fun unpack(bytes: ByteArray, k: Int, index: Int, r: FloatArray, g: FloatArray, b: FloatArray) {
        val v = (bytes[2 * k].toInt() and 255) or ((bytes[2 * k + 1].toInt() and 255) shl 8)
        r[index] = ((v shr 11) * 8).toFloat()
        g[index] = ((v shr 5 and 63) * 4).toFloat()
        b[index] = ((v and 31) * 8).toFloat()
    }

    @Synchronized
    fun around(p: NavPoint, base: MinimapLocalizer): MinimapLocalizer {
        val col = floor((p.x + ox) / 1024).toInt()
        val row = floor((p.y + oy) / 1024).toInt()
        last?.let {
            if (abs(p.x - it.minX - 1536) < 700 && abs(p.y - it.minY - 1536) < 700) return it
        }
        if (col to row !in chunks) return base
        val w = 768
        val r = FloatArray(w * w) { 36f }
        val g = FloatArray(w * w) { 110f }
        val b = FloatArray(w * w) { 120f }
        for (j in 0..2) for (i in 0..2) {
            val (at, len) = chunks[col + i - 1 to row + j - 1] ?: continue
            val bytes = inflate(at, len)
            for (k in 0 until 65536) {
                val index = (j * 256 + k / 256) * w + i * 256 + k % 256
                unpack(bytes, k, index, r, g, b)
            }
        }
        return MinimapLocalizer(
            w, w, r, g, b, ((col - 1) * 1024 - ox).toFloat(),
            ((row - 1) * 1024 - oy).toFloat()
        ).also { last = it }
    }
}
