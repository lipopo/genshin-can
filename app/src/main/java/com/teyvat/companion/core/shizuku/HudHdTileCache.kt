package com.teyvat.companion.core.shizuku

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.concurrent.Executors
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Pure tile-coordinate & OSS crop URL specification (JVM unit-testable, zero Android dependencies).
 */
data class HdTileSpec(
    val zoom: Int,
    val tx: Int,
    val ty: Int,
    val worldMinX: Float,
    val worldMinY: Float,
    val worldSize: Float,
    val url: String
) {
    val cacheKey: String get() = "z${zoom}_${tx}_${ty}"
}

data class HdTileScheme(
    val totalW: Int,
    val totalH: Int,
    val originX: Int,
    val originY: Int,
    val sliceUrls: List<List<String>>
) {
    val rows: Int get() = sliceUrls.size
    val cols: Int get() = sliceUrls.firstOrNull()?.size ?: 0
    val sliceW: Double get() = if (cols > 0) totalW.toDouble() / cols else 2048.0
    val sliceH: Double get() = if (rows > 0) totalH.toDouble() / rows else 2048.0

    /** Picks the sharpest native zoom tier needed for the current HUD map scale. */
    fun chooseZoom(unitsPerScreenPx: Float): Int = when {
        unitsPerScreenPx <= 1.45f -> 0   // 1.0 map unit / px (4x sharper than offline 4u/px)
        unitsPerScreenPx <= 3.10f -> -1  // 2.0 map units / px (2x sharper)
        else -> -2                       // 4.0 map units / px
    }

    fun tileWorldSize(zoom: Int): Float = (256.0 * 2.0.pow(-zoom.toDouble())).toFloat()

    fun worldToTileX(wx: Float, zoom: Int): Int =
        floor((wx + originX) / tileWorldSize(zoom)).toInt()

    fun worldToTileY(wy: Float, zoom: Int): Int =
        floor((wy + originY) / tileWorldSize(zoom)).toInt()

    fun buildTileSpec(zoom: Int, tx: Int, ty: Int): HdTileSpec? {
        if (rows <= 0 || cols <= 0 || tx < 0 || ty < 0) return null
        val scalePct = ceil(100.0 * 2.0.pow(zoom.toDouble())).toInt().coerceIn(6, 100)
        val u = floor(sliceW * scalePct / 100.0).toInt().coerceAtLeast(1)
        val m = floor(sliceH * scalePct / 100.0).toInt().coerceAtLeast(1)
        val l = 256 * tx
        val v = 256 * ty
        val sliceCol = l / u
        val sliceRow = v / m
        if (sliceRow !in 0 until rows || sliceCol !in 0 until cols) return null
        val cropX = l % u
        val cropY = v % m
        val baseUrl = sliceUrls[sliceRow][sliceCol]
        if (baseUrl.isBlank()) return null
        val sizeU = tileWorldSize(zoom)
        val url = "$baseUrl?x-oss-process=image/resize,p_$scalePct/crop,x_$cropX,y_$cropY,w_256,h_256/format,webp"
        return HdTileSpec(
            zoom = zoom,
            tx = tx,
            ty = ty,
            worldMinX = tx * sizeU - originX,
            worldMinY = ty * sizeU - originY,
            worldSize = sizeU,
            url = url
        )
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun parseFromMapInfoJson(rawJson: String): HdTileScheme? = runCatching {
            val root = json.parseToJsonElement(rawJson).jsonObject
            val info = root["data"]?.jsonObject?.get("info")?.jsonObject ?: return null
            val detailElem = info["detail"] ?: return null
            val detailObj = if (detailElem.toString().startsWith("\"")) {
                json.parseToJsonElement(detailElem.jsonPrimitive.content).jsonObject
            } else {
                detailElem.jsonObject
            }
            val totalArr = detailObj["total_size"]?.jsonArray ?: return null
            val originArr = detailObj["origin"]?.jsonArray ?: return null
            val slicesArr = detailObj["slices"]?.jsonArray ?: return null
            val rows = slicesArr.map { rowEl ->
                rowEl.jsonArray.map { cellEl ->
                    cellEl.jsonObject["url"]?.jsonPrimitive?.content.orEmpty()
                }
            }
            if (rows.isEmpty() || rows.first().isEmpty()) return null
            HdTileScheme(
                totalW = totalArr[0].jsonPrimitive.int,
                totalH = totalArr[1].jsonPrimitive.int,
                originX = originArr[0].jsonPrimitive.int,
                originY = originArr[1].jsonPrimitive.int,
                sliceUrls = rows
            )
        }.getOrNull()
    }
}

/**
 * On-demand disk + LRU memory cache for official MiHoYo HD Teyvat map tiles (`1u/px` & `2u/px`).
 *
 * - Zero APK size bloat: fetches only the `256x256` WebP tiles visible in the current HUD viewport.
 * - Persists tiles in app-private `cacheDir/hud_hd_tiles/` so repeated visits load instantaneously offline.
 * - Gracefully returns `null` when offline or outside slice coverage so offline `GatherAtlas` /
 *   `teyvat_minimap_atlas.jpg` seamlessly acts as the immediate backdrop.
 */
class HudHdTileCache(
    private val cacheDir: File
) {
    private val tileDir = File(cacheDir, "hud_hd_tiles").apply { mkdirs() }
    private val manifestFile = File(tileDir, "manifest_v1.json")

    @Volatile
    private var scheme: HdTileScheme? = null

    @Volatile
    private var manifestRequested = false

    @Volatile
    private var released = false

    private val memCache = object : LruCache<String, Bitmap>(96) {
        override fun entryRemoved(evicted: Boolean, key: String?, oldValue: Bitmap?, newValue: Bitmap?) {
            // Leave GC to collect evicted bitmaps safely so in-flight Canvas draws never hit a recycled bitmap
        }
    }

    private val inFlight = Collections.synchronizedSet(HashSet<String>())
    private val failedRecently = Collections.synchronizedMap(HashMap<String, Long>())
    private val executor = Executors.newFixedThreadPool(3) { r ->
        Thread(r, "JevHudHdTile").apply { isDaemon = true }
    }

    init {
        if (manifestFile.exists()) {
            scheme = runCatching { HdTileScheme.parseFromMapInfoJson(manifestFile.readText()) }.getOrNull()
        }
    }

    fun currentScheme(onReady: () -> Unit): HdTileScheme? {
        scheme?.let { return it }
        if (!manifestRequested && !released) {
            manifestRequested = true
            executor.execute {
                val parsed = fetchManifest()
                if (parsed != null && !released) {
                    scheme = parsed
                    onReady()
                } else {
                    manifestRequested = false
                }
            }
        }
        return null
    }

    /** Returns a cached HD tile Bitmap immediately if ready, or schedules an async disk/network load. */
    fun getTileOrFetch(spec: HdTileSpec, onReady: () -> Unit): Bitmap? {
        if (released) return null
        val key = spec.cacheKey
        memCache.get(key)?.let { bmp ->
            if (!bmp.isRecycled) return bmp
        }
        val lastFail = failedRecently[key]
        if (lastFail != null && System.currentTimeMillis() - lastFail < 30_000L) {
            return null
        }
        if (!inFlight.add(key)) return null

        executor.execute {
            try {
                if (released) return@execute
                val file = File(tileDir, "$key.webp")
                val bytes = if (file.exists() && file.length() > 128L) {
                    runCatching { file.readBytes() }.getOrNull()
                } else {
                    downloadBytes(spec.url)?.also { downloaded ->
                        runCatching { file.writeBytes(downloaded) }
                    }
                }
                if (bytes != null && bytes.size > 128) {
                    val opts = BitmapFactory.Options().apply {
                        inPreferredConfig = Bitmap.Config.RGB_565
                    }
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                    if (bmp != null && !released) {
                        memCache.put(key, bmp)
                        onReady()
                    } else {
                        failedRecently[key] = System.currentTimeMillis()
                    }
                } else {
                    failedRecently[key] = System.currentTimeMillis()
                }
            } catch (_: Throwable) {
                failedRecently[key] = System.currentTimeMillis()
            } finally {
                inFlight.remove(key)
            }
        }
        return null
    }

    fun release() {
        released = true
        runCatching { executor.shutdownNow() }
        memCache.evictAll()
    }

    private fun fetchManifest(): HdTileScheme? {
        val raw = downloadBytes(MAP_INFO_URL)?.toString(Charsets.UTF_8) ?: return null
        val parsed = HdTileScheme.parseFromMapInfoJson(raw) ?: return null
        runCatching { manifestFile.writeText(raw) }
        return parsed
    }

    private fun downloadBytes(urlStr: String): ByteArray? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 6000
                requestMethod = "GET"
                setRequestProperty("Referer", "https://webstatic.mihoyo.com/")
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) TeyvatCompanion/2.0")
            }
            if (conn.responseCode == 200) {
                conn.inputStream.use { it.readBytes() }
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    companion object {
        private const val MAP_INFO_URL =
            "https://waf-api-takumi.mihoyo.com/common/map_user/ys_obc/v1/map/info?map_id=2&app_sn=ys_obc&lang=zh-cn"
    }
}
