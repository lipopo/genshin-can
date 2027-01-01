package com.teyvat.companion.core.shizuku

import org.junit.Assert.*
import org.junit.Test

class WorldMapFeedbackTest {
    @Test fun regionOverviewAcquiresWideZoomAndRejectsBlankFrames() {
        val side = 1024
        val red = FloatArray(side * side) { (60 + (it % side / 19 * 61 + it / side / 31 * 47) % 140).toFloat() }
        val blue = FloatArray(red.size) { 250f - red[it] }
        val map = WorldMapRegistration(side, side, red, red, blue, -2048f, -2048f, 4f)
        val pixels = IntArray(640 * 400) { i ->
            val x = 512 + Math.round((i % 640 - 320) / .58f)
            val y = 512 + Math.round((i / 640 - 200) / .58f)
            if (x !in 0 until side) 0 else {
                val j = y * side + x
                red[j].toInt() * 0x10100 + blue[j].toInt()
            }
        }
        val prior = NavPoint(64f, 96f)
        val fix = requireNotNull(map.locate(pixels, 640, 400, prior, radius = 256f))
        assertEquals(.145f, fix.pxPerUnit, .004f)
        assertTrue(fix.center.distanceTo(NavPoint(0f,0f)) <= 8f)
        pixels.fill(0x708090)
        assertNull(map.locate(pixels, 640, 400, prior))
    }

    @Test fun coldGatherStartRequiresGroundedIdleAndExplicitMapRescue() {
        val goal = NavPoint(516f, 384f)
        assertTrue(canRecoverGatherStart(goal, true, true, true, true, false))
        assertFalse(canRecoverGatherStart(goal, false, true, true, true, false))
        assertFalse(canRecoverGatherStart(goal, true, false, true, true, false))
        assertFalse(canRecoverGatherStart(goal, true, true, false, true, false))
        assertFalse(canRecoverGatherStart(goal, true, true, true, false, false))
        assertFalse(canRecoverGatherStart(goal, true, true, true, true, true))
        assertFalse(canRecoverGatherStart(goal.copy(layer = 1), true, true, true, true, false))
        assertFalse(canRecoverGatherStart(NavPoint(-1008f,2336f), true, true, true, true, false))
    }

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
