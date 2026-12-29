package com.teyvat.companion.core.shizuku

/**
 * Separately measured HUD geometry in 800-high units, relative to the right edge.
 * Only the default 16:10 touch layout has been checked. Retain Xbox support at 16:9.
 * These are observation regions, never input coordinates.
 */
internal enum class CombatHudLayout(
    private val eInset: Int, private val eY: Int, private val eRadius: Int,
    private val qInset: Int, private val qY: Int, private val qRadius: Int
) {
    TOUCH(344, 700, 36, 456, 728, 32),
    GAMEPAD(60, 572, 18, 126, 618, 22);

    fun skillX(w: Int, h: Int) = w - scaled(eInset, h)
    fun skillY(h: Int) = scaled(eY, h)
    private fun scaled(value: Int, h: Int) = (value * h + 400) / 800
    private fun minimum(c: Int) = minOf(c shr 16 and 255, c shr 8 and 255, c and 255)

    fun ready(pixels: IntArray, w: Int, h: Int, burst: Boolean): Boolean {
        if (this == TOUCH && (w * 5 != h * 8 || h < 600)) return false
        val cx = if (burst) w - scaled(qInset, h) else skillX(w, h)
        val cy = if (burst) scaled(qY, h) else skillY(h)
        val radius = scaled(if (burst) qRadius else eRadius, h)
        val offset = if (burst) 0 else (radius * 16 + 50) / 100
        val margin = radius + offset
        if (radius < 5 || cx < margin || cy < margin || cx + margin >= w || cy + margin >= h) return false
        val stride = (h / 800).coerceAtLeast(1)
        val rr = radius * radius
        var count = 0
        var bright = 0
        var edges = 0
        var upper = 0
        var lower = 0
        var capSize = 0
        for (dy in -radius..radius step stride) {
            val row = (cy + dy) * w + cx
            for (dx in -radius..radius step stride) {
                val d = dx * dx + dy * dy
                if (d >= rr) continue
                val color = pixels[row + dx]
                val r = color shr 16 and 255
                val g = color shr 8 and 255
                val b = color and 255
                val lo = minOf(r, g, b)
                val lit = if (burst) {
                    val hi = maxOf(r, g, b)
                    hi > 195 && hi - lo > 65
                } else lo > 172
                count++
                if (lit) bright++
                if (burst) continue
                // Timer digits are central. Require strokes above AND below them,
                // and reject large bright patches without local glyph contrast.
                if (dy * 100 > radius * 34) capSize++
                if (!lit) continue
                val i = row + dx
                if (minimum(pixels[i-offset]) < lo-55 || minimum(pixels[i+offset]) < lo-55 ||
                    minimum(pixels[i-offset*w]) < lo-55 || minimum(pixels[i+offset*w]) < lo-55) {
                    edges++
                    if (dy * 100 < -radius * 34) upper++
                    if (dy * 100 > radius * 34) lower++
                }
            }
        }
        if (burst) return bright > count * .22f
        // Small RT glyphs lose edge contrast when downsampled to the 960x600 stream.
        val edgeRatio = if (this == TOUCH) .60f else .50f
        return bright >= count * .11f && edges >= bright * edgeRatio && minOf(upper, lower) > capSize * .04f
    }
}
