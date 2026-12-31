package com.teyvat.companion.core.shizuku

/**
 * Decomposed dynamic cost breakdown for selecting the next gathering target.
 * Lower [totalCost] wins. All terms are in comparable map-unit equivalents.
 */
internal data class RouteScoreBreakdown(
    val totalCost: Float,
    val travelCost: Float,
    val terrainCost: Float,
    val clusterBonus: Float,
    val obstaclePenalty: Float,
    val statsAdjustment: Float,
    val missPenalty: Float,
    val teleportAdjusted: Boolean
)

/** Buckets are as wide as the search radius. Always apply the exact distance test too. */
internal class GatherGrid<T>(private val width: Float, items: List<T>, position: (T) -> NavPoint) {
    private val cells = items.groupBy {
        val p = position(it)
        key(cell(p.x), cell(p.y))
    }
    private fun cell(x: Float) = kotlin.math.floor(x / width).toInt()
    private fun key(x: Int, y: Int) = (x.toLong() shl 32) or (y.toLong() and 0xffffffffL)

    inline fun nearby(p: NavPoint, visit: (T) -> Unit) {
        val x = cell(p.x)
        val y = cell(p.y)
        for (i in x-1..x+1) for (j in y-1..y+1) {
            val list = cells[key(i,j)] ?: continue
            for (item in list) visit(item)
        }
    }
}

/**
 * P1-B dynamic value/cost global route scorer for [GatherRoute].
 *
 * Combines:
 * 1. Direct travel distance with optional teleport-anchor shortcut cost;
 * 2. Terrain traversal cost from [TeyvatTerrainCostGrid] (deep water / cliff penalties vs road bonus);
 * 3. Spatial cluster density bonus (nearby siblings within 28u) + post-receipt same-material continuity;
 * 4. [LocalObstacleMemory] soft penalty;
 * 5. [GatherRegionStats] empirical historical yield bias;
 * 6. Local miss cluster deferral (+75u).
 */
internal class GatherRouteScorer(
    private val terrainGrid: TeyvatTerrainCostGrid? = null,
    private val teleportAnchors: List<NavPoint> = emptyList(),
    private val allowTeleport: Boolean = false
) {
    private val anchorGrid = if (allowTeleport && teleportAnchors.isNotEmpty())
        GatherGrid(TELEPORT_ANCHOR_MAX_WALK, teleportAnchors) { it } else null

    fun score(
        pos: NavPoint,
        candidate: GatherNode,
        pending: List<GatherNode>,
        obstacles: LocalObstacleMemory,
        stats: GatherRegionStats,
        deferredMaterials: Set<String>,
        lastReceiptMaterial: String?,
        lastReceiptPos: NavPoint?,
        nowMs: Long,
        grid: GatherGrid<GatherNode>? = null,
        deferArea: Boolean = false
    ): RouteScoreBreakdown {
        val directDist = pos.distanceTo(candidate.pos)
        var travelCost = directDist
        var teleportAdjusted = false

        if (anchorGrid != null && directDist > TELEPORT_CONSIDER_MIN_DIST) {
            var bestAnchorDist = Float.MAX_VALUE
            anchorGrid.nearby(candidate.pos) { anchor ->
                if (anchor.mapId != candidate.pos.mapId || anchor.layer != candidate.pos.layer) return@nearby
                val d = anchor.distanceTo(candidate.pos)
                if (d < bestAnchorDist) bestAnchorDist = d
            }
            if (bestAnchorDist <= TELEPORT_ANCHOR_MAX_WALK) {
                val tpCost = TELEPORT_EQUIVALENT_COST + bestAnchorDist * 1.15f
                if (tpCost < travelCost) {
                    travelCost = tpCost
                    teleportAdjusted = true
                }
            }
        }

        val terrainCost = if (!teleportAdjusted && terrainGrid != null && directDist <= 220f) {
            estimateTerrainPenalty(terrainGrid, pos, candidate.pos)
        } else 0f

        var clusterBonus = 0f
        if (candidate.material == lastReceiptMaterial &&
            (lastReceiptPos?.distanceTo(candidate.pos) ?: Float.MAX_VALUE) <= 16f
        ) {
            clusterBonus -= 12f
        }
        var siblingWeight = 0f
        fun add(other: GatherNode) {
            if (other.id != candidate.id && siblingWeight < MAX_CLUSTER_WEIGHT &&
                candidate.pos.distanceTo(other.pos) <= CLUSTER_RADIUS_UNITS) {
                siblingWeight = minOf(MAX_CLUSTER_WEIGHT,
                    siblingWeight + if (other.material == candidate.material) 1f else .6f)
            }
        }
        if (grid == null) pending.forEach(::add)
        else grid.nearby(candidate.pos) { add(it) }
        clusterBonus -= siblingWeight * CLUSTER_BONUS_PER_SIBLING

        val obstaclePenalty = obstacles.routePenalty(pos, candidate.pos, nowMs)
        val statsAdjustment = stats.costAdjustment(candidate.pos, candidate.material)
        val missPenalty = if (deferArea || candidate.material in deferredMaterials) 75f else 0f

        val total = travelCost + terrainCost + clusterBonus + obstaclePenalty + statsAdjustment + missPenalty
        return RouteScoreBreakdown(
            totalCost = total,
            travelCost = travelCost,
            terrainCost = terrainCost,
            clusterBonus = clusterBonus,
            obstaclePenalty = obstaclePenalty,
            statsAdjustment = statsAdjustment,
            missPenalty = missPenalty,
            teleportAdjusted = teleportAdjusted
        )
    }

    private fun estimateTerrainPenalty(grid: TeyvatTerrainCostGrid, from: NavPoint, to: NavPoint): Float {
        if (!grid.containsWorld(to.x, to.y)) return 0f
        var waterPen = 0f
        var cliffPen = 0f
        var roadBonus = 0f
        for (t in SAMPLE_FRACTIONS) {
            val wx = from.x + (to.x - from.x) * t
            val wy = from.y + (to.y - from.y) * t
            if (!grid.containsWorld(wx, wy)) continue
            when (grid.classAtWorld(wx, wy)) {
                TeyvatTerrainCostGrid.CLASS_DEEP_WATER -> waterPen += 22f
                TeyvatTerrainCostGrid.CLASS_SHALLOW_WATER -> waterPen += 5f
                TeyvatTerrainCostGrid.CLASS_CLIFF -> cliffPen += 14f
                TeyvatTerrainCostGrid.CLASS_ROAD -> roadBonus -= 2f
            }
        }
        return waterPen.coerceAtMost(48f) + cliffPen.coerceAtMost(32f) + roadBonus.coerceAtLeast(-6f)
    }

    companion object {
        private val SAMPLE_FRACTIONS = floatArrayOf(0.35f, 0.70f, 1.00f)
        const val CLUSTER_RADIUS_UNITS = 28f
        const val MAX_CLUSTER_WEIGHT = 4.0f
        const val CLUSTER_BONUS_PER_SIBLING = 5.5f
        const val TELEPORT_CONSIDER_MIN_DIST = TeyvatNavigationPlanner.DEFAULT_TELEPORT_THRESHOLD_UNITS
        const val TELEPORT_ANCHOR_MAX_WALK = 160f
        const val TELEPORT_EQUIVALENT_COST = TeyvatNavigationPlanner.DEFAULT_TELEPORT_EQUIV_COST_UNITS
    }
}
