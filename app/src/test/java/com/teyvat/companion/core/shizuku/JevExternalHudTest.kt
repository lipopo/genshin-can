package com.teyvat.companion.core.shizuku

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class JevExternalHudTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun hudLayoutTierAdaptsToWideStackedAndCompactExternalDisplays() {
        // 1920x1080 @ 1.5 density (1280x720 dp) -> WIDE_COCKPIT
        assertEquals(HudLayoutTier.WIDE_COCKPIT, HudLayoutTier.classify(1920, 1080, 1.5f))
        // 2560x1440 @ 2.0 density (1280x720 dp) -> WIDE_COCKPIT
        assertEquals(HudLayoutTier.WIDE_COCKPIT, HudLayoutTier.classify(2560, 1440, 2.0f))
        // 1080x1920 portrait @ 2.0 density (540x960 dp) -> STACKED_MEDIUM
        assertEquals(HudLayoutTier.STACKED_MEDIUM, HudLayoutTier.classify(1080, 1920, 2.0f))
        // 1024x768 @ 1.5 density (682x512 dp) -> STACKED_MEDIUM
        assertEquals(HudLayoutTier.STACKED_MEDIUM, HudLayoutTier.classify(1024, 768, 1.5f))
        // 800x480 small desk monitor @ 1.5 density (533x320 dp) -> COMPACT_MINI
        assertEquals(HudLayoutTier.COMPACT_MINI, HudLayoutTier.classify(800, 480, 1.5f))
    }

    @Test
    fun externalDisplaySelectorPrefersPresentationThenLargestNonDefaultDisplay() {
        val primary = DisplayDescriptor(0, "Built-in", 2560, 1600, isPresentation = false, isValid = true)
        assertNull(ExternalDisplaySelector.pickBestExternal(listOf(primary)))

        val smallExt = DisplayDescriptor(2, "MiniHDMI", 800, 480, isPresentation = false, isValid = true)
        val hdPres = DisplayDescriptor(3, "HDMI-1080p", 1920, 1080, isPresentation = true, isValid = true)
        val invalid = DisplayDescriptor(4, "Ghost", 3840, 2160, isPresentation = true, isValid = false)

        val picked = ExternalDisplaySelector.pickBestExternal(listOf(primary, smallExt, hdPres, invalid))
        assertNotNull(picked)
        assertEquals(3, picked!!.displayId)
    }

    @Test
    fun mapViewportFitsPlayerAndNearbyTargetAndProjectsAccurately() {
        val vp = TeyvatMapViewport.fitPlayerAndTarget(
            playerX = 100f,
            playerY = 200f,
            targetX = 220f,
            targetY = 260f,
            viewWidthPx = 900f,
            viewHeightPx = 600f
        )
        // Both player and target must project cleanly inside the 900x600 viewport
        val px = vp.worldToScreenX(100f)
        val py = vp.worldToScreenY(200f)
        val tx = vp.worldToScreenX(220f)
        val ty = vp.worldToScreenY(260f)
        assertTrue("Player X in frame: $px", px in 50f..850f)
        assertTrue("Player Y in frame: $py", py in 50f..550f)
        assertTrue("Target X in frame: $tx", tx in 50f..850f)
        assertTrue("Target Y in frame: $ty", ty in 50f..550f)

        // Atlas pixel mapping matches MinimapLocalizer constants
        assertEquals(0f, vp.worldToAtlasPxX(MinimapLocalizer.DEFAULT_MIN_X), 1e-4f)
        assertEquals(0f, vp.worldToAtlasPxY(MinimapLocalizer.DEFAULT_MIN_Y), 1e-4f)
        assertEquals(100f, vp.worldToAtlasPxX(MinimapLocalizer.DEFAULT_MIN_X + 400f), 1e-4f)

        // Grid step stays clean round world units
        assertTrue(TeyvatMapViewport.gridStepUnits(vp.unitsPerScreenPx) in setOf(20f, 50f, 100f, 200f, 500f))
    }

    @Test
    fun spatialMemorySnapshotsNearbyHudCellsForMapOverlay() {
        val f = tmp.newFile("hud_mem.csv")
        f.delete()
        val mem = UnifiedSpatialExperienceMemory(f)
        mem.recordSuccessfulProgress(NavPoint(100f, 200f), NavPoint(108f, 200f))
        mem.recordObstacleEncounter(NavPoint(100f, 200f), 0.0, severity = 0.8f)
        mem.recordSuccessfulProgress(NavPoint(3000f, 3000f), NavPoint(3008f, 3000f)) // Far away

        val near = mem.snapshotHudCells(centerX = 100f, centerY = 200f, radiusUnits = 200f)
        assertEquals(1, near.size)
        assertTrue(near[0].corridorConfidence > 0f)
        assertTrue(near[0].maxObstacleRisk >= 0.7f)
    }

    @Test
    fun resolutionDrivenScaleAndShrunkWindowDetectionFillExternalMonitors() {
        // 1920x1080 stays WIDE_COCKPIT even if an OEM reports tablet-high density (2.5)
        assertEquals(HudLayoutTier.WIDE_COCKPIT, HudLayoutTier.classify(1920, 1080, 2.5f))

        // Scale tracks actual pixel resolution cleanly from 720p -> 1080p -> 1440p -> 4K
        val s720 = HudScaleMetrics.forViewport(1280, 720)
        val s1080 = HudScaleMetrics.forViewport(1920, 1080)
        val s1440 = HudScaleMetrics.forViewport(2560, 1440)
        val s4k = HudScaleMetrics.forViewport(3840, 2160)
        assertEquals(1.0f, s720.uiScale, 1e-3f)
        assertEquals(1.5f, s1080.uiScale, 1e-3f)
        assertEquals(2.0f, s1440.uiScale, 1e-3f)
        assertEquals(3.0f, s4k.uiScale, 1e-3f)

        // Shrunk or offset Freeform/PC-Mode window detector triggers below 94% or non-zero top bar offset
        assertTrue(ExternalWindowFitCheck.isShrunk(1280, 720, 1920, 1080))
        assertTrue(ExternalWindowFitCheck.isShrunk(1920, 960, 1920, 1080))
        assertTrue(ExternalWindowFitCheck.isShrunk(1920, 1080, 1920, 1080, offsetX = 0, offsetY = 52))
        assertTrue(!ExternalWindowFitCheck.isShrunk(1920, 1080, 1920, 1080))
        assertTrue(!ExternalWindowFitCheck.isShrunk(1900, 1060, 1920, 1080))
    }

    @Test
    fun hdTileSchemeComputesExact1uAnd2uCropUrls() {
        val sampleJson = """
            {"data":{"info":{"detail":"{\"total_size\":[4096,4096],\"origin\":[2048,2048],\"slices\":[[{\"url\":\"https://cdn.test/s00.png\"},{\"url\":\"https://cdn.test/s01.png\"}],[{\"url\":\"https://cdn.test/s10.png\"},{\"url\":\"https://cdn.test/s11.png\"}]]}"}}}
        """.trimIndent()
        val scheme = HdTileScheme.parseFromMapInfoJson(sampleJson)
        assertNotNull(scheme)
        scheme!!
        assertEquals(0, scheme.chooseZoom(0.9f))
        assertEquals(-1, scheme.chooseZoom(2.1f))
        assertEquals(-2, scheme.chooseZoom(4.5f))

        // World (100, 100) -> pixel (2148, 2148) -> z=0 tile (8, 8) -> slice (1, 1) crop (0, 0)
        val tx = scheme.worldToTileX(100f, 0)
        val ty = scheme.worldToTileY(100f, 0)
        assertEquals(8, tx)
        assertEquals(8, ty)
        val spec = scheme.buildTileSpec(0, tx, ty)
        assertNotNull(spec)
        assertTrue(spec!!.url.contains("s11.png"))
        assertTrue(spec.url.contains("resize,p_100/crop,x_0,y_0,w_256,h_256/format,webp"))
        assertEquals(0f, spec.worldMinX, 1e-3f)
        assertEquals(256f, spec.worldSize, 1e-3f)
    }

    @Test
    fun boxSelectionAutoPlansNearestNeighbor2OptRouteAndSupportsMicroTweak() {
        val csv = """
            1,风车菊,100,0
            2,风车菊,300,0
            3,风车菊,200,0
            4,薄荷,150,20
            5,风车菊,900,900
        """.trimIndent()
        val catalog = HudMapResourceCatalog.parse(csv)
        assertEquals(5, catalog.nodes.size)

        // Box around x=[50..350], y=[-50..50] filtered to 风车菊 -> must auto-order 100 -> 200 -> 300!
        val plan = catalog.planBoxRoute(
            rawX0 = 50f, rawY0 = -50f, rawX1 = 350f, rawY1 = 50f,
            startX = 0f, startY = 0f,
            materialFilter = "风车菊",
            segmentPlanner = { x0, y0, x1, y1 -> listOf(x0 to y0, (x0 + x1) * 0.5f to (y0 + y1) * 0.5f, x1 to y1) }
        )
        assertEquals(3, plan.activeStops.size)
        assertEquals(listOf(1, 3, 2), plan.activeStops.map { it.node.id })
        assertTrue(plan.usesAStar)
        assertEquals(300f, plan.totalDistanceUnits, 1e-2f)

        // Micro-tweak: toggle stop #3 off -> route recomputes cleanly with 2 active stops
        val tweaked = catalog.toggleStop(plan, nodeId = 3, startX = 0f, startY = 0f)
        assertEquals(2, tweaked.activeStops.size)
        assertEquals(listOf(1, 2), tweaked.activeStops.map { it.node.id })
    }

    @Test
    fun officialMapIconCatalogParsesOfficialMiHoYoLabelTreeIcons() {
        val sampleTree = """
            {"retcode":0,"data":{"tree":[
              {"id":1,"name":"传送","children":[
                {"id":2,"name":"七天神像","icon":"https://uploadstatic.mihoyo.com/ys-obc/statue.png"},
                {"id":3,"name":"传送锚点","icon":"https://uploadstatic.mihoyo.com/ys-obc/tp.png"},
                {"id":4,"name":"秘境","icon":"https://uploadstatic.mihoyo.com/ys-obc/domain.png"}
              ]},
              {"id":5,"name":"特产","children":[
                {"id":6,"name":"风车菊","icon":"https://uploadstatic.mihoyo.com/ys-obc/windwheel.png"},
                {"id":7,"name":"绯樱绣球","icon":"https://uploadstatic.mihoyo.com/ys-obc/sakura.png"}
              ]}
            ]}}
        """.trimIndent()
        val parsed = OfficialMapIconCatalog.parseLabelIcons(sampleTree)
        assertEquals("https://uploadstatic.mihoyo.com/ys-obc/statue.png", parsed["七天神像"])
        assertEquals("https://uploadstatic.mihoyo.com/ys-obc/tp.png", parsed["传送锚点"])
        assertEquals("https://uploadstatic.mihoyo.com/ys-obc/domain.png", parsed["秘境"])
        assertEquals("https://uploadstatic.mihoyo.com/ys-obc/windwheel.png", parsed["风车菊"])
        assertEquals("https://uploadstatic.mihoyo.com/ys-obc/sakura.png", parsed["绯樱绣球"])
    }

    @Test
    fun hudShortcutMapperResolvesDefaultsCustomSideKeysAndLinuxEvKey() {
        val mapper = HudShortcutMapper()
        // Built-in defaults
        assertEquals(HudShortcutAction.ZOOM_IN, mapper.resolve(android.view.KeyEvent.KEYCODE_ZOOM_IN))
        assertEquals(HudShortcutAction.ZOOM_OUT, mapper.resolve(android.view.KeyEvent.KEYCODE_MINUS))
        assertEquals(HudShortcutAction.TOGGLE_FOLLOW, mapper.resolve(android.view.KeyEvent.KEYCODE_F))

        // Capture & bind a custom monitor side key (keyCode=0, scanCode=0x192)
        val sideKey = CapturedHardwareKey(keyCode = 0, scanCode = 0x192, deviceName = "CD160FH-HID")
        mapper.bind(sideKey, HudShortcutAction.ZOOM_IN)
        assertEquals(HudShortcutAction.ZOOM_IN, mapper.resolve(0, 0x192))

        // Round-trip serialization
        val serialized = mapper.exportBindings()
        val restored = HudShortcutMapper(HudShortcutMapper.importBindings(serialized))
        assertEquals(HudShortcutAction.ZOOM_IN, restored.resolve(0, 0x192))
        assertEquals(1, restored.customCount())

        // Linux getevent EV_KEY key-down parser
        assertEquals(0x73, HudShortcutMapper.parseLinuxEvKeyDownScanCode("/dev/input/event0: 0001 0073 00000001"))
        assertNull(HudShortcutMapper.parseLinuxEvKeyDownScanCode("/dev/input/event0: 0001 0073 00000000"))
        assertNull(HudShortcutMapper.parseLinuxEvKeyDownScanCode("/dev/input/event5: 0003 0035 00000400"))
    }
}
