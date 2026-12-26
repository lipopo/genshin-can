package com.teyvat.companion.core.shizuku

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.hypot

/**
 * Offline terrain & road-network cost grid baked from official MiHoYo Teyvat map tiles
 * (`app/src/main/assets/map/teyvat_nav_grid.bin`, ~110 KB, 16 official map units/cell).
 *
 * Class codes:
 * - 0: Official Road / Stone Bridge (`0.30x` cost — strongly preferred by A*!)
 * - 1: Walkable Plains / Grassland (`1.00x`)
 * - 2: Rough Hills / Dense Forest (`1.55x`)
 * - 3: Steep Cliff / Mountain Ridge (`5.50x` — routed around via mountain passes like Stone Gate)
 * - 4: Shallow Water / Stream Ford (`4.50x`)
 * - 5: Deep Water / Wide Lake / Ocean (`65.0x` — blocks blind lake-jumping like Dawn Winery Lake!)
 * - 6: Out-of-Bounds / Unexplored Fog (impassable)
 */
class TeyvatTerrainCostGrid(
    val cellSize: Int,
    val minX: Int,
    val minY: Int,
    val width: Int,
    val height: Int,
    private val cells: ByteArray
) {
    val maxX: Int get() = minX + width * cellSize
    val maxY: Int get() = minY + height * cellSize

    fun containsWorld(wx: Float, wy: Float): Boolean =
        wx >= minX && wx < maxX && wy >= minY && wy < maxY

    fun worldToCellX(wx: Float): Int = floor((wx - minX) / cellSize).toInt().coerceIn(0, width - 1)
    fun worldToCellY(wy: Float): Int = floor((wy - minY) / cellSize).toInt().coerceIn(0, height - 1)

    fun cellToWorldX(gx: Int): Float = minX + (gx + 0.5f) * cellSize
    fun cellToWorldY(gy: Int): Float = minY + (gy + 0.5f) * cellSize

    fun classAtCell(gx: Int, gy: Int): Int {
        if (gx !in 0 until width || gy !in 0 until height) return CLASS_FOG
        return cells[gy * width + gx].toInt() and 0xFF
    }

    fun classAtWorld(wx: Float, wy: Float): Int {
        if (!containsWorld(wx, wy)) return CLASS_PLAINS
        return classAtCell(worldToCellX(wx), worldToCellY(wy))
    }

    fun costForClass(cls: Int): Float = when (cls) {
        CLASS_ROAD -> 0.25f
        CLASS_PLAINS -> 1.00f
        CLASS_HILLS -> 1.75f
        CLASS_CLIFF -> 12.0f
        CLASS_SHALLOW_WATER -> 18.0f
        CLASS_DEEP_WATER -> 85.0f
        else -> 250.0f
    }

    fun isRoadAt(wx: Float, wy: Float): Boolean = classAtWorld(wx, wy) == CLASS_ROAD
    fun isDeepWaterAt(wx: Float, wy: Float): Boolean = classAtWorld(wx, wy) == CLASS_DEEP_WATER

    /**
     * Finds the exact world compass heading (radians) from a water position `(wx, wy)` to the
     * nearest gentle walkable dry shore!
     *
     * Pass 1 strictly searches for `CLASS_PLAINS` (flat grass/sand riverbanks) so a swimming
     * character NEVER nose-rams elevated wooden bridges or vertical stone island walls (which are
     * painted beige as `CLASS_ROAD`, e.g. Wangshu Inn)! Pass 2 falls back to any dry cell if no
     * grass beach exists within [maxRadiusCells].
     */
    fun bearingToNearestDryLand(wx: Float, wy: Float, maxRadiusCells: Int = 24): Double? {
        if (!containsWorld(wx, wy)) return null
        val cx = worldToCellX(wx)
        val cy = worldToCellY(wy)
        // Pass 1: real gentle grass/beach shore (CLASS_PLAINS) — immune to elevated bridge & sheer stone wall traps!
        var bestDist = Double.POSITIVE_INFINITY
        var bestRad: Double? = null
        for (r in 1..maxRadiusCells) {
            for (dy in -r..r) {
                for (dx in -r..r) {
                    if (kotlin.math.abs(dx) != r && kotlin.math.abs(dy) != r) continue
                    val nx = cx + dx
                    val ny = cy + dy
                    if (classAtCell(nx, ny) == CLASS_PLAINS) {
                        val d = hypot(dx.toDouble(), dy.toDouble())
                        if (d < bestDist) {
                            bestDist = d
                            bestRad = atan2((cellToWorldY(ny) - wy).toDouble(), (cellToWorldX(nx) - wx).toDouble())
                        }
                    }
                }
            }
            if (bestRad != null) return bestRad
        }
        // Pass 2: fallback to any dry land cell if surrounded purely by stone/hills
        for (r in 1..maxRadiusCells) {
            for (dy in -r..r) {
                for (dx in -r..r) {
                    if (kotlin.math.abs(dx) != r && kotlin.math.abs(dy) != r) continue
                    val nx = cx + dx
                    val ny = cy + dy
                    val cls = classAtCell(nx, ny)
                    if (cls == CLASS_ROAD || cls == CLASS_PLAINS || cls == CLASS_HILLS) {
                        val d = hypot(dx.toDouble(), dy.toDouble())
                        if (d < bestDist) {
                            bestDist = d
                            bestRad = atan2((cellToWorldY(ny) - wy).toDouble(), (cellToWorldX(nx) - wx).toDouble())
                        }
                    }
                }
            }
            if (bestRad != null) return bestRad
        }
        return null
    }

    /**
     * Finds the exact world compass heading (radians) from an off-road position `(wx, wy)` back to
     * the nearest official `CLASS_ROAD` cell (used by escalating cove-escape when trapped off-road).
     */
    fun bearingToNearestRoad(wx: Float, wy: Float, maxRadiusCells: Int = 36): Double? {
        if (!containsWorld(wx, wy)) return null
        val cx = worldToCellX(wx)
        val cy = worldToCellY(wy)
        var bestDist = Double.POSITIVE_INFINITY
        var bestRad: Double? = null
        for (r in 1..maxRadiusCells) {
            for (dy in -r..r) {
                for (dx in -r..r) {
                    if (kotlin.math.abs(dx) != r && kotlin.math.abs(dy) != r) continue
                    val nx = cx + dx
                    val ny = cy + dy
                    if (classAtCell(nx, ny) == CLASS_ROAD) {
                        val d = hypot(dx.toDouble(), dy.toDouble())
                        if (d < bestDist) {
                            bestDist = d
                            bestRad = atan2((cellToWorldY(ny) - wy).toDouble(), (cellToWorldX(nx) - wx).toDouble())
                        }
                    }
                }
            }
            if (bestRad != null) return bestRad
        }
        return null
    }

    /**
     * Fast `< 0.05ms` directional terrain lookahead (16u, 32u, 48u along heading and ±35° flanks)
     * so Jev v7.0-RL can anticipate rivers, lakes, and cliffs 30+ units ahead and make a single
     * smooth micro-adjustment instead of last-second jerking!
     */
    data class DirectionalTerrainLookahead(
        val aheadWater: Float,
        val leftSafe: Float,
        val rightSafe: Float,
        val forwardSafe: Float = 0.75f
    )

    fun sampleDirectionalLookahead(wx: Float, wy: Float, headingRad: Double): DirectionalTerrainLookahead {
        if (!containsWorld(wx, wy)) return DirectionalTerrainLookahead(0f, 0.75f, 0.75f, 0.75f)
        val dists = floatArrayOf(16f, 32f, 48f)
        val cosC = kotlin.math.cos(headingRad)
        val sinC = kotlin.math.sin(headingRad)
        val cosL = kotlin.math.cos(headingRad - Math.toRadians(35.0))
        val sinL = kotlin.math.sin(headingRad - Math.toRadians(35.0))
        val cosR = kotlin.math.cos(headingRad + Math.toRadians(35.0))
        val sinR = kotlin.math.sin(headingRad + Math.toRadians(35.0))

        var waterSum = 0f
        var fwdSum = 0f
        var leftSum = 0f
        var rightSum = 0f
        for (d in dists) {
            val cAhead = classAtWorld((wx + cosC * d).toFloat(), (wy + sinC * d).toFloat())
            waterSum += when (cAhead) {
                CLASS_DEEP_WATER -> 1.0f
                CLASS_SHALLOW_WATER -> 0.65f
                else -> 0f
            }
            fwdSum += walkabilityScore(cAhead)
            leftSum += walkabilityScore(classAtWorld((wx + cosL * d).toFloat(), (wy + sinL * d).toFloat()))
            rightSum += walkabilityScore(classAtWorld((wx + cosR * d).toFloat(), (wy + sinR * d).toFloat()))
        }
        return DirectionalTerrainLookahead(
            aheadWater = (waterSum / dists.size).coerceIn(0f, 1f),
            leftSafe = (leftSum / dists.size).coerceIn(0f, 1f),
            rightSafe = (rightSum / dists.size).coerceIn(0f, 1f),
            forwardSafe = (fwdSum / dists.size).coerceIn(0f, 1f)
        )
    }

    private fun walkabilityScore(cls: Int): Float = when (cls) {
        CLASS_ROAD -> 1.0f
        CLASS_PLAINS -> 0.85f
        CLASS_HILLS -> 0.55f
        CLASS_CLIFF -> 0.08f
        else -> 0.0f
    }

    companion object {
        const val ASSET_PATH = "map/teyvat_nav_grid.bin"
        const val CLASS_ROAD = 0
        const val CLASS_PLAINS = 1
        const val CLASS_HILLS = 2
        const val CLASS_CLIFF = 3
        const val CLASS_SHALLOW_WATER = 4
        const val CLASS_DEEP_WATER = 5
        const val CLASS_FOG = 6

        fun fromBytes(bytes: ByteArray): TeyvatTerrainCostGrid? {
            if (bytes.size < 20) return null
            if (bytes[0] != 'T'.code.toByte() || bytes[1] != 'N'.code.toByte() ||
                bytes[2] != 'A'.code.toByte() || bytes[3] != 'V'.code.toByte()
            ) {
                return null
            }
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            bb.position(4)
            @Suppress("UNUSED_VARIABLE")
            val version = bb.short.toInt() and 0xFFFF
            val cellSize = bb.short.toInt() and 0xFFFF
            val minX = bb.int
            val minY = bb.int
            val width = bb.short.toInt() and 0xFFFF
            val height = bb.short.toInt() and 0xFFFF
            val expected = width * height
            if (expected <= 0 || bytes.size < 20 + expected) return null
            val data = ByteArray(expected)
            bb.get(data)
            return TeyvatTerrainCostGrid(cellSize, minX, minY, width, height, data)
        }
    }
}
