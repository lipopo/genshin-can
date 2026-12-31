package com.teyvat.companion.core.shizuku

import java.util.Locale
import kotlin.math.roundToInt

/**
 * Bounded-memory profiler and A/B/C/D evaluation metrics collector for autonomous gathering.
 *
 * Separately measures target-3D inference latency/count vs capture/decode/localize/motion/gamepad
 * overhead, and tracks per-node approach quality (camera turns, spins, wrong climbs, stalls,
 * drops, HP loss, false interactions, move distance, and verified receipts).
 */
internal class GatherSpatialProfiler(
    private val maxSamples: Int = 1024
) {
    private val stagesUs = LinkedHashMap<String, ArrayDeque<Long>>()

    var nodesVisited: Int = 0
        private set
    var confirmedVisibleNodes: Int = 0
        private set
    var verifiedReceipts: Int = 0
        private set
    var spatialInferences: Int = 0
        private set
    var predictionStepsSkippedVision: Int = 0
        private set
    var cameraTurns: Int = 0
        private set
    var spinEvents: Int = 0
        private set
    var wrongClimbs: Int = 0
        private set
    var stallEvents: Int = 0
        private set
    var dropEvents: Int = 0
        private set
    var hpLossEvents: Int = 0
        private set
    var falseInteractions: Int = 0
        private set
    var totalMoveUnits: Float = 0f
        private set

    private val nodeApproachMs = ArrayDeque<Long>()
    private var currentNodeStartMonoMs: Long = -1L
    private var currentNodeSawTarget: Boolean = false

    @Synchronized
    fun recordStageUs(stage: String, durationUs: Long) {
        if (durationUs < 0L) return
        val q = stagesUs.getOrPut(stage) { ArrayDeque(maxSamples) }
        if (q.size >= maxSamples) q.removeFirst()
        q.addLast(durationUs)
    }

    @Synchronized
    fun onNodeStarted(nowMonoMs: Long) {
        currentNodeStartMonoMs = nowMonoMs
        currentNodeSawTarget = false
    }

    @Synchronized
    fun onTargetConfirmedVisible() {
        currentNodeSawTarget = true
    }

    @Synchronized
    fun onSpatialInference(inferUs: Long) {
        spatialInferences++
        recordStageUs("SpatialInfer", inferUs)
    }

    @Synchronized
    fun onPredictionSkippedVision() {
        predictionStepsSkippedVision++
    }

    @Synchronized
    fun onCameraTurn() {
        cameraTurns++
    }

    @Synchronized
    fun onSpinDetected() {
        spinEvents++
    }

    @Synchronized
    fun onWrongClimb() {
        wrongClimbs++
    }

    @Synchronized
    fun onStall() {
        stallEvents++
    }

    @Synchronized
    fun onDrop() {
        dropEvents++
    }

    @Synchronized
    fun onHpLoss() {
        hpLossEvents++
    }

    @Synchronized
    fun onFalseInteraction() {
        falseInteractions++
    }

    @Synchronized
    fun onDisplacement(deltaUnits: Float) {
        if (deltaUnits.isFinite() && deltaUnits in 0f..48f) {
            totalMoveUnits += deltaUnits
        }
    }

    @Synchronized
    fun onNodeFinished(result: GatherResult, nowMonoMs: Long) {
        nodesVisited++
        if (currentNodeSawTarget || result == GatherResult.RECEIPT) {
            confirmedVisibleNodes++
        }
        if (result == GatherResult.RECEIPT) {
            verifiedReceipts++
        }
        if (currentNodeStartMonoMs > 0L && nowMonoMs >= currentNodeStartMonoMs) {
            if (nodeApproachMs.size >= maxSamples) nodeApproachMs.removeFirst()
            nodeApproachMs.addLast(nowMonoMs - currentNodeStartMonoMs)
        }
        currentNodeStartMonoMs = -1L
        currentNodeSawTarget = false
    }

    @Synchronized
    fun percentileUs(stage: String, p: Double): Long {
        val q = stagesUs[stage] ?: return 0L
        if (q.isEmpty()) return 0L
        val sorted = q.sorted()
        val idx = ((sorted.size - 1) * p.coerceIn(0.0, 1.0)).roundToInt().coerceIn(0, sorted.lastIndex)
        return sorted[idx]
    }

    @Synchronized
    fun visionSkipRatio(): Float {
        val total = spatialInferences + predictionStepsSkippedVision
        return if (total <= 0) 0f else predictionStepsSkippedVision.toFloat() / total.toFloat()
    }

    @Synchronized
    fun meanInferencesPerNode(): Float =
        if (nodesVisited <= 0) spatialInferences.toFloat() else spatialInferences.toFloat() / nodesVisited.toFloat()

    @Synchronized
    fun meanCameraTurnsPerNode(): Float =
        if (nodesVisited <= 0) cameraTurns.toFloat() else cameraTurns.toFloat() / nodesVisited.toFloat()

    @Synchronized
    fun meanApproachMs(): Long =
        if (nodeApproachMs.isEmpty()) 0L else nodeApproachMs.sum() / nodeApproachMs.size

    @Synchronized
    fun summaryLine(mode: GatherControlMode): String {
        val infP50Ms = percentileUs("SpatialInfer", 0.50) / 1000.0
        val infP95Ms = percentileUs("SpatialInfer", 0.95) / 1000.0
        val e2eP50Ms = percentileUs("GatherTick", 0.50) / 1000.0
        val e2eP95Ms = percentileUs("GatherTick", 0.95) / 1000.0
        return String.format(
            Locale.US,
            "mode=%s nodes=%d vis=%d rc=%d infer=%d(skip=%.0f%%,%.1f/pt) turns=%d spin=%d wrongClimb=%d drop=%d falseX=%d infP50=%.2fms infP95=%.2fms tickP50=%.1fms tickP95=%.1fms captureToHandleP50=%.1fms captureToHandleP95=%.1fms",
            mode.name,
            nodesVisited,
            confirmedVisibleNodes,
            verifiedReceipts,
            spatialInferences,
            visionSkipRatio() * 100f,
            meanInferencesPerNode(),
            cameraTurns,
            spinEvents,
            wrongClimbs,
            dropEvents,
            falseInteractions,
            infP50Ms,
            infP95Ms,
            e2eP50Ms,
            e2eP95Ms,
            percentileUs("CaptureToHandle", .50) / 1000.0,
            percentileUs("CaptureToHandle", .95) / 1000.0
        )
    }
}
