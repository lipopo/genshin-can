package com.teyvat.companion.core.shizuku

import java.io.File
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Spatial memory of local obstacles encountered during gathering (walls, eaves, fences, rocks).
 *
 * Prevents repeated climb->descend->switch-target->re-climb loops on the same building while
 * enabling alternate-side approach before giving up on a reachable material.
 */
internal data class LocalObstacleZone(
    val worldX: Float,
    val worldY: Float,
    val radius: Float,
    val blockedApproachRad: Double,
    val obstacleType: String,
    val wasClimbing: Boolean,
    val hasEave: Boolean,
    val lastEscapeHeadingRad: Double?,
    val hitCount: Int,
    val timestampMs: Long,
    val confidence: Float
) {
    fun center() = NavPoint(worldX, worldY)
}

internal class LocalObstacleMemory(
    private val file: File? = null,
    private val ttlMs: Long = 30 * 60_000L
) {
    private val zones = mutableListOf<LocalObstacleZone>()

    init {
        load()
    }

    fun snapshot(nowMs: Long = System.currentTimeMillis()): List<LocalObstacleZone> {
        prune(nowMs)
        return zones.toList()
    }

    fun recordObstacle(
        pos: NavPoint,
        target: NavPoint,
        obstacleType: String,
        wasClimbing: Boolean,
        hasEave: Boolean = false,
        escapeHeadingRad: Double? = null,
        radius: Float = DEFAULT_RADIUS,
        nowMs: Long = System.currentTimeMillis()
    ): LocalObstacleZone {
        prune(nowMs)
        val approachRad = atan2((target.y - pos.y).toDouble(), (target.x - pos.x).toDouble())
        val existingIdx = zones.indexOfFirst { it.center().distanceTo(pos) <= MERGE_RADIUS }
        val updated = if (existingIdx >= 0) {
            val prev = zones[existingIdx]
            prev.copy(
                worldX = (prev.worldX * prev.hitCount + pos.x) / (prev.hitCount + 1),
                worldY = (prev.worldY * prev.hitCount + pos.y) / (prev.hitCount + 1),
                radius = maxOf(prev.radius, radius),
                blockedApproachRad = approachRad,
                obstacleType = obstacleType,
                wasClimbing = prev.wasClimbing || wasClimbing,
                hasEave = prev.hasEave || hasEave,
                lastEscapeHeadingRad = escapeHeadingRad ?: prev.lastEscapeHeadingRad,
                hitCount = prev.hitCount + 1,
                timestampMs = nowMs,
                confidence = (prev.confidence + 0.15f).coerceAtMost(0.98f)
            ).also { zones[existingIdx] = it }
        } else {
            LocalObstacleZone(
                worldX = pos.x,
                worldY = pos.y,
                radius = radius,
                blockedApproachRad = approachRad,
                obstacleType = obstacleType,
                wasClimbing = wasClimbing,
                hasEave = hasEave,
                lastEscapeHeadingRad = escapeHeadingRad,
                hitCount = 1,
                timestampMs = nowMs,
                confidence = if (wasClimbing) 0.85f else 0.70f
            ).also {
                zones.add(it)
                if (zones.size > MAX_ZONES) zones.removeAt(0)
            }
        }
        persist()
        return updated
    }

    /**
     * Soft route-scoring penalty when the straight path from [from] to [target] intersects or
     * approaches a remembered obstacle zone from a previously failed direction.
     */
    fun routePenalty(from: NavPoint, target: NavPoint, nowMs: Long = System.currentTimeMillis()): Float {
        prune(nowMs)
        if (zones.isEmpty()) return 0f
        val approachRad = atan2((target.y - from.y).toDouble(), (target.x - from.x).toDouble())
        var penalty = 0f
        for (z in zones) {
            val zPos = z.center()
            val sameDir = angleDiff(approachRad, z.blockedApproachRad) <= Math.toRadians(65.0)
            val nearTarget = target.distanceTo(zPos) <= z.radius
            val nearFromSameAngle = from.distanceTo(zPos) <= z.radius + 6f && sameDir
            val blocksSegment = segmentBlockedAhead(zPos, from, target, z.radius)
            if (nearTarget || nearFromSameAngle || blocksSegment) {
                val climbWeight = if (z.wasClimbing) 1.4f else 1.0f
                penalty += 38f * z.hitCount.coerceAtMost(4) * climbWeight * z.confidence
            }
        }
        return penalty.coerceAtMost(240f)
    }

    /**
     * Returns an alternate-side flanking approach waypoint if the direct line to [target] is blocked
     * by a remembered obstacle zone; returns null when the direct approach is clear.
     */
    fun alternateApproachPoint(
        from: NavPoint,
        target: NavPoint,
        attempt: Int = 0,
        nowMs: Long = System.currentTimeMillis()
    ): NavPoint? {
        prune(nowMs)
        val approachRad = atan2((target.y - from.y).toDouble(), (target.x - from.x).toDouble())
        val blocker = zones.firstOrNull { z ->
            val zPos = z.center()
            val relevant = target.distanceTo(zPos) <= z.radius + (if (z.wasClimbing) 10f else 4f) ||
                pointToSegmentDistance(zPos, from, target) <= z.radius
            // Only climbing walls or repeated (>=2 hits) blockers should pre-arm a wide flank;
            // prevents a single transient grass/bush DETOUR_STALL from poisoning nearby flowers!
            relevant && (z.wasClimbing || z.hitCount >= 2) &&
                angleDiff(approachRad, z.blockedApproachRad) <= Math.toRadians(75.0)
        } ?: return null

        // Rotate ±95 deg around the target to approach from the building's opposite/clear side.
        val sideSign = if (attempt % 2 == 0) 1.0 else -1.0
        val flankAngle = blocker.blockedApproachRad + sideSign * Math.toRadians(95.0)
        val flankRadius = (blocker.radius + 5f).coerceIn(11f, 18f)
        return target.copy(
            x = target.x + (flankRadius * cos(flankAngle)).toFloat(),
            y = target.y + (flankRadius * sin(flankAngle)).toFloat()
        )
    }

    /** True if [pos] sits inside a recently recorded climb obstacle with >= 2 hits. */
    fun isRepeatedClimbZone(pos: NavPoint, nowMs: Long = System.currentTimeMillis()): Boolean {
        prune(nowMs)
        return zones.any { it.wasClimbing && it.hitCount >= 2 && it.center().distanceTo(pos) <= 12f }
    }

    private fun prune(nowMs: Long) {
        zones.removeAll { nowMs - it.timestampMs > ttlMs || nowMs < it.timestampMs }
    }

    private fun load() {
        val f = file ?: return
        if (!f.isFile) return
        runCatching {
            f.forEachLine { line ->
                val p = line.split(',')
                if (p.size >= 10) {
                    val ts = p[8].toLongOrNull() ?: return@forEachLine
                    zones.add(
                        LocalObstacleZone(
                            worldX = p[0].toFloat(),
                            worldY = p[1].toFloat(),
                            radius = p[2].toFloat(),
                            blockedApproachRad = p[3].toDouble(),
                            obstacleType = p[4],
                            wasClimbing = p[5] == "1",
                            hasEave = p[6] == "1",
                            lastEscapeHeadingRad = p[9].takeIf { it.isNotBlank() }?.toDoubleOrNull(),
                            hitCount = p[7].toInt().coerceAtLeast(1),
                            timestampMs = ts,
                            confidence = p.getOrNull(10)?.toFloatOrNull() ?: 0.75f
                        )
                    )
                }
            }
        }
    }

    private fun persist() {
        val f = file ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val text = buildString {
                for (z in zones) {
                    append(
                        String.format(
                            Locale.US,
                            "%.1f,%.1f,%.1f,%.3f,%s,%d,%d,%d,%d,%s,%.2f\n",
                            z.worldX, z.worldY, z.radius, z.blockedApproachRad, z.obstacleType,
                            if (z.wasClimbing) 1 else 0,
                            if (z.hasEave) 1 else 0,
                            z.hitCount, z.timestampMs,
                            z.lastEscapeHeadingRad?.let { String.format(Locale.US, "%.3f", it) } ?: "",
                            z.confidence
                        )
                    )
                }
            }
            f.writeText(text)
        }
    }

    companion object {
        private const val DEFAULT_RADIUS = 9f
        private const val MERGE_RADIUS = 10f
        private const val MAX_ZONES = 48

        private fun angleDiff(a: Double, b: Double): Double {
            var d = (a - b) % (2 * PI)
            if (d > PI) d -= 2 * PI
            if (d < -PI) d += 2 * PI
            return abs(d)
        }

        private fun pointToSegmentDistance(p: NavPoint, a: NavPoint, b: NavPoint): Float {
            val dx = b.x - a.x
            val dy = b.y - a.y
            val lenSq = dx * dx + dy * dy
            if (lenSq < 1e-4f) return p.distanceTo(a)
            val t = (((p.x - a.x) * dx + (p.y - a.y) * dy) / lenSq).coerceIn(0f, 1f)
            val proj = NavPoint(a.x + t * dx, a.y + t * dy)
            return p.distanceTo(proj)
        }

        private fun segmentBlockedAhead(p: NavPoint, a: NavPoint, b: NavPoint, radius: Float): Boolean {
            val dx = b.x - a.x
            val dy = b.y - a.y
            val lenSq = dx * dx + dy * dy
            if (lenSq < 1e-4f) return false
            val t = ((p.x - a.x) * dx + (p.y - a.y) * dy) / lenSq
            if (t !in 0.15f..1.0f) return false
            val proj = NavPoint(a.x + t * dx, a.y + t * dy)
            return p.distanceTo(proj) <= radius
        }
    }
}
