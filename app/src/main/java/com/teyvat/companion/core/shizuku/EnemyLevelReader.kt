package com.teyvat.companion.core.shizuku

import kotlin.math.abs

/** Weak cue for undamaged enemies on farmer-pad. A nameplate is not proof of a hit. */
internal object EnemyLevelReader {
    // The game renders a small, high-contrast "Lv." followed by two digits.
    // Only use the calibrated gamepad capture scale. Do not scan party names or the minimap.
    fun closest(pixels: IntArray, w: Int, h: Int): Float? {
        if (w != 960 || h != 600) return null
        fun gray(index: Int): Int {
            val c = pixels[index]
            return ((c shr 16 and 255) + 2 * (c shr 8 and 255) + (c and 255)) / 4
        }
        fun stroke(i: Int): Boolean {
            val c = pixels[i]
            val r = c shr 16 and 255
            val g = c shr 8 and 255
            val b = c and 255
            if (maxOf(r,g,b) - minOf(r,g,b) > 44) return false
            val l = gray(i)
            return l >= 110 && l - maxOf(gray(i-2), gray(i+2)) >= 36
        }
        var best = w
        for (y in 96..409) for (x in 120..774) {
            if (x < 160 && y < 153 || abs(x+11-w/2) >= abs(best-w/2)) continue
            val i = y*w+x
            if (!stroke(i) || !stroke(i+2*w) || !stroke(i+4*w)) continue
            var background = 0
            for (row in -1..5) background += gray(i+row*w-3) + gray(i+row*w-2)
            if (background > 108*14) continue
            val threshold = maxOf(110, background/14+47)
            fun ink(left: Int, right: Int, top: Int, bottom: Int): Int {
                var n = 0
                for (v in top..bottom) for (u in left..right) if (gray(i+w*v+u) > threshold) n++
                return n
            }
            if (ink(0,0,-1,6) < 5 || ink(2,3,-1,2) > 2 || ink(1,3,4,6) == 0 ||
                ink(4,8,-1,3) < 3 || ink(5,7,3,6) == 0 || ink(9,10,-1,2) > 2 ||
                ink(9,11,4,6) == 0 || ink(12,16,-1,6) < 6 || ink(18,22,-1,6) < 6 ||
                ink(0,22,-1,6) !in 30..104) continue
            var above = 0
            var below = 0
            for (u in 0..21) {
                above += gray(i+u-3*w) + gray(i+u-2*w)
                below += gray(i+u+8*w) + gray(i+u+9*w)
            }
            if (above <= 110*44 && below <= 110*44) best = x+11
        }
        return if (best == w) null else (best-w/2)*2f/w
    }
}
