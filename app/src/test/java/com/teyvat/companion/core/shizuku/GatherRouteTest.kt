package com.teyvat.companion.core.shizuku

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import com.teyvat.companion.core.shizuku.GatherClimbRecovery.Action

class GatherRouteTest {
    private val start = NavPoint(500f,390f)
    private val nodes = GatherNode.parse("1,风车菊,500.5,390\n2,风车菊,503.75,390.5\n3,苹果,505,391")
    private fun temp() = Files.createTempFile("gather", ".csv").toFile().also { it.deleteOnExit() }

    @Test fun isolatedSamplingChecksFullCatalogAcrossGridAndCooldownBoundaries() {
        val samples = listOf(-1f,5f,12f).mapIndexed { i, x -> GatherNode(i, "薄荷", NavPoint(x,0f)) }
        val ledger = temp().apply { writeText("0,100,RECEIPT\n") }
        val route = GatherRoute(samples, "薄荷", ledger, 1, now=101, isolatedOnly=true)
        assertEquals(2, route.sameMaterialNeighborsCount(samples[1]))
        assertEquals(3, route.sameMaterialNeighborsCount(samples[1], 7f))
        assertEquals(2, route.next(NavPoint(5f,0f))?.id)
    }

    @Test fun gridScoreMatchesReferenceAcrossNegativeCellsAndMaterialBoundaries() {
        val samples = listOf(-56.1f, -56f, -28f, -27.9f, -.1f, 0f, 28f, 28.01f, 56f).mapIndexed { i, x ->
            GatherNode(i, if (i%2==0) "薄荷" else "甜甜花", NavPoint(x,-28f))
        }
        val scorer = GatherRouteScorer(teleportAnchors = listOf(NavPoint(-160f,-28f)), allowTeleport = true)
        val buckets = GatherGrid(GatherRouteScorer.CLUSTER_RADIUS_UNITS, samples) { it.pos }
        for (n in samples) {
            fun score(index: GatherGrid<GatherNode>?) = scorer.score(NavPoint(1000f,0f),n,samples,
                LocalObstacleMemory(),GatherRegionStats(),emptySet(),null,null,5000L,index)
            val indexed = score(buckets)
            assertEquals(score(null).totalCost, indexed.totalCost, .001f)
            assertEquals(n.pos.x <= 0f, indexed.teleportAdjusted)
        }
    }

    @Test fun overlappingVerticalMissesDeferButDoNotDeleteNearbyNodes() {
        val cluster = GatherNode.parse("1,鸟蛋,0,0\n2,蘑菇,1,0\n3,薄荷,2,0\n4,甜甜花,35,0")
        val r = GatherRoute(cluster,"*",temp(),0)
        val pos = NavPoint(0f,0f)
        assertEquals(1,r.next(pos)?.id)
        r.finish(GatherResult.BLOCKED)
        assertEquals(2,r.next(pos)?.id)
        r.finish(GatherResult.EMPTY)
        assertEquals(4,r.next(pos)?.id)
        r.finish(GatherResult.RECEIPT)
        assertEquals(3,r.next(pos)?.id)
    }

    @Test fun fallDamageRequiresRepeatReadingAndHonorsDisabledTeleportAndSingleRestoreLimit() {
        val h = GatherHealth()
        assertEquals(GatherHealth.Step.WAIT,h.observe(.026f,true,true))
        assertEquals(GatherHealth.Step.WALK,h.observe(1f,true,true))
        assertEquals(GatherHealth.Step.WAIT,h.observe(.026f,false,true))
        assertEquals(GatherHealth.Step.WAIT,h.observe(.026f,true,true))
        assertEquals(GatherHealth.Step.RESTORE,h.observe(.026f,true,true))
        assertEquals(GatherHealth.Step.WALK,h.observe(1f,true,true))
        assertEquals(GatherHealth.Step.WAIT,h.observe(.15f,true,true))
        assertEquals(GatherHealth.Step.STOP,h.observe(.15f,true,true))
        val localOnly = GatherHealth()
        assertEquals(GatherHealth.Step.WAIT,localOnly.observe(.026f,true,false))
        assertEquals(GatherHealth.Step.STOP,localOnly.observe(.026f,true,false))
    }

    @Test fun pilotStallRequestsControlledDescentAndRequiresTwoGroundFrames() {
        val c = GatherClimbRecovery()
        c.requestRetreat()
        assertEquals(Action.DESCEND,c.step(start,4f,true,false,1f,.60f))
        assertEquals(Action.WAIT,c.step(start,4f,false,false,1f,.60f))
        assertEquals(Action.SKIP,c.step(start,4f,false,false,1f,.60f))
        val exhausted = GatherClimbRecovery()
        exhausted.requestRetreat()
        assertEquals(Action.STOP,exhausted.step(start,4f,true,false,0f,.10f))
    }

    @Test fun aCloseMinimapFixCannotEstablishAnEmptyCliff() {
        fun result(name: String, frames: Int): GatherResult {
            val route = GatherRoute(listOf(GatherNode(61,name,start)), "*", temp(), 0)
            route.next(start)
            route.closeFrames = frames
            return route.searchOutcome()
        }
        assertEquals(GatherResult.BLOCKED,result("琉璃袋",12))
        assertEquals(GatherResult.BLOCKED,result("鸟蛋",5))
        assertEquals(GatherResult.BLOCKED,result("薄荷",1))
        assertEquals(GatherResult.EMPTY,result("薄荷",4))
    }

    @Test fun incidentalPickupsRespectRequestDistanceAndLedgerAndKeepOriginalGoal() {
        val file = temp()
        val r = GatherRoute(nodes,"*",file,0)
        val original = requireNotNull(r.next(start))
        assertEquals("风车菊",original.material)
        assertNull(r.nearbyPickup("调查",start))
        assertNull(r.nearbyPickup("苹果",NavPoint(600f,390f)))
        val observed = requireNotNull(r.nearbyPickup("苹果",start))
        r.redirectPickup(observed)
        r.finish(GatherResult.RECEIPT)
        assertEquals(1,r.receipts)
        assertEquals(original,r.next(start))
        assertNull(r.nearbyPickup("苹果",start))
        assertTrue(file.readText().startsWith("3,"))
        val filtered = GatherRoute(nodes,"风车菊",temp(),0)
        filtered.next(start)
        assertNull(filtered.nearbyPickup("苹果",start))
    }

    @Test fun wholeCatalogChoosesAgainAfterSettlingAndKeepsNearbyNodesDistinct() {
        val all = GatherNode.parse(File("src/main/assets/map/gather_surface.csv").readText())
        val route = GatherRoute(all,"*",temp(),0)
        assertTrue(route.total > 18000)
        val p = NavPoint(-8323f,-5451f)
        val first = requireNotNull(route.next(p))
        assertTrue(first.pos.distanceTo(p) < 240f)
        route.finish(GatherResult.RECEIPT)
        val next = requireNotNull(route.next(first.pos))
        assertNotEquals(first.id,next.id)
        assertTrue(first.pos.distanceTo(next.pos) < 40f)
    }

    @Test fun onlyDescendAfterStationaryNearClimbAndVerifyLanding() {
        val r = GatherRoute(nodes, "*", temp(), 2)
        r.next(start)
        fun observe(d: Float = 3f, wall: Boolean = true, air: Boolean = false, flow: Float = .04f) =
            r.climb.step(start, d, wall, air, flow, .6f)
        repeat(6) { assertEquals(Action.PASS, observe(d = 20f)) }
        repeat(6) { assertEquals(Action.PASS, observe(flow = .22f)) }
        repeat(3) { assertEquals(Action.PASS, observe()) }
        assertEquals(Action.PASS, observe(wall = false))
        repeat(3) { assertEquals(Action.PASS, observe()) }
        assertEquals(Action.DESCEND, observe())
        assertEquals(Action.WAIT, observe(wall = false))
        assertEquals(Action.DESCEND, observe(d = 14f))
        assertEquals(Action.PASS, observe(air = true))
        assertEquals(Action.WAIT, observe(wall = false))
        assertEquals(Action.SKIP, observe(wall = false))
        r.finish(GatherResult.BLOCKED)
        r.next(start)
        assertEquals(Action.PASS, observe())
    }

    @Test fun longApproachNeedsMoreEvidenceAndRemembersBlockedAreaAcrossTargets() {
        val r = GatherRoute(nodes, "*", temp(), 2)
        r.next(start)
        fun tick() = r.climb.step(start, 33f, true, false, .02f, .7f)
        repeat(7) { assertEquals(Action.PASS, tick()) }
        assertEquals(Action.DESCEND, tick())
        r.rememberRetreat(start)
        assertFalse(r.repeatedObstacle)
        r.finish(GatherResult.BLOCKED)
        r.next(start)
        r.rememberRetreat(start.copy(x = start.x + 4f))
        assertTrue(r.repeatedObstacle)
    }

    @Test fun stopRetreatOnLowStaminaOrRepeatedFailure() {
        for (budget in listOf(0, 8)) {
            val climb = GatherClimbRecovery()
            fun tick(stamina: Float) = climb.step(start, 4f, true, false, .02f, stamina)
            repeat(3) { assertEquals(Action.PASS, tick(.5f)) }
            repeat(budget) { assertEquals(Action.DESCEND, tick(.5f)) }
            if (budget == 8) repeat(3) { assertEquals(Action.WAIT, tick(.5f)) }
            assertEquals(Action.STOP, tick(if (budget == 0) .1f else .5f))
            assertTrue(climb.stopped)
        }
    }

    @Test fun landingAfterFinalPulseDoesNotStopRoute() {
        val climb = GatherClimbRecovery()
        fun tick(wall: Boolean) = climb.step(start, 2.7f, wall, false, .08f, .32f)
        repeat(3) { assertEquals(Action.PASS, tick(true)) }
        repeat(8) { assertEquals(Action.DESCEND, tick(true)) }
        repeat(2) { assertEquals(Action.WAIT, tick(true)) }
        assertEquals(Action.WAIT, tick(false))
        assertEquals(Action.SKIP, tick(false))
        assertFalse(climb.stopped)
    }

    @Test fun persistsPerPlantReplansAndDoesNotCountMissingReceipts() {
        val f = temp()
        val r = GatherRoute(nodes, "风车菊", f, 2, 100)
        assertEquals(1,r.next(start)?.id)
        assertEquals(1,r.next(nodes.last().pos)?.id)
        r.finish(GatherResult.RECEIPT, 200)
        assertEquals(2,r.next(start)?.id)
        r.finish(GatherResult.EMPTY, 300)
        assertEquals(1,r.receipts)
        assertNull(r.next(start))
        assertEquals(3,GatherRoute(nodes,"*",f,0,400).next(start)?.id)
        assertEquals(2,GatherRoute(nodes,"*",f,0,2000000).next(start)?.id)
        assertEquals(1,GatherRoute(nodes,"*",f,0,200000000).next(start)?.id)
    }

    @Test fun filtersAndStopsApplyAcrossRegions() {
        val f = temp()
        val distant = GatherNode(4, "苹果", NavPoint(-5000f,0f))
        val r = GatherRoute(nodes + distant,"风车菊,苹果", f, 1)
        assertEquals(4,r.next(distant.pos)?.id)
        r.finish(GatherResult.UNVERIFIED)
        assertEquals(0,r.receipts)
        assertNull(r.next(start))
        assertTrue(runCatching { GatherRoute(nodes,"宝箱",f,0) }.isFailure)
    }

    @Test fun approachProbesAroundTheNodeNotTheCamera() {
        val r = GatherRoute(nodes, "*", temp(), 0)
        val point = requireNotNull(r.next(start)).pos
        assertEquals(point, r.searchGoal(4.9f))
        val goals = (2..28).map { r.searchTicks = it; r.searchGoal(4.9f) }
        assertTrue(goals.all { it.distanceTo(point) <= 7.01f })
        assertTrue(goals.any { it.x > point.x+6f } && goals.any { it.x < point.x-6f })
        assertEquals(point, r.searchGoal(14f))
        r.finish(GatherResult.EMPTY)
        assertEquals(r.next(start)?.pos, r.searchGoal(4f))
    }

    @Test fun emptyClusterDefersButDoesNotDropSameMaterialAcrossRestart() {
        val file = temp()
        val set = nodes + GatherNode(4,"风车菊",NavPoint(504f,390f))
        val r = GatherRoute(set,"*",file,0,100)
        repeat(2) { r.next(start); r.finish(GatherResult.EMPTY,105) }
        val resumed = GatherRoute(set,"*",file,0,120)
        assertEquals(3,resumed.next(start)?.id)
        resumed.finish(GatherResult.RECEIPT,121)
        assertEquals(4,resumed.next(start)?.id)
        assertEquals(4,GatherRoute(set,"风车菊",file,0,130).next(start)?.id)
    }

    @Test fun glintNeedsFourArmsAndMustExcludeHudAndCharacter() {
        val p = IntArray(960*600)
        fun draw(x: Int, y: Int, cross: Boolean): GatherGlint.Hint? {
            p.fill(0)
            for (j in -8..8) {
                p[y*960+x+j] = -1
                if (cross) p[(y+j)*960+x] = -1
            }
            return GatherGlint.detect(p,960,600)
        }
        assertNull(draw(740,380,false))
        assertNull(draw(480,380,true))
        assertNull(draw(850,450,true))
        assertTrue(requireNotNull(draw(740,380,true)).angle > 0)
        assertTrue(requireNotNull(draw(150,340,true)).angle < 0)
    }

    @Test fun resumeRequiresRecentReliableTrackAndTwoFreshLocalMatches() {
        val file = temp()
        val hint = RecentMinimapFix(file)
        val fix = MinimapFix(NavPoint(456f,108f),.444f,546,2)
        hint.record(fix, 10)
        assertNull(hint.load(11))
        hint.record(fix, 12)
        val loaded = requireNotNull(RecentMinimapFix(file).load(15))
        assertFalse(hint.corroborates(loaded, fix))
        assertFalse(hint.corroborates(loaded, fix.copy(pos = start)))
        assertFalse(hint.corroborates(loaded, fix))
        assertTrue(hint.corroborates(loaded, fix))
        assertNull(hint.load(1_000_000))
        assertNull(hint.load(1))
        file.writeText("12,NaN,0")
        assertNull(hint.load(15))
    }

    @Test fun genericXAndCookingAreNotGatherCommands() {
        assertTrue(GatherEvidence.retryEntryFrame(GenshinScreenState.TITLE_OR_DOOR, 1))
        assertFalse(GatherEvidence.retryEntryFrame(GenshinScreenState.TITLE_OR_DOOR, 4))
        assertFalse(GatherEvidence.retryEntryFrame(GenshinScreenState.DIALOG_NPC, 1))
        assertFalse(GatherEvidence.retryEntryFrame(GenshinScreenState.WELKIN_MOON, 1))
        assertFalse(GatherEvidence.canWaitAtEntry(GenshinScreenState.WELKIN_MOON))
        assertFalse(GatherEvidence.canWaitAtEntry(GenshinScreenState.DIALOG_NPC))
        assertTrue(GatherEvidence.canWaitAtEntry(GenshinScreenState.LOADING_SCREEN))
        val s = ScreenStateSnapshot(GenshinScreenState.OPEN_WORLD_GAMEPAD, .99f,
            GenshinControlMode.XBOX_GAMEPAD, lootInteractPrompt = true)
        fun route(f: ScreenStateSnapshot) = WorkflowBrainRouter.decideRoute(f,AgentMissionType.WORLD_GATHER,true,true)
        assertEquals(WorkflowBrainRouter.RouteAction.RUN_TRAVERSAL_STEP,route(s))
        assertEquals(WorkflowBrainRouter.RouteAction.ENGAGE_COMBAT,route(s.copy(combatEngaged=true)))
        assertFalse(GatherEvidence.selected("烹饪", "苹果"))
        assertFalse(GatherEvidence.selected("苹果树", "苹果"))
        assertTrue(GatherEvidence.selected("风 车 菊", "风车菊"))
        assertTrue(GatherEvidence.selected(">薄荷", "薄荷"))
        assertFalse(GatherEvidence.selected(">烹饪薄荷", "薄荷"))
        assertEquals(0,GatherEvidence.pickedCount(listOf("风车菊", "摩拉×24"),"风车菊"))
        assertEquals(2,GatherEvidence.pickedCount(listOf("风 车菊 × 2"),"风车菊"))
        assertEquals(1,GatherEvidence.pickedCount(listOf("获得","薄荷1"),"薄荷"))
        assertEquals(0,GatherEvidence.pickedCount(listOf("薄荷","薄荷0","薄荷1/5"),"薄荷"))
        assertEquals(0,GatherEvidence.pickedCount(listOf("慕风蘑菇1"),"蘑菇"))
        assertEquals(1,GatherEvidence.pickedCount(listOf("获得 薄荷 1"),"薄荷"))
        for (line in listOf("蘑菇,1","蘑菇、1","蘑菇，1")) {
            assertEquals(1,GatherEvidence.pickedCount(listOf(line),"蘑菇"))
        }
        assertEquals(0,GatherEvidence.pickedCount(listOf("慕风蘑菇×1","蘑菇×1000"),"蘑菇"))
        assertEquals(3,GatherEvidence.pickedCount(listOf("获得 蘑菇×2","蘑菇×1"),"蘑菇"))
    }

    @Test fun sunsetAndFalseLevelDoNotInterruptGatheringButDamageAndHpBarsDo() {
        val threat = GatherThreat()
        val red = ScreenStateSnapshot(GenshinScreenState.OPEN_WORLD_GAMEPAD, .99f,
            GenshinControlMode.XBOX_GAMEPAD, combatEngaged = true, combatScore = .61f,
            threatChevron = true, enemyIndicatorVisible = true)
        assertFalse(threat.filter(red, false).combatEngaged)
        assertNull(threat.filter(red.copy(enemyLevelX = .25f), false).enemyLevelX)
        assertNull(threat.filter(red.copy(targetBarX = .4f), false).targetBarX)
        assertTrue(threat.filter(red.copy(activeHpRatio = .8f), false).combatEngaged)
        repeat(4) { threat.filter(red, false) }
        assertFalse(threat.filter(red, false).combatEngaged)
        assertTrue(threat.filter(red.copy(targetBarX = -.2f), true).combatEngaged)
        val entry = GatherThreat()
        val edge = red.copy(targetBarX = .23f, targetBarY = .31f)
        assertFalse(entry.filter(edge, true, awaitingOrigin = true).combatEngaged)
        assertFalse(entry.filter(edge.copy(targetBarX = -.21f), true, awaitingOrigin = true).combatEngaged)
        assertFalse(entry.filter(edge.copy(targetBarX = -.22f), true, awaitingOrigin = true).combatEngaged)
        assertTrue(entry.filter(edge.copy(activeHpRatio = .8f), true, awaitingOrigin = true).combatEngaged)
    }

    @Test fun longSamplingRouteIsDeferredWithoutClaimingAnAttempt() {
        val ledger = temp()
        val target = GatherNode(11913, "薄荷", NavPoint(691f, 424.7f))
        val pos = NavPoint(576f, 472f)
        fun route(isolated: Boolean) = GatherRoute(listOf(target), "*", ledger, 0,
            isolatedOnly = isolated).also {
            assertEquals(target, it.next(pos))
            it.routeTicks = 1
        }
        val r = route(true)
        assertFalse(route(false).deferSamplingDetour(124f, 600f, .91f))
        assertFalse(r.deferSamplingDetour(124f, 600f, .6f))
        assertFalse(r.deferSamplingDetour(50f, 240f, .91f))
        assertFalse(r.deferSamplingDetour(124f, 490f, .91f))
        r.pendingAt = 123L
        assertFalse(r.deferSamplingDetour(124f, 600f, .91f))
        r.pendingAt = -1L
        r.routeTicks = 2
        assertFalse(r.deferSamplingDetour(124f, 600f, .91f))
        r.routeTicks = 1
        assertTrue(r.deferSamplingDetour(124f, 600f, .91f))
        assertNull(r.current)
        assertNull(r.next(pos))
        assertEquals(0, r.visited)
        assertEquals("", ledger.readText())
    }

    @Test fun arrivingAtSamplingFlankClearsStaleDetourBudget() {
        val target = GatherNode(99, "薄荷", NavPoint(0f, 0f))
        fun stalled(isolated: Boolean): GatherRoute {
            val r = GatherRoute(listOf(target), "*", temp(), 0, isolatedOnly = isolated)
            r.next(NavPoint(20f, 0f))
            repeat(4) { assertFalse(r.needDetour(15f)) }
            assertTrue(r.needDetour(15f))
            r.flankGoal = NavPoint(14f, 0f)
            return r
        }
        val r = stalled(true)
        assertFalse(r.settleSamplingFlank(NavPoint(14f, 0f), .6f))
        assertFalse(r.settleSamplingFlank(NavPoint(22f, 0f), .9f))
        assertTrue(r.settleSamplingFlank(NavPoint(14f, 0f), .9f))
        assertNull(r.flankGoal)
        repeat(4) { assertFalse(r.needDetour(14f)) }
        assertTrue(r.needDetour(14f))
        assertTrue(stalled(true).settleSamplingFlank(NavPoint(4f, 0f), .9f))
        assertFalse(stalled(false).settleSamplingFlank(NavPoint(14f, 0f), .9f))
    }

    @Test fun wallStallReturnsToOverlandPilotAndClearsOnApproach() {
        val r = GatherRoute(nodes,"*",temp(),0)
        r.next(start)
        repeat(4) { assertFalse(r.needDetour(18.707224f)) }
        assertTrue(r.needDetour(18.707224f))
        assertTrue(r.needDetour(13f))
        assertFalse(r.needDetour(6f))
        assertFalse(r.needDetour(11f))
        repeat(12) { assertFalse(r.needDetour(3f)) }
    }

    @Test fun coldStartOutsideOriginalAtlas() {
        // Read an outlying 1024-unit tile directly, independent of the runtime's 3x3 window.
        val path = "src/main/assets/map/gather_tiles.bin"
        val data = listOf(File(path), File("app/$path")).first { it.isFile }.readBytes()
        val input = java.nio.ByteBuffer.wrap(data).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val ox = input.int
        val oy = input.int
        val count = input.int
        var offset = 12 + 8*count
        val atlas = GatherAtlas(data)
        val base = MinimapLocalizer(1,1,FloatArray(1),FloatArray(1),FloatArray(1))
        base.extraTiles = atlas
        var checked = 0
        repeat(count) {
            val col = input.short.toInt()
            val row = input.short.toInt()
            val len = input.int
            if (col to row in setOf(26 to 21, 14 to 20)) {
                val tile = java.util.zip.GZIPInputStream(data.inputStream(offset,len)).use { it.readBytes() }
                val pixels = IntArray(640*400) { i ->
                    val x = 128 + Math.round((i%640-320)/1.92f)
                    val y = 128 + Math.round((i/640-200)/1.92f)
                    if (x !in 0..255 || y !in 0..255) 0 else {
                        val j = 2*(256*y+x)
                        val c = (tile[j].toInt() and 255) or ((tile[j+1].toInt() and 255) shl 8)
                        ((c and 0xf800) shl 8) or ((c and 0x07e0) shl 5) or ((c and 31) shl 3)
                    }
                }
                val expected = NavPoint(col*1024+512f-ox,row*1024+512f-oy)
                val fix = atlas.recover(base,pixels,640,400)
                println("OUTSIDE_MAP $expected got $fix")
                assertTrue("$expected got $fix", fix != null && fix.center.distanceTo(expected) <= 12f)
                checked++
            }
            offset += len
        }
        assertEquals(2,checked)
    }

    @Test fun surfacePointsHaveAMatchingNavigationWindow() {
        val root = listOf(File("src/main/assets/map"), File("app/src/main/assets/map")).first { it.isDirectory }
        val pts = GatherNode.parse(File(root,"gather_surface.csv").readText())
        assertTrue(pts.size > 18000)
        assertEquals(pts.size,pts.distinctBy { it.id }.size)
        assertTrue(pts.all { it.pos.layer == 0 && it.pos.mapId == 2 })
        assertTrue(pts.any { it.material == "风车菊" && it.pos.distanceTo(start)<1f })
        val extra = GatherAtlas(File(root,"gather_tiles.bin").readBytes())
        val base = MinimapLocalizer(1450,1250,FloatArray(0),FloatArray(0),FloatArray(0))
        base.extraTiles = extra
        val groups = pts.groupBy { it.pos.x.toInt()/512 to it.pos.y.toInt()/512 }
        for (n in groups.values.flatten()) {
            val area = base.region(n.pos)
            assertTrue("x ${n.id}", n.pos.x in area.minX..area.minX+(if(area === base) 5800f else 3072f))
            assertTrue("y ${n.id}", n.pos.y in area.minY..area.minY+(if(area === base) 5000f else 3072f))
        }
    }

    @Test fun visualTrackerFollowsConvergingGlintWithYawAndRejectsStagnantPullAway() {
        val tracker = VisualTargetTracker()
        val node = GatherNode(9048, "蘑菇", NavPoint(174f, 397.5f))
        tracker.reset(node)
        assertEquals(GatherHeightRelation.UNKNOWN, tracker.currentState?.estimatedHeightRelation)
        assertEquals(GatherAttachmentType.UNKNOWN, tracker.currentState?.attachmentType)

        // Reproduce 9048 converging glint sequence past old cap=4 -> must keep tracking + steer camera rx
        val xs = listOf(0.088f, 0.143f, 0.215f, 0.289f, 0.360f, 0.430f)
        val ys = listOf(0.380f, 0.385f, 0.407f, 0.433f, 0.480f, 0.540f)
        var t = 1000L
        var lastCmd: VisualServoCommand? = null
        for (i in xs.indices) {
            val cmd = tracker.observeGlint(GatherGlint.Hint(xs[i], ys[i]), distance = 2.5f, blockedAhead = 0.1f, nowMs = t)
            assertNotNull("Expected converging glint step $i to stay locked", cmd)
            if (xs[i] < 0.30f) assertTrue("Expected negative yaw toward left glint, got ${cmd!!.rx}", cmd.rx < -0.1f)
            lastCmd = cmd
            t += 300L
        }
        assertEquals(GatherPhase.FINE_ALIGN, lastCmd?.phase)

        // Short-term blink memory holds for up to 2 frames (<= 1.8s), then clears cleanly
        val mem1 = tracker.observeGlint(null, distance = 2.5f, blockedAhead = 0.1f, nowMs = t)
        assertNotNull(mem1)
        assertTrue(mem1!!.fromMemory)
        val mem2 = tracker.observeGlint(null, distance = 2.5f, blockedAhead = 0.1f, nowMs = t + 300L)
        assertNotNull(mem2)
        assertNull(tracker.observeGlint(null, distance = 2.5f, blockedAhead = 0.1f, nowMs = t + 600L))

        // Reproduce 9046 false stationary glint pulling away (d: 8.6 -> 10.6u) -> rejected & blacklisted
        val tracker2 = VisualTargetTracker()
        tracker2.reset(GatherNode(9046, "蘑菇", NavPoint(201.5f, 416.5f)))
        assertNotNull(tracker2.observeGlint(GatherGlint.Hint(0.088f, 0.53f), distance = 8.6f, blockedAhead = 0.1f, nowMs = 1000L))
        assertNull(tracker2.observeGlint(GatherGlint.Hint(0.088f, 0.53f), distance = 10.6f, blockedAhead = 0.1f, nowMs = 1400L))
        // Re-observing the same blacklisted pixel stays rejected
        assertNull(tracker2.observeGlint(GatherGlint.Hint(0.090f, 0.53f), distance = 10.4f, blockedAhead = 0.1f, nowMs = 1800L))
    }

    @Test fun localObstacleMemoryPenalizesBlockedPathGeneratesFlankAndPersists() {
        val obsFile = Files.createTempFile("gather_obs", ".csv").toFile().also { it.deleteOnExit() }
        val mem = LocalObstacleMemory(obsFile)
        val player = NavPoint(160f, 380f)
        val wallNode = GatherNode(988, "慕风蘑菇", NavPoint(160f, 392f))
        val openNode = GatherNode(9050, "蘑菇", NavPoint(176f, 380f))

        mem.recordObstacle(player, wallNode.pos, "CLIMB_EAVE_STALL", wasClimbing = true, hasEave = true, nowMs = 5000L)
        assertTrue(mem.routePenalty(player, wallNode.pos, nowMs = 5500L) > 30f)
        assertEquals(0f, mem.routePenalty(player, openNode.pos, nowMs = 5500L), 0.01f)

        // Alternate-side flanking point is rotated off the blocked direct line
        val flank = mem.alternateApproachPoint(player, wallNode.pos, attempt = 0, nowMs = 5500L)
        assertNotNull(flank)
        assertTrue("Flank should step laterally around building", kotlin.math.abs(flank!!.x - wallNode.pos.x) > 8f)

        // Route defers blocked wallNode in favor of openNode without deleting wallNode
        val ledger = temp()
        val route = GatherRoute(listOf(wallNode, openNode), "*", ledger, 0, now = 5600L, obstacles = mem)
        assertEquals(openNode.id, route.next(player, nowMs = 5600L)?.id)
        route.finish(GatherResult.RECEIPT, now = 5700L)
        assertEquals(wallNode.id, route.next(player, nowMs = 5800L)?.id)
        assertNotNull("Approaching remembered obstacle should schedule a flanking point", route.flankGoal)

        // Persistence round-trip
        val reloaded = LocalObstacleMemory(obsFile)
        assertEquals(1, reloaded.snapshot(nowMs = 6000L).size)
        assertTrue(reloaded.snapshot(nowMs = 6000L).first().wasClimbing)
    }

    @Test fun forbiddenNonMaterialPromptsAreRejectedEvenWithPrefix() {
        for (bad in listOf("烹饪", "X烹饪", ">调查", "对话", "精致的宝箱", "复苏", "商店", "合成台", "进入秘境")) {
            assertTrue("Expected forbidden: $bad", GatherEvidence.isForbiddenPrompt(bad))
            assertFalse(GatherEvidence.selected(bad, bad))
        }
        assertFalse(GatherEvidence.isForbiddenPrompt("慕风蘑菇"))
        assertTrue(GatherEvidence.selected(">慕风蘑菇", "慕风蘑菇"))
        // Real farmer-pad ML Kit confusable (11721): 慕凤蘑菇 -> 慕风蘑菇 (allowed only on >=4 chars)
        assertTrue(GatherEvidence.selected("慕凤蘑菇", "慕风蘑菇"))
        assertEquals(1, GatherEvidence.pickedCount(listOf("获得 慕凤蘑菇 1"), "慕风蘑菇"))
        // Never allow short-name or cross-material false matches
        assertFalse(GatherEvidence.selected("慕凤蘑菇", "蘑菇"))
        assertFalse(GatherEvidence.selected("风蘑菇", "慕风蘑菇"))
    }

    @Test fun sameMaterialClusterGetsPriorityAndEarlyLowStaminaClimbDescendsSafely() {
        val p = NavPoint(211f, 419f)
        val pinecone1 = GatherNode(6051, "松果", NavPoint(211.5f, 419f))
        val mushroom = GatherNode(9046, "蘑菇", NavPoint(205f, 419f)) // 6u away
        val pinecone2 = GatherNode(6058, "松果", NavPoint(218.5f, 419f)) // 7.5u away, same cluster as 6051!
        val r = GatherRoute(listOf(pinecone1, mushroom, pinecone2), "*", temp(), 0)
        assertEquals(6051, r.next(p)?.id)
        r.finish(GatherResult.RECEIPT)
        // Cluster bonus (-12u) keeps harvesting stacked pinecones before walking away to a different material
        assertEquals(6058, r.next(p)?.id)

        // Early safe descent triggers at stamina=0.24 before OverlandPilot hard cutoff, while 0.10 still STOP
        val climb = GatherClimbRecovery()
        assertEquals(Action.DESCEND, climb.step(p, 50f, true, false, .25f, .24f))
        assertFalse(climb.stopped)
        val critical = GatherClimbRecovery()
        repeat(3) { assertEquals(Action.PASS, critical.step(p, 4f, true, false, .02f, .50f)) }
        assertEquals(Action.STOP, critical.step(p, 4f, true, false, .02f, .10f))
        assertTrue(critical.stopped)

        // Sideways cliff climbing with high background motion still descends safely after 18 stationary XY ticks
        val sidestep = GatherClimbRecovery()
        repeat(17) { assertEquals(Action.PASS, sidestep.step(p, 40f, true, false, .30f, .70f)) }
        assertEquals(Action.DESCEND, sidestep.step(p, 40f, true, false, .30f, .70f))
    }

    @Test fun desensitizedReceiptReplayCoversStackedExpiryForbiddenAndWallConfusables() {
        // Real OCR transcripts observed across farmer-pad g9a..g22a and p0-b0..p0-v8 runs
        data class PromptCase(val row: String, val want: String, val allow: Boolean)
        val prompts = listOf(
            PromptCase(">薄荷", "薄荷", true),
            PromptCase("风车菊", "风车菊", true),
            PromptCase("慕风蘑菇", "慕风蘑菇", true),
            PromptCase("慕凤蘑菇", "慕风蘑菇", true), // ML Kit single-stroke confusable on 11721
            PromptCase("蘑菇", "慕风蘑菇", false),
            PromptCase("调查", "慕风蘑菇", false),
            PromptCase("烹饪", "甜甜花", false),
            PromptCase("与杜拉夫对话", "薄荷", false),
            PromptCase("精致的宝箱", "松果", false),
            PromptCase("传送锚点", "风车菊", false),
            PromptCase("复苏", "甜甜花", false),
            PromptCase("商店", "蘑菇", false)
        )
        for (c in prompts) {
            assertEquals("prompt=${c.row} want=${c.want}", c.allow, GatherEvidence.selected(c.row, c.want))
        }

        // Receipt replay helper mirroring GatherRuntime.observeReceipt toast-expiry lowering logic
        fun replayReceipt(item: String, beforeCount: Int, frames: List<List<String>>): GatherResult {
            var baseline = beforeCount
            for (lines in frames) {
                val now = GatherEvidence.pickedCount(lines, item)
                if (now < baseline) baseline = now
                if (now > baseline) return GatherResult.RECEIPT
            }
            return GatherResult.UNVERIFIED
        }

        // 1. Standard delimiter variants observed on farmer-pad
        assertEquals(GatherResult.RECEIPT, replayReceipt("薄荷", 0, listOf(listOf("薄荷1"))))
        assertEquals(GatherResult.RECEIPT, replayReceipt("日落果", 0, listOf(listOf("日落果 1"))))
        assertEquals(GatherResult.RECEIPT, replayReceipt("风车菊", 0, listOf(listOf("风车菊,1"))))
        assertEquals(GatherResult.RECEIPT, replayReceipt("慕风蘑菇", 0, listOf(listOf("慕风蘑菇 1"))))
        // 2. Stacked cluster pickup: already had 1 on-screen, second pickup raises count 1 -> 2
        assertEquals(GatherResult.RECEIPT, replayReceipt("甜甜花", 1, listOf(listOf("甜甜花 ×1"), listOf("甜甜花 ×2"))))
        // 3. Previous toast expired right after X press (1 -> 0 -> 1) still confirms fresh pickup!
        assertEquals(GatherResult.RECEIPT, replayReceipt("松果", 1, listOf(emptyList(), listOf("松果 1"))))
        // 4. Non-target loot / Mora / EXP / vanished prompt MUST stay UNVERIFIED
        assertEquals(GatherResult.UNVERIFIED, replayReceipt("蘑菇", 0, listOf(listOf("摩拉 24", "冒险阅历 10"), emptyList())))
        assertEquals(GatherResult.UNVERIFIED, replayReceipt("风车菊", 1, listOf(listOf("风车菊 1"), listOf("风车菊 1"))))
    }

    @Test fun accountScopeIsolatesLedgersObstaclesAndStatsWithoutBreakingDefault() {
        val baseDir = File.createTempFile("gather_accounts", "").apply { delete(); mkdirs() }
        val defaultScope = GatherAccountScope(baseDir, "")
        assertEquals("default", defaultScope.accountId)
        assertEquals(File(baseDir, "gather_ledger.csv"), defaultScope.ledgerFile)

        val accA = GatherAccountScope(baseDir, "uid_main#1")
        val accB = GatherAccountScope(baseDir, "uid_alt_2")
        assertEquals("uid_main_1", accA.accountId)
        assertNotEquals(accA.ledgerFile, accB.ledgerFile)

        val n1 = GatherNode(101, "风车菊", NavPoint(500f, 380f))
        val n2 = GatherNode(102, "风车菊", NavPoint(510f, 380f))

        // Account A harvests n1 -> n1 enters 48h cooldown ONLY in Account A
        val statsA = GatherRegionStats(accA.statsFile)
        val routeA = GatherRoute(listOf(n1, n2), "风车菊", accA.ledgerFile, 0, now = 10_000L, stats = statsA)
        assertEquals(101, routeA.next(NavPoint(500f, 380f), nowMs = 10_000L)?.id)
        routeA.finish(GatherResult.RECEIPT, now = 10_500L)

        // Restarting Account A skips 101; Account B still sees 101 and has zero stats bleed
        val routeA2 = GatherRoute(listOf(n1, n2), "风车菊", accA.ledgerFile, 0, now = 20_000L, stats = GatherRegionStats(accA.statsFile))
        assertEquals(102, routeA2.next(NavPoint(500f, 380f), nowMs = 20_000L)?.id)
        val statsB = GatherRegionStats(accB.statsFile)
        val routeB = GatherRoute(listOf(n1, n2), "风车菊", accB.ledgerFile, 0, now = 20_000L, stats = statsB)
        assertEquals(101, routeB.next(NavPoint(500f, 380f), nowMs = 20_000L)?.id)
        assertTrue(statsB.snapshot().isEmpty())
    }

    @Test fun dynamicRouteScorerPrioritizesDenseClusterRespectsStatsAndTeleportDiscount() {
        val origin = NavPoint(0f, 0f)
        // Solitary node 30u east vs dense 4-node cluster 38u north
        val solitary = GatherNode(1, "薄荷", NavPoint(30f, 0f))
        val c1 = GatherNode(2, "薄荷", NavPoint(0f, 38f))
        val c2 = GatherNode(3, "薄荷", NavPoint(4f, 40f))
        val c3 = GatherNode(4, "薄荷", NavPoint(-4f, 41f))
        val c4 = GatherNode(5, "薄荷", NavPoint(2f, 44f))
        val route = GatherRoute(listOf(solitary, c1, c2, c3, c4), "薄荷", temp(), 0)
        val picked = route.next(origin, nowMs = 1_000L)
        assertNotNull(picked)
        assertTrue("Dense 4-node cluster should beat solitary node 8u closer, got ${picked!!.id}", picked.id in setOf(2, 3, 4, 5))
        assertTrue((route.lastScoreBreakdown?.clusterBonus ?: 0f) <= -15f)

        // Empirical region stats bias: repeatedly blocked region gets deferred vs productive region at similar distance
        val statsFile = temp()
        val stats = GatherRegionStats(statsFile)
        val badPos = NavPoint(50f, 0f)
        val goodPos = NavPoint(-55f, 0f)
        stats.record(badPos, "甜甜花", GatherResult.BLOCKED, 1000L)
        stats.record(badPos, "甜甜花", GatherResult.BLOCKED, 2000L)
        stats.record(goodPos, "甜甜花", GatherResult.RECEIPT, 3000L)
        stats.record(goodPos, "甜甜花", GatherResult.RECEIPT, 4000L)
        assertTrue(stats.costAdjustment(badPos, "甜甜花") > 20f)
        assertTrue(stats.costAdjustment(goodPos, "甜甜花") < -5f)
        val reloaded = GatherRegionStats(statsFile)
        assertEquals(2, reloaded.statAt(goodPos, "甜甜花")?.receipts)

        // Teleport discount: distant node next to a teleport anchor beats closer un-anchored 260u hike
        val farAnchored = GatherNode(10, "风车菊", NavPoint(1000f, 1000f))
        val midHike = GatherNode(11, "风车菊", NavPoint(240f, 0f))
        val scorer = GatherRouteScorer(
            teleportAnchors = listOf(NavPoint(1010f, 1005f)),
            allowTeleport = true
        )
        val tpRoute = GatherRoute(listOf(midHike, farAnchored), "风车菊", temp(), 0, scorer = scorer)
        assertEquals(10, tpRoute.next(origin, nowMs = 5_000L)?.id)
        assertEquals(true, tpRoute.lastScoreBreakdown?.teleportAdjusted)
    }

    @Test fun nearRangeStabilizationPreventsDetourPingPongAndJitterWhipping() {
        // 1. Single transient non-climbing DETOUR_STALL must NOT pre-arm a wide flank for neighboring flowers
        val mem = LocalObstacleMemory()
        val p = NavPoint(0f, 0f)
        val flower = GatherNode(77, "风车菊", NavPoint(0f, 12f))
        mem.recordObstacle(p, flower.pos, "DETOUR_STALL", wasClimbing = false, nowMs = 1000L)
        assertNull("1st transient grass stall should not force wide flank", mem.alternateApproachPoint(p, flower.pos, 0, 1100L))
        // 2nd repeated hit at the same blocker DOES generate a flank
        mem.recordObstacle(p, flower.pos, "DETOUR_STALL", wasClimbing = false, nowMs = 1200L)
        assertNotNull("Repeated blocker should generate flank", mem.alternateApproachPoint(p, flower.pos, 0, 1300L))

        // 2. Reaching a flank clears stale detour budget so agent walks straight in instead of ping-ponging
        val r = GatherRoute(listOf(flower), "风车菊", temp(), 0)
        r.next(NavPoint(0f, 0f))
        repeat(4) { assertFalse(r.needDetour(13f)) }
        assertTrue(r.needDetour(13f))
        r.flankGoal = NavPoint(12f, 12f)
        r.clearReachedFlank()
        assertNull(r.flankGoal)
        assertFalse("After clearReachedFlank, detour must not immediately re-arm", r.needDetour(12f))

        // 3. VisualTargetTracker EMA damps abrupt horizontal jitter & deadzones yaw when aligned
        val tracker = VisualTargetTracker()
        tracker.reset(flower)
        val cmd1 = tracker.observeGlint(GatherGlint.Hint(0.46f, 0.58f), distance = 4.0f, blockedAhead = 0f, nowMs = 1000L)
        assertNotNull(cmd1)
        assertEquals("Aligned target inside ±0.14 deadzone must not whip camera", 0f, cmd1!!.rx, 1e-4f)
        assertTrue("Close-range visual lock should decelerate below 0.55 to avoid overshoot", kotlin.math.hypot(cmd1.lx.toDouble(), cmd1.ly.toDouble()) <= 0.55)
        // Abrupt jump to 0.85 on next frame gets damped smoothly by EMA alpha=0.28 -> ~0.57 instead of 0.85!
        val cmd2 = tracker.observeGlint(GatherGlint.Hint(0.85f, 0.62f), distance = 3.5f, blockedAhead = 0f, nowMs = 1300L)
        assertNotNull(cmd2)
        val smX = tracker.currentState?.visualTargetX ?: 1f
        assertTrue("EMA must damp single-frame jump (got $smX)", smX in 0.52f..0.64f)
    }
}
