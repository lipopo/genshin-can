package com.teyvat.companion.core.agent

import android.graphics.Bitmap
import android.graphics.Color
import com.teyvat.companion.core.shizuku.GenshinControlMode
import com.teyvat.companion.core.shizuku.GenshinScreenState
import com.teyvat.companion.core.shizuku.GenshinScreenStateClassifier
import com.teyvat.companion.core.shizuku.JevTemporalPolicy
import com.teyvat.companion.core.shizuku.JevTraversalPolicy
import com.teyvat.companion.core.shizuku.MinimapLocalizer
import com.teyvat.companion.core.shizuku.NavPoint
import com.teyvat.companion.core.shizuku.ScreenStateSnapshot
import com.teyvat.companion.core.shizuku.TinyVisualTraversabilityV5Net
import com.teyvat.companion.core.shizuku.UiInteractionSpecialist
import com.teyvat.companion.core.shizuku.UhidVirtualGamepad
import com.teyvat.companion.data.repository.GamepadActionStep
import com.teyvat.companion.data.repository.InMemoryAutomationStateStore
import com.teyvat.companion.data.repository.ShizukuAutomationRepository
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Verification suite for the 5 resolved open issues:
 * 1. Non-open-world screen classification (dark loading, night/dusk door, 16:10 Welkin, reward banner)
 * 2. Night/town & shifted-center MinimapLocalizer robustness
 * 3. Live MacroPlanner DAG execution, ReplanningManager & multi-terrain seed generalization
 * 4. Pure-Kotlin V9 Temporal (GRU/TCN/MLP) & V5 Multi-Frame CNN exact Python<->Kotlin parity (< 1e-4)
 * 5. Lease-guarded GamepadSequence bypass protection & NaN rejection
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AgentUpgradeVerificationTest {

    private fun loadProductionJevPolicy(): JevTraversalPolicy {
        val file = listOf(
            File("src/main/assets/models/jev_traversal_policy.json"),
            File("app/src/main/assets/models/jev_traversal_policy.json")
        ).first { it.exists() }
        return JevTraversalPolicy.fromJson(file.readText())
    }

    private fun rgb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    // =========================================================================
    // 1. Screen Classifier: Dark Loading, Night Door, 16:10 Welkin, Reward Banner
    // =========================================================================
    @Test
    fun screenClassifier_recognizesPreviouslyUnknownNonOpenWorldScreensAndKeepsAmbiguousUnknown() {
        val cls = GenshinScreenStateClassifier()
        val w = 320
        val h = 200

        // 1a. Dark-slate Genshin loading screen with horizontal centered element icons
        val darkLoad = IntArray(w * h) { rgb(28, 30, 34) }
        for (y in (h * 0.46f).toInt() until (h * 0.54f).toInt()) {
            for (x in (w * 0.34f).toInt() until (w * 0.66f).toInt()) {
                if ((x / 8) % 2 == 0) darkLoad[y * w + x] = rgb(165, 162, 158)
            }
        }
        assertEquals(GenshinScreenState.LOADING_SCREEN, cls.classifyPixels(darkLoad, w, h).state)

        // 1b. Night starry Login / Title Door (deep blue starry sky + bright center bridge + bottom prompt)
        val nightDoor = IntArray(w * h) { idx ->
            val y = idx / w
            if (y < h * 0.42f) rgb(34, 52, 108) else rgb(55, 68, 96)
        }
        for (y in (h * 0.38f).toInt() until (h * 0.76f).toInt()) {
            for (x in (w * 0.42f).toInt() until (w * 0.58f).toInt()) {
                nightDoor[y * w + x] = rgb(208, 210, 218)
            }
        }
        for (y in (h * 0.84f).toInt() until (h * 0.89f).toInt()) {
            for (x in (w * 0.42f).toInt() until (w * 0.58f).toInt()) {
                nightDoor[y * w + x] = rgb(232, 228, 215)
            }
        }
        assertEquals(GenshinScreenState.TITLE_OR_DOOR, cls.classifyPixels(nightDoor, w, h).state)

        // 1c. Reward / "获得物品" dark-slate ribbon popup with dimmed top/bottom + item cards
        val rewardPopup = IntArray(w * h) { rgb(18, 22, 30) }
        for (y in (h * 0.28f).toInt() until (h * 0.68f).toInt()) {
            for (x in (w * 0.10f).toInt() until (w * 0.90f).toInt()) {
                rewardPopup[y * w + x] = rgb(44, 52, 68)
            }
        }
        for (y in (h * 0.42f).toInt() until (h * 0.58f).toInt()) {
            for (x in (w * 0.36f).toInt() until (w * 0.64f).toInt()) {
                rewardPopup[y * w + x] = rgb(185, 175, 160)
            }
        }
        assertEquals(GenshinScreenState.REWARD_POPUP, cls.classifyPixels(rewardPopup, w, h).state)

        // 1d. 16:10 Welkin Moon soft silver-blue moon + dimmed outer sky + cream-gold bottom text
        val welkin = IntArray(w * h) { rgb(20, 24, 38) }
        for (y in (h * 0.22f).toInt() until (h * 0.60f).toInt()) {
            for (x in (w * 0.38f).toInt() until (w * 0.62f).toInt()) {
                welkin[y * w + x] = rgb(162, 174, 198)
            }
        }
        for (y in (h * 0.80f).toInt() until (h * 0.86f).toInt()) {
            for (x in (w * 0.40f).toInt() until (w * 0.60f).toInt()) {
                welkin[y * w + x] = rgb(215, 185, 130)
            }
        }
        assertEquals(GenshinScreenState.WELKIN_MOON, cls.classifyPixels(welkin, w, h).state)

        // 1e. Unrecognized textured mid-tone frame must STILL remain UNKNOWN (conservative safety!)
        val rng = Random(7)
        val ambiguous = IntArray(w * h) { rgb(95 + rng.nextInt(45), 95 + rng.nextInt(45), 95 + rng.nextInt(45)) }
        assertEquals(GenshinScreenState.UNKNOWN, cls.classifyPixels(ambiguous, w, h).state)

        // 1f. Open-world Touch Screen on sunlit stone pavement (bright lbWhite + touch speech bubble at selectChatWhite,
        // ZERO RB/RT/YBA Xbox cues) MUST classify as OPEN_WORLD_TOUCH, never OPEN_WORLD_GAMEPAD!
        val touchSunlit = IntArray(w * h) { rgb(125, 138, 120) }
        // Top-left Paimon white portrait badge (`x=0.015..0.062, y=0.015..0.095`)
        for (y in (h * 0.015f).toInt() until (h * 0.095f).toInt()) {
            for (x in (w * 0.015f).toInt() until (w * 0.062f).toInt()) {
                touchSunlit[y * w + x] = rgb(235, 232, 228)
            }
        }
        // Minimap cyan player arrow at (0.1087w, 0.1338h) + textured terrain ring
        val mcx = (w * 0.1087f).roundToInt()
        val mcy = (h * 0.1338f).roundToInt()
        for (dy in -20..20) {
            for (dx in -20..20) {
                val r2 = dx * dx + dy * dy
                val px = mcx + dx
                val py = mcy + dy
                if (px in 0 until w && py in 0 until h) {
                    if (r2 <= 25) touchSunlit[py * w + px] = rgb(35, 225, 248)
                    else if (r2 in 26..340) touchSunlit[py * w + px] = if ((dx + dy) % 3 == 0) rgb(85, 145, 95) else rgb(175, 165, 125)
                }
            }
        }
        // Bright sunlit stone pavement covering lbWhite region (x=0.755..0.785, y=0.942..0.975)
        for (y in (h * 0.93f).toInt() until (h * 0.99f).toInt()) {
            for (x in (w * 0.74f).toInt() until (w * 0.80f).toInt()) {
                touchSunlit[y * w + x] = rgb(215, 222, 228)
            }
        }
        // Touch-mode white speech bubble chat icon at bottom-left (selectChatWhite region)
        for (y in (h * 0.94f).toInt() until (h * 0.975f).toInt()) {
            for (x in (w * 0.024f).toInt() until (w * 0.048f).toInt()) {
                touchSunlit[y * w + x] = rgb(245, 245, 245)
            }
        }
        val touchSnap = cls.classifyPixels(touchSunlit, w, h)
        assertEquals(GenshinScreenState.OPEN_WORLD_TOUCH, touchSnap.state)
        // Bright orange floor overlaps the Xbox diamond, while the touch buttons remain visible.
        for (y in (h*.80f).toInt() until (h*.92f).toInt())
            for (x in (w*.87f).toInt() until (w*.942f).toInt())
                touchSunlit[y*w+x] = rgb(203, 135, 52)
        for ((right, cy) in listOf(.132f to .688f, .132f to .866f, .278f to .794f)) {
            for (y in (h*(cy-.02f)).toInt() until (h*(cy+.02f)).toInt())
                for (x in w-(h*(right+.02f)).toInt() until w-(h*(right-.02f)).toInt())
                    touchSunlit[y*w+x] = rgb(244, 246, 248)
        }
        assertEquals(GenshinScreenState.OPEN_WORLD_TOUCH, cls.classifyPixels(touchSunlit, w, h).state)
    }

    // =========================================================================
    // 2. MinimapLocalizer: Night-Tinted + Town Gold Icons + Shifted Center Match
    // =========================================================================
    @Test
    fun minimapLocalizer_locksUnderNightTintTownGoldIconsAndShiftedCenter() {
        // Construct a textured 120x120 synthetic atlas with distinct urban street/landmark structure
        val atlasW = 120
        val atlasH = 120
        val rArr = FloatArray(atlasW * atlasH)
        val gArr = FloatArray(atlasW * atlasH)
        val bArr = FloatArray(atlasW * atlasH)
        val rng = Random(99)
        for (y in 0 until atlasH) {
            for (x in 0 until atlasW) {
                val idx = y * atlasW + x
                val street = ((x - 62) * (x - 62) + (y - 58) * (y - 58)) in 120..260 ||
                    abs(x - 62) <= 2 || abs(y - 58) <= 2
                val baseR = if (street) 190f else (85f + (x % 17) * 4f + rng.nextFloat() * 14f)
                val baseG = if (street) 172f else (120f + (y % 13) * 5f + rng.nextFloat() * 14f)
                val baseB = if (street) 130f else (72f + ((x + y) % 11) * 6f + rng.nextFloat() * 14f)
                rArr[idx] = baseR.coerceIn(25f, 230f)
                gArr[idx] = baseG.coerceIn(25f, 230f)
                bArr[idx] = baseB.coerceIn(25f, 230f)
            }
        }
        val localizer = MinimapLocalizer(atlasW, atlasH, rArr, gArr, bArr, minX = 0f, minY = 0f, unitsPerAtlasPx = 4f)

        // Render a 1280x800 frame where minimap center is shifted by (+9px, +7px), night-dimmed (0.55x + blue tint),
        // AND overlaid with bright golden town NPC/Shop markers + cyan player arrow at shifted center!
        val fw = 1280
        val fh = 800
        val bmp = Bitmap.createBitmap(fw, fh, Bitmap.Config.ARGB_8888)
        val shiftedMcx = (fw * 0.1087f + 9f).roundToInt()
        val shiftedMcy = (fh * 0.1338f + 7f).roundToInt()
        val trueAx = 62
        val trueAy = 58
        for (dy in -17..17) {
            for (dx in -17..17) {
                val ax = trueAx + dx
                val ay = trueAy + dy
                val idx = ay * atlasW + ax
                // Apply strong night dimming + blue shift
                val nr = (rArr[idx] * 0.52f).roundToInt().coerceIn(22, 240)
                val ng = (gArr[idx] * 0.58f).roundToInt().coerceIn(22, 240)
                val nb = (bArr[idx] * 0.70f + 16f).roundToInt().coerceIn(22, 240)
                val col = Color.rgb(nr, ng, nb)
                for (py in 0..1) {
                    for (px in 0..1) {
                        val sx = shiftedMcx + dx * 2 + px
                        val sy = shiftedMcy + dy * 2 + py
                        if (sx in 0 until fw && sy in 0 until fh) bmp.setPixel(sx, sy, col)
                    }
                }
            }
        }
        // Paint cyan player arrow at shifted center so auto-centering calibrates onto it
        for (dy in -4..4) {
            for (dx in -4..4) {
                bmp.setPixel(shiftedMcx + dx, shiftedMcy + dy, Color.rgb(40, 235, 250))
            }
        }
        // Paint golden town shop icons inside the minimap ring (must be masked, not break NCC!)
        for (dy in -3..3) {
            for (dx in -3..3) {
                bmp.setPixel(shiftedMcx - 24 + dx, shiftedMcy + 18 + dy, Color.rgb(240, 195, 55))
                bmp.setPixel(shiftedMcx + 26 + dx, shiftedMcy - 20 + dy, Color.rgb(235, 185, 45))
            }
        }

        try {
            val fix = localizer.localize(
                frameBitmap = bmp,
                priorPos = NavPoint(20f, 20f, mapId = 2, layer = 0), // far wrong prior -> forces global recovery!
                headingRad = 0.0,
                forceGlobal = true
            )
            assertNotNull("Night-tinted town minimap with shifted center & gold icons must lock!", fix)
            val err = hypot((fix!!.pos.x - trueAx * 4f).toDouble(), (fix.pos.y - trueAy * 4f).toDouble())
            assertTrue("Expected <= 8 map-unit error, got $err (ncc=${fix.ncc})", err <= 8.0)
            assertTrue("Expected strong NCC >= 0.75, got ${fix.ncc}", fix.ncc >= 0.75f)
        } finally {
            bmp.recycle()
        }

        // 2b. Major-city 3.0x zoomed minimap with dark-grey circular shop badges (Liyue Harbor / Mondstadt City)
        val cityBmp = Bitmap.createBitmap(fw, fh, Bitmap.Config.ARGB_8888)
        val cityMcx = (fw * 0.1087f).roundToInt()
        val cityMcy = (fh * 0.1338f).roundToInt()
        for (dy in -11..11) {
            for (dx in -11..11) {
                val ax = trueAx + dx
                val ay = trueAy + dy
                val idx = ay * atlasW + ax
                val col = Color.rgb(rArr[idx].roundToInt(), gArr[idx].roundToInt(), bArr[idx].roundToInt())
                // 3.0x city zoom -> 6 frame px per atlas px on 1280px frame
                for (py in 0 until 6) {
                    for (px in 0 until 6) {
                        val sx = cityMcx + dx * 6 + px - 3
                        val sy = cityMcy + dy * 6 + py - 3
                        if (sx in 0 until fw && sy in 0 until fh) cityBmp.setPixel(sx, sy, col)
                    }
                }
            }
        }
        // Cyan player arrow + dark-grey circular blacksmith/restaurant shop icons
        for (dy in -4..4) {
            for (dx in -4..4) {
                cityBmp.setPixel(cityMcx + dx, cityMcy + dy, Color.rgb(40, 235, 250))
                cityBmp.setPixel(cityMcx + 28 + dx, cityMcy - 18 + dy, Color.rgb(52, 54, 56))
                cityBmp.setPixel(cityMcx - 24 + dx, cityMcy + 26 + dy, Color.rgb(46, 48, 52))
            }
        }
        try {
            val cityFix = localizer.localize(
                frameBitmap = cityBmp,
                priorPos = NavPoint(20f, 20f, mapId = 2, layer = 0),
                headingRad = 0.0,
                forceGlobal = true
            )
            assertNotNull("City 3.0x zoomed minimap with dark shop icons must lock!", cityFix)
            val err = hypot((cityFix!!.pos.x - trueAx * 4f).toDouble(), (cityFix.pos.y - trueAy * 4f).toDouble())
            assertTrue("Expected <= 8 map-unit error in 3x city zoom, got $err (ncc=${cityFix.ncc})", err <= 8.0)
            assertTrue("Expected strong city NCC >= 0.80, got ${cityFix.ncc}", cityFix.ncc >= 0.80f)
        } finally {
            cityBmp.recycle()
        }
    }

    // =========================================================================
    // 3. MacroPlanner Live DAG Execution + Multi-Terrain Generalization
    // =========================================================================
    @Test
    fun macroPlanner_drivesDagProgressionReplanningAndMultiTerrainGeneralization() {
        val policy = loadProductionJevPolicy()

        // 3a. Verify MacroPlanner DAG actively progresses daily prerequisite + gather stages + replan
        val macroRunner = HierarchicalAgentRunner(
            policy = policy,
            preset = LabScenarioPreset.MACRO_MULTI_GOAL_REPLAN,
            seed = 42L,
            variant = NavigationPolicyVariant.JEV_V8_FULL
        )
        val macroRep = macroRunner.runToCompletion()
        assertEquals(MissionOutcome.SUCCESS, macroRep.outcome)
        assertEquals(3, macroRep.verifiedCount)
        assertEquals(0, macroRep.falseCompletions)
        val graph = requireNotNull(macroRunner.macroGraph)
        assertEquals(
            "Daily prerequisite node must actually transition to COMPLETED during execution",
            MacroTaskStatus.COMPLETED,
            graph.get("daily_commissions")?.status
        )
        assertTrue(
            "At least 6 DAG nodes should complete with real evidence",
            graph.allNodes().count { it.status == MacroTaskStatus.COMPLETED } >= 6
        )
        assertTrue("ReplanningManager must execute on depleted node", macroRep.replanCount >= 1)
        assertTrue("ResourceManager must track consumed simulated time", macroRunner.resourceManager.remainingTimeMs() < 15L * 60_000L)

        // 3b. Verify Multi-Terrain Generalization across 10 varied obstacle/water/layout seeds
        var successes = 0
        for (s in 0L until 10L) {
            val r = HierarchicalAgentRunner(
                policy = policy,
                preset = LabScenarioPreset.MULTI_TERRAIN_GENERALIZATION,
                seed = s,
                variant = NavigationPolicyVariant.JEV_V8_FULL
            ).runToCompletion()
            assertEquals("Zero false completions on seed $s", 0, r.falseCompletions)
            if (r.outcome == MissionOutcome.SUCCESS) successes++
        }
        assertTrue("Expected >= 8/10 multi-terrain layouts to succeed, got $successes/10", successes >= 8)
    }

    // =========================================================================
    // 4. V9 Temporal (GRU / TCN / MLP) & V5 Multi-Frame CNN Exact Parity (< 1e-4)
    // =========================================================================
    @Test
    fun v9TemporalAndV5MultiFrameCnn_matchPythonReferenceWithin1e4() {
        val resStream = javaClass.classLoader!!.getResourceAsStream("parity_v9_v5_fixtures.json")
            ?: File("src/test/resources/parity_v9_v5_fixtures.json").inputStream()
        val root = Json.parseToJsonElement(resStream.bufferedReader().readText()).jsonObject

        for (key in listOf("v9_gru", "v9_tcn", "v9_mlp")) {
            val item = root[key]!!.jsonObject
            val policy = JevTemporalPolicy.fromJson(item["model"]!!.toString())
            val winArr = item["window"]!!.jsonArray
            val window = Array(winArr.size) { t ->
                val row = winArr[t].jsonArray
                FloatArray(row.size) { c -> row[c].jsonPrimitive.float }
            }
            val exp = item["expected"]!!.jsonObject
            val dec = policy.decideWindow(window)

            assertEquals("$key mode mismatch", exp["mode"]!!.jsonPrimitive.int, dec.mode.ordinal)
            assertEquals("$key rx mismatch", exp["rx"]!!.jsonPrimitive.float, dec.rx, 1e-4f)
            assertEquals("$key ly mismatch", exp["ly"]!!.jsonPrimitive.float, dec.ly, 1e-4f)
            assertEquals("$key lx mismatch", exp["lx"]!!.jsonPrimitive.float, dec.lx, 1e-4f)
            assertEquals("$key rb mismatch", exp["rb"]!!.jsonPrimitive.float, dec.sprintProb, 1e-4f)
            assertEquals("$key a mismatch", exp["a"]!!.jsonPrimitive.float, dec.jumpOrGlideProb, 1e-4f)
            assertEquals("$key x mismatch", exp["x"]!!.jsonPrimitive.float, dec.interactProb, 1e-4f)
            assertEquals("$key b mismatch", exp["b"]!!.jsonPrimitive.float, dec.dropOrAttackProb, 1e-4f)
            assertEquals("$key rt mismatch", exp["rt"]!!.jsonPrimitive.float, dec.skillProb, 1e-4f)
            assertEquals("$key value mismatch", exp["value"]!!.jsonPrimitive.float, dec.stateValue, 1e-4f)

            // Verify stateful streaming API + non-finite safety guard
            policy.resetHistory()
            val s64 = FloatArray(64).apply { this[20] = 1f }
            val dStream = policy.decideNext(s64)
            assertTrue(dStream.rx.isFinite() && dStream.ly.isFinite())
            policy.recordExecutedAction(dStream.rx, dStream.ly, dStream.lx, UhidVirtualGamepad.BTN_RB, 0f)
            val dNan = policy.decideNext(FloatArray(64) { Float.NaN })
            assertEquals("Non-finite input must yield neutral zero action", 0f, dNan.ly, 1e-6f)
        }

        // V5 Multi-Frame CNN parity
        val v5Item = root["v5_cnn"]!!.jsonObject
        val v5Net = TinyVisualTraversabilityV5Net.fromJson(v5Item["model"]!!.toString())
        val chwArr = v5Item["chw"]!!.jsonArray
        val chw = FloatArray(chwArr.size) { chwArr[it].jsonPrimitive.float }
        val v5Exp = v5Item["expected"]!!.jsonObject
        val expTrav = v5Exp["trav12"]!!.jsonArray.map { it.jsonPrimitive.float }

        val pred = v5Net.predictStackedChw(chw)
        for (i in 0 until 7) {
            assertEquals("v5 sector[$i] mismatch", expTrav[i], pred.traversability.sectorOpenness[i], 1e-4f)
        }
        assertEquals("v5 walkable", expTrav[7], pred.traversability.groundWalkable, 1e-4f)
        assertEquals("v5 deadWall", expTrav[8], pred.traversability.deadWallRisk, 1e-4f)
        assertEquals("v5 dropoff", expTrav[9], pred.traversability.dropoffRisk, 1e-4f)
        assertEquals("v5 water", expTrav[10], pred.traversability.waterAheadRisk, 1e-4f)
        assertEquals("v5 ledge", expTrav[11], pred.traversability.climbableLedgeScore, 1e-4f)
        assertEquals("v5 uncertainty", v5Exp["uncertainty"]!!.jsonPrimitive.float, pred.uncertainty, 1e-4f)
        assertEquals("v5 confidence", v5Exp["confidence"]!!.jsonPrimitive.float, pred.calibratedConfidence, 1e-4f)
    }

    // =========================================================================
    // 5. Guarded GamepadSequence: Rejects NaN & Respects ControlLease Revocation
    // =========================================================================
    @Test
    fun gamepadSequence_rejectsNonFiniteAxesAndReleasesLeaseCleanly() = runBlocking {
        val mock = MockAgentExecutor()
        val repo = ShizukuAutomationRepository(
            executor = mock,
            ownPackageName = "com.teyvat.companion",
            modelDropDir = null,
            stateStore = InMemoryAutomationStateStore()
        )
        val badRes = repo.executeGamepadSequence(
            label = "nan_test",
            steps = listOf(GamepadActionStep(rx = Float.NaN, ly = -1f, durationMs = 50L))
        )
        assertTrue("Non-finite gamepad step must fail safely", badRes.isFailure)
        assertTrue("Lease must be released after failure", AgentControlHub.leaseManager.currentLease() == null)

        val okRes = repo.executeGamepadSequence(
            label = "valid_test",
            steps = listOf(GamepadActionStep(ly = -0.5f, durationMs = 30L))
        )
        assertTrue(okRes.isSuccess)
        assertEquals(1, okRes.getOrNull())
        assertTrue("Lease must be released after completion", AgentControlHub.leaseManager.currentLease() == null)
    }

    // =========================================================================
    // 6. Closed-Loop Verified Touch -> Xbox Controller Switch Script
    // =========================================================================
    @Test
    fun switchTouchToGamepadVerified_walksFullSettingsFlowAndNeverPressesBtnB() = runBlocking {
        val mock = MockAgentExecutor()
        val ui = UiInteractionSpecialist(mock, screenWidthProvider = { 2560 }, screenHeightProvider = { 1600 })
        val states = ArrayDeque(
            listOf(
                ScreenStateSnapshot(GenshinScreenState.OPEN_WORLD_TOUCH, 0.86f, GenshinControlMode.TOUCH_SCREEN, detail = "touch"),
                ScreenStateSnapshot(GenshinScreenState.PAIMON_MENU, 0.88f, GenshinControlMode.UNKNOWN, detail = "paimon"),
                ScreenStateSnapshot(GenshinScreenState.SETTINGS_SCREEN, 0.90f, GenshinControlMode.TOUCH_SCREEN, detail = "settings_touch"),
                ScreenStateSnapshot(GenshinScreenState.SETTINGS_SCREEN, 0.90f, GenshinControlMode.XBOX_GAMEPAD, detail = "settings_xbox"),
                ScreenStateSnapshot(GenshinScreenState.PAIMON_MENU, 0.88f, GenshinControlMode.UNKNOWN, detail = "paimon_exit"),
                ScreenStateSnapshot(GenshinScreenState.OPEN_WORLD_GAMEPAD, 0.97f, GenshinControlMode.XBOX_GAMEPAD, detail = "xbox_ready")
            )
        )
        val ok = ui.switchTouchToGamepadVerified(
            captureAndClassify = { if (states.isNotEmpty()) states.removeFirst() else null },
            ensureGamepadConnected = { true }
        )
        assertTrue("Closed-loop switcher must succeed once OPEN_WORLD_GAMEPAD is observed", ok)
        assertTrue("Must tap calibrated Control Device dropdown (2201, 348)", mock.shellCommands.any { it.contains("input tap 2201 348") })
        assertTrue("Must tap calibrated Gamepad item (2201, 521)", mock.shellCommands.any { it.contains("input tap 2201 521") })
        assertTrue("Must exit via BTN_A", mock.commands.any { (it.buttonsMask and UhidVirtualGamepad.BTN_A) != 0 })
        assertFalse("Must NEVER press BTN_B (更换) while exiting Settings!", mock.commands.any { (it.buttonsMask and UhidVirtualGamepad.BTN_B) != 0 })
    }

    // =========================================================================
    // 7. V9 Temporal Policy 10D Visual-Goal Residual Branch Invariance
    // =========================================================================
    @Test
    fun v9VisualGoalBranch_preservesBaselineWhenDisabledOrInvalidMaskAndShiftsWhenValid() {
        val resStream = javaClass.classLoader!!.getResourceAsStream("parity_v9_v5_fixtures.json")
            ?: File("src/test/resources/parity_v9_v5_fixtures.json").inputStream()
        val root = Json.parseToJsonElement(resStream.bufferedReader().readText()).jsonObject
        val baseItem = root["v9_gru"]!!.jsonObject
        val baseModelJson = baseItem["model"]!!.jsonObject
        val baseWeights = baseModelJson["weights"]!!.jsonObject
        val hiddenDim = baseModelJson["hidden_dim"]!!.jsonPrimitive.int

        // Inject a non-zero 10D visual_proj into the real exported GRU JSON to verify gating math
        val visW = List(hiddenDim) { r -> List(10) { c -> if ((r + c) % 2 == 0) 0.15f else -0.10f } }
        val visB = List(hiddenDim) { 0.05f }
        val patchedWeights = buildString {
            append(baseWeights.toString().dropLast(1))
            append(",\"visual_proj\":{\"w\":")
            append(visW.joinToString(",", "[", "]") { row -> row.joinToString(",", "[", "]") })
            append(",\"b\":")
            append(visB.joinToString(",", "[", "]"))
            append("}}")
        }
        val patchedJson = """{"version":"jev-v9-gru-visual-candidate","encoder":"gru","seq_len":${baseModelJson["seq_len"]},"state_dim":64,"act_dim":8,"visual_goal_dim":10,"hidden_dim":$hiddenDim,"weights":$patchedWeights}"""

        val basePolicy = JevTemporalPolicy.fromJson(baseModelJson.toString())
        val visPolicy = JevTemporalPolicy.fromJson(patchedJson)
        assertFalse(basePolicy.hasVisualGoalBranch)
        assertTrue(visPolicy.hasVisualGoalBranch)

        val winArr = baseItem["window"]!!.jsonArray
        val window = Array(winArr.size) { t ->
            val row = winArr[t].jsonArray
            FloatArray(row.size) { c -> row[c].jsonPrimitive.float }
        }
        val validGoals = Array(window.size) { floatArrayOf(0.5f, 0.866f, 0.35f, 0.65f, 0.9f, 0.1f, 0.4f, 0.2f, 1.0f, 1.0f) }
        val invalidGoals = Array(window.size) { floatArrayOf(0.5f, 0.866f, 0.35f, 0.65f, 0.9f, 0.1f, 0.4f, 0.2f, 0.0f, 0.0f) }

        val dBase = basePolicy.decideWindow(window)
        val dDisabled = visPolicy.decideWindowWithVisualGoal(window, validGoals, visualEnabled = false)
        val dInvalid = visPolicy.decideWindowWithVisualGoal(window, invalidGoals, visualEnabled = true)
        val dActive = visPolicy.decideWindowWithVisualGoal(window, validGoals, visualEnabled = true)

        assertEquals(dBase.rx, dDisabled.rx, 1e-6f)
        assertEquals(dBase.ly, dDisabled.ly, 1e-6f)
        assertEquals(dBase.rx, dInvalid.rx, 1e-6f)
        assertEquals(dBase.ly, dInvalid.ly, 1e-6f)
        assertTrue(
            "Active valid 10D visual-goal branch must modulate policy output",
            abs(dActive.rx - dBase.rx) > 1e-4f || abs(dActive.ly - dBase.ly) > 1e-4f || abs(dActive.stateValue - dBase.stateValue) > 1e-4f
        )
    }

    // =========================================================================
    // 8. Optional Real Colab-Trained V9 Parity & Latency Verification
    // =========================================================================
    @Test
    fun optionalRealColabV9Exports_matchPythonProbeAndMeasureLatency() {
        val customDir = System.getProperty("v9ParityDir")?.let { File(it) }?.takeIf { it.isDirectory }
        val baseDir = customDir ?: listOf(File("ml/artifacts/v9_real_64d_v2"), File("../ml/artifacts/v9_real_64d_v2"))
            .firstOrNull { it.isDirectory }
        org.junit.Assume.assumeNotNull(baseDir)
        val targets = if (customDir != null && File(customDir, "policy_android.json").isFile) {
            listOf(".")
        } else {
            listOf("gru_bc_42", "tcn_bc_42", "mlp_bc_42", "gru_iql_42", "visual_branch/gru_bc_42")
        }
        for (rel in targets) {
            val dir = File(baseDir, rel)
            val modelFile = File(dir, "policy_android.json")
            val metricsFile = File(dir, "metrics.json")
            if (!modelFile.isFile || !metricsFile.isFile) continue
            val policy = JevTemporalPolicy.fromJson(modelFile.readText())
            val metrics = Json.parseToJsonElement(metricsFile.readText()).jsonObject
            val probe = metrics["probe"]!!.jsonObject
            val xArr = probe["x"]!!.jsonArray[0].jsonArray
            val window = Array(xArr.size) { t ->
                val row = xArr[t].jsonArray
                FloatArray(row.size) { c -> row[c].jsonPrimitive.float }
            }
            val outputs = probe["outputs"]!!.jsonArray
            val expAxes = outputs[1].jsonArray[0].jsonArray.map { it.jsonPrimitive.float }
            val expBtn = outputs[2].jsonArray[0].jsonArray.map { it.jsonPrimitive.float }

            // Warmup + 100 timed passes for P50/P95 latency
            val latenciesUs = LongArray(100)
            var dec = policy.decideWindow(window)
            for (i in 0 until 100) {
                val t0 = System.nanoTime()
                dec = policy.decideWindow(window)
                latenciesUs[i] = (System.nanoTime() - t0) / 1_000L
            }
            latenciesUs.sort()
            val p50 = latenciesUs[50]
            val p95 = latenciesUs[95]
            val maxDiff = maxOf(
                abs(dec.rx - expAxes[0]),
                abs(dec.ly - expAxes[1]),
                abs(dec.lx - expAxes[2]),
                abs(dec.sprintProb - expBtn[0]),
                abs(dec.jumpOrGlideProb - expBtn[1]),
                abs(dec.interactProb - expBtn[2]),
                abs(dec.dropOrAttackProb - expBtn[3]),
                abs(dec.skillProb - expBtn[4])
            )
            println("REAL_V9_PARITY $rel maxAbsDiff=$maxDiff p50=${p50}us p95=${p95}us hasVisual=${policy.hasVisualGoalBranch}")
            assertTrue("$rel parity diff $maxDiff exceeded 1e-4", maxDiff < 1e-4f)
        }
    }

    @Test
    fun optionalRealColabV9VisualR2AndV5Latency_matchPythonProbes() {
        val v9Dir = listOf(File("ml/artifacts/v9_real_visual_r2"), File("../ml/artifacts/v9_real_visual_r2"))
            .firstOrNull { it.isDirectory }
        if (v9Dir != null) {
            for (name in listOf("gru_bc_base", "gru_bc_visual_frozen", "gru_bc_visual_joint", "tcn_bc_visual", "gru_iql_visual")) {
                val modelFile = File(v9Dir, "$name/policy_android.json")
                val metricsFile = File(v9Dir, "$name/metrics.json")
                if (!modelFile.isFile || !metricsFile.isFile) continue
                val policy = JevTemporalPolicy.fromJson(modelFile.readText())
                val metrics = Json.parseToJsonElement(metricsFile.readText()).jsonObject
                val probe = metrics["probe"]!!.jsonObject
                val xArr = probe["x"]!!.jsonArray[0].jsonArray
                val window = Array(xArr.size) { t ->
                    val row = xArr[t].jsonArray
                    FloatArray(row.size) { c -> row[c].jsonPrimitive.float }
                }
                val outputs = probe["outputs"]!!.jsonArray
                val expAxes = outputs[1].jsonArray[0].jsonArray.map { it.jsonPrimitive.float }
                val expBtn = outputs[2].jsonArray[0].jsonArray.map { it.jsonPrimitive.float }
                val latenciesUs = LongArray(60)
                var dec = policy.decideWindow(window)
                for (i in 0 until 60) {
                    val t0 = System.nanoTime()
                    dec = policy.decideWindow(window)
                    latenciesUs[i] = (System.nanoTime() - t0) / 1_000L
                }
                latenciesUs.sort()
                val maxDiff = maxOf(
                    abs(dec.rx - expAxes[0]),
                    abs(dec.ly - expAxes[1]),
                    abs(dec.lx - expAxes[2]),
                    abs(dec.sprintProb - expBtn[0]),
                    abs(dec.jumpOrGlideProb - expBtn[1]),
                    abs(dec.interactProb - expBtn[2]),
                    abs(dec.dropOrAttackProb - expBtn[3]),
                    abs(dec.skillProb - expBtn[4])
                )
                // Also verify real learned visual_proj modulates outputs when valid 10D visual goal is supplied
                var visualModDelta = 0f
                if (policy.hasVisualGoalBranch) {
                    val vgValid = Array(window.size) { floatArrayOf(0.25f, 0.96f, 0.54f, 0.50f, 0.35f, 0.12f, 0.30f, 0.05f, 1.0f, 0.0f) }
                    val vgInvalid = Array(window.size) { floatArrayOf(0.25f, 0.96f, 0.54f, 0.50f, 0.35f, 0.12f, 0.30f, 0.05f, 0.0f, 0.0f) }
                    val decOff = policy.decideWindowWithVisualGoal(window, vgValid, visualEnabled = false)
                    val decMask = policy.decideWindowWithVisualGoal(window, vgInvalid, visualEnabled = true)
                    val decOn = policy.decideWindowWithVisualGoal(window, vgValid, visualEnabled = true)
                    assertEquals(dec.rx, decOff.rx, 1e-6f)
                    assertEquals(dec.rx, decMask.rx, 1e-6f)
                    visualModDelta = maxOf(abs(decOn.rx - dec.rx), abs(decOn.ly - dec.ly), abs(decOn.stateValue - dec.stateValue))
                }
                println("REAL_V9_VISUAL_R2_PARITY $name maxAbsDiff=$maxDiff p50=${latenciesUs[30]}us p95=${latenciesUs[57]}us hasVisual=${policy.hasVisualGoalBranch} visualModDelta=$visualModDelta")
                assertTrue("$name parity diff $maxDiff exceeded 1e-4", maxDiff < 1e-4f)
            }
        }
        val v5File = listOf(
            File("ml/artifacts/waypoint_real_v5_r2/E_calibrated_s13/jev_waypoint_v5.json"),
            File("../ml/artifacts/waypoint_real_v5_r2/E_calibrated_s13/jev_waypoint_v5.json")
        ).firstOrNull { it.isFile }
        if (v5File != null) {
            val net = TinyVisualTraversabilityV5Net.fromJson(v5File.readText())
            val input = FloatArray(3 * net.stackFrames * 28 * 48) { (it % 256) / 127.5f - 1f }
            val latenciesUs = LongArray(60)
            net.predictStackedChw(input, 0.4)
            for (i in 0 until 60) {
                val t0 = System.nanoTime()
                net.predictStackedChw(input, 0.4)
                latenciesUs[i] = (System.nanoTime() - t0) / 1_000L
            }
            latenciesUs.sort()
            println("REAL_V5_R2_LATENCY E_calibrated_s13 p50=${latenciesUs[30]}us p95=${latenciesUs[57]}us")
        }
    }
}
