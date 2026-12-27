package com.teyvat.companion.core.shizuku

import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.abs

/** Screen coordinates: east is 0 degrees and positive yaw is clockwise. */
internal object MinimapViewCone {
    private val dx = FloatArray(360) { cos(Math.toRadians(it.toDouble())).toFloat() }
    private val dy = FloatArray(360) { sin(Math.toRadians(it.toDouble())).toFloat() }

    // The camera overlay brightens a 90-degree wedge. Match opposite luminance
    // steps along both edges, not absolute brightness (bridges, roofs and icons).
    fun estimate(pixels: IntArray, width: Int, height: Int): Int? {
        val cx = width * .1087f
        val cy = height * .1302f
        if (cx < height * .067f || cx + height * .067f >= width) return null
        fun sample(angle: Int, radius: Float): Int {
            val x = (cx + dx[angle] * radius).toInt()
            val y = (cy + dy[angle] * radius).toInt()
            val c = pixels[y * width + x]
            return ((c shr 16 and 255) + (c shr 8 and 255) + (c and 255)) / 3
        }

        var best: Int? = null
        var bestScore = 0
        val samples = 19
        // Compare pixels 3 degrees either side of each edge. Keep the sampling
        // annulus clear of the player arrow and the minimap rim.
        val halfWidth = 45
        val offset = 3
        for (heading in 0 until 360) {
            val leftOuter = (heading + 360 - halfWidth - offset) % 360
            val leftInner = (heading + 360 - halfWidth + offset) % 360
            val rightInner = (heading + halfWidth - offset) % 360
            val rightOuter = (heading + halfWidth + offset) % 360
            var left = 0
            var right = 0
            for (i in 0 until samples) {
                val r = height * (.020f + .0025f * i)
                left += (sample(leftInner, r) - sample(leftOuter, r)).coerceIn(-16, 20)
                right += (sample(rightInner, r) - sample(rightOuter, r)).coerceIn(-16, 20)
            }
            val weaker = minOf(left, right)
            val score = left + right + weaker
            if (weaker >= 5 * samples && score >= 24 * samples && score > bestScore) {
                bestScore = score
                best = heading
            }
        }
        return best
    }
}

/** Reject at most one uncommanded jump during straight travel. Never lag a commanded turn. */
internal class StraightHeadingFilter {
    private var previous: Int? = null

    fun reset() { previous = null }

    fun update(cone: Int?, prevLy: Float, prevRx: Float): Int? {
        val last = previous
        if (cone != null && last != null && prevLy < -.45f && abs(prevRx) <= .125f &&
            abs((cone - last + 540) % 360 - 180) > 30
        ) {
            // Use the next observation unconditionally, even after a real camera snap.
            reset()
            return last
        }
        previous = cone
        return cone
    }
}
