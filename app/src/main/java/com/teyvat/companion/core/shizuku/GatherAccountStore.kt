package com.teyvat.companion.core.shizuku

import java.io.File
import java.util.Locale
import kotlin.math.floor

/**
 * Account-isolated storage scope for autonomous gathering ledgers, local obstacle memory,
 * and empirical per-region yield statistics.
 *
 * The default account ("default") preserves the original flat file layout under [baseDir]
 * for 100% backward compatibility with existing on-device ledgers. Named accounts isolate
 * all files under `gather_profiles/<sanitizedId>/`.
 */
internal class GatherAccountScope(
    baseDir: File,
    rawAccountId: String = DEFAULT_ACCOUNT
) {
    val accountId: String = sanitizeAccountId(rawAccountId)
    val rootDir: File = if (accountId == DEFAULT_ACCOUNT) baseDir
        else File(File(baseDir, "gather_profiles"), accountId)

    val ledgerFile: File get() = File(rootDir, "gather_ledger.csv")
    val obstaclesFile: File get() = File(rootDir, "gather_obstacles.csv")
    val statsFile: File get() = File(rootDir, "gather_stats.csv")
    /** Shared world-geometry spatial memory, intentionally separated from account respawn ledger. */
    val spatialMemoryFile: File = File(baseDir, "gather_spatial_memory_v1.jsonl")
    /** Privacy-desensitized schema-v1 3D spatial observation & action replay log. */
    val spatialReplayFile: File = File(baseDir, "gather_spatial_replay.jsonl")

    companion object {
        const val DEFAULT_ACCOUNT = "default"
        private val SAFE_CHAR = Regex("[^A-Za-z0-9_-]")

        fun sanitizeAccountId(raw: String?): String {
            val cleaned = raw.orEmpty().trim().replace(SAFE_CHAR, "_").take(32)
            return if (cleaned.isBlank()) DEFAULT_ACCOUNT else cleaned
        }
    }
}

internal data class RegionMaterialStat(
    val cellX: Int,
    val cellY: Int,
    val material: String,
    val receipts: Int,
    val empties: Int,
    val blocked: Int,
    val unverified: Int,
    val lastUpdatedMs: Long
) {
    val attempts: Int get() = receipts + empties + blocked + unverified
    fun smoothedYield(): Float = (receipts + 1f) / (attempts + 2f)
}

/**
 * Tracks historical gathering yield per (120u region cell, material) pair so global route
 * scoring can softly prioritize productive clusters and defer repeatedly blocked/empty zones
 * without ever deleting nodes from the catalog.
 */
internal class GatherRegionStats(
    private val file: File? = null
) {
    private data class Key(val cellX: Int, val cellY: Int, val material: String)

    private val map = LinkedHashMap<Key, RegionMaterialStat>()

    init {
        load()
    }

    private fun cellOf(pos: NavPoint): Pair<Int, Int> =
        floor(pos.x / CELL_SIZE_UNITS).toInt() to floor(pos.y / CELL_SIZE_UNITS).toInt()

    fun record(
        pos: NavPoint,
        material: String,
        result: GatherResult,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val (cx, cy) = cellOf(pos)
        val key = Key(cx, cy, material)
        val prev = map[key]
        val updated = RegionMaterialStat(
            cellX = cx,
            cellY = cy,
            material = material,
            receipts = (prev?.receipts ?: 0) + if (result == GatherResult.RECEIPT) 1 else 0,
            empties = (prev?.empties ?: 0) + if (result == GatherResult.EMPTY) 1 else 0,
            blocked = (prev?.blocked ?: 0) + if (result == GatherResult.BLOCKED) 1 else 0,
            unverified = (prev?.unverified ?: 0) + if (result == GatherResult.UNVERIFIED) 1 else 0,
            lastUpdatedMs = nowMs
        )
        map[key] = updated
        if (map.size > MAX_ENTRIES) {
            val oldest = map.entries.minByOrNull { it.value.lastUpdatedMs }?.key
            if (oldest != null) map.remove(oldest)
        }
        save()
    }

    fun statAt(pos: NavPoint, material: String): RegionMaterialStat? {
        val (cx, cy) = cellOf(pos)
        return map[Key(cx, cy, material)]
    }

    fun successRate(pos: NavPoint, material: String): Float? {
        val st = statAt(pos, material) ?: return null
        if (st.attempts < 2) return null
        return st.receipts.toFloat() / st.attempts.toFloat()
    }

    /**
     * Returns a soft cost adjustment in map units:
     * - Negative (up to -14u) for historically productive areas;
     * - Positive (up to +38u) for repeatedly empty or blocked areas;
     * - Zero when fewer than 2 historical observations exist.
     */
    fun costAdjustment(pos: NavPoint, material: String): Float {
        val st = statAt(pos, material) ?: return 0f
        if (st.attempts < 2) return 0f
        val p = st.smoothedYield()
        var adj = if (p >= 0.5f) {
            -((p - 0.5f) * 28f).coerceAtMost(14f)
        } else {
            ((0.5f - p) * 60f).coerceAtMost(30f)
        }
        if (st.blocked >= 2 && st.receipts == 0) adj += 8f
        return adj
    }

    fun snapshot(): List<RegionMaterialStat> = map.values.toList()

    fun summaryLine(): String {
        val totalReceipts = map.values.sumOf { it.receipts }
        val totalAttempts = map.values.sumOf { it.attempts }
        return String.format(Locale.US, "cells=%d hist=%d/%d", map.size, totalReceipts, totalAttempts)
    }

    private fun load() {
        val f = file ?: return
        if (!f.isFile) return
        runCatching {
            f.forEachLine { line ->
                if (line.isBlank() || line.startsWith("#")) return@forEachLine
                val v = line.split(',')
                if (v.size < 8) return@forEachLine
                val cx = v[0].toIntOrNull() ?: return@forEachLine
                val cy = v[1].toIntOrNull() ?: return@forEachLine
                val mat = v[2].trim()
                if (mat.isBlank()) return@forEachLine
                val receipts = v[3].toIntOrNull() ?: 0
                val empties = v[4].toIntOrNull() ?: 0
                val blocked = v[5].toIntOrNull() ?: 0
                val unverified = v[6].toIntOrNull() ?: 0
                val updated = v[7].toLongOrNull() ?: 0L
                map[Key(cx, cy, mat)] = RegionMaterialStat(cx, cy, mat, receipts, empties, blocked, unverified, updated)
            }
        }
    }

    private fun save() {
        val f = file ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val text = buildString {
                for (st in map.values) {
                    append(st.cellX).append(',')
                    append(st.cellY).append(',')
                    append(st.material.replace(',', '_')).append(',')
                    append(st.receipts).append(',')
                    append(st.empties).append(',')
                    append(st.blocked).append(',')
                    append(st.unverified).append(',')
                    append(st.lastUpdatedMs).append('\n')
                }
            }
            f.writeText(text)
        }
    }

    companion object {
        const val CELL_SIZE_UNITS = 120f
        const val MAX_ENTRIES = 512
    }
}
