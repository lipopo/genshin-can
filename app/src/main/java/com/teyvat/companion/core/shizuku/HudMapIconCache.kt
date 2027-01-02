package com.teyvat.companion.core.shizuku

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.concurrent.Executors

/**
 * Pure parser for MiHoYo official interactive map `label/tree` icon catalog (JVM unit-testable).
 */
object OfficialMapIconCatalog {
    private val json = Json { ignoreUnknownKeys = true }

    fun parseLabelIcons(rawJson: String): Map<String, String> = runCatching {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val tree = root["data"]?.jsonObject?.get("tree")?.jsonArray ?: return emptyMap()
        val out = LinkedHashMap<String, String>(256)
        for (groupEl in tree) {
            val children = groupEl.jsonObject["children"]?.jsonArray ?: continue
            for (childEl in children) {
                val obj = childEl.jsonObject
                val name = obj["name"]?.jsonPrimitive?.content.orEmpty()
                val icon = obj["icon"]?.jsonPrimitive?.content.orEmpty()
                if (name.isNotBlank() && icon.startsWith("http")) {
                    out[name] = icon
                }
            }
        }
        out
    }.getOrDefault(emptyMap())
}

/**
 * On-demand disk + LRU memory cache for real official Genshin Impact map marker PNG icons
 * (`七天神像`, `传送锚点`, `秘境`, and all 91 gatherable materials).
 */
class HudMapIconCache(cacheDir: File) {
    private val iconDir = File(cacheDir, "hud_icons").apply { mkdirs() }
    private val treeFile = File(iconDir, "label_tree_v1.json")

    @Volatile
    private var iconUrls: Map<String, String> = emptyMap()

    @Volatile
    private var treeRequested = false

    @Volatile
    private var released = false

    private val memCache = LruCache<String, Bitmap>(128)
    private val inFlight = Collections.synchronizedSet(HashSet<String>())
    private val failedRecently = Collections.synchronizedMap(HashMap<String, Long>())
    private val executor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "JevHudIconLoader").apply { isDaemon = true }
    }

    init {
        if (treeFile.exists()) {
            iconUrls = runCatching { OfficialMapIconCatalog.parseLabelIcons(treeFile.readText()) }
                .getOrDefault(emptyMap())
        }
    }

    fun getIconOrFetch(labelName: String, onReady: () -> Unit): Bitmap? {
        if (released || labelName.isBlank()) return null
        memCache.get(labelName)?.let { if (!it.isRecycled) return it }

        if (iconUrls.isEmpty()) {
            ensureTreeLoaded(onReady)
            return null
        }
        val url = iconUrls[labelName] ?: return null
        val lastFail = failedRecently[labelName]
        if (lastFail != null && System.currentTimeMillis() - lastFail < 60_000L) return null
        if (!inFlight.add(labelName)) return null

        executor.execute {
            try {
                if (released) return@execute
                val fileName = "${labelName.hashCode().toUInt().toString(16)}.png"
                val file = File(iconDir, fileName)
                val bytes = if (file.exists() && file.length() > 64L) {
                    runCatching { file.readBytes() }.getOrNull()
                } else {
                    downloadBytes(url)?.also { downloaded ->
                        runCatching { file.writeBytes(downloaded) }
                    }
                }
                if (bytes != null && bytes.size > 64) {
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    if (bmp != null && !released) {
                        memCache.put(labelName, bmp)
                        onReady()
                    } else {
                        failedRecently[labelName] = System.currentTimeMillis()
                    }
                } else {
                    failedRecently[labelName] = System.currentTimeMillis()
                }
            } catch (_: Throwable) {
                failedRecently[labelName] = System.currentTimeMillis()
            } finally {
                inFlight.remove(labelName)
            }
        }
        return null
    }

    fun release() {
        released = true
        runCatching { executor.shutdownNow() }
        memCache.evictAll()
    }

    private fun ensureTreeLoaded(onReady: () -> Unit) {
        if (treeRequested || released) return
        treeRequested = true
        executor.execute {
            val raw = downloadBytes(LABEL_TREE_URL)?.toString(Charsets.UTF_8)
            val parsed = if (raw != null) OfficialMapIconCatalog.parseLabelIcons(raw) else emptyMap()
            if (parsed.isNotEmpty() && !released) {
                runCatching { treeFile.writeText(raw!!) }
                iconUrls = parsed
                onReady()
            } else {
                treeRequested = false
            }
        }
    }

    private fun downloadBytes(urlStr: String): ByteArray? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 6000
                requestMethod = "GET"
                setRequestProperty("Referer", "https://webstatic.mihoyo.com/")
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) TeyvatCompanion/2.1")
            }
            if (conn.responseCode == 200) conn.inputStream.use { it.readBytes() } else null
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    companion object {
        private const val LABEL_TREE_URL =
            "https://waf-api-takumi.mihoyo.com/common/map_user/ys_obc/v1/map/label/tree?map_id=2&app_sn=ys_obc&lang=zh-cn"
    }
}
