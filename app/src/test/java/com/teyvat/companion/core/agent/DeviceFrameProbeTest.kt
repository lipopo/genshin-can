package com.teyvat.companion.core.agent

import android.graphics.Bitmap
import com.teyvat.companion.core.shizuku.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import android.graphics.BitmapFactory
import kotlin.math.atan2

/** Opt-in screenshot replay. No access to the device, input handlers or account data. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DeviceFrameProbeTest {
    @Test fun ochreMapDrawerNeedsHeaderBadgeWhenTerrainAloneIsWeak() {
        val w = 1280
        val h = 800
        val pixels = IntArray(w*h) { i ->
            val x = i % w
            when {
                x >= 870 && i / w < 62 -> 0xff364152.toInt()
                x >= 870 -> 0xffe0dbc9.toInt()
                x in 161..338 -> 0xff427b95.toInt()
                else -> 0xff71632c.toInt()
            }
        }
        val cls = GenshinScreenStateClassifier()
        assertTrue(cls.classifyPixels(pixels, w, h).state != GenshinScreenState.WORLD_MAP)
        for (x in 888..902) for (y in 20..36) pixels[y*w+x] = 0xff36cff5.toInt()
        assertEquals(GenshinScreenState.WORLD_MAP, cls.classifyPixels(pixels, w, h).state)
    }

    @Test fun darkMapEdgeNeedsBothLayerSelectorAndReticle() {
        val cls = GenshinScreenStateClassifier()
        val pixels = IntArray(800*500) { 0xff403953.toInt() }
        for (y in -18..18) for (x in -18..18) {
            if (x*x+y*y in 225..289) pixels[(250+y)*800+400+x] = -1
        }
        assertTrue(!cls.hasMapReticleAndLayerSelector(pixels,800,500))
        for (y in -18..18) for (x in -18..18) {
            if (x*x+y*y in 225..289) pixels[(215+y)*800+760+x] = 0xff24b9e8.toInt()
        }
        assertTrue(cls.hasMapReticleAndLayerSelector(pixels,800,500))
        System.getProperty("deviceFrames")?.let { dir ->
            for (name in listOf("lake-drawer.jpg", "lake-drawer960.jpg", "lake-drawer736.jpg")) {
                val file = File(dir, name)
                if (!file.isFile) continue
                val image = load(file, 1280)
                try {
                    assertTrue(ScriptedMapTeleporter.isTeleportDrawerVisible(image))
                    assertTrue(ScriptedMapTeleporter.isTeleportHeaderIconPresent(image))
                    assertEquals(file.name, GenshinScreenState.WORLD_MAP, cls.classify(image, true).state)
                } finally { image.recycle() }
            }
            File(dir, "welkin-day.jpg").takeIf { it.isFile }?.let { file ->
                val image = load(file, 1280)
                try {
                    assertEquals(file.name, GenshinScreenState.WELKIN_MOON, cls.classify(image, true).state)
                } finally { image.recycle() }
            }
            File(dir, "map-exit.jpg").takeIf { it.isFile }?.let { file ->
                val image = load(file, 1280)
                try {
                    assertEquals(file.name, GenshinScreenState.PAIMON_MENU, cls.classify(image, true).state)
                } finally { image.recycle() }
            }
            File(dir, "map-edge").listFiles()?.filter { it.extension == "jpg" }?.forEach { file ->
                val image = load(file, 1280)
                try {
                    assertEquals(file.name, GenshinScreenState.WORLD_MAP, cls.classify(image, true).state)
                } finally { image.recycle() }
            }
        }
    }

    private fun load(file: File, maxWidth: Int): Bitmap {
        val image = requireNotNull(BitmapFactory.decodeFile(file.absolutePath))
        if (image.width <= maxWidth) return image
        return Bitmap.createScaledBitmap(image, maxWidth, image.height * maxWidth / image.width, true)
            .also { image.recycle() }
    }

    @Test
    fun shadowTraceLabelsUnappliedCommandsAndMasksHud() {
        val file = File.createTempFile("waypoint", ".jsonl")
        val bitmap = Bitmap.createBitmap(960, 600, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(android.graphics.Color.WHITE)
            val session = WaypointSession(WaypointMode.SHADOW, null, file)
            val vision = VisualTraversabilityPrediction(FloatArray(7) { .8f }, .8f, .1f, .1f)
            val features = GenshinFrameFeatureExtractor().extract(bitmap)
            val goal = session.observe(1, 900, 0.0, .3, bitmap, vision, features)
            session.record("probe", 1, 1010, 900, NavPoint(1f, 1f), 0.0, goal, null, "stopped")
            val row = org.json.JSONObject(file.readText())
            assertEquals("SHADOW", row.getString("mode"))
            assertEquals("stopped", row.getString("outcome"))
            assertEquals(900, row.getInt("mono_ms"))
            assertTrue(!row.has("command"))
            val data = android.util.Base64.decode(row.getString("rgb48x28"), android.util.Base64.DEFAULT)
            assertEquals(48 * 28 * 3, data.size)
            assertEquals(255, data[3 * (48 * 14 + 24)].toInt() and 255)
            assertTrue(data.takeLast(48 * 3 * 5).all { it == 0.toByte() })
        } finally {
            bitmap.recycle()
            file.delete()
        }
    }

    @Test
    fun replayReviewedTouchSkillCrops() {
        val path = System.getProperty("touchHudDir")
        assumeNotNull(path)
        val dir = File(requireNotNull(path))
        val pixels = IntArray(1280 * 800)
        val errors = mutableListOf<String>()
        var checked = 0
        File(dir, "timeline.jsonl").forEachLine { line ->
            val label = org.json.JSONObject(line)
            if (label.getString("status") != "touch" || label.isNull("e")) return@forEachLine
            val clip = label.getString("clip")
            val t = label.getInt("time_ms").toString().padStart(5, '0')
            val file = File(dir, "icons/$clip/$t-E.png")
            val image = load(file, 96)
            try {
                image.getPixels(pixels, 652 * 1280 + 888, 1280, 0, 0, 96, 96)
            } finally {
                image.recycle()
            }
            val ready = CombatHudLayout.TOUCH.ready(pixels, 1280, 800, burst = false)
            if (ready != (label.getString("e") in setOf("base", "follow"))) errors.add("$clip/$t")
            checked++
        }
        println("TOUCH_E checked=$checked errors=$errors")
        assertTrue(checked > 0 && errors.isEmpty())
    }

    @Test
    fun replayFramesWithoutSendingInput() {
        val directory = System.getProperty("deviceFrames")
        assumeNotNull(directory)
        val files = File(requireNotNull(directory)).listFiles().orEmpty().filter {
            it.isFile && it.name.startsWith("frame") && it.extension.lowercase() in setOf("png", "jpg", "jpeg")
        }.sortedBy { it.name }
        assertTrue("Provide frame*.png or frame*.jpg", files.isNotEmpty())
        val assets = File("src/main/assets")
        val policy = JevTraversalPolicy.fromJson(File(assets, JevTraversalPolicy.ASSET_PATH).readText())
        val vision = requireNotNull(TinyVisualTraversabilityNet.fromJson(File(assets, TinyVisualTraversabilityNet.ASSET_PATH).readText()))
        val atlas = load(File(assets, "map/teyvat_minimap_atlas.jpg"), Int.MAX_VALUE)
        val localizer = MinimapLocalizer.fromBitmap(atlas)
        val extraTiles = GatherAtlas(File(assets, "map/gather_tiles.bin").readBytes())
        localizer.extraTiles = extraTiles
        atlas.recycle()
        File(directory, "gather_climb.csv").takeIf { it.isFile }?.forEachLine { row ->
            val (first, second, stationary) = row.split(',')
            val bg = ClimbBackground()
            fun sample(name: String): Float {
                val bitmap = load(File(directory, name), 1280)
                return try { bg.changedFraction(bitmap) } finally { bitmap.recycle() }
            }
            assertEquals(1f, sample(first), 0f)
            val change = sample(second)
            println("CLIMB_BG $first $second $change")
            assertEquals(second, stationary.toBooleanStrict(), change < .12f)
        }
        File(directory, "gather_bars.csv").takeIf { it.isFile }?.forEachLine { row ->
            val (name, expected) = row.split(',')
            val bitmap = load(File(directory, name),1280)
            try {
                val snap = GenshinScreenStateClassifier().classify(bitmap)
                val threat = GatherThreat()
                val result = threat.filter(snap,threat.barConfirmed(bitmap,snap))
                assertEquals(name,expected.toBooleanStrict(),result.combatEngaged || result.targetBarX != null)
            } finally { bitmap.recycle() }
        }
        // Optional glints.csv: image,expected x pixel,expected y pixel, or image,NONE.
        File(directory, "glints.csv").takeIf { it.isFile }?.forEachLine { row ->
            val fields = row.split(',')
            val bitmap = load(File(directory, fields[0]),1280)
            try {
                val w = bitmap.width
                val h = bitmap.height
                val p = IntArray(w*h)
                bitmap.getPixels(p,0,w,0,0,w,h)
                val hint = GatherGlint.detect(p,w,h)
                println("GLINT $row got $hint")
                if (fields[1] == "NONE") assertTrue(row, hint == null)
                else assertTrue(row, hint != null && kotlin.math.abs(hint.x*w-fields[1].toInt()) < 5 &&
                    kotlin.math.abs(hint.y*h-fields[2].toInt()) < 5)
            } finally { bitmap.recycle() }
        }
        // Optional gather_receipts.jsonl: desensitized prompt & press-receipt transcripts from real runs.
        File(directory, "gather_receipts.jsonl").takeIf { it.isFile }?.forEachLine { line ->
            if (line.isBlank()) return@forEachLine
            val obj = org.json.JSONObject(line)
            when (obj.optString("kind")) {
                "prompt" -> {
                    val row = obj.getString("row")
                    val want = obj.getString("want")
                    val matched = GatherEvidence.selected(row, want)
                    if (GatherEvidence.isForbiddenPrompt(row)) {
                        assertTrue("Forbidden prompt must never match: $line", !matched)
                    }
                    if (obj.has("expected_match")) {
                        assertEquals(line, obj.getBoolean("expected_match"), matched)
                    }
                }
                "receipt" -> {
                    val item = obj.getString("item")
                    var baseline = obj.optInt("before_count", 0)
                    val obs = obj.getJSONArray("observations")
                    var verdict = GatherResult.UNVERIFIED
                    for (i in 0 until obs.length()) {
                        val step = obs.getJSONObject(i)
                        val arr = step.getJSONArray("lines")
                        val lines = List(arr.length()) { idx -> arr.getString(idx) }
                        val count = GatherEvidence.pickedCount(lines, item)
                        if (count < baseline) baseline = count
                        if (count > baseline) {
                            verdict = GatherResult.RECEIPT
                            break
                        }
                    }
                    val expectedResult = obj.optString("expected_result")
                    if (expectedResult.isNotBlank()) {
                        assertEquals(line, GatherResult.valueOf(expectedResult), verdict)
                    }
                }
            }
        }
        // Optional gather.csv: image,screen state[,reference X,Y,tolerance]. No controls are sent.
        File(directory, "gather.csv").takeIf { it.isFile }?.forEachLine { row ->
            val fields = row.split(',')
            val bitmap = load(File(directory, fields[0]), 1280)
            try {
                val snap = GenshinScreenStateClassifier().classify(bitmap)
                assertEquals(row, fields[1], snap.state.name)
                if (fields.size == 3) {
                    val y = GatherPrompt.selectedRow(bitmap)
                    if (fields[2] == "NONE") assertTrue(row, y == null)
                    else assertTrue(row, y != null && kotlin.math.abs(y-fields[2].toFloat()) <= .012f)
                }
                if (fields.size == 5) {
                    val expected = NavPoint(fields[2].toFloat(), fields[3].toFloat())
                    val view = GenshinFrameFeatureExtractor().extract(bitmap)
                    val heading = atan2(view.headingSin.toDouble(), view.headingCos.toDouble())
                    val global = localizer.localize(bitmap, NavPoint(0f,0f), heading, forceGlobal = true)
                    val local = localizer.localize(bitmap, expected, heading, searchRadiusUnits = 36f)
                    println("GATHER_CHECK ${fields[0]} heading=$heading global=$global local=$local")
                    assertTrue(row, local != null && local.pos.distanceTo(expected) <= fields[4].toFloat())
                }
            } finally {
                bitmap.recycle()
            }
        }
        // Redacted region-selector frame. Distances between statues 19 and 13
        // constrain the zoom independently of the registration algorithm.
        File(directory, "mondstadt-wide.jpg").takeIf { it.isFile }?.let { file ->
            val bitmap = load(file, 1280)
            try {
                val p = IntArray(bitmap.width * bitmap.height)
                bitmap.getPixels(p, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                val fix = requireNotNull(localizer.worldMap.locate(p, bitmap.width, bitmap.height,
                    NavPoint(250f, 150f), radius = 900f))
                println("MONDSTADT_WIDE $fix")
                assertTrue("$fix", fix.center.distanceTo(NavPoint(130f, 45f)) < 75f)
                assertTrue("$fix", fix.pxPerUnit * 1280f / bitmap.width in .27f.. .31f)
            } finally {
                bitmap.recycle()
            }
        }
        // Optional map.csv: file,priorX,priorY,expectedX,expectedY,tolerance in map units.
        File(directory, "map.csv").takeIf { it.isFile }?.forEachLine { row ->
            if (row.isNotBlank()) {
                val fields = row.split(',')
                val bitmap = load(File(directory, fields[0]), 1280)
                try {
                    val p = IntArray(bitmap.width * bitmap.height)
                    bitmap.getPixels(p, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                    val prior = NavPoint(fields[1].toFloat(), fields[2].toFloat())
                    val expected = NavPoint(fields[3].toFloat(), fields[4].toFloat())
                    val fix = requireNotNull(localizer.worldMap.locate(p, bitmap.width, bitmap.height, prior)) { row }
                    assertTrue("$row got $fix", fix.center.distanceTo(expected) <= fields[5].toFloat())
                    println("MAP ${fields[0]} $fix")
                    val cold = extraTiles.recover(localizer, p, bitmap.width, bitmap.height)
                    println("COLD_MAP ${fields[0]} $cold")
                    assertTrue(row, cold != null && cold.center.distanceTo(expected) <= fields[5].toFloat())
                } finally {
                    bitmap.recycle()
                }
            }
        }
        val hudCases = mapOf(
            "boss/false-a40.png" to true, "boss/false-a58.png" to false,
            "boss/true-b83.png" to false, "boss/true-c82.png" to true,
            "cleared.jpg" to false, "threat.jpg" to true,
            "frame-windrise-full.jpg" to true, "frame-windrise-low.jpg" to true
        )
        for ((path, ready) in hudCases) {
            val file = File(directory, path)
            if (!file.exists()) continue
            val bitmap = load(file, Int.MAX_VALUE)
            try {
                val snap = GenshinScreenStateClassifier().classify(bitmap)
                val touch = path.startsWith("boss/")
                assertEquals(path, if (touch) GenshinControlMode.TOUCH_SCREEN else GenshinControlMode.XBOX_GAMEPAD,
                    snap.controlMode)
                assertEquals(path, ready, snap.skillEReady)
                if (touch) assertTrue(path, snap.skillIcon == null)
                println("HUD $path E=$ready Q=${snap.burstQReady}")
            } finally {
                bitmap.recycle()
            }
        }
        File(directory, "boss").listFiles()?.filter { it.extension == "png" }?.forEach { file ->
            val bitmap = load(file, 1280)
            try {
                val snap = GenshinScreenStateClassifier().classify(bitmap)
                println("BOSS ${file.name} visible=${snap.bossBarVisible} state=${snap.state}")
                assertEquals(file.name, file.name.substringBefore('-').toBooleanStrict(), snap.bossBarVisible)
                if (snap.bossBarVisible) {
                    assertTrue(file.name, snap.combatEngaged && snap.enemyIndicatorVisible)
                    assertEquals(file.name, GenshinScreenState.OPEN_WORLD_TOUCH, snap.state)
                }
            } finally {
                bitmap.recycle()
            }
        }
        File(directory, "threat.csv").takeIf { it.isFile }?.forEachLine { row ->
            if (row.isNotBlank()) {
                val (file, expected) = row.split(',')
                val bitmap = load(File(directory, file), 1280)
                try {
                    val s = GenshinScreenStateClassifier().classify(bitmap)
                    assertTrue(file, s.isGamepadReady)
                    assertEquals(file, expected.toBooleanStrict(), s.enemyIndicatorVisible)
                    println("THREAT $file visible=${s.enemyIndicatorVisible} engaged=${s.combatEngaged}")
                } finally {
                    bitmap.recycle()
                }
            }
        }
        val classifier = GenshinScreenStateClassifier()
        val extractor = GenshinFrameFeatureExtractor()
        val core = UnifiedNavigationCore(policy)
        val manager = ControlLeaseManager()
        val gate = ActionGate(manager)
        val lease = manager.acquire("offline", "replay")
        // Optional controls.csv rows: filename,previousLY,previousRX (no header).
        val controls = File(directory, "controls.csv").takeIf { it.isFile }?.readLines()
            ?.filter { it.isNotBlank() }?.associate { row ->
                val (name, ly, rx) = row.split(',')
                name to (ly.toFloat() to rx.toFloat())
            }.orEmpty()
        // Optional safety.csv (no header): filename,state,emergency D-pad direction or NONE.
        val expected = File(directory, "safety.csv").takeIf { it.isFile }?.readLines()
            ?.filter { it.isNotBlank() }?.associate { row ->
                val (name, state, key) = row.split(',').map { it.trim() }
                name to (GenshinScreenState.valueOf(state) to key)
            }.orEmpty()
        assertTrue("Missing labelled screenshot", files.map { it.name }.containsAll(expected.keys))
        for (file in files) {
            val bitmap = load(file, 1280)
            try {
                val snap = classifier.classify(bitmap)
                expected[file.name]?.let { (state, key) ->
                    assertEquals(file.name, state, snap.state)
                    val direction = if (!snap.isGamepadReady) 0 else JevCombatSpecialist().decide(
                        snap.copy(activeHpRatio = .22f, combatEngaged = true)
                    ).dpad
                    val name = when (direction) {
                        UhidVirtualGamepad.DPAD_UP -> "UP"
                        UhidVirtualGamepad.DPAD_LEFT -> "LEFT"
                        UhidVirtualGamepad.DPAD_RIGHT -> "RIGHT"
                        UhidVirtualGamepad.DPAD_DOWN -> "DOWN"
                        UhidVirtualGamepad.DPAD_CENTER -> "NONE"
                        else -> error("Invalid swap key $direction")
                    }
                    assertEquals("${file.name} party=${snap.partySlotHpRatios.toList()} keys=${snap.partySlotKeys.toList()}", key, name)
                }
                val prior = controls[file.name]
                val f = extractor.extract(bitmap, prevLy = prior?.first ?: 0f, prevRx = prior?.second ?: 0f)
                val pred = vision.predict(bitmap)
                val heading = atan2(f.headingSin.toDouble(), f.headingCos.toDouble())
                val goal = WaypointSession(WaypointMode.SHADOW, null, null).observe(
                    1, 1000, heading, heading, bitmap, pred, f)
                val masked = WaypointSession.maskedFrame(bitmap)
                assertTrue(masked.takeLast(48 * 3 * 5).all { it == 0.toByte() })
                println("WAYPOINT ${file.name} ${goal.reason} walk=${pred.groundWalkable} wall=${pred.deadWallRisk} " +
                    "water=${pred.waterAheadRisk} drop=${pred.dropoffRisk} lower=${f.lowerDropoffRisk} " +
                    "open=${pred.sectorOpenness.joinToString()}")
                val fix = if (snap.isPlayable) localizer.localize(bitmap, NavPoint(0f, 0f), heading, forceGlobal = true) else null
                val decision = core.decide(NavigationCoreInput(
                    f, pred, NavPoint(0f, 0f), NavPoint(100f, 0f), emptyList(), 0, null, heading, 0f, 0, 0f, 0, 0,
                    desiredBearingRad = heading, canLock = false
                ))
                val gated = gate.evaluate(decision.rawProposal, decision.arbitratedProposal,
                    ActionGateContext(lease, true, snap.state, snap.confidence, snap.controlMode, false, 1000, 1050))
                println("PROBE ${file.name} state=${snap.state} confidence=${snap.confidence} world=${f.isOpenWorld} " +
                    "headingDeg=${Math.round(Math.toDegrees(heading))} swim=${f.isSwimming} stamina=${f.staminaRatio} " +
                    "party=${snap.partySlotHpRatios.joinToString()} hp=${f.hpRatio} hudHp=${snap.activeHpRatio} ncc=${fix?.ncc} wall=${pred.deadWallRisk} " +
                    "proposed=${decision.rawPolicyDecision.mode} allowed=${gated.allowed}")
                if (snap.isPlayable && f.isOpenWorld) assertEquals(snap.activeHpRatio, f.hpRatio, 0f)
                assertEquals(64, decision.policyInput.toFloatArray().size)
                assertTrue(decision.policyInput.toFloatArray().all { it.isFinite() })
                assertTrue(pred.sectorOpenness.all { it in 0f..1f })
                assertTrue("No gamepad connected", !gated.allowed)
                val expected = file.nameWithoutExtension.substringAfter("__", "")
                if (expected.isNotEmpty()) assertEquals(file.name, expected, snap.state.name)
            } finally {
                bitmap.recycle()
            }
        }
    }
}
