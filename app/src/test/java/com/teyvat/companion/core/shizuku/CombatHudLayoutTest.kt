package com.teyvat.companion.core.shizuku

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class CombatHudLayoutTest {
    @Test fun ignoresSkillsAtOtherLayoutsCoordinates() {
        for (scale in 1..2) {
            val w = 1280 * scale
            val h = 800 * scale
            for (touch in listOf(true, false)) {
                val pixels = IntArray(w * h)
                fun paint(cx: Int, cy: Int, radius: Int, color: Int) {
                    for (y in (cy-radius)*scale until (cy+radius)*scale)
                        for (x in cx*scale until (cx+radius)*scale) {
                            if (color != 0xffffff || (y / scale) % 9 < 3) pixels[y*w+x] = color
                        }
                }
                if (touch) {
                    paint(936, 700, 36, 0xffffff)
                    paint(824, 728, 32, 0x00ffcc)
                } else {
                    paint(1220, 572, 18, 0xffffff)
                    paint(1154, 618, 22, 0x00ffcc)
                }
                for (mode in CombatHudLayout.entries) for (burst in listOf(false, true)) {
                    assertEquals(touch == (mode == CombatHudLayout.TOUCH), mode.ready(pixels, w, h, burst))
                }
            }
        }
    }

    @Test fun rejectsTimerOnlyAndUnsupportedTouch() {
        val frame = IntArray(1280 * 800)
        for (y in 690..710) for (x in 920..952) frame[y*1280+x] = 0xffffff
        assertFalse(CombatHudLayout.TOUCH.ready(frame, 1280, 800, false))
        assertFalse(CombatHudLayout.TOUCH.ready(IntArray(1280*720) { 0x00ffaa }, 1280, 720, true))
    }
}
