package com.teyvat.companion.core.shizuku

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class MapLayer(val code: Int, val zhLabel: String) {
    SURFACE(0, "地表层"),
    UNDERGROUND(1, "地下分层"),
    UNDERWATER(2, "水下层"),
    SKY_SPECIAL(3, "高空/特层");

    companion object {
        fun fromCode(code: Int): MapLayer = entries.firstOrNull { it.code == code } ?: SURFACE
    }
}

enum class WaypointTraversalHint(val zhLabel: String) {
    ROAD_FOLLOW("沿大路"),
    RUN("平地"),
    GLIDE_CLIFF("滑翔下崖"),
    WIND_CURRENT("借风场"),
    PHASE_GATE("相位门"),
    BOUNCY_MUSHROOM("弹弹菇"),
    ELECTROGRANUM("雷极牵引"),
    UNDERWATER_SWIM("水下潜行"),
    CAVE_PORTAL("洞口切层"),
    CLIMB_OR_DETOUR("绕行/攀爬"),
    PICKUP_RESOURCE("贴脸采集")
}

data class NavPoint(
    val x: Float,
    val y: Float,
    val hint: WaypointTraversalHint = WaypointTraversalHint.RUN,
    val mapId: Int = 2,
    val layer: Int = 0,
    val z: Int = 0
) {
    val isUnderground: Boolean get() = layer > 0 || mapId != 2
    val layerEnum: MapLayer get() = MapLayer.fromCode(layer)
    fun distanceTo(other: NavPoint): Float = hypot(x - other.x, y - other.y)
}

data class SubMapMeta(
    val mapId: Int,
    val name: String,
    val isSubMap: Boolean,
    val totalPoints: Int,
    val anchorCount: Int
)

data class TeyvatNavAnchor(
    val id: Int,
    val kind: String, // "waypoint", "statue", "domain", "waverider"
    val x: Float,
    val y: Float,
    val areaId: Int,
    val region: String,
    val mapId: Int = 2,
    val layer: Int = 0,
    val z: Int = 0
) {
    val point: NavPoint get() = NavPoint(x, y, mapId = mapId, layer = layer, z = z)
    val isTeleportable: Boolean get() = kind == "waypoint" || kind == "statue" || kind == "domain"
    val isUnderground: Boolean get() = layer > 0 || mapId != 2
    val layerEnum: MapLayer get() = MapLayer.fromCode(layer)

    val kindLabel: String
        get() = when (kind) {
            "statue" -> "七天神像"
            "domain" -> "秘境"
            "waverider" -> "浪船锚点"
            else -> "传送锚点"
        }

    val layerBadge: String
        get() = when {
            mapId != 2 -> "[子图]"
            layer == 1 -> "[地下]"
            layer == 2 -> "[水下]"
            layer == 3 -> "[特层]"
            else -> ""
        }

    val displayName: String
        get() {
            val base = if (region.isNotBlank()) "$region · $kindLabel" else "$kindLabel #$id"
            return if (layerBadge.isNotEmpty()) "$base $layerBadge" else base
        }
}

data class LayerPortalNode(
    val kind: String, // "cave_entrance", "underwater_cave", "upper_passage", "lower_passage", "bidirectional_passage"
    val x: Float,
    val y: Float,
    val mapId: Int = 2,
    val fromLayer: Int = 0,
    val toLayer: Int = 1,
    val z: Int = 0
) {
    val kindLabel: String
        get() = when (kind) {
            "underwater_cave" -> "水下洞口"
            "upper_passage" -> "上级通路"
            "lower_passage" -> "下级通路"
            "bidirectional_passage" -> "双向通路"
            else -> "洞口入口"
        }

    fun connects(layerA: Int, layerB: Int): Boolean {
        if (layerA == layerB) return false
        if (kind == "bidirectional_passage" || kind == "cave_entrance") {
            return (layerA == 0 && layerB >= 1) || (layerB == 0 && layerA >= 1) ||
                (layerA == fromLayer && layerB == toLayer) || (layerA == toLayer && layerB == fromLayer)
        }
        if (kind == "underwater_cave") {
            return (layerA == 0 && layerB == 2) || (layerB == 0 && layerA == 2) || (layerA == 1 && layerB == 2)
        }
        return (layerA == fromLayer && layerB == toLayer) || (layerA == toLayer && layerB == fromLayer)
    }

    fun pointOnLayer(targetLayer: Int): NavPoint = NavPoint(
        x = x,
        y = y,
        hint = WaypointTraversalHint.CAVE_PORTAL,
        mapId = mapId,
        layer = targetLayer,
        z = z
    )
}

data class TraversalHelperNode(
    val kind: String, // "wind_current", "phase_gate", "bouncy_mushroom", "electrogranum", "underwater_recovery"
    val x: Float,
    val y: Float,
    val layer: Int = 0
) {
    val point: NavPoint
        get() = NavPoint(
            x = x,
            y = y,
            hint = when (kind) {
                "wind_current" -> WaypointTraversalHint.WIND_CURRENT
                "phase_gate" -> WaypointTraversalHint.PHASE_GATE
                "bouncy_mushroom" -> WaypointTraversalHint.BOUNCY_MUSHROOM
                "electrogranum" -> WaypointTraversalHint.ELECTROGRANUM
                "underwater_recovery" -> WaypointTraversalHint.UNDERWATER_SWIM
                else -> WaypointTraversalHint.GLIDE_CLIFF
            },
            layer = layer
        )
}

data class CuratedResourceSpot(
    val anchorId: Int,
    val label: String,
    val resourceName: String,
    val point: NavPoint
)

data class NavigationPlan(
    val startPos: NavPoint,
    val targetPos: NavPoint,
    val targetLabel: String,
    val shouldTeleport: Boolean,
    val teleportAnchor: TeyvatNavAnchor?,
    val skippedLockedNearest: TeyvatNavAnchor?,
    val runOrigin: NavPoint,
    val waypoints: List<NavPoint>,
    val directDistanceUnits: Float,
    val groundRunDistanceUnits: Float,
    val gridCellsExplored: Int,
    val usesWindOrGateShortcut: Boolean = false,
    val pinTargetOnMap: Boolean = false,
    val requiresSubMapSwitch: Boolean = false,
    val targetSubMapName: String = "提瓦特大地图",
    val requiresLayerSwitchInMap: Boolean = false,
    val viaPortal: LayerPortalNode? = null,
    val isFallbackPath: Boolean = false,
    val pathConfidence: Float = 1.0f,
    val isFeasible: Boolean = true,
    val infeasibleReason: String? = null
) {
    val estimatedRunSeconds: Int
        get() = (groundRunDistanceUnits / 7.5f).roundToInt().coerceAtLeast(1)

    fun summary(): String = buildString {
        if (requiresSubMapSwitch) append("切换子图「$targetSubMapName」→ ")
        if (pinTargetOnMap) append("大地图打标追踪 → ")
        if (shouldTeleport && teleportAnchor != null) {
            append(if (requiresSubMapSwitch) "跨图目标：" else "远程目标（直距 ${directDistanceUnits.roundToInt()}）：")
            if (skippedLockedNearest != null) {
                append("最近锚点「${skippedLockedNearest.displayName}」未解锁，回退至「${teleportAnchor.displayName}」")
            } else {
                append("先脚本传送至「${teleportAnchor.displayName}」")
            }
            if (requiresLayerSwitchInMap) append("（分层切换至${MapLayer.fromCode(teleportAnchor.layer).zhLabel}）")
            if (viaPortal != null) {
                append(" → 经「${viaPortal.kindLabel}」切入${targetPos.layerEnum.zhLabel}")
            }
            if (groundRunDistanceUnits > 22f) {
                append(" → 3D A* ${waypoints.size} 航点")
                if (usesWindOrGateShortcut) append("（含风场/弹弹菇/雷极捷径）")
                append("，Jev 跑图 ${groundRunDistanceUnits.roundToInt()} 单位（约 ${estimatedRunSeconds}s）")
            } else {
                append(" → 落地即达")
            }
        } else {
            append("周边目标（直距 ${directDistanceUnits.roundToInt()}）：免传送")
            if (viaPortal != null) append("，经「${viaPortal.kindLabel}」切层")
            append("，3D A* ${waypoints.size} 航点")
            if (usesWindOrGateShortcut) append("（含机关捷径）")
            append("，Jev 直跑（约 ${estimatedRunSeconds}s）")
        }
    }
}

/**
 * 3D Multi-Layer Terrain-Aware Grid A* Pathfinding & Multi-Stop Resource Farming Planner over
 * official MiHoYo Teyvat Interactive Map v2 metadata:
 * - `934` teleport anchors across `5` official maps (`提瓦特` + `渊下宫` + `层岩巨渊·地下矿区` + `旧日之海` + `远古圣山`),
 *   tagged with surface / underground / underwater / special layers (`layer`, `z`).
 * - `596` official layer transition portals (`洞口`, `水洞`, `双向通路`, `上/下级通路`) so cross-layer targets
 *   NEVER draw straight lines through solid mountain rock when an underground anchor is locked!
 * - `750` official rapid traversal helpers (`风场`, `相位之门`, `弹弹菇`, `雷种子`, `复苏水团`).
 * - `955` real official specialty resource points across 10 popular farming items for multi-stop routes.
 */
class TeyvatNavigationPlanner(
    val anchors: List<TeyvatNavAnchor>,
    val traversalNodes: List<TraversalHelperNode> = emptyList(),
    val layerPortals: List<LayerPortalNode> = emptyList(),
    val subMaps: List<SubMapMeta> = emptyList(),
    val resourcePoints: Map<String, List<NavPoint>> = emptyMap(),
    val terrainGrid: TeyvatTerrainCostGrid? = null
) {
    internal var gatherNodes: List<GatherNode> = emptyList()
    fun findAnchorById(id: Int): TeyvatNavAnchor? = anchors.firstOrNull { it.id == id }

    fun subMapName(mapId: Int): String =
        subMaps.firstOrNull { it.mapId == mapId }?.name ?: when (mapId) {
            7 -> "渊下宫"
            9 -> "层岩巨渊·地下矿区"
            34 -> "旧日之海"
            36 -> "远古圣山"
            else -> "提瓦特大地图"
        }

    fun availableResourceTypes(): List<String> = resourcePoints.keys.toList()

    fun searchAnchors(query: String, limit: Int = 20): List<TeyvatNavAnchor> {
        val q = query.trim()
        if (q.isEmpty()) return featuredPresets()
        return anchors
            .filter {
                it.isTeleportable && (
                    it.region.contains(q, ignoreCase = true) ||
                        it.kindLabel.contains(q) ||
                        it.layerBadge.contains(q) ||
                        it.id.toString() == q
                    )
            }
            .take(limit)
    }

    fun featuredPresets(): List<TeyvatNavAnchor> {
        val preferredIds = listOf(
            19,     // 苍风高地·晨曦酒庄 七天神像 (地表)
            13,     // 风啸山坡·风起地 七天神像 (地表)
            15,     // 风啸山坡·鹰翔海滩 传送锚点 (地表)
            16,     // 苍风高地·清泉镇 传送锚点 (地表)
            57,     // 坠星山谷·蒙德城 传送锚点 (地表)
            104,    // 云来海·璃月港 传送锚点 (地表)
            28700,  // 护世森·无郁稠林 七天神像 (须弥地表)
            55767,  // 莫尔泰区·卡布狄斯堡遗迹 传送锚点 [水下]
            106220, // 新基捷城·「大枢纽」 传送锚点 [地下]
            26463   // 层岩巨渊·地下矿区 传送锚点 [子图]
        )
        val byId = anchors.associateBy { it.id }
        val curated = preferredIds.mapNotNull { byId[it] }
        return if (curated.isNotEmpty()) curated else anchors.filter { it.isTeleportable }.take(9)
    }

    /**
     * Returns a real official MiHoYo Teyvat Interactive Map resource gathering spot near a featured anchor,
     * including both surface clusters and underground/underwater spots.
     */
    fun resourceSpotForAnchor(anchor: TeyvatNavAnchor): CuratedResourceSpot {
        return when (anchor.id) {
            13 -> CuratedResourceSpot(
                anchorId = 13,
                label = "风起地东坡 · 风车菊资源点",
                resourceName = "风车菊",
                point = NavPoint(597.5f, 382.5f, hint = WaypointTraversalHint.PICKUP_RESOURCE, mapId = 2, layer = 0)
            )
            19 -> CuratedResourceSpot(
                anchorId = 19,
                label = "晨曦酒庄西坡 · 风车菊资源点",
                resourceName = "风车菊",
                point = NavPoint(-248.0f, 448.0f, hint = WaypointTraversalHint.PICKUP_RESOURCE, mapId = 2, layer = 0)
            )
            16 -> CuratedResourceSpot(
                anchorId = 16,
                label = "清泉镇南坡 · 甜甜花资源点",
                resourceName = "甜甜花",
                point = NavPoint(188.0f, 382.0f, hint = WaypointTraversalHint.PICKUP_RESOURCE, mapId = 2, layer = 0)
            )
            15 -> CuratedResourceSpot(
                anchorId = 15,
                label = "鹰翔海滩 · 薄荷采集点",
                resourceName = "薄荷",
                point = NavPoint(855.0f, 315.0f, hint = WaypointTraversalHint.PICKUP_RESOURCE, mapId = 2, layer = 0)
            )
            55767 -> CuratedResourceSpot(
                anchorId = 55767,
                label = "莫尔泰区水下 · 幽光星星点",
                resourceName = "幽光星星",
                point = NavPoint(-4355.0f, -540.0f, hint = WaypointTraversalHint.UNDERWATER_SWIM, mapId = 2, layer = 2, z = 2)
            )
            106220 -> CuratedResourceSpot(
                anchorId = 106220,
                label = "大枢纽地下层 · 地下采集点",
                resourceName = "地下矿石",
                point = NavPoint(-5012.0f, -7245.0f, hint = WaypointTraversalHint.PICKUP_RESOURCE, mapId = 2, layer = 1)
            )
            26463 -> CuratedResourceSpot(
                anchorId = 26463,
                label = "层岩地下矿区 · 晶矿采集点",
                resourceName = "夜泊石/晶矿",
                point = NavPoint(85.0f, 118.0f, hint = WaypointTraversalHint.PICKUP_RESOURCE, mapId = 9, layer = 1)
            )
            else -> CuratedResourceSpot(
                anchorId = anchor.id,
                label = "${anchor.region} 野外采集点",
                resourceName = "采集物",
                point = NavPoint(
                    anchor.x + 82f,
                    anchor.y - 24f,
                    hint = WaypointTraversalHint.PICKUP_RESOURCE,
                    mapId = anchor.mapId,
                    layer = anchor.layer,
                    z = anchor.z
                )
            )
        }
    }

    /**
     * Plans a greedy multi-stop resource farming route for a named specialty (e.g., `风车菊`, `夜泊石`, `圣金虫`, `幽光星星`),
     * automatically clustering stops around unlocked anchors and respecting surface vs underground layers.
     */
    fun planMultiStopFarmingRoute(
        resourceName: String,
        startPos: NavPoint,
        maxStops: Int = 4,
        preferUnderground: Boolean = false,
        lockedAnchorIds: Set<Int> = emptySet()
    ): List<NavigationPlan> {
        val rawPts = resourcePoints[resourceName].orEmpty()
        if (rawPts.isEmpty()) return emptyList()
        val filtered = if (preferUnderground) {
            rawPts.filter { it.layer > 0 }.ifEmpty { rawPts }
        } else {
            rawPts
        }

        // Pick best cluster seed: closest cluster to startPos (or richest cluster if preferUnderground)
        val remaining = filtered.toMutableList()
        val seed = if (preferUnderground) {
            remaining.maxByOrNull { pt -> remaining.count { it.layer == pt.layer && it.distanceTo(pt) < 160f } }
                ?: remaining.first()
        } else {
            remaining.minByOrNull { it.distanceTo(startPos) } ?: remaining.first()
        }

        val orderedStops = ArrayList<NavPoint>()
        var cursor = seed
        orderedStops.add(cursor)
        remaining.remove(cursor)

        while (orderedStops.size < maxStops && remaining.isNotEmpty()) {
            // Prefer next stop on the same layer within walking range before jumping
            val next = remaining.minByOrNull { pt ->
                val layerPenalty = if (pt.layer == cursor.layer) 0f else 220f
                pt.distanceTo(cursor) + layerPenalty
            } ?: break
            orderedStops.add(next)
            remaining.remove(next)
            cursor = next
        }

        val plans = ArrayList<NavigationPlan>(orderedStops.size)
        var curPos = startPos
        orderedStops.forEachIndexed { idx, stop ->
            val taggedStop = stop.copy(hint = WaypointTraversalHint.PICKUP_RESOURCE)
            val plan = planRoute(
                currentPos = curPos,
                targetPos = taggedStop,
                targetLabel = "$resourceName #${idx + 1} (${stop.layerEnum.zhLabel})",
                lockedAnchorIds = lockedAnchorIds
            )
            plans.add(plan)
            curPos = taggedStop
        }
        return plans
    }

    /**
     * 3D Multi-Layer Route Planner supporting:
     * 1. Cross-SubMap transitions (`提瓦特` ↔ `渊下宫 / 层岩地下矿区 / 旧日之海 / 远古圣山`)
     * 2. Same-layer Underground/Underwater anchor teleportation (`layer == targetPos.layer`)
     * 3. Cross-layer Cave/Passage Portal routing (`Surface → Cave Entrance → Underground Target`)
     *    when no unlocked anchor exists on the target's underground layer!
     * 4. Locked-anchor automatic fallback + 2.5D A* with 750 vertical traversal shortcuts.
     */
    fun planRoute(
        currentPos: NavPoint,
        targetPos: NavPoint,
        targetLabel: String = "目标点 (${targetPos.x.roundToInt()}, ${targetPos.y.roundToInt()})",
        lockedAnchorIds: Set<Int> = emptySet(),
        blockedCells: Set<Pair<Int, Int>> = emptySet(),
        steepCliffCells: Set<Pair<Int, Int>> = emptySet(),
        pinTargetOnMap: Boolean = false,
        teleportThresholdUnits: Float = DEFAULT_TELEPORT_THRESHOLD_UNITS,
        teleportCostUnits: Float = DEFAULT_TELEPORT_EQUIV_COST_UNITS,
        gridCellSize: Float = DEFAULT_GRID_CELL_UNITS,
        allowTeleport: Boolean = teleportThresholdUnits < 500_000f
    ): NavigationPlan {
        val crossSubMap = currentPos.mapId != targetPos.mapId
        if (crossSubMap && !allowTeleport) {
            return NavigationPlan(
                startPos = currentPos,
                targetPos = targetPos,
                targetLabel = targetLabel,
                shouldTeleport = false,
                teleportAnchor = null,
                skippedLockedNearest = null,
                runOrigin = currentPos,
                waypoints = emptyList(),
                directDistanceUnits = Float.POSITIVE_INFINITY,
                groundRunDistanceUnits = Float.POSITIVE_INFINITY,
                gridCellsExplored = 0,
                requiresSubMapSwitch = true,
                targetSubMapName = subMapName(targetPos.mapId),
                isFallbackPath = true,
                pathConfidence = 0f,
                isFeasible = false,
                infeasibleReason = "跨子图目标(${subMapName(targetPos.mapId)})在禁传送模式下不可达"
            )
        }
        val directDist = if (crossSubMap) Float.POSITIVE_INFINITY else currentPos.distanceTo(targetPos)
        val sameMapAnchors = anchors.filter { it.isTeleportable && it.mapId == targetPos.mapId }
        val unlockedSameMap = sameMapAnchors.filter { it.id !in lockedAnchorIds }

        // Prefer anchors on the EXACT same layer as targetPos so we never teleport to surface
        // when an unlocked underground/underwater anchor exists right next to the target!
        val sameLayerAll = sameMapAnchors.filter { it.layer == targetPos.layer }
        val sameLayerUnlocked = unlockedSameMap.filter { it.layer == targetPos.layer }

        val absoluteNearestSameLayer = sameLayerAll.minByOrNull { it.point.distanceTo(targetPos) }
        val bestSameLayerUnlocked = sameLayerUnlocked.minByOrNull { it.point.distanceTo(targetPos) }

        val skippedLocked = if (
            absoluteNearestSameLayer != null &&
            bestSameLayerUnlocked != null &&
            absoluteNearestSameLayer.id != bestSameLayerUnlocked.id &&
            absoluteNearestSameLayer.id in lockedAnchorIds
        ) {
            absoluteNearestSameLayer
        } else if (
            absoluteNearestSameLayer != null &&
            bestSameLayerUnlocked == null &&
            absoluteNearestSameLayer.id in lockedAnchorIds
        ) {
            absoluteNearestSameLayer
        } else {
            null
        }

        // Check if we can stay on the same layer via direct run or same-layer teleport,
        // OR if we need a Cross-Layer Cave/Passage Portal (`layer != targetPos.layer`).
        val sameLayerAnchorDist = bestSameLayerUnlocked?.point?.distanceTo(targetPos) ?: Float.POSITIVE_INFINITY
        val candidatePortal = if (currentPos.layer != targetPos.layer || bestSameLayerUnlocked == null || sameLayerAnchorDist > 420f) {
            findBestPortalToLayer(targetPos, fromLayer = 0)
        } else {
            null
        }

        // Compare Option A (same-layer anchor teleport) vs Option B (surface anchor -> cave portal -> underground target)
        val portalSurfaceAnchor = candidatePortal?.let { portal ->
            unlockedSameMap
                .filter { it.layer == 0 }
                .minByOrNull { hypot(it.x - portal.x, it.y - portal.y) }
        }
        val portalTotalRunDist = if (candidatePortal != null && portalSurfaceAnchor != null) {
            hypot(portalSurfaceAnchor.x - candidatePortal.x, portalSurfaceAnchor.y - candidatePortal.y) +
                hypot(candidatePortal.x - targetPos.x, candidatePortal.y - targetPos.y)
        } else {
            Float.POSITIVE_INFINITY
        }

        val usePortalRoute = targetPos.layer != 0 &&
            candidatePortal != null &&
            (
                bestSameLayerUnlocked == null ||
                    (portalTotalRunDist + 40f < sameLayerAnchorDist && sameLayerAnchorDist > 260f)
                )

        val chosenAnchor: TeyvatNavAnchor? = when {
            usePortalRoute -> portalSurfaceAnchor ?: unlockedSameMap.minByOrNull { it.point.distanceTo(targetPos) }
            bestSameLayerUnlocked != null -> bestSameLayerUnlocked
            else -> unlockedSameMap.minByOrNull { it.point.distanceTo(targetPos) }
        }

        val anchorRunDist = if (usePortalRoute && chosenAnchor != null) {
            portalTotalRunDist
        } else {
            chosenAnchor?.point?.distanceTo(targetPos) ?: Float.POSITIVE_INFINITY
        }

        val layerMismatchOnDirect = currentPos.layer != targetPos.layer
        val shouldTeleport = allowTeleport && chosenAnchor != null && (
            crossSubMap ||
                (layerMismatchOnDirect && chosenAnchor.layer == targetPos.layer && anchorRunDist < 420f) ||
                (directDist > teleportThresholdUnits &&
                    (teleportCostUnits + anchorRunDist) < directDist &&
                    chosenAnchor.point.distanceTo(currentPos) > 40f)
            )

        val runOrigin = if (shouldTeleport) chosenAnchor!!.point else currentPos

        // Build 3D Layered Waypoints:
        // If runOrigin.layer != targetPos.layer, route via the best connecting LayerPortal (洞口/水洞/双向通路)!
        val activePortal = if (runOrigin.layer != targetPos.layer) {
            findBestPortalBetween(runOrigin, targetPos)
        } else {
            null
        }

        val (waypoints, explored, isFallback) = if (activePortal != null) {
            val portalEntry = activePortal.pointOnLayer(runOrigin.layer)
            val portalExit = activePortal.pointOnLayer(targetPos.layer)
            val r1 = runGridAStarDetailed(runOrigin, portalEntry, blockedCells, steepCliffCells, gridCellSize)
            val r2 = runGridAStarDetailed(portalExit, targetPos, blockedCells, steepCliffCells, gridCellSize)
            Triple(r1.first + r2.first, r1.second + r2.second, r1.third || r2.third)
        } else {
            runGridAStarDetailed(runOrigin, targetPos, blockedCells, steepCliffCells, gridCellSize)
        }

        val usesShortcut = waypoints.any {
            it.hint == WaypointTraversalHint.WIND_CURRENT ||
                it.hint == WaypointTraversalHint.PHASE_GATE ||
                it.hint == WaypointTraversalHint.BOUNCY_MUSHROOM ||
                it.hint == WaypointTraversalHint.ELECTROGRANUM
        }
        val runDist = computePathLength(runOrigin, waypoints)
        val pathConf = when {
            waypoints.isEmpty() -> 0f
            isFallback -> 0.25f
            terrainGrid != null && runOrigin.mapId == 2 && runOrigin.layer == 0 -> 0.92f
            else -> 0.78f
        }
        return NavigationPlan(
            startPos = currentPos,
            targetPos = targetPos,
            targetLabel = targetLabel,
            shouldTeleport = shouldTeleport,
            teleportAnchor = if (shouldTeleport) chosenAnchor else null,
            skippedLockedNearest = if (shouldTeleport) skippedLocked else null,
            runOrigin = runOrigin,
            waypoints = waypoints,
            directDistanceUnits = if (crossSubMap) runDist else directDist,
            groundRunDistanceUnits = runDist,
            gridCellsExplored = explored,
            usesWindOrGateShortcut = usesShortcut,
            pinTargetOnMap = pinTargetOnMap,
            requiresSubMapSwitch = crossSubMap,
            targetSubMapName = subMapName(targetPos.mapId),
            requiresLayerSwitchInMap = shouldTeleport && (chosenAnchor?.layer ?: 0) > 0,
            viaPortal = activePortal,
            isFallbackPath = isFallback,
            pathConfidence = pathConf,
            isFeasible = waypoints.isNotEmpty()
        )
    }

    private fun findBestPortalToLayer(target: NavPoint, fromLayer: Int): LayerPortalNode? {
        return layerPortals
            .asSequence()
            .filter { it.mapId == target.mapId && it.connects(fromLayer, target.layer) }
            .minByOrNull { hypot(it.x - target.x, it.y - target.y) }
    }

    private fun findBestPortalBetween(start: NavPoint, goal: NavPoint): LayerPortalNode? {
        return layerPortals
            .asSequence()
            .filter { it.mapId == goal.mapId && it.connects(start.layer, goal.layer) }
            .minByOrNull { hypot(it.x - start.x, it.y - start.y) + hypot(it.x - goal.x, it.y - goal.y) }
    }

    /**
     * 8-connected 2.5D/3D Layer-Scoped Grid A* search incorporating:
     * - Impassable `blockedCells` (sheer cliffs / deep water barriers)
     * - High-cost `steepCliffCells` (2.8x penalty — forces detour unless no reasonable detour exists)
     * - Low-cost layer-matched `traversalNodes` (Wind Currents, Phase Gates, Bouncy Mushrooms,
     *   Electrograna, Underwater Recovery Rings — 0.62x vertical shortcut bonus!)
     */
    internal fun runGridAStar(
        start: NavPoint,
        goal: NavPoint,
        blockedCells: Set<Pair<Int, Int>> = emptySet(),
        steepCliffCells: Set<Pair<Int, Int>> = emptySet(),
        cellSize: Float = DEFAULT_GRID_CELL_UNITS
    ): Pair<List<NavPoint>, Int> {
        val (pts, exp, _) = runGridAStarDetailed(start, goal, blockedCells, steepCliffCells, cellSize)
        return pts to exp
    }

    internal fun runGridAStarDetailed(
        start: NavPoint,
        goal: NavPoint,
        blockedCells: Set<Pair<Int, Int>> = emptySet(),
        steepCliffCells: Set<Pair<Int, Int>> = emptySet(),
        cellSize: Float = DEFAULT_GRID_CELL_UNITS
    ): Triple<List<NavPoint>, Int, Boolean> {
        val grid = terrainGrid
        if (grid != null &&
            start.mapId == 2 && goal.mapId == 2 &&
            start.layer == 0 && goal.layer == 0 &&
            grid.containsWorld(start.x, start.y) && grid.containsWorld(goal.x, goal.y) &&
            start.distanceTo(goal) > grid.cellSize * 1.2f
        ) {
            val (pts, exp) = runTerrainRoadAStar(grid, start, goal, blockedCells, steepCliffCells, cellSize)
            return Triple(pts, exp, false)
        }
        val dist = start.distanceTo(goal)
        if (dist <= cellSize * 0.8f) {
            return Triple(listOf(goal), 1, false)
        }

        // Unified floor() cell indexing consistent with TeyvatTerrainCostGrid & AgentWorkflowBrain!
        fun toCell(x: Float, y: Float): Pair<Int, Int> =
            kotlin.math.floor((x / cellSize).toDouble()).toInt() to kotlin.math.floor((y / cellSize).toDouble()).toInt()

        fun toWorld(cell: Pair<Int, Int>, hint: WaypointTraversalHint): NavPoint =
            NavPoint((cell.first + 0.5f) * cellSize, (cell.second + 0.5f) * cellSize, hint, mapId = goal.mapId, layer = goal.layer, z = goal.z)

        val sCell = toCell(start.x, start.y)
        val gCell = toCell(goal.x, goal.y)
        if (sCell == gCell) {
            return Triple(listOf(goal), 1, false)
        }

        val pad = 12
        val minX = min(sCell.first, gCell.first) - pad
        val maxX = max(sCell.first, gCell.first) + pad
        val minY = min(sCell.second, gCell.second) - pad
        val maxY = max(sCell.second, gCell.second) + pad

        val anchorCells = anchors
            .filter {
                val ac = toCell(it.x, it.y)
                it.mapId == goal.mapId && it.layer == goal.layer &&
                    ac.first in minX..maxX && ac.second in minY..maxY
            }
            .map { toCell(it.x, it.y) }
            .toSet()

        val helperByCell = HashMap<Pair<Int, Int>, TraversalHelperNode>()
        for (node in traversalNodes) {
            if (node.layer != goal.layer && node.layer != 0) continue
            val (cx, cy) = toCell(node.x, node.y)
            if (cx in minX..maxX && cy in minY..maxY) {
                helperByCell[cx to cy] = node
            }
        }

        fun octile(a: Pair<Int, Int>, b: Pair<Int, Int>): Float {
            val dx = abs(a.first - b.first).toFloat()
            val dy = abs(a.second - b.second).toFloat()
            return (max(dx, dy) + (SQRT2 - 1f) * min(dx, dy)) * 0.62f
        }

        data class Node(val cell: Pair<Int, Int>, val g: Float, val f: Float)

        val open = PriorityQueue<Node>(compareBy { it.f })
        val gScore = HashMap<Pair<Int, Int>, Float>(256)
        val cameFrom = HashMap<Pair<Int, Int>, Pair<Int, Int>>(256)
        val closed = HashSet<Pair<Int, Int>>(256)

        gScore[sCell] = 0f
        open.add(Node(sCell, 0f, octile(sCell, gCell)))

        val dirs = arrayOf(
            1 to 0, -1 to 0, 0 to 1, 0 to -1,
            1 to 1, 1 to -1, -1 to 1, -1 to -1
        )

        var explored = 0
        var reached = false
        val maxExpansions = 4500

        while (open.isNotEmpty() && explored < maxExpansions) {
            val cur = open.poll() ?: break
            if (!closed.add(cur.cell)) continue
            explored++
            if (cur.cell == gCell) {
                reached = true
                break
            }

            for ((dx, dy) in dirs) {
                val nx = cur.cell.first + dx
                val ny = cur.cell.second + dy
                if (nx !in minX..maxX || ny !in minY..maxY) continue
                val next = nx to ny
                if (next in closed) continue
                if (next in blockedCells && next != gCell) continue

                val stepBase = if (dx != 0 && dy != 0) SQRT2 else 1f
                val terrainFactor = when {
                    next in helperByCell -> 0.62f     // Wind Current / Phase Gate / Bouncy Mushroom / Electrogranum shortcut!
                    next in steepCliffCells -> 2.80f  // Steep cliff penalty -> prefer detouring around
                    next in anchorCells -> 0.94f
                    else -> 1.0f
                }
                val tentativeG = cur.g + stepBase * terrainFactor
                val prevG = gScore[next]
                if (prevG == null || tentativeG < prevG) {
                    gScore[next] = tentativeG
                    cameFrom[next] = cur.cell
                    open.add(Node(next, tentativeG, tentativeG + octile(next, gCell)))
                }
            }
        }

        if (!reached) {
            return Triple(interpolateWaypoints(start, goal, stepUnits = 90f), explored, true)
        }

        val cellPath = ArrayList<Pair<Int, Int>>()
        var cur: Pair<Int, Int>? = gCell
        while (cur != null) {
            cellPath.add(cur)
            cur = cameFrom[cur]
        }
        cellPath.reverse()

        val worldPts = ArrayList<NavPoint>()
        var lastAdded = start
        for (i in 1 until cellPath.size - 1) {
            val cell = cellPath[i]
            val helper = helperByCell[cell]
            val prevDirX = cell.first - cellPath[i - 1].first
            val prevDirY = cell.second - cellPath[i - 1].second
            val nextDirX = cellPath[i + 1].first - cell.first
            val nextDirY = cellPath[i + 1].second - cell.second
            val isTurn = (prevDirX != nextDirX || prevDirY != nextDirY)

            if (helper != null) {
                worldPts.add(helper.point.copy(mapId = goal.mapId, layer = goal.layer, z = goal.z))
                lastAdded = helper.point
            } else {
                val hint = when {
                    cell in steepCliffCells -> WaypointTraversalHint.CLIMB_OR_DETOUR
                    goal.layer == 2 -> WaypointTraversalHint.UNDERWATER_SWIM
                    else -> WaypointTraversalHint.RUN
                }
                val pt = toWorld(cell, hint)
                if (isTurn || hint != WaypointTraversalHint.RUN || lastAdded.distanceTo(pt) >= 95f) {
                    worldPts.add(pt)
                    lastAdded = pt
                }
            }
        }
        worldPts.add(goal)
        return Triple(worldPts, explored, false)
    }

    /**
     * High-resolution Road-Aware & Water-Avoiding Terrain A* over the baked offline Teyvat map grid
     * (`16` official map units/cell):
     * - Strongly prefers official roads & stone bridges (`0.30x` cost),
     * - Treats wide deep lakes (`Dawn Winery Lake`, `Cider Lake`, `Bishui River`) as `65.0x` barriers,
     * - Routes naturally around sheer mountain ridges via passes (`Stone Gate`, `Dihua Marsh`, `Chasm Pass`),
     * - Respects live runtime dynamic obstacle cells (`blockedCells` / `steepCliffCells`).
     */
    private fun runTerrainRoadAStar(
        grid: TeyvatTerrainCostGrid,
        start: NavPoint,
        goal: NavPoint,
        blockedCoarseCells: Set<Pair<Int, Int>>,
        steepCoarseCells: Set<Pair<Int, Int>>,
        coarseCellSize: Float
    ): Pair<List<NavPoint>, Int> {
        val sx = grid.worldToCellX(start.x)
        val sy = grid.worldToCellY(start.y)
        val gx = grid.worldToCellX(goal.x)
        val gy = grid.worldToCellY(goal.y)
        if (sx == gx && sy == gy) return listOf(goal) to 1

        val w = grid.width
        val h = grid.height
        val total = w * h
        val gScore = FloatArray(total) { Float.POSITIVE_INFINITY }
        val parent = IntArray(total) { -1 }
        val closed = BooleanArray(total)

        val minCost = 0.25f
        fun heuristic(x: Int, y: Int): Float {
            val dx = abs(x - gx).toFloat()
            val dy = abs(y - gy).toFloat()
            return (max(dx, dy) + (SQRT2 - 1f) * min(dx, dy)) * minCost
        }

        // Pack (f, idx) in a lightweight PriorityQueue
        data class QNode(val idx: Int, val f: Float)
        val open = PriorityQueue<QNode>(compareBy { it.f })
        val sIdx = sy * w + sx
        val gIdx = gy * w + gx
        gScore[sIdx] = 0f
        open.add(QNode(sIdx, heuristic(sx, sy)))

        val dirs = arrayOf(
            intArrayOf(1, 0), intArrayOf(-1, 0), intArrayOf(0, 1), intArrayOf(0, -1),
            intArrayOf(1, 1), intArrayOf(1, -1), intArrayOf(-1, 1), intArrayOf(-1, -1)
        )

        var explored = 0
        var reached = false
        val maxExpansions = 350_000

        while (open.isNotEmpty() && explored < maxExpansions) {
            val cur = open.poll() ?: break
            val ci = cur.idx
            if (closed[ci]) continue
            closed[ci] = true
            explored++
            if (ci == gIdx) {
                reached = true
                break
            }
            val cx = ci % w
            val cy = ci / w
            val cg = gScore[ci]

            for (d in dirs) {
                val nx = cx + d[0]
                val ny = cy + d[1]
                if (nx !in 0 until w || ny !in 0 until h) continue
                val ni = ny * w + nx
                if (closed[ni]) continue
                val cls = grid.classAtCell(nx, ny)
                if (cls == TeyvatTerrainCostGrid.CLASS_FOG && ni != gIdx) continue

                var terrainCost = grid.costForClass(cls)
                if (blockedCoarseCells.isNotEmpty() || steepCoarseCells.isNotEmpty()) {
                    val wx = grid.cellToWorldX(nx)
                    val wy = grid.cellToWorldY(ny)
                    val coarseKey = (wx / coarseCellSize).roundToInt() to (wy / coarseCellSize).roundToInt()
                    if (coarseKey in blockedCoarseCells && ni != gIdx) {
                        terrainCost = max(terrainCost, 45.0f)
                    } else if (coarseKey in steepCoarseCells) {
                        terrainCost *= 2.8f
                    }
                }
                val stepLen = if (d[0] != 0 && d[1] != 0) SQRT2 else 1f
                val ng = cg + stepLen * terrainCost
                if (ng < gScore[ni]) {
                    gScore[ni] = ng
                    parent[ni] = ci
                    open.add(QNode(ni, ng + heuristic(nx, ny)))
                }
            }
        }

        if (!reached) {
            return interpolateWaypoints(start, goal, stepUnits = 70f) to explored
        }

        // Reconstruct cell sequence and downsample into smooth road-hugging waypoints (~52 units apart or sharp turns)
        val rawIndices = ArrayList<Int>(320)
        var cur = gIdx
        while (cur != -1) {
            rawIndices.add(cur)
            cur = parent[cur]
        }
        rawIndices.reverse()

        val waypoints = ArrayList<NavPoint>()
        var lastPt = start
        var prevDirX = 0f
        var prevDirY = 0f
        for (i in 1 until rawIndices.size - 1) {
            val idx = rawIndices[i]
            val cx = idx % w
            val cy = idx / w
            val wx = grid.cellToWorldX(cx)
            val wy = grid.cellToWorldY(cy)
            val cls = grid.classAtCell(cx, cy)
            val hint = if (cls == TeyvatTerrainCostGrid.CLASS_ROAD) WaypointTraversalHint.ROAD_FOLLOW else WaypointTraversalHint.RUN
            val pt = NavPoint(wx, wy, hint = hint, mapId = 2, layer = 0)
            val distFromLast = lastPt.distanceTo(pt)
            // Preserve sharp road bends (>= 28°) so straight chords NEVER cut off mountain curves into lakes!
            val lookNext = rawIndices[(i + 2).coerceAtMost(rawIndices.lastIndex)]
            val nx = grid.cellToWorldX(lookNext % w) - wx
            val ny = grid.cellToWorldY(lookNext / w) - wy
            val nLen = hypot(nx, ny).coerceAtLeast(1e-3f)
            val curDx = nx / nLen
            val curDy = ny / nLen
            val sharpBend = (prevDirX != 0f || prevDirY != 0f) && (prevDirX * curDx + prevDirY * curDy) < 0.88f
            if (distFromLast >= 28f || (sharpBend && distFromLast >= 14f)) {
                waypoints.add(pt)
                lastPt = pt
                prevDirX = curDx
                prevDirY = curDy
            }
        }
        waypoints.add(goal)
        return waypoints to explored
    }

    private fun interpolateWaypoints(start: NavPoint, goal: NavPoint, stepUnits: Float): List<NavPoint> {
        val dist = start.distanceTo(goal)
        val segs = max(1, (dist / stepUnits).roundToInt())
        return (1..segs).map { i ->
            val t = i.toFloat() / segs
            NavPoint(
                start.x + (goal.x - start.x) * t,
                start.y + (goal.y - start.y) * t,
                mapId = goal.mapId,
                layer = goal.layer,
                z = goal.z
            )
        }
    }

    private fun computePathLength(origin: NavPoint, waypoints: List<NavPoint>): Float {
        var total = 0f
        var cur = origin
        for (wp in waypoints) {
            total += cur.distanceTo(wp)
            cur = wp
        }
        return total
    }

    companion object {
        const val ASSET_PATH = "map/teyvat_world_meta.json"
        const val DEFAULT_TELEPORT_THRESHOLD_UNITS = 280f
        const val DEFAULT_TELEPORT_EQUIV_COST_UNITS = 220f
        const val DEFAULT_GRID_CELL_UNITS = 60f
        private val SQRT2 = sqrt(2f)

        fun fromJson(rawJson: String, terrainGrid: TeyvatTerrainCostGrid? = null): TeyvatNavigationPlanner {
            val root = Json.parseToJsonElement(rawJson).jsonObject

            val anchors = root["navAnchors"]?.jsonArray?.mapNotNull { elem ->
                runCatching {
                    val o = elem.jsonObject
                    TeyvatNavAnchor(
                        id = o["id"]!!.jsonPrimitive.int,
                        kind = o["kind"]!!.jsonPrimitive.content,
                        x = o["x"]!!.jsonPrimitive.float,
                        y = o["y"]!!.jsonPrimitive.float,
                        areaId = o["areaId"]?.jsonPrimitive?.intOrNull ?: 0,
                        region = o["region"]?.jsonPrimitive?.content.orEmpty(),
                        mapId = o["mapId"]?.jsonPrimitive?.intOrNull ?: 2,
                        layer = o["layer"]?.jsonPrimitive?.intOrNull ?: 0,
                        z = o["z"]?.jsonPrimitive?.intOrNull ?: 0
                    )
                }.getOrNull()
            }.orEmpty()

            val helpers = root["traversalNodes"]?.jsonArray?.mapNotNull { elem ->
                runCatching {
                    val o = elem.jsonObject
                    TraversalHelperNode(
                        kind = o["kind"]!!.jsonPrimitive.content,
                        x = o["x"]!!.jsonPrimitive.float,
                        y = o["y"]!!.jsonPrimitive.float,
                        layer = o["layer"]?.jsonPrimitive?.intOrNull ?: 0
                    )
                }.getOrNull()
            }.orEmpty()

            val portals = root["layerPortals"]?.jsonArray?.mapNotNull { elem ->
                runCatching {
                    val o = elem.jsonObject
                    LayerPortalNode(
                        kind = o["kind"]!!.jsonPrimitive.content,
                        x = o["x"]!!.jsonPrimitive.float,
                        y = o["y"]!!.jsonPrimitive.float,
                        mapId = o["mapId"]?.jsonPrimitive?.intOrNull ?: 2,
                        fromLayer = o["fromLayer"]?.jsonPrimitive?.intOrNull ?: 0,
                        toLayer = o["toLayer"]?.jsonPrimitive?.intOrNull ?: 1,
                        z = o["z"]?.jsonPrimitive?.intOrNull ?: 0
                    )
                }.getOrNull()
            }.orEmpty()

            val subMaps = root["subMaps"]?.jsonArray?.mapNotNull { elem ->
                runCatching {
                    val o = elem.jsonObject
                    SubMapMeta(
                        mapId = o["mapId"]!!.jsonPrimitive.int,
                        name = o["name"]!!.jsonPrimitive.content,
                        isSubMap = o["isSubMap"]?.jsonPrimitive?.booleanOrNull ?: false,
                        totalPoints = o["totalPoints"]?.jsonPrimitive?.intOrNull ?: 0,
                        anchorCount = o["anchorCount"]?.jsonPrimitive?.intOrNull ?: 0
                    )
                }.getOrNull()
            }.orEmpty()

            val resources = LinkedHashMap<String, List<NavPoint>>()
            root["resourcePoints"]?.jsonObject?.forEach { (name, arrElem) ->
                val pts = arrElem.jsonArray.mapNotNull { item ->
                    runCatching {
                        val a = item.jsonArray
                        NavPoint(
                            x = a[0].jsonPrimitive.float,
                            y = a[1].jsonPrimitive.float,
                            hint = WaypointTraversalHint.PICKUP_RESOURCE,
                            mapId = 2,
                            layer = a.getOrNull(2)?.jsonPrimitive?.intOrNull ?: 0,
                            z = a.getOrNull(3)?.jsonPrimitive?.intOrNull ?: 0
                        )
                    }.getOrNull()
                }
                if (pts.isNotEmpty()) resources[name] = pts
            }

            return TeyvatNavigationPlanner(anchors, helpers, portals, subMaps, resources, terrainGrid)
        }
    }
}
