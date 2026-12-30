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
    private var pulses = 0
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
            if (otherPosture || pulses == 0) {
                grounded = 0
                return Action.PASS
            }
            return if (++grounded >= 2) Action.SKIP else Action.WAIT
        }
        grounded = 0
        if (pulses == 0) {
            // The minimap alone cannot distinguish a stuck character from vertical progress.
            if (motion >= .12f || (anchor?.distanceTo(pos) ?: 0f) > 6f) {
                anchor = null
                still = 0
                return Action.PASS
            }
            if (anchor == null) anchor = pos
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

    fun filter(s: ScreenStateSnapshot, hasBar: Boolean): ScreenStateSnapshot {
        if (!s.isGamepadReady) {
            hp = 0f
            grace = 0
            return s
        }
        val hit = hp > .05f && s.activeHpRatio > 0f && hp - s.activeHpRatio > .045f
        hp = s.activeHpRatio
        val direct = s.bossBarVisible || s.breakFreePrompt || hasBar ||
            (hit && (s.combatEngaged || s.enemyIndicatorVisible)) ||
            (s.activeHpRatio < .30f && s.combatEngaged)
        if (direct) grace = 4 else if (grace > 0) grace--
        if (direct || grace > 0) return s
        return s.copy(combatEngaged = false, targetBarX = null, targetBarY = null, targetBarSpan = 0f,
            enemyLevelX = null, enemyIndicatorVisible = false,
            combatScore = 0f, threatChevron = false, enemyDirectionHint = 0f)
    }
}

/** Each node has its own identity. Nearby plants can share both a minimap pixel and a label. */
internal class GatherRoute(
    nodes: List<GatherNode>, request: String, private val ledger: File,
    private val maxStops: Int, now: Long = System.currentTimeMillis()
) {
    private val names = request.split(',', '，').map { it.trim() }.filter { it.isNotBlank() }.toSet()
    private val pending = nodes.filter { it.pos.mapId == 2 && it.pos.layer == 0 &&
        (names.isEmpty() || "*" in names || it.material in names) }.toMutableList()
    val total = pending.size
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
    var climb = GatherClimbRecovery()
        private set
    private var lastRetreat: NavPoint? = null
    var repeatedObstacle = false
        private set

    fun rememberRetreat(pos: NavPoint) {
        repeatedObstacle = (lastRetreat?.distanceTo(pos) ?: Float.MAX_VALUE) <= 12f
        lastRetreat = pos
    }
    private var approachBest = Float.MAX_VALUE
    private var stalled = 0
    private var detourFrames = 0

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

    // One map pixel spans four world units. Don't oscillate forever between two adjacent fixes.
    fun searchGoal(distance: Float): NavPoint {
        val center = checkNotNull(current).pos
        if (distance <= 5.5f) closeFrames++
        if (closeFrames < 2 || distance > 12f) return center
        val step = (searchTicks - 1).coerceAtLeast(0) / 2
        val angle = step * Math.PI / 3
        val radius = if (step < 7) 4f else 7f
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

    fun next(pos: NavPoint): GatherNode? {
        current?.let { return it }
        if (maxStops > 0 && visited >= maxStops) return null
        val penalty = localMisses.filterValues { misses -> misses.count { pos.distanceTo(it) <= 100f } >= 2 }.keys
        val index = pending.indices.minByOrNull {
            val candidate = pending[it]
            pos.distanceTo(candidate.pos) + if (candidate.material in penalty) 75f else 0f
        } ?: return null
        searchTicks = 0
        routeTicks = 0
        presses = 0
        pendingAt = -1L
        beforeCount = 0
        closeFrames = 0
        glintSteps = 0
        climb = GatherClimbRecovery()
        approachBest = Float.MAX_VALUE
        stalled = 0
        detourFrames = 0
        lastSeen = 0
        return pending.removeAt(index).also { current = it }
    }

    fun finish(result: GatherResult, now: Long = System.currentTimeMillis()) {
        val node = checkNotNull(current)
        ledger.parentFile?.mkdirs()
        ledger.appendText("${node.id},$now,$result\n")
        if (result == GatherResult.RECEIPT) {
            receipts++
            localMisses.remove(node.material)
        } else if (result == GatherResult.EMPTY) rememberMiss(node)
        visited++
        current = null
    }

    fun summary() = "本轮巡查 ${visited} 点，获得提示 ${receipts} 次，待巡 ${pending.size} 点"
}

/** X is allowed only on a read-back of the selected row. Never treat a vanished prompt as loot. */
internal object GatherEvidence {
    fun canWaitAtEntry(state: GenshinScreenState) =
        state == GenshinScreenState.LOADING_SCREEN || state == GenshinScreenState.RECONNECTING_SERVER

    fun normalize(value: String) = value.filterNot { it.isWhitespace() }
    fun pickedCount(lines: List<String>, material: String): Int {
        // On the narrow obtained-items strip ML Kit often drops the small × glyph.
        // Keep exact item boundaries and a mandatory quantity, even when the glyph is absent.
        val rx = Regex("(?:获得[：:]?)?" + Regex.escape(material) + "[×xX✕*、,，]?([1-9]\\d{0,2})")
        return lines.sumOf { line -> rx.matchEntire(normalize(line))?.groupValues?.get(1)?.toIntOrNull() ?: 0 }
    }
    fun selected(row: String, material: String): Boolean =
        normalize(row).removePrefix("X").removePrefix("×").removePrefix(">").removePrefix("＞") == material
}
