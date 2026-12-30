package com.teyvat.companion.core.shizuku

import kotlin.math.*

/** A four-armed white glint can suggest a short approach, never an interaction. */
internal object GatherGlint {
    data class Hint(val x: Float, val y: Float) {
        // Estimate direction from character feet. Keep the step shallow near the horizon.
        val angle get() = atan2((x-.50f)*1.6f, (.72f-y).coerceAtLeast(.04f)).toDouble()
    }

    fun detect(p: IntArray, w: Int, h: Int): Hint? {
        if (w < h || h < 200 || p.size < w*h) return null
        val r = (h*.007f).roundToInt().coerceAtLeast(3)
        var best = 0
        var point: Hint? = null
        fun red(i: Int) = p[i] shr 16 and 255
        fun peak(i: Int, stride: Int) = maxOf(red(i-stride), red(i), red(i+stride))
        for (y in (h*.29f).toInt()..(h*.78f).toInt()) {
            for (x in (w*.045f).toInt()..(w*.91f).toInt()) {
                val i = w*y+x
                val c = p[i]
                val green = c shr 8 and 255
                if (red(i) < 240 || green < 240 || red(i) + green < 494 || (c and 255) < 176) continue
                val fx = x.toFloat()/w
                val fy = y.toFloat()/h
                if (fx in .40f.. .60f || fx < .18f && fy < .38f ||
                    fx in .55f.. .79f && fy in .42f.. .57f ||
                    fx > .79f && (fy < .315f || fy in .35f.. .53f || fy > .57f) ||
                    fx in .79f.. .86f && fy < .35f) continue
                val up = peak(i-r*w,1)
                val down = peak(i+r*w,1)
                val left = peak(i-r,w)
                val right = peak(i+r,w)
                val nw = red(i-r*w-r)
                val ne = red(i-r*w+r)
                val sw = red(i+r*w-r)
                val se = red(i+r*w+r)
                if (maxOf(nw,ne,sw,se) > 213 || maxOf(nw,ne,sw,se)-minOf(nw,ne,sw,se) > 108) continue
                val corners = (nw+ne+sw+se)/4
                val weakest = minOf(up,down,left,right)
                val strength = (up+down+left+right)/4 - corners
                if (weakest < 90 || weakest-corners < 30 || strength < 56 || corners > 184) continue
                val score = strength + weakest/3 + (fy*36).roundToInt()
                if (score > best) {
                    best = score
                    point = Hint(fx,fy)
                }
            }
        }
        return point
    }
}
