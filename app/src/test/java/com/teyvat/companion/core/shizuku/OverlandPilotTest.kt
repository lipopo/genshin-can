package com.teyvat.companion.core.shizuku

import org.junit.Assert.*
import com.teyvat.companion.core.agent.AgentActionProposal
import com.teyvat.companion.core.agent.NavigationCoreDecision
import kotlin.math.*
import org.junit.Test

class OverlandPilotTest {
    private val screen = ScreenStateSnapshot(GenshinScreenState.OPEN_WORLD_GAMEPAD,
        .95f, GenshinControlMode.XBOX_GAMEPAD)
    private val ground = GenshinFrameFeatures(
        headingSin = 0f, headingCos = 1f, targetBearingNorm = 0f,
        clearFarLeft = 1f, clearLeft = 1f, clearCenter = 1f, clearRight = 1f, clearFarRight = 1f,
        upperWallRatio = 0f, lowerDropoffRisk = 0f, windCurrentScore = 0f,
        minimapRoad = 1f, minimapWater = 0f, motionFlow = .8f, verticalFlow = 0f,
        stuckScore = 0f, interactScore = 0f, staminaRatio = 1f, skillEReady = 0f,
        hpRatio = 1f, openWorld = 1f, postureAirborne = 0f, postureGliding = 0f, postureClimbing = 0f)
    private fun decision(error: Float, f: GenshinFrameFeatures = ground): NavigationCoreDecision {
        val command = AgentActionProposal("test", 0, "test", ly = -1f)
        val policy = JevActionDecision(TacticalMode.CRUISE_RUN, 1f, 0f, -1f, 0f, 0f, 0f, 0f, 0f, 0f)
        return NavigationCoreDecision(policy, command, command, false, error,
            NavPoint(0f, 0f), "", false, f)
    }

    @Test fun recoversHeadingAndAdvancesFromFacingBackwards() {
        val pilot = OverlandPilot(null)
        var p = NavPoint(0f, 0f)
        val target = NavPoint(110f, 0f)
        var heading = Math.PI
        repeat(26) {
            val action = requireNotNull(pilot.decide(decision(-Math.toDegrees(heading).toFloat()),
                p, target, null, heading, screen))
            val seconds = action.holdMs / 1000.0
            heading += sign(action.rx) * Math.toRadians(90.0) * seconds
            val forward = -action.ly * 5 * seconds
            p = NavPoint(p.x + (cos(heading) * forward).toFloat(), p.y + (sin(heading) * forward).toFloat())
            if (p.distanceTo(target) < 6) return
        }
        fail("never reached the simulated waypoint")
    }

    @Test fun unsafeObservationNeverAdvances() {
        val p = NavPoint(0f, 0f)
        val pilot = OverlandPilot(null)
        assertNull(pilot.decide(decision(0f, ground.copy(openWorld = 0f)), p, p, null, 0.0, screen))
        assertNull(pilot.decide(decision(0f), p, p, null, Double.NaN, screen))
        val fatigued = ground.copy(postureClimbing = 1f, staminaRatio = .1f)
        assertNull(pilot.decide(decision(0f, fatigued), p, p, null, 0.0, screen))
    }

    @Test fun swimmingDoesNotPivotOrSprint() {
        val pilot = OverlandPilot(null)
        val water = ground.copy(postureSwimming = 1f, staminaRatio = .32f)
        val p = NavPoint(0f, 0f)
        val a = requireNotNull(pilot.decide(decision(153f, water), p, p, null, 0.0, screen))
        assertEquals(0f, a.rx, 0f)
        assertEquals(0, a.buttonsMask)
        assertTrue(hypot(a.lx, a.ly) > .9f)
    }

    @Test fun stationaryBridgeWithCameraMotionStillStops() {
        val pilot = OverlandPilot(StallModel(1.98, -6.02))
        val bridge = ground.copy(v8 = JevV8TacticalContext(localRevisitDensity = 1f))
        val target = NavPoint(-3093.5f, 2331.8f)
        val actions = (1..42).map {
            pilot.decide(decision(110f, bridge), NavPoint(-1120f, 1320f), target, null, it * .4, screen)
        }
        assertTrue(actions.any { it != null && abs(it.lx) > .4f })
        assertNull(actions.last())
    }

    @Test fun bridgeNoiseCannotRenewEscapeBudget() {
        val watch = ProgressWatch()
        val actions = (1..42).map {
            val p = NavPoint(-1120f + it % 3 * 4, 1316f)
            watch.observe(p, 2219f, highRisk = true, climbing = false)
        }
        assertEquals(5, actions.count { it == ProgressWatch.State.ESCAPE })
        assertEquals(ProgressWatch.State.STOP, actions.last())
    }

    @Test fun verticalTravelGetsMoreTimeAndMotionResetsAttempts() {
        val watch = ProgressWatch()
        repeat(22) {
            assertEquals(ProgressWatch.State.FOLLOW, watch.observe(NavPoint(0f, 0f), 500f, true, true))
        }
        assertEquals(ProgressWatch.State.ESCAPE, watch.observe(NavPoint(0f, 0f), 500f, true, true))
        assertEquals(ProgressWatch.State.FOLLOW, watch.observe(NavPoint(24f, 0f), 476f, true, false))
        assertEquals(0, watch.attempts)
    }

    @Test fun movingAroundALoopIsNotRouteProgress() {
        val watch = ProgressWatch()
        repeat(160) { watch.observe(NavPoint((it % 2) * 40f, 20f), 500f, false, false) }
        assertEquals(ProgressWatch.State.STOP, watch.observe(NavPoint(0f, 20f), 500f, false, false))
    }

    @Test fun ordinaryProgressDoesNotExhaustBudget() {
        val watch = ProgressWatch()
        repeat(360) {
            assertEquals(ProgressWatch.State.FOLLOW,
                watch.observe(NavPoint(it * 4f, 20f), 2000f - it * 4f, false, false))
        }
    }

    @Test fun compressedCriticalHpDoesNotIncludeDarkRedTrack() {
        val pixels = IntArray(960 * 600)
        for (y in 554..558) {
            for (x in 386..570) pixels[y * 960 + x] = 0xA15F57
            for (x in 386..390) pixels[y * 960 + x] = 0xCD605E
        }
        assertTrue(readActiveHpRatio(pixels, 960, 600) in 0.02f..0.04f)
    }

    @Test fun modelUsesMagnitudeOfProgress() {
        val model = StallModel(1.9819631, -6.0204615)
        assertEquals(.87889, model.risk(0f), .0001)
        assertTrue(model.risk(.24f) < .1)
        assertEquals(model.risk(-.15f), model.risk(.15f), 0.0)
    }
}
