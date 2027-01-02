package com.teyvat.companion.core.shizuku

import java.io.File

internal data class GatherNode(val id: Int, val material: String, val pos: NavPoint) {
    companion object {
        fun parse(csv: String): List<GatherNode> = csv.lineSequence().filter { it.isNotBlank() }.map {
            val (id, name, x, y) = it.split(',')
            GatherNode(id.toInt(), name, NavPoint(x.toFloat(), y.toFloat(), hint = WaypointTraversalHint.PICKUP_RESOURCE))
        }.toList()
    }
}

internal enum class GatherResult(val retryMs: Long) {
    RECEIPT(48 * 3600000L), UNVERIFIED(600000L), EMPTY(1800000L), BLOCKED(300000L)
}

/** Backing down a wall is safer than trying to jump off an unseen ledge. */
internal class GatherClimbRecovery {
    enum class Action { PASS, DESCEND, WAIT, SKIP, STOP }
    private var anchor: NavPoint? = null
    private var still = 0
    private var xyStill = 0
    private var pulses = 0
    private var pilotStalled = false
    fun requestRetreat() { pilotStalled = true }
    private var settleFrames = 0
    private var grounded = 0
    var stopped = false
        private set

    fun step(pos: NavPoint, distance: Float, climbing: Boolean, otherPosture: Boolean,
             motion: Float, stamina: Float): Action {
        if (stopped) return Action.STOP
        if (otherPosture || !climbing) {
            anchor = null
            still = 0
            xyStill = 0
            if (otherPosture || (pulses == 0 && !pilotStalled)) {
                grounded = 0
                return Action.PASS
            }
            return if (++grounded >= 2) Action.SKIP else Action.WAIT
        }
        grounded = 0
        if (pulses == 0 && !pilotStalled) {
            // Early safe descent: if climbing stamina drops into [0.16, 0.28], descend onto safe
            // ground BEFORE OverlandPilot hits its hard low-stamina cutoff and aborts the whole run.
            if (stamina in .16f.. .28f) {
                pulses++
                return Action.DESCEND
            }
            if ((anchor?.distanceTo(pos) ?: 0f) > 6f) {
                anchor = pos
                still = 0
                xyStill = 0
                return Action.PASS
            }
            if (anchor == null) anchor = pos
            // Even when sideways climbing shifts the background (motion >= 0.12), staying within
            // 6u XY for 18+ climbing ticks means we are trapped on a cliff face -> descend safely!
            if (++xyStill >= 18) {
                pulses++
                return Action.DESCEND
            }
            // The minimap alone cannot distinguish a stuck character from vertical progress.
            if (motion >= .12f) {
                still = 0
                return Action.PASS
            }
            // Changing the destination can leave the climber on the exact same structure.
            val required = if (distance <= 12f) 4 else 8
            if (++still < required) return Action.PASS
        }
        // On farmer-pad the climbing HUD can outlive the last step down by several frames.
        if (pulses >= 8 && settleFrames++ < 3) return Action.WAIT
        if (stamina < .16f || pulses >= 8) {
            stopped = true
            return Action.STOP
        }
        pulses++
        return Action.DESCEND
    }
}

/** During harvesting a lone red patch or isolated level text is not a reason to start a rotation. */
internal class GatherThreat {
    private var hp = 0f
    private var grace = 0

    // Sunset clouds and the edge of a cliff can cross the crimson threshold for one row.
    // Require a narrow peak in redness relative to BOTH sides of the proposed HP strip.
    fun barConfirmed(b: android.graphics.Bitmap, s: ScreenStateSnapshot): Boolean {
        val cx = (((s.targetBarX ?: return false)+1)*b.width/2).toInt()
        val cy = ((s.targetBarY ?: return false)*b.height).toInt()
        val dy = maxOf(3,b.height/110)
        val dx = maxOf(1,(s.targetBarSpan*b.width/8).toInt())
        if (cy !in dy until b.height-dy || cx !in 2*dx until b.width-2*dx) return false
        fun red(x: Int,y: Int): Int {
            val c = b.getPixel(x,y)
            return (c shr 16 and 255) - (c shr 8 and 255)
        }
        return (-2..2).count {
            val x = cx+it*dx
            val peak = maxOf(red(x,cy),red(x,cy-1),red(x,cy+1))
            peak >= 99 && peak-red(x,cy-dy) >= 23 && peak-red(x,cy+dy) >= 15
        } >= 3
    }

    fun filter(s: ScreenStateSnapshot, hasBar: Boolean, awaitingOrigin: Boolean = false): ScreenStateSnapshot {
        if (!s.isGamepadReady) {
            hp = 0f
            grace = 0
            return s
        }
        val hit = hp > .05f && s.activeHpRatio > 0f && hp - s.activeHpRatio > .045f
        hp = s.activeHpRatio
        // A static red mural can also satisfy temporal bar consistency. Before the
        // requested teleport only damage or emergency cues should preempt the map.
        val direct = s.bossBarVisible || s.breakFreePrompt || (hasBar && !awaitingOrigin) ||
            (hit && (s.combatEngaged || s.enemyIndicatorVisible)) ||
            (s.activeHpRatio < .30f && s.combatEngaged)
        if (direct) grace = 4 else if (grace > 0) grace--
        if (direct || grace > 0) return s
        return s.copy(combatEngaged = false, targetBarX = null, targetBarY = null, targetBarSpan = 0f,
            enemyLevelX = null, enemyIndicatorVisible = false,
            combatScore = 0f, threatChevron = false, enemyDirectionHint = 0f)
    }
}

/** Only out-of-combat traversal can arm this. A hidden party HUD never authorizes a teleport. */
internal class GatherHealth {
    enum class Step { WALK, WAIT, RESTORE, STOP }
    private var consecutive = 0
    private var restored = false
    private var uncertain = 0

    fun observe(hp: Float, reliable: Boolean, allowTeleport: Boolean): Step {
        if (!hp.isFinite() || hp !in 0f..1f || !reliable) {
            consecutive = 0
            if (hp in .30f..1f) { uncertain = 0; return Step.WALK }
            return if (++uncertain >= 5) Step.STOP else Step.WAIT
        }
        uncertain = 0
        if (hp >= .30f) {
            consecutive = 0
            return Step.WALK
        }
        if (++consecutive < 2) return Step.WAIT
        if (!allowTeleport || restored || hp <= 0f) return Step.STOP
        restored = true
        consecutive = 0
        return Step.RESTORE
    }
}

/** Each node has its own identity. Nearby plants can share both a minimap pixel and a label. */
internal class GatherRoute(
    nodes: List<GatherNode>, request: String, private val ledger: File,
    private val maxStops: Int, now: Long = System.currentTimeMillis(),
    val obstacles: LocalObstacleMemory = LocalObstacleMemory(),
    val stats: GatherRegionStats = GatherRegionStats(),
    val scorer: GatherRouteScorer = GatherRouteScorer(),
    private val isolatedOnly: Boolean = false
) {
    private val names = request.split(',', '，').map { it.trim() }.filter { it.isNotBlank() }.toSet()
    val requestedNames: Set<String> get() = names
    private val allSurfaceNodes = nodes.filter { it.pos.mapId == 2 && it.pos.layer == 0 }
    private val catalog by lazy { GatherGrid(6f, allSurfaceNodes) { it.pos } }
    private val pending = allSurfaceNodes.filter {
        (names.isEmpty() || "*" in names || it.material in names) &&
            (!isolatedOnly || sameMaterialNeighborsCount(it) == 1)
    }.toMutableList()
    val total = pending.size

    /** Counts catalog nodes of the same material within [radiusUnits] (including [node] itself). */
    fun sameMaterialNeighborsCount(node: GatherNode, radiusUnits: Float = 6.0f): Int {
        fun matches(it: GatherNode) = it.material == node.material && it.pos.distanceTo(node.pos) <= radiusUnits
        if (radiusUnits > 6f) return allSurfaceNodes.count(::matches)
        var count = 0
        catalog.nearby(node.pos) { if (matches(it)) count++ }
        return count
    }
    val tracker = VisualTargetTracker()
    private val localMisses = mutableMapOf<String, ArrayDeque<NavPoint>>()

    // A cluster of empty points may be on another level, exhausted or offset on the base map.
    // Defer that material locally without removing any of the remaining plants from the route.
    private fun rememberMiss(node: GatherNode) {
        val list = localMisses.getOrPut(node.material) { ArrayDeque() }
        list.addLast(node.pos)
        if (list.size > 6) list.removeFirst()
    }
    var visited = 0
        private set
    var receipts = 0
        private set
    var current: GatherNode? = null
        private set
    var searchTicks = 0
    var routeTicks = 0
    var presses = 0
    var pendingAt = -1L
    var beforeCount = 0
    var lastSeen = 0
    var closeFrames = 0
    var glintSteps = 0
    var backstepsUsed = 0
    var pitchedDown = false
    var flankGoal: NavPoint? = null
    var flankAttempts = 0
    var lastScoreBreakdown: RouteScoreBreakdown? = null
        private set
    private var lastMiss: NavPoint? = null
    private var deferredArea: NavPoint? = null
    private var lastReceiptMaterial: String? = null
    private var lastReceiptPos: NavPoint? = null
    var climb = GatherClimbRecovery()
        private set
    private var lastRetreat: NavPoint? = null
    var repeatedObstacle = false
        private set

    fun rememberRetreat(pos: NavPoint, nowMs: Long = System.currentTimeMillis()) {
        repeatedObstacle = (lastRetreat?.distanceTo(pos) ?: Float.MAX_VALUE) <= 12f
        lastRetreat = pos
        current?.let {
            obstacles.recordObstacle(
                pos = pos,
                target = it.pos,
                obstacleType = "CLIMB_EAVE_STALL",
                wasClimbing = true,
                hasEave = true,
                nowMs = nowMs
            )
        }
    }
    private var approachBest = Float.MAX_VALUE
    private var stalled = 0
    private var detourFrames = 0

    // A cheap straight-line candidate can require a very long walk around water.
    // Drop only an unattempted sample from this run. No visit, ledger or failure memory.
    fun deferSamplingDetour(direct: Float, walk: Float, ncc: Float): Boolean {
        if (!isolatedOnly || current == null || routeTicks != 1 || pendingAt >= 0 || presses != 0 ||
            ncc !in .75f..1f || !direct.isFinite() || !walk.isFinite() || direct <= 0f ||
            walk <= 240f || walk < 4f * direct) return false
        current = null
        flankGoal = null
        return true
    }

    // An isolated sampling run must reassess the original target after reaching
    // a flank. Leftover detour frames used to immediately arm the opposite flank.
    fun settleSamplingFlank(pos: NavPoint, ncc: Float): Boolean {
        val flank = flankGoal ?: return false
        val target = current ?: return false
        if (!isolatedOnly || ncc !in .75f..1f ||
            (pos.distanceTo(flank) > 6f && pos.distanceTo(target.pos) > 5.5f)) return false
        flankGoal = null
        detourFrames = 0
        stalled = 0
        approachBest = Float.MAX_VALUE
        return true
    }

    fun needDetour(distance: Float): Boolean {
        if (distance < 8f) {
            stalled = 0
            detourFrames = 0
            approachBest = Float.MAX_VALUE
            return false
        }
        if (detourFrames > 0) {
            detourFrames--
            return true
        }
        if (distance < approachBest-2f) {
            approachBest = distance
            stalled = 0
        } else if (++stalled >= 4) {
            stalled = 0
            approachBest = Float.MAX_VALUE
            detourFrames = 8
            return true
        }
        return false
    }

    /**
     * Clears a completed flanking waypoint AND resets stale detour/stall counters so the agent
     * walks straight into the target instead of immediately re-arming the opposite ±95° flank!
     */
    fun clearReachedFlank() {
        flankGoal = null
        detourFrames = 0
        stalled = 0
        approachBest = Float.MAX_VALUE
    }

    // One map pixel spans four world units. Probe tightly around the true center first (2.0u -> 3.8u)
    // before expanding to 6.8u only on late ticks, preventing wide 4..7u orbiting!
    fun searchGoal(distance: Float): NavPoint {
        val center = checkNotNull(current).pos
        if (distance <= 5.5f) closeFrames++
        if (closeFrames < 2 || distance > 12f) return center
        val step = (searchTicks - 1).coerceAtLeast(0) / 2
        val angle = step * Math.PI / 3
        val radius = when {
            step < 4 -> 2.0f
            step < 8 -> 3.8f
            else -> 6.8f
        }
        return center.copy(x = center.x + radius*kotlin.math.cos(angle).toFloat(),
            y = center.y + radius*kotlin.math.sin(angle).toFloat())
    }

    init {
        require(total > 0) { "找不到匹配的地表采集点，检查材料名及点位文件" }
        require(names.all { name -> name == "*" || pending.any { it.material == name } }) { "含未知采集材料" }
        val skip = mutableMapOf<Int, Long>()
        val empty = mutableSetOf<Int>()
        if (ledger.isFile) ledger.forEachLine { line ->
            val v = line.split(',')
            if (v.size == 3) {
                val id = v[0].toIntOrNull() ?: return@forEachLine
                val t = v[1].toLongOrNull() ?: return@forEachLine
                val result = GatherResult.entries.find { it.name == v[2] } ?: return@forEachLine
                if (t <= now) {
                    skip[id] = t + result.retryMs
                    if (result == GatherResult.EMPTY) empty.add(id) else empty.remove(id)
                }
            }
        }
        pending.removeAll {
            val excluded = (skip[it.id] ?: 0L) > now
            if (excluded && it.id in empty) rememberMiss(it)
            excluded
        }
    }

    fun next(pos: NavPoint, nowMs: Long = System.currentTimeMillis()): GatherNode? {
        current?.let { return it }
        if (maxStops > 0 && visited >= maxStops) return null
        val penalty = localMisses.filterValues { misses -> misses.count { pos.distanceTo(it) <= 100f } >= 2 }.keys
        val area = deferredArea
        val grid = GatherGrid(GatherRouteScorer.CLUSTER_RADIUS_UNITS, pending) { it.pos }
        var bestIdx = -1
        var bestScore: RouteScoreBreakdown? = null
        for (i in pending.indices) {
            val candidate = pending[i]
            val score = scorer.score(
                pos = pos,
                candidate = candidate,
                pending = pending,
                obstacles = obstacles,
                stats = stats,
                deferredMaterials = penalty,
                lastReceiptMaterial = lastReceiptMaterial,
                lastReceiptPos = lastReceiptPos,
                nowMs = nowMs,
                grid = grid,
                deferArea = area != null && candidate.pos.distanceTo(area) < 18f
            )
            if (bestScore == null || score.totalCost < bestScore.totalCost) {
                bestScore = score
                bestIdx = i
            }
        }
        if (bestIdx < 0) return null
        val index = bestIdx
        lastScoreBreakdown = bestScore
        searchTicks = 0
        routeTicks = 0
        presses = 0
        pendingAt = -1L
        beforeCount = 0
        closeFrames = 0
        glintSteps = 0
        backstepsUsed = 0
        pitchedDown = false
        flankAttempts = 0
        climb = GatherClimbRecovery()
        approachBest = Float.MAX_VALUE
        stalled = 0
        detourFrames = 0
        lastSeen = 0
        val chosen = pending.removeAt(index)
        current = chosen
        tracker.reset(chosen)
        flankGoal = obstacles.alternateApproachPoint(pos, chosen.pos, flankAttempts, nowMs)
        return chosen
    }

    // Opportunistic pickups are limited to requested, unvisited plants inside the GPS error
    // circle. Never turn fuzzy OCR or an interaction outside the catalogue into an X press.
    fun nearbyPickup(label: String, pos: NavPoint): GatherNode? {
        val text = GatherEvidence.normalize(label)
        if (text.length < 2 || GatherEvidence.isForbiddenPrompt(text) || current == null ||
            pendingAt >= 0 || current?.material == text) return null
        return pending.asSequence().filter { it.material == text && it.pos.distanceTo(pos) <= 9f }
            .minByOrNull { it.pos.distanceTo(pos) }
    }

    fun redirectPickup(node: GatherNode) {
        val planned = checkNotNull(current)
        check(pendingAt < 0 && pending.remove(node))
        pending.add(planned)
        current = node
        tracker.reset(node)
        flankGoal = null
    }

    fun finish(result: GatherResult, now: Long = System.currentTimeMillis()) {
        val node = checkNotNull(current)
        tracker.recordInteractionResult(result)
        ledger.parentFile?.mkdirs()
        ledger.appendText("${node.id},$now,$result\n")
        stats.record(node.pos, node.material, result, now)
        if (result == GatherResult.BLOCKED || result == GatherResult.EMPTY) {
            // Different materials can share a minimap pixel but sit on different levels.
            if ((lastMiss?.distanceTo(node.pos) ?: Float.MAX_VALUE) <= 10f) deferredArea = node.pos
            lastMiss = node.pos
        } else {
            lastMiss = null
            deferredArea = null
        }
        if (result == GatherResult.RECEIPT) {
            receipts++
            localMisses.remove(node.material)
            lastReceiptMaterial = node.material
            lastReceiptPos = node.pos
        } else if (result == GatherResult.EMPTY) rememberMiss(node)
        visited++
        current = null
        flankGoal = null
    }

    /** A map coordinate supplies no evidence of height or which side of a cliff was searched. */
    fun searchOutcome(): GatherResult {
        val node = checkNotNull(current)
        if (closeFrames < 2 || VisualTargetTracker.isWallCapableMaterial(node.material) ||
            node.material == "鸟蛋") return GatherResult.BLOCKED
        return GatherResult.EMPTY
    }

    fun summary() = "本轮巡查 ${visited} 点，获得提示 ${receipts} 次，待巡 ${pending.size} 点"
}

/** X is allowed only on a read-back of the selected row. Never treat a vanished prompt as loot. */
internal object GatherEvidence {
    // After switching back from the overlay, a single bright gameplay frame
    // can look like the title. Re-read without clicking through a real login.
    fun retryEntryFrame(state: GenshinScreenState, attempt: Int) =
        attempt in 1..3 && (state == GenshinScreenState.UNKNOWN || state == GenshinScreenState.TITLE_OR_DOOR)

    fun canWaitAtEntry(state: GenshinScreenState) =
        state == GenshinScreenState.LOADING_SCREEN || state == GenshinScreenState.RECONNECTING_SERVER

    fun normalize(value: String) = value.filterNot { it.isWhitespace() }
    private val FORBIDDEN_PROMPTS = listOf(
        "烹饪", "对话", "调查", "宝箱", "传送", "复苏", "商店", "合成", "锻造", "祈愿", "消耗", "挑战", "进入"
    )

    // Verified single-stroke OCR confusable pairs seen on farmer-pad ML Kit (e.g. 慕风蘑菇 -> 慕凤蘑菇).
    // Only permitted on >= 4-char material names with exact same length and at most 1 differing glyph.
    private val CONFUSABLE_PAIRS = setOf(
        '风' to '凤', '凤' to '风',
        '蘑' to '磨', '磨' to '蘑',
        '菇' to '姑', '姑' to '菇',
        '莲' to '连', '连' to '莲',
        '果' to '菓', '菓' to '果',
        '甜' to '恬', '恬' to '甜'
    )

    private fun materialMatches(observed: String, material: String): Boolean {
        if (observed == material) return true
        if (material.length < 4 || observed.length != material.length) return false
        var diffs = 0
        for (i in material.indices) {
            val a = observed[i]
            val b = material[i]
            if (a != b) {
                if ((a to b) !in CONFUSABLE_PAIRS) return false
                if (++diffs > 1) return false
            }
        }
        return diffs == 1
    }

    fun isForbiddenPrompt(row: String): Boolean {
        val clean = normalize(row).removePrefix("X").removePrefix("×").removePrefix(">").removePrefix("＞")
        return FORBIDDEN_PROMPTS.any { clean.contains(it) }
    }

    fun pickedCount(lines: List<String>, material: String): Int {
        // On the narrow obtained-items strip ML Kit often drops the small × glyph.
        // Keep exact item boundaries and a mandatory quantity, even when the glyph is absent.
        val tailRx = Regex("^(?:获得[：:]?)?(.+?)[×xX✕*、,，]?([1-9]\\d{0,2})$")
        return lines.sumOf { line ->
            val m = tailRx.matchEntire(normalize(line)) ?: return@sumOf 0
            val name = m.groupValues[1]
            if (!materialMatches(name, material)) 0 else m.groupValues[2].toIntOrNull() ?: 0
        }
    }

    fun selected(row: String, material: String): Boolean {
        if (isForbiddenPrompt(row)) return false
        val clean = normalize(row).removePrefix("X").removePrefix("×").removePrefix(">").removePrefix("＞")
        return materialMatches(clean, material)
    }
}
