package com.teyvat.companion.domain

import com.teyvat.companion.core.storage.MetadataStore
import com.teyvat.companion.data.db.GachaItemEntity
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

data class FiveStarPull(
    val id: String,
    val name: String,
    val itemType: String,
    val time: String,
    val pullCount: Int,
    val isStandardLoss: Boolean,
    val isGuaranteed: Boolean
)

data class BannerSummary(
    val uigfGachaType: String,
    val bannerName: String,
    val totalPulls: Int,
    val hardPity: Int,
    val currentFiveStarPity: Int,
    val currentFourStarPity: Int,
    val fiveStarCount: Int,
    val fourStarCount: Int,
    val averageFiveStarPulls: Double,
    val win5050Rate: Double?, // null for non-50/50 banners or zero limited checks
    val isNextGuaranteed: Boolean,
    val fiveStarHistory: List<FiveStarPull> // newest first
)

object GachaAnalyzer {
    val TRACKED_BANNERS = listOf("301", "302", "200", "500", "100")

    private val STANDARD_FIVE_STAR_CHARACTERS = setOf(
        "琴", "迪卢克", "七七", "莫娜", "刻晴", "提纳里", "迪希雅", "梦见月瑞希",
        "Jean", "Diluc", "Qiqi", "Mona", "Keqing", "Tighnari", "Dehya", "Yumemizuki Mizuki"
    )

    fun normalizeGachaType(gachaType: String): String =
        if (gachaType == "400") "301" else gachaType

    fun hardPityForBanner(uigfType: String): Int = when (uigfType) {
        "302" -> 80
        else -> 90
    }

    fun analyzeBanner(uigfType: String, allItems: List<GachaItemEntity>): BannerSummary {
        val chronological = allItems
            .filter { normalizeGachaType(it.uigfGachaType) == uigfType }
            .sortedWith(compareBy<GachaItemEntity> { it.id.toLongOrNull() ?: 0L }.thenBy { it.id })

        val isEventCharacter = uigfType == "301"
        var fivePity = 0
        var fourPity = 0
        var fourStarCount = 0
        var guaranteed = false
        var fiftyFiftyChecks = 0
        var fiftyFiftyWins = 0
        val fiveStars = mutableListOf<FiveStarPull>()

        for (item in chronological) {
            fivePity++
            fourPity++
            when (item.rankType) {
                4 -> {
                    fourStarCount++
                    fourPity = 0
                }
                5 -> {
                    val isStandard = isEventCharacter && item.name in STANDARD_FIVE_STAR_CHARACTERS
                    val wasGuaranteed = isEventCharacter && guaranteed
                    if (isEventCharacter && !wasGuaranteed) {
                        fiftyFiftyChecks++
                        if (!isStandard) fiftyFiftyWins++
                    }
                    fiveStars += FiveStarPull(
                        id = item.id,
                        name = item.name,
                        itemType = item.itemType,
                        time = item.time,
                        pullCount = fivePity,
                        isStandardLoss = isStandard && !wasGuaranteed,
                        isGuaranteed = wasGuaranteed
                    )
                    if (isEventCharacter) {
                        guaranteed = isStandard && !wasGuaranteed
                    }
                    fivePity = 0
                }
            }
        }

        val avg = if (fiveStars.isNotEmpty()) {
            fiveStars.sumOf { it.pullCount }.toDouble() / fiveStars.size
        } else 0.0

        val winRate = if (isEventCharacter && fiftyFiftyChecks > 0) {
            fiftyFiftyWins.toDouble() / fiftyFiftyChecks
        } else null

        return BannerSummary(
            uigfGachaType = uigfType,
            bannerName = MetadataStore.bannerName(uigfType),
            totalPulls = chronological.size,
            hardPity = hardPityForBanner(uigfType),
            currentFiveStarPity = fivePity,
            currentFourStarPity = fourPity,
            fiveStarCount = fiveStars.size,
            fourStarCount = fourStarCount,
            averageFiveStarPulls = avg,
            win5050Rate = winRate,
            isNextGuaranteed = isEventCharacter && guaranteed,
            fiveStarHistory = fiveStars.reversed()
        )
    }
}

// --- UIGF v4.0 Interchangeable Format ---
@Serializable
data class UigfV4Root(
    val info: UigfInfo,
    val hk4e: List<UigfHk4eAccount> = emptyList()
)

@Serializable
data class UigfInfo(
    @SerialName("export_timestamp") val exportTimestamp: Long = System.currentTimeMillis() / 1000L,
    @SerialName("export_app") val exportApp: String = "TeyvatCompanion",
    @SerialName("export_app_version") val exportAppVersion: String = "1.0.0",
    val version: String = "v4.0"
)

@Serializable
data class UigfHk4eAccount(
    val uid: String,
    val timezone: Int = 8,
    val lang: String = "zh-cn",
    val list: List<UigfGachaItem> = emptyList()
)

@Serializable
data class UigfGachaItem(
    val uigf_gacha_type: String,
    val gacha_type: String,
    val item_id: String = "",
    val count: String = "1",
    val time: String,
    val name: String,
    val item_type: String,
    val rank_type: String,
    val id: String
)

object UigfCodec {
    fun exportJson(
        uid: String,
        items: List<GachaItemEntity>,
        json: Json,
        timezone: Int = 8
    ): String {
        val sorted = items.sortedWith(compareBy<GachaItemEntity> { it.id.toLongOrNull() ?: 0L })
        val lang = sorted.firstOrNull()?.lang ?: "zh-cn"
        val uigfItems = sorted.map {
            UigfGachaItem(
                uigf_gacha_type = GachaAnalyzer.normalizeGachaType(it.uigfGachaType),
                gacha_type = it.gachaType,
                item_id = it.itemId,
                count = "1",
                time = it.time,
                name = it.name,
                item_type = it.itemType,
                rank_type = it.rankType.toString(),
                id = it.id
            )
        }
        val root = UigfV4Root(
            info = UigfInfo(),
            hk4e = listOf(UigfHk4eAccount(uid = uid, timezone = timezone, lang = lang, list = uigfItems))
        )
        return json.encodeToString(root)
    }

    fun importJson(raw: String, json: Json): Map<String, List<GachaItemEntity>> {
        val root = json.decodeFromString<UigfV4Root>(raw)
        val result = mutableMapOf<String, List<GachaItemEntity>>()
        for (acct in root.hk4e) {
            if (acct.uid.isBlank()) continue
            val mapped = acct.list.map {
                GachaItemEntity(
                    uid = acct.uid,
                    id = it.id,
                    gachaType = it.gacha_type,
                    uigfGachaType = GachaAnalyzer.normalizeGachaType(
                        it.uigf_gacha_type.ifBlank { it.gacha_type }
                    ),
                    itemId = it.item_id,
                    name = it.name,
                    itemType = it.item_type,
                    rankType = it.rank_type.toIntOrNull() ?: 3,
                    time = it.time,
                    lang = acct.lang
                )
            }
            result[acct.uid] = mapped
        }
        return result
    }
}
