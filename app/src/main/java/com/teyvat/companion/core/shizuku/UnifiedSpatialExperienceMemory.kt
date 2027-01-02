package com.teyvat.companion.core.shizuku

import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Phase C-Fast — Persistent Unified Spatial Corridor & Obstacle Experience Memory.
 *
 * Bridges the gap between "finding a valid path once" and "immediately reusing it next time"
 * without waiting for offline GPU retraining:
 * - Indexed by `(mapId, layer, cellX, cellY)` (`cellSize = 8.0` world units).
 * - Records verified forward travel headings (EMA unit corridor vector), blocked obstacle sectors
 *   (8 angular bins), and visit counts, persisted atomically to CSV.
 * - Directly produces the exact 16D `kinMem16` feature vector fed into `JevUnifiedMoENet` V2
 *   (`validMask = 1.0f` when live telemetry is available).
 */
class UnifiedSpatialExperienceMemory(
    private val file: File?,
    private val cellSize: Float = 8.0f
) {
    data class CellKey(val mapId: Int, val layer: Int, val cx: Int, val cy: Int)

    data class CellRecord(
        val key: CellKey,
        val corridorCos: Float = 0f,
        val corridorSin: Float = 0f,
        val corridorCount: Int = 0,
        val obstacleBins: FloatArray = FloatArray(8), // 8 world-angle sectors [-pi, pi)
        val visits: Int = 0,
        val lastUpdatedEpochMs: Long = 0L
    ) {
        val corridorConfidence: Float
            get() {
                if (corridorCount <= 0) return 0f
                val mag = hypot(corridorCos.toDouble(), corridorSin.toDouble()).toFloat()
                return (mag * (corridorCount / 4f).coerceAtMost(1f)).coerceIn(0f, 1f)
            }
    }

    private val cells = LinkedHashMap<CellKey, CellRecord>()
    private var dirtyWrites = 0

    init {
        load()
    }

    fun cellKeyFor(pos: NavPoint): CellKey = CellKey(
        mapId = pos.mapId,
        layer = pos.layer,
        cx = floor(pos.x / cellSize).toInt(),
        cy = floor(pos.y / cellSize).toInt()
    )

    private fun angleToBin(angleRad: Double): Int {
        var norm = angleRad
        while (norm < 0.0) norm += 2.0 * Math.PI
        while (norm >= 2.0 * Math.PI) norm -= 2.0 * Math.PI
        return ((norm / (2.0 * Math.PI)) * 8.0).toInt().coerceIn(0, 7)
    }

    /**
     * Records a verified traversal segment from [fromPos] to [toPos] when the agent made real
     * unobstructed progress (`dist >= 2.5u`). Next time the agent visits this cell, it immediately
     * receives the learned corridor direction in `kinMem16`.
     */
    @Synchronized
    fun recordSuccessfulProgress(
        fromPos: NavPoint,
        toPos: NavPoint,
        nowEpochMs: Long = System.currentTimeMillis()
    ) {
        val dx = (toPos.x - fromPos.x).toDouble()
        val dy = (toPos.y - fromPos.y).toDouble()
        val dist = hypot(dx, dy)
        if (dist < 2.5 || dist > 60.0) return
        val ux = (dx / dist).toFloat()
        val uy = (dy / dist).toFloat()
        val key = cellKeyFor(fromPos)
        val cur = cells[key] ?: CellRecord(key)
        val alpha = if (cur.corridorCount == 0) 1.0f else 0.35f
        val newCos = cur.corridorCos * (1f - alpha) + ux * alpha
        val newSin = cur.corridorSin * (1f - alpha) + uy * alpha
        // Slightly decay obstacle risk in the newly proven passable bin
        val bin = angleToBin(atan2(dy, dx))
        val bins = cur.obstacleBins.copyOf()
        bins[bin] = (bins[bin] * 0.7f).coerceAtLeast(0f)
        cells[key] = cur.copy(
            corridorCos = newCos,
            corridorSin = newSin,
            corridorCount = (cur.corridorCount + 1).coerceAtMost(1000),
            obstacleBins = bins,
            visits = (cur.visits + 1).coerceAtMost(10_000),
            lastUpdatedEpochMs = nowEpochMs
        )
        maybePersist()
    }

    /**
     * Records a verified blockage/wall/stall/hazard encountered at [pos] while moving along
     * [blockedHeadingRad] (world radians).
     */
    @Synchronized
    fun recordObstacleEncounter(
        pos: NavPoint,
        blockedHeadingRad: Double,
        severity: Float = 0.75f,
        nowEpochMs: Long = System.currentTimeMillis()
    ) {
        val key = cellKeyFor(pos)
        val cur = cells[key] ?: CellRecord(key)
        val bin = angleToBin(blockedHeadingRad)
        val bins = cur.obstacleBins.copyOf()
        bins[bin] = (bins[bin] * 0.5f + severity.coerceIn(0.1f, 1.0f)).coerceIn(0f, 1f)
        cells[key] = cur.copy(
            obstacleBins = bins,
            visits = (cur.visits + 1).coerceAtMost(10_000),
            lastUpdatedEpochMs = nowEpochMs
        )
        maybePersist(force = true)
    }

    @Synchronized
    fun getCell(pos: NavPoint): CellRecord? = cells[cellKeyFor(pos)]

    @Synchronized
    fun size(): Int = cells.size

    @Synchronized
    fun snapshotHudCells(
        centerX: Float,
        centerY: Float,
        mapId: Int = 2,
        layer: Int = 0,
        radiusUnits: Float = 800f,
        maxCells: Int = 180
    ): List<HudSpatialCell> {
        if (cells.isEmpty()) return emptyList()
        val out = ArrayList<HudSpatialCell>(minOf(cells.size, maxCells))
        for (r in cells.values) {
            if (r.key.mapId != mapId || r.key.layer != layer) continue
            val wx = (r.key.cx + 0.5f) * cellSize
            val wy = (r.key.cy + 0.5f) * cellSize
            if (abs(wx - centerX) > radiusUnits || abs(wy - centerY) > radiusUnits) continue
            var maxObs = 0f
            for (b in r.obstacleBins) if (b > maxObs) maxObs = b
            out.add(
                HudSpatialCell(
                    worldX = wx,
                    worldY = wy,
                    corridorCos = r.corridorCos,
                    corridorSin = r.corridorSin,
                    corridorConfidence = r.corridorConfidence,
                    maxObstacleRisk = maxObs,
                    visits = r.visits
                )
            )
            if (out.size >= maxCells) break
        }
        return out
    }

    /**
     * Builds the exact 16D `kinMem16` vector consumed by `JevUnifiedMoENet` V2:
     * `[0..1] vxNorm, vyNorm`
     * `[2] cameraPitchEst`
     * `[3] gpsConfidence (NCC)`
     * `[4] gpsAgeNorm`
     * `[5..7] memCorridorCosRel, memCorridorSinRel, memCorridorConf` (relative to `headingRad`!)
     * `[8..10] memObstacleAhead, memObstacleLeft, memObstacleRight`
     * `[11] memCellVisitsNorm`
     * `[12..14] spatialDepthNorm, spatialHeightEnc, spatialPresentProb`
     * `[15] validMask (1.0f)`
     */
    @Synchronized
    fun buildKinMem16(
        pos: NavPoint,
        headingRad: Double,
        vxUnitsPerSec: Float = 0f,
        vyUnitsPerSec: Float = 0f,
        cameraPitchEst: Float = 0f,
        gpsNcc: Float = 0f,
        gpsAgeMs: Long = 0L,
        lastSpatial: JevUnifiedMoENet.SpatialPrediction? = null
    ): FloatArray {
        val out = FloatArray(16)
        out[0] = (vxUnitsPerSec / 12f).coerceIn(-1f, 1f)
        out[1] = (vyUnitsPerSec / 12f).coerceIn(-1f, 1f)
        out[2] = cameraPitchEst.coerceIn(-1f, 1f)
        out[3] = gpsNcc.coerceIn(0f, 1f)
        out[4] = (gpsAgeMs.coerceAtLeast(0L) / 3000f).coerceIn(0f, 1f)

        val rec = cells[cellKeyFor(pos)]
        if (rec != null) {
            val conf = rec.corridorConfidence
            if (conf > 0.01f) {
                val worldCorridor = atan2(rec.corridorSin.toDouble(), rec.corridorCos.toDouble())
                val rel = worldCorridor - headingRad
                out[5] = cos(rel).toFloat()
                out[6] = sin(rel).toFloat()
                out[7] = conf
            }
            val aheadBin = angleToBin(headingRad)
            val leftBin = (aheadBin + 2) and 7
            val rightBin = (aheadBin + 6) and 7
            out[8] = rec.obstacleBins[aheadBin].coerceIn(0f, 1f)
            out[9] = rec.obstacleBins[leftBin].coerceIn(0f, 1f)
            out[10] = rec.obstacleBins[rightBin].coerceIn(0f, 1f)
            out[11] = (rec.visits / 10f).coerceIn(0f, 1f)
        }

        if (lastSpatial != null) {
            out[12] = lastSpatial.relDepth.coerceIn(0f, 1f)
            out[13] = when (lastSpatial.heightRelation) {
                GatherHeightRelation.ABOVE -> 1f
                GatherHeightRelation.BELOW -> -1f
                else -> 0f
            }
            out[14] = lastSpatial.presentProb.coerceIn(0f, 1f)
        }
        out[15] = 1.0f // Explicit live validity gate
        return out
    }

    @Synchronized
    fun flush() {
        save()
        dirtyWrites = 0
    }

    private fun maybePersist(force: Boolean = false) {
        dirtyWrites++
        if (force || dirtyWrites >= 5) {
            save()
            dirtyWrites = 0
        }
    }

    private fun load() {
        val f = file ?: return
        if (!f.isFile) return
        runCatching {
            f.readLines(Charsets.UTF_8).drop(1).forEach { line ->
                if (line.isBlank()) return@forEach
                val c = line.split(',')
                if (c.size < 17) return@forEach
                val key = CellKey(
                    mapId = c[0].toIntOrNull() ?: return@forEach,
                    layer = c[1].toIntOrNull() ?: return@forEach,
                    cx = c[2].toIntOrNull() ?: return@forEach,
                    cy = c[3].toIntOrNull() ?: return@forEach
                )
                val bins = FloatArray(8) { i -> c[7 + i].toFloatOrNull() ?: 0f }
                cells[key] = CellRecord(
                    key = key,
                    corridorCos = c[4].toFloatOrNull() ?: 0f,
                    corridorSin = c[5].toFloatOrNull() ?: 0f,
                    corridorCount = c[6].toIntOrNull() ?: 0,
                    obstacleBins = bins,
                    visits = c[15].toIntOrNull() ?: 0,
                    lastUpdatedEpochMs = c[16].toLongOrNull() ?: 0L
                )
            }
        }
    }

    private fun save() {
        val f = file ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val sb = StringBuilder()
            sb.append("mapId,layer,cx,cy,corridorCos,corridorSin,corridorCount,b0,b1,b2,b3,b4,b5,b6,b7,visits,lastUpdatedMs\n")
            for (r in cells.values) {
                sb.append(r.key.mapId).append(',')
                    .append(r.key.layer).append(',')
                    .append(r.key.cx).append(',')
                    .append(r.key.cy).append(',')
                    .append(String.format(Locale.US, "%.4f", r.corridorCos)).append(',')
                    .append(String.format(Locale.US, "%.4f", r.corridorSin)).append(',')
                    .append(r.corridorCount)
                for (b in r.obstacleBins) {
                    sb.append(',').append(String.format(Locale.US, "%.3f", b))
                }
                sb.append(',').append(r.visits).append(',').append(r.lastUpdatedEpochMs).append('\n')
            }
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(sb.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                f.writeText(sb.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }
}

/**
 * Phase C-Fast — Bounded Online MoE Router Gate Bandit (zero mutation of neural weights!).
 *
 * Adjusts per-(taskId, expertIdx) router logits within a strict safety envelope `[-maxBias, +maxBias]`
 * based on immediate intrinsic rewards (verified progress vs stall/wall crash), with exponential
 * decay back toward zero and instant `reset()` rollback.
 */
class MoERouterBandit(
    private val numTasks: Int = 3,
    private val numExperts: Int = 6,
    private val learningRate: Float = 0.04f,
    private val decay: Float = 0.985f,
    private val maxBias: Float = 0.35f
) {
    private val biases = Array(numTasks) { FloatArray(numExperts) }
    private var updates = 0

    @Synchronized
    fun biasFor(taskId: Int, expertIdx: Int): Float {
        if (taskId !in 0 until numTasks || expertIdx !in 0 until numExperts) return 0f
        return biases[taskId][expertIdx]
    }

    @Synchronized
    fun recordFeedback(taskId: Int, topExperts: IntArray, gateWeights: FloatArray, reward: Float) {
        if (taskId !in 0 until numTasks || topExperts.isEmpty()) return
        val row = biases[taskId]
        for (i in row.indices) row[i] *= decay
        val clippedR = reward.coerceIn(-2.0f, 2.0f)
        for (k in topExperts.indices) {
            val e = topExperts[k]
            if (e in 0 until numExperts) {
                val w = gateWeights.getOrElse(k) { 0.5f }.coerceIn(0f, 1f)
                row[e] = (row[e] + learningRate * w * clippedR).coerceIn(-maxBias, maxBias)
            }
        }
        updates++
    }

    @Synchronized
    fun reset() {
        for (row in biases) row.fill(0f)
        updates = 0
    }

    @Synchronized
    fun updateCount(): Int = updates

    @Synchronized
    fun formatSummary(taskId: Int): String {
        if (taskId !in 0 until numTasks) return "[]"
        return biases[taskId].joinToString(",", "[", "]") { String.format(Locale.US, "%+.2f", it) }
    }
}
