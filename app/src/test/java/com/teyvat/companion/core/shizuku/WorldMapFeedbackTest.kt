package com.teyvat.companion.core.shizuku

import org.junit.Assert.*
import org.junit.Test

class WorldMapFeedbackTest {
    private fun fix(x: Float, y: Float) = MapFix(NavPoint(x,y), .65f, .9f)

    @Test fun shortensPulseAndReversesAfterOvershoot() {
        val controller = WorldMapController(NavPoint(516f,404f))
        val far = requireNotNull(controller.next(fix(0f,600f)))
        assertTrue(far.lx > 0 && far.ly < 0)
        val near = requireNotNull(controller.next(fix(468f,404f)))
        assertTrue(near.ms < far.ms)
        assertTrue(requireNotNull(controller.next(fix(540f,404f))).lx < 0)
        assertNull(controller.next(fix(520f,404f)))
        assertFalse(controller.blocked)
    }

    @Test fun ordinaryWaypointCorrectsObservedMissBeforeSelection() {
        val goal = NavPoint(783f, 353.5f)
        val missed = MapFix(NavPoint(764f, 364f), .4949f, .78f)
        val waypoint = WorldMapController(goal, smallWaypoint = true)
        val correction = requireNotNull(waypoint.next(missed))
        assertTrue(correction.lx in 0f.. .34f && correction.ly < 0f)
        // If the first micro-nudge falls in the deadzone (no movement), the next pulse escalates.
        val escalated = requireNotNull(waypoint.next(missed))
        assertTrue(kotlin.math.hypot(escalated.lx, escalated.ly) > kotlin.math.hypot(correction.lx, correction.ly) + .05f)
        assertTrue(escalated.ms > correction.ms)
        assertNull(waypoint.next(MapFix(NavPoint(780f, 356f), .4949f, .78f)))
        assertFalse(waypoint.blocked)
        assertNull(WorldMapController(goal).next(missed))
    }

    @Test fun immobileMapAndWrongWayMotionStopWithoutConfirmation() {
        val controller = WorldMapController(NavPoint(500f,0f))
        repeat(4) { assertNotNull(controller.next(fix(0f,0f))) }
        assertNull(controller.next(fix(0f,0f)))
        assertTrue(controller.blocked)
        val reversed = WorldMapController(NavPoint(500f,0f))
        reversed.next(fix(0f,0f))
        assertNull(reversed.next(fix(-100f,0f)))
        assertTrue(reversed.blocked)
    }
}
