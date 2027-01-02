package com.teyvat.companion.core.shizuku

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Single surface gatherable resource point loaded from `assets/map/gather_surface.csv` (18,435 nodes).
 */
data class HudResourceNode(
    val id: Int,
    val material: String,
    val x: Float,
    val y: Float
)

/**
 * Surface teleport anchor (Statue of the Seven / Waypoint / Domain) from `teyvat_world_meta.json`.
 */
data class HudAnchorNode(
    val id: Int,
    val kind: String,
    val name: String,
    val x: Float,
    val y: Float
)

/**
 * One stop inside an interactive HUD box-selected route plan (can be toggled on/off by tapping).
 */
data class HudPlannedStop(
    val node: HudResourceNode,
    val orderIndex: Int,
    val enabled: Boolean = true
)

/**
 * Auto-generated route plan produced by dragging a selection box on the HUD map.
 */
data class HudBoxRoutePlan(
    val minX: Float,
    val minY: Float,
    val maxX: Float,
    val maxY: Float,
    val materialFilter: String?,
    val stops: List<HudPlannedStop>,
    val polyline: List<Pair<Float, Float>>,
    val totalDistanceUnits: Float,
    val usesAStar: Boolean
) {
    val activeStops: List<HudPlannedStop> get() = stops.filter { it.enabled }
}

/**
 * Fast spatial-indexed resource catalog + Nearest-Neighbor / 2-opt / A* box-selection route planner
 * for the external Tactical HUD (100% JVM unit-testable, zero Android dependencies).
 */
class HudMapResourceCatalog(
    val nodes: List<HudResourceNode>,
    val anchors: List<HudAnchorNode> = emptyList()
) {
    private val cellIndex = HashMap<Long, MutableList<HudResourceNode>>(512)

    /** Top materials sorted by total count for quick HUD filter cycling. */
    val materialFilterOptions: List<String>

    init {
        val counts = HashMap<String, Int>(128)
        for (n in nodes) {
            val key = cellKey(n.x, n.y)
            cellIndex.getOrPut(key) { ArrayList(16) }.add(n)
            counts[n.material] = (counts[n.material] ?: 0) + 1
        }
        val popularFirst = listOf(
            "风车菊", "甜甜花", "薄荷", "绯樱绣球", "慕风蘑菇", "琉璃袋",
            "日落果", "蘑菇", "鸟蛋", "清心", "小灯草", "绝云椒椒", "霓裳花"
        ).filter { it in counts }
        val rest = counts.entries
            .sortedByDescending { it.value }
            .map { it.key }
            .filter { it !in popularFirst }
        materialFilterOptions = popularFirst + rest
    }

    /** O(1) spatial query of resource points visible inside the current HUD viewport. */
    fun queryViewport(
        minX: Float,
        minY: Float,
        maxX: Float,
        maxY: Float,
        materialFilter: String? = null,
        limit: Int = 280
    ): List<HudResourceNode> {
        val c0 = floor(minX / CELL_SIZE).toInt()
        val c1 = floor(maxX / CELL_SIZE).toInt()
        val r0 = floor(minY / CELL_SIZE).toInt()
        val r1 = floor(maxY / CELL_SIZE).toInt()
        val out = ArrayList<HudResourceNode>(min(limit, 128))
        for (r in r0..r1) {
            for (c in c0..c1) {
                val bucket = cellIndex[packKey(c, r)] ?: continue
                for (node in bucket) {
                    if (node.x < minX || node.x > maxX || node.y < minY || node.y > maxY) continue
                    if (materialFilter != null && node.material != materialFilter) continue
                    out.add(node)
                    if (out.size >= limit) return out
                }
            }
        }
        return out
    }

    fun queryAnchors(minX: Float, minY: Float, maxX: Float, maxY: Float): List<HudAnchorNode> =
        anchors.filter { it.x in minX..maxX && it.y in minY..maxY }

    /**
     * Automatically orders all matching resource points inside a dragged box using
     * Nearest-Neighbor + 2-opt tour refinement and synthesizes the full path (via A* when
     * `segmentPlanner` is provided, falling back to direct legs outside mainland grid).
     */
    fun planBoxRoute(
        rawX0: Float,
        rawY0: Float,
        rawX1: Float,
        rawY1: Float,
        startX: Float,
        startY: Float,
        materialFilter: String? = null,
        maxStops: Int = 28,
        segmentPlanner: ((Float, Float, Float, Float) -> List<Pair<Float, Float>>?)? = null
    ): HudBoxRoutePlan {
        val minX = min(rawX0, rawX1)
        val maxX = max(rawX0, rawX1)
        val minY = min(rawY0, rawY1)
        val maxY = max(rawY0, rawY1)
        val rawMatches = queryViewport(minX, minY, maxX, maxY, materialFilter, limit = 500)
        val selected = if (rawMatches.size > maxStops) {
            rawMatches.sortedBy { dist(startX, startY, it.x, it.y) }.take(maxStops)
        } else {
            rawMatches
        }
        val ordered = orderNearestNeighbor2Opt(selected, startX, startY)
        val stops = ordered.mapIndexed { idx, node -> HudPlannedStop(node, idx + 1, enabled = true) }
        return buildPlanWithPolyline(minX, minY, maxX, maxY, materialFilter, stops, startX, startY, segmentPlanner)
    }

    /** Micro-tweak: toggles a stop on/off (or reorders) and instantly recomputes the route polyline. */
    fun toggleStop(
        plan: HudBoxRoutePlan,
        nodeId: Int,
        startX: Float,
        startY: Float,
        segmentPlanner: ((Float, Float, Float, Float) -> List<Pair<Float, Float>>?)? = null
    ): HudBoxRoutePlan {
        var nextOrder = 1
        val updated = plan.stops.map { s ->
            val toggled = if (s.node.id == nodeId) !s.enabled else s.enabled
            s.copy(enabled = toggled, orderIndex = if (toggled) nextOrder++ else 0)
        }
        return buildPlanWithPolyline(
            plan.minX, plan.minY, plan.maxX, plan.maxY,
            plan.materialFilter, updated, startX, startY, segmentPlanner
        )
    }

    private fun buildPlanWithPolyline(
        minX: Float,
        minY: Float,
        maxX: Float,
        maxY: Float,
        materialFilter: String?,
        stops: List<HudPlannedStop>,
        startX: Float,
        startY: Float,
        segmentPlanner: ((Float, Float, Float, Float) -> List<Pair<Float, Float>>?)?
    ): HudBoxRoutePlan {
        val active = stops.filter { it.enabled }
        if (active.isEmpty()) {
            return HudBoxRoutePlan(minX, minY, maxX, maxY, materialFilter, stops, emptyList(), 0f, false)
        }
        val poly = ArrayList<Pair<Float, Float>>(active.size * 4)
        var curX = startX
        var curY = startY
        poly.add(curX to curY)
        var totalDist = 0f
        var anyAStar = false
        for (stop in active) {
            val leg = segmentPlanner?.invoke(curX, curY, stop.node.x, stop.node.y)
            if (leg != null && leg.size >= 2) {
                anyAStar = true
                for (i in 1 until leg.size) {
                    val prev = leg[i - 1]
                    val pt = leg[i]
                    totalDist += dist(prev.first, prev.second, pt.first, pt.second)
                    poly.add(pt)
                }
            } else {
                totalDist += dist(curX, curY, stop.node.x, stop.node.y)
                poly.add(stop.node.x to stop.node.y)
            }
            curX = stop.node.x
            curY = stop.node.y
        }
        return HudBoxRoutePlan(
            minX = minX,
            minY = minY,
            maxX = maxX,
            maxY = maxY,
            materialFilter = materialFilter,
            stops = stops,
            polyline = poly,
            totalDistanceUnits = totalDist,
            usesAStar = anyAStar
        )
    }

    private fun orderNearestNeighbor2Opt(
        input: List<HudResourceNode>,
        startX: Float,
        startY: Float
    ): List<HudResourceNode> {
        if (input.size <= 1) return input
        val remaining = input.toMutableList()
        val tour = ArrayList<HudResourceNode>(input.size)
        var cx = startX
        var cy = startY
        while (remaining.isNotEmpty()) {
            var bestIdx = 0
            var bestD = Float.MAX_VALUE
            for (i in remaining.indices) {
                val d = dist(cx, cy, remaining[i].x, remaining[i].y)
                if (d < bestD) {
                    bestD = d
                    bestIdx = i
                }
            }
            val next = remaining.removeAt(bestIdx)
            tour.add(next)
            cx = next.x
            cy = next.y
        }
        // 2-opt open-path refinement (keeps start pinned at player position)
        var improved = true
        var passes = 0
        while (improved && passes < 12 && tour.size >= 4) {
            improved = false
            passes++
            for (i in 0 until tour.size - 2) {
                val prevX = if (i == 0) startX else tour[i - 1].x
                val prevY = if (i == 0) startY else tour[i - 1].y
                for (k in i + 1 until tour.size) {
                    val curEdge = dist(prevX, prevY, tour[i].x, tour[i].y) +
                        if (k + 1 < tour.size) dist(tour[k].x, tour[k].y, tour[k + 1].x, tour[k + 1].y) else 0f
                    val newEdge = dist(prevX, prevY, tour[k].x, tour[k].y) +
                        if (k + 1 < tour.size) dist(tour[i].x, tour[i].y, tour[k + 1].x, tour[k + 1].y) else 0f
                    if (newEdge + 0.5f < curEdge) {
                        var l = i
                        var r = k
                        while (l < r) {
                            val tmp = tour[l]; tour[l] = tour[r]; tour[r] = tmp
                            l++; r--
                        }
                        improved = true
                    }
                }
            }
        }
        return tour
    }

    private fun cellKey(x: Float, y: Float): Long =
        packKey(floor(x / CELL_SIZE).toInt(), floor(y / CELL_SIZE).toInt())

    private fun packKey(cx: Int, cy: Int): Long =
        (cx.toLong() shl 32) or (cy.toLong() and 0xFFFF_FFFFL)

    private fun dist(x0: Float, y0: Float, x1: Float, y1: Float): Float =
        hypot((x1 - x0).toDouble(), (y1 - y0).toDouble()).toFloat()

    companion object {
        private const val CELL_SIZE = 512f
        private val json = Json { ignoreUnknownKeys = true }

        fun parse(csvText: String, worldMetaJson: String? = null): HudMapResourceCatalog {
            val nodes = ArrayList<HudResourceNode>(18500)
            csvText.lineSequence().forEach { line ->
                if (line.isBlank()) return@forEach
                val parts = line.split(',')
                if (parts.size < 4) return@forEach
                val id = parts[0].toIntOrNull() ?: return@forEach
                val x = parts[2].toFloatOrNull() ?: return@forEach
                val y = parts[3].toFloatOrNull() ?: return@forEach
                nodes.add(HudResourceNode(id, parts[1], x, y))
            }
            val anchors = if (!worldMetaJson.isNullOrBlank()) parseAnchors(worldMetaJson) else emptyList()
            return HudMapResourceCatalog(nodes, anchors)
        }

        private fun parseAnchors(metaJson: String): List<HudAnchorNode> = runCatching {
            val root = json.parseToJsonElement(metaJson).jsonObject
            val arr = root["navAnchors"]?.jsonArray ?: return emptyList()
            val out = ArrayList<HudAnchorNode>(arr.size)
            for (el in arr) {
                val obj = el.jsonObject
                val mapId = obj["mapId"]?.jsonPrimitive?.intOrNull ?: 2
                val layer = obj["layer"]?.jsonPrimitive?.intOrNull ?: 0
                if (mapId != 2 || layer != 0) continue
                val kind = obj["kind"]?.jsonPrimitive?.content ?: "waypoint"
                val region = obj["region"]?.jsonPrimitive?.content.orEmpty()
                val id = obj["id"]?.jsonPrimitive?.int ?: 0
                val x = obj["x"]?.jsonPrimitive?.float ?: continue
                val y = obj["y"]?.jsonPrimitive?.float ?: continue
                out.add(HudAnchorNode(id, kind, region.ifBlank { kind }, x, y))
            }
            out
        }.getOrDefault(emptyList())
    }
}
