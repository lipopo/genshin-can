package com.teyvat.companion.core.shizuku

import org.junit.Assert.*
import org.junit.Test

class DailyProgressTest {
    private val header = "每日委托奖励"
    private val rewards = listOf("历练点阶段奖励", "长效历练点×874.2")

    @Test fun missingDiamondUsesMeasuredMotionAndWrapsAcrossNorth() {
        val origin = NavPoint(0f,0f)
        val east = NavPoint(10f,0f)
        assertEquals(0f, CommissionGuide.correctedAngle(origin,east,NavPoint(20f,0f),0f), .01f)
        assertEquals(1.571f, CommissionGuide.correctedAngle(origin,east,NavPoint(10f,10f),0f), .01f)
        assertEquals(.20f, CommissionGuide.correctedAngle(origin,NavPoint(-10f,1f),NavPoint(-20f,0f),0f), .01f)
    }

    @Test fun rejectMissingOrUniformMarkers() {
        assertNull(CommissionGuide.markerX(IntArray(5),960,600))
        val pixels = IntArray(960*600) { 0xff7637c1.toInt() }
        assertNull(CommissionGuide.markerX(pixels,960,600))
        pixels.fill(0)
        for (y in 181..199) for (x in 690..710) {
            val radius = kotlin.math.abs(x-700)+kotlin.math.abs(y-190)
            if (radius<=10) pixels[y*960+x] = if (radius<5) 0xffb9a1ff.toInt() else 0xff7637c1.toInt()
        }
        assertTrue(requireNotNull(CommissionGuide.markerX(pixels,960,600)) in 698..702)
    }

    @Test fun commissionCountIsSeparateFromWeeklyAndResin() {
        assertEquals(DailyProgress(0,0), DailyProgress.read(listOf("1/5",header,"0/4","0/120"), rewards))
        assertEquals(DailyProgress(3,120), DailyProgress.read(listOf(header+"3/4","120/120"), rewards))
        assertEquals(DailyProgress(4,null), DailyProgress.read(listOf(header,"4/4"), rewards))
    }

    @Test fun unrelatedOrAmbiguousCountersNeverCompleteTheDay() {
        assertNull(DailyProgress.read(listOf("4/4"), rewards))
        assertNull(DailyProgress.read(listOf(header,"4/4"), listOf("领取奖励")))
        assertNull(DailyProgress.read(listOf(header,"1/4","4/4"), rewards))
        assertNull(DailyProgress.read(listOf(header,"5/4"), rewards))
        assertNull(DailyProgress.read(listOf(header,"4/120"), rewards))
        assertNull(DailyProgress.read(listOf(header,"14/4"), rewards))
    }

    @Test fun icefieldRegistrationRejectsOutliersAndRequiresFourLandmarks() {
        val points = listOf(-8858.5f to -5645.2f, -8210.3f to -5627f, -7891.2f to -5572.4f,
            -8414.7f to -5395.7f, -8724.7f to -5174.7f)
        val anchors = points.mapIndexed { i, p -> TeyvatNavAnchor(i,"waypoint",p.first,p.second,16,"古兽冰原") }
        val dots = listOf(246f to 211f, 530f to 218f, 669f to 242f, 467f to 280f, 494f to 280f,
            440f to 321f, 304f to 417f, 561f to 510f)
        val fix = requireNotNull(CommissionMap.fit(dots,anchors,null))
        assertTrue(fix.center.distanceTo(NavPoint(-8323f,-5441f)) < 6f)
        assertNull(CommissionMap.fit(dots.take(3),anchors,null))
        assertNull(CommissionMap.fit(dots,anchors,NavPoint(0f,0f)))
    }
}
