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
    private fun load(file: File, maxWidth: Int): Bitmap {
        val image = requireNotNull(BitmapFactory.decodeFile(file.absolutePath))
        if (image.width <= maxWidth) return image
        return Bitmap.createScaledBitmap(image, maxWidth, image.height * maxWidth / image.width, true)
            .also { image.recycle() }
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
        atlas.recycle()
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
        for (file in files) {
            val bitmap = load(file, 1280)
            try {
                val snap = classifier.classify(bitmap)
                val prior = controls[file.name]
                val f = extractor.extract(bitmap, prevLy = prior?.first ?: 0f, prevRx = prior?.second ?: 0f)
                val pred = vision.predict(bitmap)
                val heading = atan2(f.headingSin.toDouble(), f.headingCos.toDouble())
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
