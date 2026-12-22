package com.teyvat.companion.data.repository

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder

@Serializable
data class CharacterVoiceLine(
    val id: String,
    val title: String,
    val text: String,
    val audioUrl: String
)

@Serializable
private data class VoiceCatalogCache(
    val avatarId: Int,
    val avatarName: String,
    val lines: List<CharacterVoiceLine>
)

class VoiceRepository(
    val voicesRootDir: File,
    private val httpClient: OkHttpClient,
    private val json: Json
) {
    constructor(context: Context, httpClient: OkHttpClient, json: Json) : this(
        voicesRootDir = File(context.filesDir, "voices"),
        httpClient = httpClient,
        json = json
    )

    init {
        voicesRootDir.mkdirs()
    }

    suspend fun getVoiceLines(
        avatarId: Int,
        avatarName: String
    ): Result<List<CharacterVoiceLine>> = withContext(Dispatchers.IO) {
        runCatching {
            val charDir = File(voicesRootDir, avatarId.toString()).apply { mkdirs() }
            val cacheFile = File(charDir, "catalog.json")
            if (cacheFile.exists() && cacheFile.length() > 16) {
                val cached = runCatching {
                    json.decodeFromString<VoiceCatalogCache>(cacheFile.readText()).lines
                }.getOrNull()
                if (!cached.isNullOrEmpty()) {
                    return@runCatching cached
                }
            }

            // 1. Primary: Bilibili Genshin Wiki (fast domestic China CDN + newest characters + CHS MP3)
            val biliLines = runCatching { fetchFromBiliWiki(avatarName) }.getOrDefault(emptyList())
            val lines = if (biliLines.isNotEmpty()) {
                biliLines
            } else {
                // 2. Fallback: gi.yatta.moe structured CHS voice API
                runCatching { fetchFromYatta(avatarId) }.getOrDefault(emptyList())
            }

            if (lines.isEmpty()) {
                error("暂未获取到「$avatarName」的语音目录，请检查网络后重试")
            }

            cacheFile.writeText(
                json.encodeToString(VoiceCatalogCache(avatarId, avatarName, lines))
            )
            lines
        }
    }

    suspend fun ensureAudioFile(
        avatarId: Int,
        line: CharacterVoiceLine
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val charDir = File(voicesRootDir, avatarId.toString()).apply { mkdirs() }
            val ext = line.audioUrl.substringBefore('?').substringAfterLast('.', "ogg")
                .lowercase().takeIf { it in setOf("ogg", "mp3", "wav", "m4a") } ?: "ogg"
            val safeId = line.id.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(48).ifBlank { "voice" }
            val outFile = File(charDir, "$safeId.$ext")
            if (outFile.exists() && outFile.length() > 1024) {
                return@runCatching outFile
            }

            val req = Request.Builder()
                .url(line.audioUrl)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) TeyvatCompanion/1.0")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("语音下载失败 HTTP ${resp.code}")
                val body = resp.body ?: error("语音响应体为空")
                val tmp = File(charDir, "$safeId.$ext.part")
                body.byteStream().use { input ->
                    FileOutputStream(tmp).use { output -> input.copyTo(output) }
                }
                if (tmp.length() < 512) {
                    tmp.delete()
                    error("语音文件无效或为空")
                }
                if (outFile.exists()) outFile.delete()
                tmp.renameTo(outFile)
                outFile
            }
        }
    }

    internal fun parseYattaQuotesJson(avatarId: Int, rawJson: String): List<CharacterVoiceLine> {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val data = root["data"] as? JsonObject ?: return emptyList()
        val quotes = data["quotes"] as? JsonObject ?: return emptyList()
        val parsed = mutableListOf<CharacterVoiceLine>()
        for ((key, value) in quotes) {
            val obj = value as? JsonObject ?: continue
            val title = cleanDialogueText(obj["title"]?.jsonPrimitive?.contentOrNull.orEmpty())
            val text = cleanDialogueText(obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty())
            val audioId = obj["audio"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            if (title.isBlank() || audioId.isBlank()) continue
            val audioUrl = "https://gi.yatta.moe/assets/Audio/CHS/$avatarId/$audioId.ogg"
            parsed += CharacterVoiceLine(
                id = "${key}_$audioId",
                title = title,
                text = text.ifBlank { title },
                audioUrl = audioUrl
            )
        }
        return parsed.sortedWith(compareBy<CharacterVoiceLine> { voicePriority(it.title) }.thenBy { it.id })
    }

    private fun fetchFromYatta(avatarId: Int): List<CharacterVoiceLine> {
        val req = Request.Builder()
            .url("https://gi.yatta.moe/api/v2/chs/avatarFetter/$avatarId")
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) TeyvatCompanion/1.0")
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val body = resp.body?.string() ?: return emptyList()
            return parseYattaQuotesJson(avatarId, body)
        }
    }

    internal fun parseBiliWikiVoiceHtml(html: String): List<CharacterVoiceLine> {
        // BiliWiki desktop block structure:
        // <div ... font-weight:bold">TITLE</div> ... <div class="bikit-audio" data-src="CHS_MP3"> ...
        // <div class="voice_text_chs...">DIALOGUE</div>
        val result = mutableListOf<CharacterVoiceLine>()
        val seenTitles = HashSet<String>()
        val tagStrip = Regex("""<[^>]+>""")
        val blockRegex = Regex(
            """font-weight:bold[^>]*>([^<]+)</div>(.*?)<div class="voice_text_chs[^"]*">(.*?)</div>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        )
        val audioRegex = Regex(
            """data-src="(https(?:&#58;|:)//patchwiki\.biligame\.com/[^"]+\.(?:mp3|ogg))"""",
            RegexOption.IGNORE_CASE
        )

        var idx = 0
        for (m in blockRegex.findAll(html)) {
            val rawTitle = cleanHtmlEntities(m.groupValues[1]).trim()
            val middle = m.groupValues[2]
            val rawDialogue = cleanHtmlEntities(tagStrip.replace(m.groupValues[3], " ")).trim()
            val audioMatch = audioRegex.find(middle) ?: continue
            val audioUrl = audioMatch.groupValues[1].replace("&#58;", ":")
            if (rawTitle.isBlank() || !seenTitles.add("$rawTitle|$audioUrl")) continue
            result += CharacterVoiceLine(
                id = "bili_${idx++}",
                title = rawTitle.take(36),
                text = rawDialogue.ifBlank { rawTitle },
                audioUrl = audioUrl
            )
            if (result.size >= 60) break
        }
        return result.sortedWith(compareBy<CharacterVoiceLine> { voicePriority(it.title) }.thenBy { it.id })
    }

    private fun fetchFromBiliWiki(avatarName: String): List<CharacterVoiceLine> {
        val encoded = URLEncoder.encode("${avatarName}语音", "UTF-8").replace("+", "%20")
        val req = Request.Builder()
            .url("https://wiki.biligame.com/ys/$encoded")
            .header("User-Agent", "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36")
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val html = resp.body?.string() ?: return emptyList()
            return parseBiliWikiVoiceHtml(html)
        }
    }

    companion object {
        internal fun cleanDialogueText(raw: String): String {
            return raw
                .replace("{NICKNAME}", "旅行者")
                .replace(Regex("""\{[FM]#([^}]*)\}"""), "$1")
                .replace(Regex("""<color=[^>]+>|</color>|<i>|</i>|<b>|</b>"""), "")
                .replace("\\n", "\n")
                .replace(Regex("""\s+"""), " ")
                .trim()
        }

        private fun cleanHtmlEntities(raw: String): String {
            return raw
                .replace("&nbsp;", " ")
                .replace("&quot;", "\"")
                .replace("&amp;", "&")
                .replace("&#58;", ":")
                .replace(Regex("""\s+"""), " ")
                .trim()
        }

        private fun voicePriority(title: String): Int = when {
            title.contains("初次见面") -> 0
            title.contains("闲聊") -> 1
            title.contains("早上好") || title.contains("晚上好") || title.contains("晚安") -> 2
            title.contains("元素爆发") || title.contains("元素战技") -> 3
            title.contains("加入队伍") -> 4
            title.contains("生日") -> 5
            else -> 10
        }
    }
}
