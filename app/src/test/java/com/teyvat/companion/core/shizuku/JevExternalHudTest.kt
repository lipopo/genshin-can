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
}
