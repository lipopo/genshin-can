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
}
