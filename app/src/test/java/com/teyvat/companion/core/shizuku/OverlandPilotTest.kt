package com.teyvat.companion.core.shizuku

import org.junit.Assert.*
import com.teyvat.companion.core.agent.AgentActionProposal
import com.teyvat.companion.core.agent.NavigationCoreDecision
import kotlin.math.*
import org.junit.Test

class OverlandPilotTest {
    private val open = VisualTraversabilityPrediction(FloatArray(7) { .8f }, .8f, .1f, .1f)

    @Test fun dimViewVetoesAnOpenSector() {
        val dim = WaypointSession.lowVisibility(ByteArray(48 * 28 * 3) { 60 })
        assertTrue(dim)
        assertFalse(WaypointSession.lowVisibility(ByteArray(48 * 28 * 3) { 120 }))
        val goal = VisualWaypointPlanner().select(1, 1000, 0.0, 0.0, open, 0f, lowVisibility = dim)
        assertEquals(WaypointState.REJECT, goal.state)
        assertEquals("low_visibility", goal.reason)
    }

    @Test fun optionalExportedHeatmapMatchesPython() {
        val dir = System.getProperty("deviceFrames")?.let { java.io.File(it) }
        val file = dir?.resolve("jev_waypoint_v5.json")
        org.junit.Assume.assumeTrue(file?.isFile == true)
        val net = TinyVisualTraversabilityV5Net.fromJson(requireNotNull(file).readText())
        assertTrue(net.hasWaypointHead)
        val expected = requireNotNull(dir).resolve("waypoint_parity.txt").readText().trim().split(" ")
        val input = FloatArray(3 * net.stackFrames * 28 * 48) { (it % 256) / 127.5f - 1 }
        val actual = requireNotNull(net.predictStackedChw(input, 0.4).waypointProbabilities)
        assertEquals(85, expected.size)
        actual.forEachIndexed { i, p -> assertEquals("waypoint $i", expected[i].toFloat(), p, 1e-5f) }
    }

    @Test fun directionConditionsSelectionAndWrapsAtPi() {
        val planner = VisualWaypointPlanner()
        assertEquals("missing_heading", planner.select(1, 1000, 0.0, 0.0, open, 0f,
            headingObserved = false).reason)
        val left = planner.select(1, 1000, 0.0, -.64, open, 0f)
        val right = planner.select(2, 1800, 0.0, .64, open, 0f)
        assertTrue(left.controlRad < 0 && right.controlRad > 0)
        val wrapped = planner.select(3, 2500, Math.PI - .02, -Math.PI + .02, open, 0f)
        assertEquals(WaypointState.TRACK, wrapped.state)
        assertEquals(Math.PI - .02, wrapped.controlRad, .001)
        assertNull(wrapped.candidates.first().v)
    }

    @Test fun leftBridgeEntranceActuallyTurnsLeftDespiteRightRoute() {
        val bridge = open.copy(sectorOpenness = floatArrayOf(.7f,.96f,.54f,.1f,.1f,.1f,.1f))
        val goal = VisualWaypointPlanner().select(1, 1000, 0.0, .31, bridge, 0f)
        val p = NavPoint(0f, 0f)
        val target = NavPoint(100f, 32f)
        val policy = JevTraversalPolicy.fromJson(java.io.File("src/main/assets", JevTraversalPolicy.ASSET_PATH).readText())
        val core = com.teyvat.companion.core.agent.UnifiedNavigationCore(policy).decide(
            com.teyvat.companion.core.agent.NavigationCoreInput(
                ground, bridge, p, target, emptyList(), 0, null, 0.0, 0f, 0, 0f, 0, 0,
                desiredBearingRad = goal.controlRad, canLock = false))
        assertTrue(core.policyInput.targetBearingNorm < 0 && core.bearingDeg < 0)
        val action = requireNotNull(OverlandPilot(null).decide(core, p, target, null, 0.0, screen, goal))
        assertTrue(action.rx < 0 && action.ly == 0f && action.buttonsMask == 0)
    }

    @Test fun adjacentSectorMovesWithoutPivotingAndStagnationStopsIt() {
        val pilot = OverlandPilot(null)
        val p = NavPoint(0f, 0f)
        val goal = VisualWaypointPlanner().select(1, 1000, 0.0, .32, open, 0f)
        val core = decision(Math.toDegrees(goal.controlRad).toFloat())
        repeat(9) {
            val move = requireNotNull(pilot.decide(core, p, p, null, 0.0, screen, goal))
            assertTrue(move.ly < 0 && move.lx > .125f && move.rx == 0f)
        }
        assertNull(pilot.decide(core, p, p, null, 0.0, screen, goal))
    }

    @Test fun invalidOrRiskyGroundNeverFallsThroughToForward() {
        val p = NavPoint(0f, 0f)
        for (v in listOf(null, open.copy(deadWallRisk = .9f), open.copy(waterAheadRisk = .7f),
                open.copy(dropoffRisk = .6f), open.copy(groundWalkable = Float.NaN),
                open.copy(sectorOpenness = FloatArray(7) { if (it == 3) .9f else 0f }))) {
            val goal = VisualWaypointPlanner().select(1, 1000, 0.0, 0.0, v, 0f)
            assertEquals(WaypointState.REJECT, goal.state)
            assertNull(OverlandPilot(null).decide(decision(0f), p, p, null, 0.0, screen, goal))
        }
    }

    @Test fun heatmapChoosesVisiblePeakAndHonorsAbstention() {
        val planner = VisualWaypointPlanner()
        val scores = FloatArray(85).apply { this[4 * 12 + 3] = .7f; this[4 * 12 + 9] = .3f }
        val point = planner.select(1, 1000, 0.0, .2, open, 0f, scores)
        assertEquals(.29167f, point.candidates.first().u!!, .001f)
        assertTrue(point.controlRad < 0)
        scores[51] = .2f
        scores[84] = .5f
        assertEquals("no_point", planner.select(2, 2000, 0.0, .2, open, 0f, scores).reason)
        assertEquals("invalid_heatmap", planner.select(3, 3000, 0.0, .2, open, 0f, FloatArray(85)).reason)
        val turn = planner.select(4, 4000, 0.0, 2.1, open, 0f)
        assertEquals(WaypointState.TURN, turn.state)
    }

    @Test fun gapDropsHysteresis() {
        val planner = VisualWaypointPlanner()
        planner.select(1, 1000, 0.0, 0.0, open, 0f)
        assertEquals(0.0, planner.select(2, 1500, 0.0, .19, open, 0f).controlRad, .001)
        assertTrue(planner.select(4, 2100, 0.0, .19, open, 0f).controlRad > 0)
    }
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

    @Test fun climbGlideHysteresisResistsMossyCliffFlicker() {
        // Already climbing a mossy green cliff (clearCenter=0.54, upperWall=0.20, lDrop=0.01):
        // must remain CLIMBING instead of flipping to GLIDING.
        assertTrue(
            classifyHiddenRbRtAsClimbing(
                upperWallRatio = 0.20f,
                clearCenter = 0.54f,
                closeWallCenter = 0.35f,
                lowerDropoffRisk = 0.01f,
                prevWasClimbing = true,
                prevWasGliding = false
            )
        )
        // Genuine jump into open valley with dropoff transitions to GLIDING.
        assertFalse(
            classifyHiddenRbRtAsClimbing(
                upperWallRatio = 0.05f,
                clearCenter = 0.78f,
                closeWallCenter = 0.10f,
                lowerDropoffRisk = 0.22f,
                prevWasClimbing = true,
                prevWasGliding = false
            )
        )
        // Already gliding in open air stays GLIDING on minor horizon fluctuations.
        assertFalse(
            classifyHiddenRbRtAsClimbing(
                upperWallRatio = 0.28f,
                clearCenter = 0.52f,
                closeWallCenter = 0.20f,
                lowerDropoffRisk = 0.18f,
                prevWasClimbing = false,
                prevWasGliding = true
            )
        )
    }

    @Test fun overlandPilotStopsOnClimbGlideFlickerAndStagnantClimb() {
        val p = NavPoint(-3236f, 200f)
        val target = NavPoint(-1100f, 200f)
        val climbing = ground.copy(postureClimbing = 1f, staminaRatio = 0.55f)
        val gliding = ground.copy(postureGliding = 1f, staminaRatio = 0.55f)

        // Repeated climb <-> glide oscillation at the same cliff anchor stops cleanly.
        val flickerPilot = OverlandPilot(null)
        var stoppedOnFlicker = false
        for (i in 0..10) {
            val feat = if (i % 2 == 0) climbing else gliding
            if (flickerPilot.decide(decision(10f, feat), p, target, null, 0.0, screen) == null) {
                stoppedOnFlicker = true
                break
            }
        }
        assertTrue("Expected climb/glide flicker guard to stop", stoppedOnFlicker)
        assertTrue(flickerPilot.stopReason.contains("姿态抖动"))

        // Prolonged stationary climbing stops within 35 ticks instead of burning 138 ticks.
        val climbPilot = OverlandPilot(null)
        var stoppedOnStagnant = false
        for (i in 1..35) {
            if (climbPilot.decide(decision(0f, climbing), p, target, null, 0.0, screen) == null) {
                stoppedOnStagnant = true
                break
            }
        }
        assertTrue("Expected stagnant climb guard to stop", stoppedOnStagnant)
        assertTrue(climbPilot.stopReason.contains("攀爬受阻"))
    }

    @Test fun heatmapIgnoresMoonlitCobblestoneFalseWaterButRejectsRealWaterAndSupportsSpreadCorridor() {
        val planner = VisualWaypointPlanner()
        val roadHeat = FloatArray(85).apply {
            this[3 * 12 + 5] = 0.13f
            this[3 * 12 + 6] = 0.13f
            this[3 * 12 + 7] = 0.10f
            this[84] = 0.06f
            val rem = 1f - 0.42f
            for (c in 0 until 84) if (this[c] == 0f) this[c] = rem / 81f
        }
        val moonlitRoad = open.copy(waterAheadRisk = 0.65f)
        // Dry road confirmed by terrain grid: calibrated spread corridor tracks cleanly without false water veto.
        val ok = planner.select(1, 1000, 0.0, 0.0, moonlitRoad, 0f, roadHeat, onRoad = true, gridAheadWater = 0.0f)
        assertEquals(WaypointState.TRACK, ok.state)
        assertEquals("heatmap", ok.reason)
        // Genuine water confirmed by terrain grid or extreme V4 risk still rejects strictly.
        val realWater = planner.select(2, 1800, 0.0, 0.0, moonlitRoad, 0f, roadHeat, onRoad = false, gridAheadWater = 0.55f)
        assertEquals(WaypointState.REJECT, realWater.state)
        assertEquals("water", realWater.reason)
        val extremeWater = planner.select(3, 2600, 0.0, 0.0, open.copy(waterAheadRisk = 0.85f), 0f, roadHeat, onRoad = true, gridAheadWater = 0.0f)
        assertEquals(WaypointState.REJECT, extremeWater.state)
        assertEquals("water", extremeWater.reason)
        // High no_point probability (0.28) with low peak (<0.15) still rejects as uncertain.
        val ambiguous = FloatArray(85).apply {
            this[3 * 12 + 5] = 0.13f
            this[3 * 12 + 6] = 0.13f
            this[84] = 0.28f
            val rem = 1f - 0.54f
            for (c in 0 until 84) if (this[c] == 0f) this[c] = rem / 82f
        }
        val rej = planner.select(4, 3400, 0.0, 0.0, open, 0f, ambiguous, onRoad = true, gridAheadWater = 0.0f)
        assertEquals(WaypointState.REJECT, rej.state)
    }

    @Test fun moderateObstacleAvoidanceWaypointAdvancesSmoothlyWithoutStopTurnOscillation() {
        val planner = VisualWaypointPlanner()
        val heatCenter = FloatArray(85).apply { this[3 * 12 + 6] = 0.65f; this[3 * 12 + 5] = 0.35f }
        val heatLeft = FloatArray(85).apply { this[3 * 12 + 3] = 0.65f; this[3 * 12 + 4] = 0.35f }
        val g1 = planner.select(1, 1000, 0.0, 0.0, open, 0f, heatCenter)
        val g2 = planner.select(2, 1700, 0.0, 0.0, open, 0f, heatLeft)
        assertEquals(WaypointState.TRACK, g2.state)
        // Smoothed bearing must sit strictly between previous bearing (g1) and raw left cell (-30.8 deg)
        assertTrue("Expected smoothed left bearing, got ${Math.toDegrees(g2.controlRad)}",
            g2.controlRad < g1.controlRad && Math.toDegrees(g2.controlRad) > -30.5)

        // A -30 deg avoidance waypoint advances forward with gentle steering instead of stopping to pivot
        val pilot = OverlandPilot(null)
        val avoidGoal = VisualWaypoint(WaypointState.TRACK, "heatmap", 0.0, Math.toRadians(-30.0))
        val action = requireNotNull(pilot.decide(decision(-30f), NavPoint(0f, 0f), NavPoint(100f, 0f), null, 0.0, screen, avoidGoal))
        assertTrue("Expected forward advance during 30-deg avoidance, got ly=${action.ly}", action.ly < -0.5f)
        assertTrue("Expected left lateral stick, got lx=${action.lx}", action.lx < -0.3f)
        assertTrue("Expected gentle left camera follow, got rx=${action.rx}", action.rx in -0.4f..-0.1f)
    }

    @Test fun sunsetSpreadGroundCorridorTracksWhenNoPointLowButRejectsWhenNoPointElevated() {
        val planner = VisualWaypointPlanner()
        // Spread probability across 8 wide-open road cells (peak=0.10, corridorMass=0.28, groundMass=0.76, no_point=0.08)
        val spreadRoad = FloatArray(85).apply {
            for (c in 2..9) this[3 * 12 + c] = 0.095f
            this[3 * 12 + 6] = 0.105f
            this[3 * 12 + 5] = 0.095f
            this[84] = 0.08f
            val used = sum()
            val rem = 1f - used
            this[4 * 12 + 6] += rem
        }
        val tracked = planner.select(1, 1000, 0.0, 0.0, open, 0f, spreadRoad, onRoad = true, gridAheadWater = 0f)
        assertEquals(WaypointState.TRACK, tracked.state)
        assertEquals("heatmap", tracked.reason)

        // Elevated no_point=0.24 with diffuse peaks must STILL reject strictly!
        val unsafeSpread = FloatArray(85).apply {
            for (c in 2..9) this[3 * 12 + c] = 0.08f
            this[84] = 0.24f
            this[4 * 12 + 6] = 1f - sum()
        }
        val rejected = planner.select(2, 1800, 0.0, 0.0, open, 0f, unsafeSpread, onRoad = true, gridAheadWater = 0f)
        assertEquals(WaypointState.REJECT, rejected.state)
    }

    @Test fun heatmapRouteAlignmentBreaksStaleWrongSideLockOnBridgeFork() {
        val planner = VisualWaypointPlanner()
        // Lock onto right cell (+30.8 deg) while route is right (+30 deg)
        val rightHeat = FloatArray(85).apply { this[3 * 12 + 8] = 0.45f; this[3 * 12 + 5] = 0.25f; this[4 * 12 + 8] = 0.30f }
        val g1 = planner.select(1, 1000, 0.0, Math.toRadians(30.0), open, 0f, rightHeat)
        assertEquals(WaypointState.TRACK, g1.state)
        assertTrue(g1.controlRad > 0)

        // Now macro route swings -32 deg LEFT (bridge entrance), while stale right cell (+30.8 deg)
        // still has slightly higher raw prob (0.25) than left-center cell (-6.8 deg, 0.20).
        // Route alignment must break the stale right lock and select the route-aligned left cell!
        val forkHeat = FloatArray(85).apply {
            this[3 * 12 + 8] = 0.25f
            this[3 * 12 + 5] = 0.20f
            this[4 * 12 + 5] = 0.55f - 0.20f
            this[84] = 0.05f
            val rem = 1f - sum()
            this[4 * 12 + 4] += rem
        }
        val g2 = planner.select(2, 1700, 0.0, Math.toRadians(-32.0), open, 0f, forkHeat)
        assertEquals(WaypointState.TRACK, g2.state)
        assertTrue("Expected bridge-fork candidate to turn toward left route, got ${g2.candidates.first().angleDeg}",
            g2.candidates.first().angleDeg < 0)
    }

    @Test fun boundedRejectScanRecoversWithoutMovingForwardAndStopsWhenBudgetExhausted() {
        val pilot = OverlandPilot(null)
        val target = NavPoint(100f, -60f)
        val track = VisualWaypoint(WaypointState.TRACK, "heatmap", Math.toRadians(-35.0), 0.0)
        // Establish 3 active tracking steps first
        for (i in 0 until 3) {
            val act = requireNotNull(pilot.decide(decision(0f), NavPoint(i * 6f, 0f), target, null, 0.0, screen, track))
            assertTrue(act.ly < -0.5f)
        }
        // Now hit water ahead with route pointing left (-35 deg): up to 4 in-place camera scans (ly==0, lx==0, rx<0)
        val waterRej = VisualWaypoint(WaypointState.REJECT, "water", Math.toRadians(-35.0), Math.toRadians(-35.0))
        val pWater = NavPoint(18f, 0f)
        repeat(4) { tick ->
            val scan = requireNotNull(pilot.decide(decision(-35f), pWater, target, null, 0.0, screen, waterRej))
            assertEquals("Scan tick $tick must have zero forward motion", 0f, scan.ly, 0f)
            assertEquals("Scan tick $tick must have zero lateral motion", 0f, scan.lx, 0f)
            assertEquals("Scan tick $tick must not press buttons", 0, scan.buttonsMask)
            assertTrue("Scan tick $tick should pivot left toward macro route, got rx=${scan.rx}", scan.rx < -0.5f)
        }
        // 5th consecutive water rejection exhausts scan budget and stops cleanly
        assertNull(pilot.decide(decision(-35f), pWater, target, null, 0.0, screen, waterRej))
        assertTrue(pilot.stopReason.contains("water"))

        // Edge (dropoff) rejection NEVER enters scan recovery, even after active tracking
        val pilotEdge = OverlandPilot(null)
        for (i in 0 until 3) {
            requireNotNull(pilotEdge.decide(decision(0f), NavPoint(i * 6f, 0f), target, null, 0.0, screen, track))
        }
        val edgeRej = VisualWaypoint(WaypointState.REJECT, "edge", 0.0, 0.0)
        assertNull(pilotEdge.decide(decision(0f), NavPoint(18f, 0f), target, null, 0.0, screen, edgeRej))
    }

    @Test fun moderateRouteBendWalksSmoothlyWhileSteeringWithoutStopping() {
        val pilot = OverlandPilot(null)
        val p = NavPoint(0f, 0f)
        val target = NavPoint(100f, 50f)
        // 28 deg bend should keep walking continuously forward while turning camera smoothly
        val bend = requireNotNull(pilot.decide(decision(28f), p, target, null, 0.0, screen))
        assertTrue("Expected continuous forward walk on 28 deg bend, got ly=${bend.ly}", bend.ly <= -0.9f)
        assertTrue("Expected smooth right camera yaw on 28 deg bend, got rx=${bend.rx}", bend.rx in 0.25f..0.65f)

        // Sharp 95 deg reversal should still stop to pivot cleanly in place
        val sharp = requireNotNull(pilot.decide(decision(95f), p, target, null, 0.0, screen))
        assertEquals("Expected in-place pivot on 95 deg reversal", 0f, sharp.ly, 0f)
        assertTrue("Expected decisive right pivot, got rx=${sharp.rx}", sharp.rx > 0.7f)
    }

    @Test fun accidentalFallDeploysGliderOnceWithCooldownAndEmergencyRedeploys() {
        val pilot = OverlandPilot(null)
        val p = NavPoint(0f, 0f)
        val target = NavPoint(100f, 0f)
        val falling = ground.copy(postureAirborne = 1f, postureGliding = 0f, verticalFlow = 0.24f)

        // Tick 1: freefall triggers a single crisp BTN_A glider deploy pulse
        val d1 = requireNotNull(pilot.decide(decision(5f, falling), p, target, null, 0.0, screen))
        assertEquals("Expected BTN_A on first falling tick", UhidVirtualGamepad.BTN_A, d1.buttonsMask)
        assertEquals(150L, d1.holdMs)

        // Ticks 2 & 3: cooldown suppresses repeat BTN_A so an opening glider is never folded back up
        val d2 = requireNotNull(pilot.decide(decision(5f, falling), p, target, null, 0.0, screen))
        val d3 = requireNotNull(pilot.decide(decision(5f, falling), p, target, null, 0.0, screen))
        assertEquals("Tick 2 must not double-tap BTN_A", 0, d2.buttonsMask)
        assertEquals("Tick 3 must not double-tap BTN_A", 0, d3.buttonsMask)

        // Tick 4: stable gliding holds steady with zero button presses
        val stableGlide = ground.copy(postureGliding = 1f, verticalFlow = 0.06f)
        val d4 = requireNotNull(pilot.decide(decision(0f, stableGlide), p, target, null, 0.0, screen))
        assertEquals(0, d4.buttonsMask)

        // Tick 5: high-speed downward plunge during glide state triggers emergency glider redeploy
        val fastDrop = ground.copy(postureGliding = 1f, verticalFlow = 0.30f)
        val d5 = requireNotNull(pilot.decide(decision(0f, fastDrop), p, target, null, 0.0, screen))
        assertEquals("Expected emergency BTN_A redeploy on fast drop", UhidVirtualGamepad.BTN_A, d5.buttonsMask)
    }
}
