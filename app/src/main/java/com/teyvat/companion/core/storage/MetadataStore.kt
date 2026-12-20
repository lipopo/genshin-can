package com.teyvat.companion.core.storage

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File

/**
 * Resolves numeric game IDs, property keys, and Enka localization hashes to Chinese labels and icons.
 * Downloads and caches Enka's characters.json & loc.json into internal storage for zero-APK-rebuild updates.
 */
class MetadataStore(
    private val context: Context,
    private val httpClient: OkHttpClient,
    private val json: Json
) {
    private val metaDir: File = File(context.filesDir, "metadata").apply { mkdirs() }
    private val charactersFile: File = File(metaDir, "characters.json")
    private val locFile: File = File(metaDir, "loc.json")

    @Volatile
    private var charactersMap: Map<String, EnkaCharMeta> = emptyMap()

    @Volatile
    private var locZhCn: Map<String, String> = emptyMap()

    @Volatile
    private var loadedFromDisk = false

    data class EnkaCharMeta(
        val nameTextMapHash: String,
        val element: String,
        val sideIconName: String
    ) {
        val iconUrl: String
            get() {
                if (sideIconName.isBlank()) return ""
                val full = sideIconName.replace("_Side_", "_")
                return "https://enka.network/ui/$full.png"
            }
    }

    fun ensureLoaded() {
        if (loadedFromDisk) return
        synchronized(this) {
            if (loadedFromDisk) return
            runCatching {
                if (locFile.exists()) {
                    locZhCn = parseLocJson(locFile.readText(Charsets.UTF_8))
                }
            }
            runCatching {
                if (charactersFile.exists()) {
                    charactersMap = parseCharactersJson(charactersFile.readText(Charsets.UTF_8))
                }
            }
            loadedFromDisk = true
        }
    }

    fun hasCachedMetadata(): Boolean = charactersFile.exists() && locFile.exists()

    suspend fun refreshFromEnka(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val charRaw = downloadFirstAvailable(ENKA_CHARACTERS_URLS)
            val locRaw = downloadFirstAvailable(ENKA_LOC_URLS)
            val parsedChars = parseCharactersJson(charRaw)
            val parsedLoc = parseLocJson(locRaw)
            charactersFile.writeText(charRaw, Charsets.UTF_8)
            locFile.writeText(locRaw, Charsets.UTF_8)
            charactersMap = parsedChars
            locZhCn = parsedLoc
            loadedFromDisk = true
            Log.d(TAG, "Enka metadata updated: chars=${parsedChars.size} loc=${parsedLoc.size}")
            Unit
        }.onFailure {
            Log.w(TAG, "Enka metadata update failed: ${it.message}")
        }
    }

    private fun downloadFirstAvailable(urls: List<String>): String {
        var lastError: Throwable? = null
        for (url in urls) {
            try {
                return downloadText(url)
            } catch (t: Throwable) {
                Log.w(TAG, "Metadata download failed from $url: ${t.message}")
                lastError = t
            }
        }
        throw lastError ?: IllegalStateException("静态资源下载失败")
    }

    private fun downloadText(url: String): String {
        val req = Request.Builder().url(url).get().build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                error("下载静态资源失败: HTTP ${resp.code}")
            }
            return resp.body?.string() ?: error("静态资源响应为空")
        }
    }

    private fun parseCharactersJson(raw: String): Map<String, EnkaCharMeta> {
        val root = json.parseToJsonElement(raw).jsonObject
        val out = HashMap<String, EnkaCharMeta>(root.size)
        for ((id, el) in root) {
            val obj = el as? JsonObject ?: continue
            val hash = obj["NameTextMapHash"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val element = obj["Element"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val sideIcon = obj["SideIconName"]?.jsonPrimitive?.contentOrNull.orEmpty()
            out[id] = EnkaCharMeta(hash, element, sideIcon)
        }
        return out
    }

    private fun parseLocJson(raw: String): Map<String, String> {
        val root = json.parseToJsonElement(raw).jsonObject
        val zhObj = (root["zh-CN"] ?: root["zh-cn"] ?: root["CHS"]) as? JsonObject ?: return emptyMap()
        val out = HashMap<String, String>(zhObj.size)
        for ((k, v) in zhObj) {
            v.jsonPrimitive.contentOrNull?.let { out[k] = it }
        }
        return out
    }

    fun resolveLoc(hash: String?, fallback: String = ""): String {
        if (hash.isNullOrBlank()) return fallback
        ensureLoaded()
        return locZhCn[hash] ?: fallback.ifBlank { hash }
    }

    fun resolveCharacterName(avatarId: Int, fallback: String = ""): String {
        ensureLoaded()
        val meta = charactersMap[avatarId.toString()]
        if (meta != null) {
            val localized = locZhCn[meta.nameTextMapHash]
            if (!localized.isNullOrBlank()) return localized
        }
        return BUILTIN_CHARACTER_NAMES[avatarId] ?: fallback.ifBlank { "角色#$avatarId" }
    }

    fun resolveCharacterIcon(avatarId: Int, fallback: String = ""): String {
        ensureLoaded()
        val meta = charactersMap[avatarId.toString()]
        return meta?.iconUrl?.ifBlank { fallback } ?: fallback
    }

    fun resolveCharacterElement(avatarId: Int, fallback: String = ""): String {
        ensureLoaded()
        val en = charactersMap[avatarId.toString()]?.element.orEmpty()
        return elementName(en).ifBlank { fallback }
    }

    companion object {
        private const val TAG = "TeyvatMeta"
        private val ENKA_CHARACTERS_URLS = listOf(
            "https://fastly.jsdelivr.net/gh/EnkaNetwork/API-docs@master/store/characters.json",
            "https://cdn.jsdelivr.net/gh/EnkaNetwork/API-docs@master/store/characters.json",
            "https://raw.githubusercontent.com/EnkaNetwork/API-docs/master/store/characters.json"
        )
        private val ENKA_LOC_URLS = listOf(
            "https://fastly.jsdelivr.net/gh/EnkaNetwork/API-docs@master/store/loc.json",
            "https://cdn.jsdelivr.net/gh/EnkaNetwork/API-docs@master/store/loc.json",
            "https://raw.githubusercontent.com/EnkaNetwork/API-docs/master/store/loc.json"
        )

        fun iconUrlFromName(iconName: String?): String {
            if (iconName.isNullOrBlank()) return ""
            return if (iconName.startsWith("http")) iconName else "https://enka.network/ui/$iconName.png"
        }

        fun propName(propId: String): String = PROP_NAMES[propId] ?: propId

        fun isPercentProp(propId: String): Boolean = propId in PERCENT_PROPS

        fun equipSlotName(equipType: String): String = EQUIP_SLOT_NAMES[equipType] ?: equipType

        fun bannerName(uigfType: String): String = BANNER_NAMES[uigfType] ?: "卡池 $uigfType"

        fun elementName(raw: String): String = ELEMENT_NAMES[raw] ?: ELEMENT_NAMES[raw.lowercase()] ?: raw

        fun regionDisplayName(region: String): String = when (region) {
            "cn_gf01" -> "天空岛 (官服)"
            "cn_qd01" -> "世界树 (B服)"
            "os_asia" -> "亚服"
            "os_usa" -> "美服"
            "os_euro" -> "欧服"
            "os_cht" -> "港澳台服"
            else -> region
        }

        fun inferRegionFromUid(uid: String): String {
            if (uid.length >= 10 && uid.startsWith("18")) return "os_asia"
            return when (uid.firstOrNull()) {
                '1', '2', '3' -> "cn_gf01"
                '5' -> "cn_qd01"
                '6' -> "os_usa"
                '7' -> "os_euro"
                '8' -> "os_asia"
                '9' -> "os_cht"
                else -> "cn_gf01"
            }
        }

        private val PERCENT_PROPS = setOf(
            "FIGHT_PROP_HP_PERCENT",
            "FIGHT_PROP_ATTACK_PERCENT",
            "FIGHT_PROP_DEFENSE_PERCENT",
            "FIGHT_PROP_CRITICAL",
            "FIGHT_PROP_CRITICAL_HURT",
            "FIGHT_PROP_CHARGE_EFFICIENCY",
            "FIGHT_PROP_HEAL_ADD",
            "FIGHT_PROP_PHYSICAL_ADD_HURT",
            "FIGHT_PROP_FIRE_ADD_HURT",
            "FIGHT_PROP_ELEC_ADD_HURT",
            "FIGHT_PROP_WATER_ADD_HURT",
            "FIGHT_PROP_WIND_ADD_HURT",
            "FIGHT_PROP_ICE_ADD_HURT",
            "FIGHT_PROP_ROCK_ADD_HURT",
            "FIGHT_PROP_GRASS_ADD_HURT"
        )

        val PROP_NAMES = mapOf(
            "FIGHT_PROP_BASE_ATTACK" to "基础攻击力",
            "FIGHT_PROP_HP" to "生命值",
            "FIGHT_PROP_ATTACK" to "攻击力",
            "FIGHT_PROP_DEFENSE" to "防御力",
            "FIGHT_PROP_HP_PERCENT" to "生命值%",
            "FIGHT_PROP_ATTACK_PERCENT" to "攻击力%",
            "FIGHT_PROP_DEFENSE_PERCENT" to "防御力%",
            "FIGHT_PROP_CRITICAL" to "暴击率",
            "FIGHT_PROP_CRITICAL_HURT" to "暴击伤害",
            "FIGHT_PROP_CHARGE_EFFICIENCY" to "元素充能",
            "FIGHT_PROP_HEAL_ADD" to "治疗加成",
            "FIGHT_PROP_ELEMENT_MASTERY" to "元素精通",
            "FIGHT_PROP_PHYSICAL_ADD_HURT" to "物伤加成",
            "FIGHT_PROP_FIRE_ADD_HURT" to "火伤加成",
            "FIGHT_PROP_ELEC_ADD_HURT" to "雷伤加成",
            "FIGHT_PROP_WATER_ADD_HURT" to "水伤加成",
            "FIGHT_PROP_WIND_ADD_HURT" to "风伤加成",
            "FIGHT_PROP_ICE_ADD_HURT" to "冰伤加成",
            "FIGHT_PROP_ROCK_ADD_HURT" to "岩伤加成",
            "FIGHT_PROP_GRASS_ADD_HURT" to "草伤加成"
        )

        val EQUIP_SLOT_NAMES = mapOf(
            "EQUIP_BRACER" to "生之花",
            "EQUIP_NECKLACE" to "死之羽",
            "EQUIP_SHOES" to "时之沙",
            "EQUIP_RING" to "空之杯",
            "EQUIP_DRESS" to "理之冠"
        )

        val BANNER_NAMES = mapOf(
            "301" to "角色活动",
            "302" to "武器活动",
            "200" to "常驻祈愿",
            "500" to "集录祈愿",
            "100" to "新手祈愿"
        )

        private val ELEMENT_NAMES = mapOf(
            "Pyro" to "火", "pyro" to "火", "Fire" to "火",
            "Hydro" to "水", "hydro" to "水", "Water" to "水",
            "Electro" to "雷", "electro" to "雷", "Electric" to "雷",
            "Cryo" to "冰", "cryo" to "冰", "Ice" to "冰",
            "Anemo" to "风", "anemo" to "风", "Wind" to "风",
            "Geo" to "岩", "geo" to "岩", "Rock" to "岩",
            "Dendro" to "草", "dendro" to "草", "Grass" to "草"
        )

        // Minimal offline fallback for common characters before Enka metadata is downloaded
        private val BUILTIN_CHARACTER_NAMES = mapOf(
            10000002 to "神里绫华",
            10000003 to "琴",
            10000005 to "空",
            10000007 to "荧",
            10000016 to "迪卢克",
            10000022 to "温迪",
            10000029 to "可莉",
            10000030 to "钟离",
            10000032 to "班尼特",
            10000033 to "达达利亚",
            10000035 to "七七",
            10000037 to "甘雨",
            10000041 to "莫娜",
            10000042 to "刻晴",
            10000046 to "胡桃",
            10000047 to "枫原万叶",
            10000052 to "雷电将军",
            10000054 to "珊瑚宫心海",
            10000060 to "夜兰",
            10000069 to "提纳里",
            10000073 to "纳西妲",
            10000078 to "艾尔海森",
            10000079 to "迪希雅",
            10000087 to "那维莱特",
            10000089 to "芙宁娜",
            10000096 to "阿蕾奇诺",
            10000103 to "希诺宁",
            10000106 to "玛薇卡",
            10000107 to "茜特菈莉"
        )
    }
}
