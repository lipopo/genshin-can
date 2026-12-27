package com.teyvat.companion.core.shizuku

import kotlin.math.abs
import kotlin.math.atan2
import org.junit.Assert.*
import org.junit.Test

class NavigationFeedbackTest {
    @Test fun straightTravelSuppressesOnlyOneUnexpectedJump() {
        val filter = StraightHeadingFilter()
        assertEquals(185, filter.update(185, 0f, 0f))
        assertEquals(185, filter.update(146, -1f, 0f))
        assertEquals(186, filter.update(186, -1f, 0f))
        assertEquals(107, filter.update(107, -1f, -.84f))
        assertEquals(107, filter.update(359, -1f, 0f))
        assertEquals(359, filter.update(359, -1f, 0f))
        assertEquals(3, filter.update(3, -1f, 0f))
        assertNull(filter.update(null, -1f, 0f))
        assertEquals(135, filter.update(135, -1f, 0f))
    }

    @Test fun fixedBrightBridgeDoesNotOwnHeading() {
        val w = 960
        val h = 600
        val pixels = IntArray(w * h)
        assertNull(MinimapViewCone.estimate(pixels, w, h))
        for (heading in listOf(167, 198, 252, 305, 359, 53)) {
            for (y in 35..121) for (x in 61..147) {
                val angle = Math.toDegrees(atan2(y + .5 - h * .1302, x + .5 - w * .1087))
                val bridge = if (abs(x + y - 207) < 8) 170 else 52
                val inside = abs((angle - heading + 900) % 360 - 180) < 45
                pixels[y * w + x] = (bridge + if (inside) 32 else 0) * 0x010101
            }
            val actual = requireNotNull(MinimapViewCone.estimate(pixels, w, h))
            assertTrue("expected $heading got $actual", abs((actual - heading + 540) % 360 - 180) <= 5)
        }
    }

    @Test fun repeatedSwimPivotStopsButMotionCanResume() {
        val guard = PivotGuard()
        repeat(8) {
            assertFalse(guard.wouldRepeat(0f, .1f, .84f))
            guard.record(0f, .1f, .84f)
        }
        assertTrue(guard.wouldRepeat(0f, .1f, .84f))
        assertTrue(guard.wouldRepeat(0f, 0f, -.9f))
        assertFalse(guard.wouldRepeat(.4f, 0f, .84f))
        assertFalse(guard.wouldRepeat(0f, -1f, .84f))
        guard.record(0f, -1f, .84f)
        assertFalse(guard.wouldRepeat(0f, .1f, .84f))
        repeat(8) { guard.record(0f, 0f, -.9f) }
        guard.reset()
        assertFalse(guard.wouldRepeat(0f, 0f, -.9f))
    }
}
