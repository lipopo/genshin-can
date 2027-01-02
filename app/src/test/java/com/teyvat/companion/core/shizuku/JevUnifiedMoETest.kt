package com.teyvat.companion.core.shizuku

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

class JevUnifiedMoETest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun corruptOrMismatchedJsonReturnsNullSafely() {
        assertNull(JevUnifiedMoENet.loadFromJsonOrNull(""))
        assertNull(JevUnifiedMoENet.loadFromJsonOrNull("{not valid json"))
        assertNull(JevUnifiedMoENet.loadFromJsonOrNull("""{"version":"wrong_v0"}"""))
    }

    @Test
    fun unifiedMoEModeParsesSafelyAndDefaultsOff() {
        assertEquals(UnifiedMoEMode.OFF, UnifiedMoEMode.fromString(null))
        assertEquals(UnifiedMoEMode.OFF, UnifiedMoEMode.fromString(""))
        assertEquals(UnifiedMoEMode.OFF, UnifiedMoEMode.fromString("ACTIVE"))
        assertEquals(UnifiedMoEMode.SHADOW, UnifiedMoEMode.fromString("shadow"))
        assertEquals(UnifiedMoEMode.SHADOW, UnifiedMoEMode.fromString("MOE_SHADOW"))
    }

    @Test
    fun optionalExportedMoEAndDenseMatchPyTorchAcrossAllThreeDomainsAndBenchmarkLatency() {
        val repoRoot = findRepoRoot()
        val runDirs = listOf("build/moe-models", "build/moe-models-v11")
            .map { File(repoRoot, it) }
            .filter { it.isDirectory }
            .flatMap { root ->
                root.walkTopDown()
                    .filter { it.isDirectory && File(it, "jev_unified_moe_parity.json").isFile }
                    .toList()
            }

        assumeTrue("No Colab-exported JEV-MoE artifacts found under build/moe-models", runDirs.isNotEmpty())

        for (dir in runDirs) {
            verifyArtifactDirectory(dir)
        }
    }

    private fun verifyArtifactDirectory(dir: File) {
        val parityObj = json.parseToJsonElement(File(dir, "jev_unified_moe_parity.json").readText()).jsonObject
        val expected = parityObj["expected_fp32"]!!.jsonObject

        val navSeq = parityObj["nav_seq"]!!.jsonArray.map { row ->
            row.jsonArray.map { it.jsonPrimitive.double.toFloat() }.toFloatArray()
        }.toTypedArray()
        val combatSeq = parityObj["combat_seq_raw"]!!.jsonArray.map { row ->
            row.jsonArray.map { it.jsonPrimitive.double.toFloat() }.toFloatArray()
        }.toTypedArray()
        val spatialCtx = parityObj["spatial_ctx_chw"]!!.jsonArray.map { it.jsonPrimitive.double.toFloat() }.toFloatArray()
        val spatialRoi = parityObj["spatial_roi_chw"]!!.jsonArray.map { it.jsonPrimitive.double.toFloat() }.toFloatArray()
        val spatialKin = parityObj["spatial_kin8"]!!.jsonArray.map { it.jsonPrimitive.double.toFloat() }.toFloatArray()

        val fp32Net = JevUnifiedMoENet.loadFromJsonOrNull(File(dir, "jev_unified_moe_v1.json").readText())
        assertNotNull("FP32 MoE model should load from ${dir.name}", fp32Net)
        fp32Net!!

        // 1. Verify FP32 exact numerical parity (< 1e-4) across ALL 3 domains!
        val navPred = fp32Net.inferNavigationSequence(navSeq)
        val cbtPred = fp32Net.inferCombatSequence(combatSeq)
        val spPred = fp32Net.inferSpatialRaw(spatialCtx, spatialRoi, spatialKin)

        val expNav = expected["nav"]!!.jsonObject
        val expCbt = expected["combat"]!!.jsonObject
        val expSp = expected["spatial"]!!.jsonObject

        val navDiff = maxOf(
            maxAbsDiff(navPred.modeProbs, jsonFloatArray(expNav, "mode_probs")),
            maxAbsDiff(floatArrayOf(navPred.rx, navPred.ly, navPred.lx), jsonFloatArray(expNav, "axes")),
            maxAbsDiff(navPred.buttonProbs, jsonFloatArray(expNav, "button_probs")),
            abs(navPred.value - expNav["value"]!!.jsonPrimitive.double.toFloat())
        )
        assertTrue("FP32 Nav parity drift too high in ${dir.name}: $navDiff", navDiff < 1e-4f)
        assertArrayEquals(
            "FP32 Nav topExperts mismatch in ${dir.name}",
            jsonIntArray(expNav, "top_experts"),
            navPred.routing.topExperts
        )

        val cbtDiff = maxOf(
            maxAbsDiff(cbtPred.actionProbs, jsonFloatArray(expCbt, "action_probs")),
            maxAbsDiff(floatArrayOf(cbtPred.lx, cbtPred.ly, cbtPred.rx), jsonFloatArray(expCbt, "stick"))
        )
        assertTrue("FP32 Combat parity drift too high in ${dir.name}: $cbtDiff", cbtDiff < 1e-4f)
        assertArrayEquals(
            "FP32 Combat topExperts mismatch in ${dir.name}",
            jsonIntArray(expCbt, "top_experts"),
            cbtPred.routing.topExperts
        )

        val spDiff = maxOf(
            abs(spPred.presentProb - expSp["present_prob"]!!.jsonPrimitive.double.toFloat()),
            maxAbsDiff(floatArrayOf(spPred.anchorU, spPred.anchorV), jsonFloatArray(expSp, "anchor_uv")),
            abs(spPred.relDepth - expSp["rel_depth"]!!.jsonPrimitive.double.toFloat()),
            abs(spPred.approachTrend - expSp["approach_trend"]!!.jsonPrimitive.double.toFloat()),
            maxAbsDiff(spPred.heightProbs, jsonFloatArray(expSp, "height_probs")),
            maxAbsDiff(spPred.surfaceProbs, jsonFloatArray(expSp, "surface_probs")),
            maxAbsDiff(
                floatArrayOf(spPred.standDx, spPred.standDy, spPred.clearLength, spPred.halfWidth),
                jsonFloatArray(expSp, "stand_xy_corridor")
            ),
            abs(spPred.confidence - expSp["confidence"]!!.jsonPrimitive.double.toFloat())
        )
        assertTrue("FP32 Spatial parity drift too high in ${dir.name}: $spDiff", spDiff < 1e-4f)
        assertArrayEquals(
            "FP32 Spatial topExperts mismatch in ${dir.name}",
            jsonIntArray(expSp, "top_experts"),
            spPred.routing.topExperts
        )

        // 2. Verify isolated stateful GRU stepping equals sequence helper and resets cleanly
        fp32Net.resetAllStates()
        var steppedNav: JevUnifiedMoENet.NavPrediction? = null
        for (step in navSeq) {
            steppedNav = fp32Net.stepNavigation(step.copyOfRange(0, 64), step.copyOfRange(64, 72))
        }
        assertEquals(0f, maxAbsDiff(navPred.modeProbs, steppedNav!!.modeProbs), 1e-6f)
        // Running combat must NOT corrupt navHidden!
        fp32Net.inferCombatSequence(combatSeq)
        fp32Net.resetCombatState()
        val afterResetNav = fp32Net.inferNavigationSequence(navSeq)
        assertEquals(0f, maxAbsDiff(navPred.modeProbs, afterResetNav.modeProbs), 1e-6f)

        // 3. Verify FP16 & INT8 quantized files load cleanly and stay within tight bounds
        val fp16Net = JevUnifiedMoENet.loadFromJsonOrNull(File(dir, "jev_unified_moe_v1_fp16.json").readText())!!
        val int8Net = JevUnifiedMoENet.loadFromJsonOrNull(File(dir, "jev_unified_moe_v1_int8.json").readText())!!

        val fp16NavDiff = maxAbsDiff(
            fp16Net.inferNavigationSequence(navSeq).let { floatArrayOf(it.rx, it.ly, it.lx) },
            floatArrayOf(navPred.rx, navPred.ly, navPred.lx)
        )
        val int8NavDiff = maxAbsDiff(
            int8Net.inferNavigationSequence(navSeq).let { floatArrayOf(it.rx, it.ly, it.lx) },
            floatArrayOf(navPred.rx, navPred.ly, navPred.lx)
        )
        assertTrue("FP16 Nav drift too high: $fp16NavDiff", fp16NavDiff < 5e-3f)
        assertTrue("INT8 Nav drift too high: $int8NavDiff", int8NavDiff < 0.12f)

        // 4. Measure JVM inference latency (P50 / P95) for INT8 runtime across all 3 domains
        repeat(10) {
            int8Net.stepNavigation(navSeq.last())
            int8Net.stepCombat(combatSeq.last())
            int8Net.inferSpatialRaw(spatialCtx, spatialRoi, spatialKin)
        }
        val nBench = 60
        val navUs = LongArray(nBench) { int8Net.stepNavigation(navSeq.last()).routing.latencyNs / 1000L }.sorted()
        val cbtUs = LongArray(nBench) { int8Net.stepCombat(combatSeq.last()).routing.latencyNs / 1000L }.sorted()
        val spUs = LongArray(nBench) { int8Net.inferSpatialRaw(spatialCtx, spatialRoi, spatialKin).routing.latencyNs / 1000L }.sorted()

        println(
            (
                "JEV-MoE PARITY & LATENCY [${dir.name} arch=${fp32Net.arch} E=${fp32Net.numExperts} K=${fp32Net.topK}]: " +
                    "fp32_max_diff=(nav=%.2e, cbt=%.2e, sp=%.2e) " +
                    "fp16_nav=%.2e int8_nav=%.2e | " +
                    "INT8_us P50/P95: nav=${navUs[nBench / 2]}/${navUs[(nBench * 95) / 100]} " +
                    "cbt=${cbtUs[nBench / 2]}/${cbtUs[(nBench * 95) / 100]} " +
                    "sp=${spUs[nBench / 2]}/${spUs[(nBench * 95) / 100]}"
                ).format(java.util.Locale.US, navDiff, cbtDiff, spDiff, fp16NavDiff, int8NavDiff)
        )
    }

    private fun jsonFloatArray(obj: kotlinx.serialization.json.JsonObject, key: String): FloatArray =
        obj[key]!!.jsonArray.map { it.jsonPrimitive.double.toFloat() }.toFloatArray()

    private fun jsonIntArray(obj: kotlinx.serialization.json.JsonObject, key: String): IntArray =
        obj[key]!!.jsonArray.map { it.jsonPrimitive.int }.toIntArray()

    private fun maxAbsDiff(a: FloatArray, b: FloatArray): Float {
        assertEquals(a.size, b.size)
        var m = 0f
        for (i in a.indices) m = maxOf(m, abs(a[i] - b[i]))
        return m
    }

    private fun findRepoRoot(): File {
        var cur = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(4) {
            if (File(cur, "settings.gradle.kts").isFile || File(cur, "settings.gradle").isFile) return cur
            cur = cur.parentFile ?: return cur
        }
        return File(".")
    }
}
