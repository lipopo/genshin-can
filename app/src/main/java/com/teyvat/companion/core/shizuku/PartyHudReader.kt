package com.teyvat.companion.core.shizuku

import kotlin.math.roundToInt

/** Xbox HUD elements are anchored to the right edge and scale with screen height. */
internal object PartyHudReader {
    data class Slots(val hp: FloatArray = FloatArray(3), val keys: IntArray = IntArray(3),
                     var dimmed: Boolean = false)

    fun read(p: IntArray, w: Int, h: Int): Slots {
        if (h < 320 || w < h) return Slots()
        // Genshin shifts the right-side 3-slot party block vertically by ~0.015h across HUD layouts
        // (e.g. active slot / top-right bar offsets). Evaluate both baselines and keep the consistent one.
        val candidates = floatArrayOf(0f, 0.015f).map { dy -> readAtOffset(p, w, h, dy) }
        return candidates.maxBy { s ->
            val validKeys = s.keys.count { it != 0 }
            val aliveBars = s.hp.count { it > 0.04f }
            val totalHp = s.hp.sum()
            validKeys * 100f + aliveBars * 10f + totalHp
        }
    }

    private fun readAtOffset(p: IntArray, w: Int, h: Int, dy: Float): Slots {
        val slots = Slots()
        val muted = FloatArray(3)
        fun x(offset: Float) = w - (h * offset).roundToInt()
        for (i in 0..2) {
            val cy = ((.282f + dy + .095f * i) * h).roundToInt()
            // Always read the off-field D-pad key even when a slot is greyed-out (downed), so activeKey()
            // can still deduce the surviving active character while slots.hp[i] stays 0f (unswappable).
            slots.keys[i] = readKey(p, w, h, cy)
            val cx = x(.074f)
            val radius = (.019f * h).roundToInt()
            var color = 0
            for (y in cy - radius..cy + radius) for (u in cx - radius..cx + radius) {
                val c = p[y * w + u]
                val r = c shr 16 and 255
                val g = c shr 8 and 255
                val b = c and 255
                if (maxOf(r,g,b) - minOf(r,g,b) >= 28) color++
            }
            val portrait = color >= (2 * radius + 1) * (2 * radius + 1) * .12f

            val start = x(.194f)
            val end = x(.121f)
            fun green(u: Int, y: Int): Boolean {
                val c = p[y * w + u]
                val r = c shr 16 and 255
                val g = c shr 8 and 255
                val b = c and 255
                return g >= 110 && g - b > 55 && g - r > 18 && r >= 55
            }
            // A thin contiguous bar starts on the left. Reject broad green scenery and red text.
            val bar = ((.299f + dy + .095f * i) * h).roundToInt()
            val margin = (.008f * h).roundToInt()
            var brightStrip = false
            for (y in bar - margin..bar + margin) {
                // Under hit stun the whole strip can be dimmed, including the portrait.
                // Recover HP for telemetry only when multiple keyed strips agree.
                if (slots.keys[i] != 0 && !brightStrip) {
                    var last = start
                    var hits = 0
                    for (x in start until end) {
                        val c = p[y*w+x]
                        val r = c shr 16 and 255
                        val g = c shr 8 and 255
                        val b = c and 255
                        if (g in 103..160 && r >= 48 && g-r >= 16 && g-b >= 30 &&
                            g - (p[(y-margin)*w+x] shr 8 and 255) >= 14 &&
                            g - (p[(y+margin)*w+x] shr 8 and 255) >= 14) {
                            hits++
                            last = x+1
                        }
                        if (x-last >= 3) break
                    }
                    if (hits > (last-start)*.72f)
                        muted[i] = maxOf(muted[i], (last-start).toFloat() / (end-start))
                }
                if (!portrait) continue
                var u = start
                while (u < start + (end - start) / 10 && !green(u, y)) u++
                val first = u
                var thin = 0
                var bright = 0
                var limeEdge = 0
                while (u < end && green(u, y)) {
                    val c = p[y*w+u]
                    val g = c shr 8 and 255
                    val b = c and 255
                    // Bright grass can match green() both above and below a real HP strip.
                    // Require the keyed HUD's yellow-green fill and a narrow chroma peak.
                    if (slots.keys[i] != 0 && g >= 185 && g - b >= 125 && g - (c shr 16 and 255) in 28..95) {
                        val top = p[(y-margin)*w+u]
                        val bottom = p[(y+margin)*w+u]
                        val topChroma = (top shr 8 and 255) - (top and 255)
                        val bottomChroma = (bottom shr 8 and 255) - (bottom and 255)
                        if (g - b >= maxOf(topChroma, bottomChroma) + 18) limeEdge++
                    }
                    if (g > 167) bright++
                    val above = p[(y-margin)*w+u] shr 8 and 255
                    val below = p[(y+margin)*w+u] shr 8 and 255
                    // A bright narrow HP strip remains visible even over a green field.
                    if ((!green(u, y-margin) && !green(u, y+margin)) ||
                        (g >= 178 && g - (c and 255) > 95 &&
                            g - maxOf(above, below) >= 22)) thin++
                    u++
                }
                if (thin > (u - first) * .7f ||
                    (limeEdge >= (end - start) * .55f && limeEdge >= (u - first) * .68f)) {
                    // The anti-aliased edges of an otherwise bright bar are muted too.
                    if (bright > (end - start) / 6) brightStrip = true
                    slots.hp[i] = maxOf(slots.hp[i], (u - first).toFloat() / (end - start))
                }
            }
            if (brightStrip) muted[i] = 0f
        }
        // The same direction cannot select two different characters.
        val repeated = slots.keys.firstOrNull { key -> key != 0 && slots.keys.count { it == key } > 1 }
        if (repeated != null) for (i in slots.keys.indices) if (slots.keys[i] == repeated) slots.keys[i] = 0
        if (muted.indices.count { muted[it] > .25f && slots.keys[it] != 0 } >= 2) {
            slots.dimmed = true
            for (i in muted.indices) slots.hp[i] = maxOf(slots.hp[i], muted[i])
        }
        return slots
    }

    private fun readKey(p: IntArray, w: Int, h: Int, cy: Int): Int {
        val cx = w - (.031f * h).roundToInt()
        val offset = (.010f * h).roundToInt()
        val radius = (.003f * h).roundToInt()
        var key = 0
        fun sample(x: Int, y: Int, direction: Int): Boolean {
            var white = 0
            var dark = 0
            for (v in y - radius..y + radius) for (u in x - radius..x + radius) {
                val c = p[v * w + u]
                val r = c shr 16 and 255
                val g = c shr 8 and 255
                val b = c and 255
                if (minOf(r,g,b) > 185) white++
                if (maxOf(r,g,b) < 115) dark++
            }
            val area = (radius * 2 + 1) * (radius * 2 + 1)
            if (dark > area * .5f) return true
            if (white <= area * .5f || key != 0) return false
            key = direction
            return true
        }
        return if (sample(cx, cy - offset, UhidVirtualGamepad.DPAD_UP) &&
            sample(cx, cy + offset, UhidVirtualGamepad.DPAD_DOWN) &&
            sample(cx - offset, cy, UhidVirtualGamepad.DPAD_LEFT) &&
            sample(cx + offset, cy, UhidVirtualGamepad.DPAD_RIGHT)) key else 0
    }
}
