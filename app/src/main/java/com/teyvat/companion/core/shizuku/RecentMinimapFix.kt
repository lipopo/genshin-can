package com.teyvat.companion.core.shizuku

import java.io.File

/** One short-lived search hint. The stored position alone never authorizes a movement. */
internal class RecentMinimapFix(private val file: File) {
    private var previous: NavPoint? = null
    private var lastSaved: NavPoint? = null
    private var savedAt = 0L

    fun load(now: Long = System.currentTimeMillis()): NavPoint? = runCatching {
        if (file.length() !in 1..96L) return null
        val (time, x, y) = file.readText().trim().split(',')
        if (now - time.toLong() !in 0L..900_000L) return null
        NavPoint(x.toFloat(), y.toFloat()).takeIf { it.x.isFinite() && it.y.isFinite() }
    }.getOrNull()

    fun record(fix: MinimapFix, now: Long = System.currentTimeMillis()) {
        val point = fix.pos
        val prev = previous
        previous = point.takeIf { it.mapId == 2 && it.layer == 0 && fix.ncc >= .42f }
        if (previous == null || prev == null || prev.distanceTo(point) > 20f) return
        if (now - savedAt < 30_000 && lastSaved?.let { it.distanceTo(point) < 8f } == true) return
        try {
            file.parentFile?.mkdirs()
            file.writeText("$now,${point.x},${point.y}")
            lastSaved = point
            savedAt = now
        } catch (_: java.io.IOException) {
            // This hint is optional. A failed write must not interrupt live control.
        }
    }

    private var first: NavPoint? = null
    fun corroborates(anchor: NavPoint, local: MinimapFix?): Boolean {
        val prev = first
        first = local?.takeIf { it.ncc >= .42f && it.pos.distanceTo(anchor) <= 16f }?.pos
        return prev != null && first?.let { it.distanceTo(prev) <= 6f } == true
    }
}
