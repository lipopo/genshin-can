package com.teyvat.companion

import com.teyvat.companion.core.network.NetworkClient
import com.teyvat.companion.data.db.GachaItemEntity
import com.teyvat.companion.domain.GachaAnalyzer
import com.teyvat.companion.domain.UigfCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GachaAnalyzerTest {

    private fun item(
        id: Long,
        gachaType: String,
        name: String,
        rank: Int,
        itemType: String = "角色"
    ) = GachaItemEntity(
        uid = "100000001",
        id = id.toString(),
        gachaType = gachaType,
        uigfGachaType = GachaAnalyzer.normalizeGachaType(gachaType),
        itemId = "",
        name = name,
        itemType = itemType,
        rankType = rank,
        time = "2026-12-01 12:00:00"
    )

    @Test
    fun mergesBanner400Into301AndComputes5050Correctly() {
        val pulls = mutableListOf<GachaItemEntity>()
        var id = 1000L
        // 9 filler 3-stars + 1 four-star (banner 301)
        repeat(9) { pulls += item(++id, "301", "黎明神剑", 3, "武器") }
        pulls += item(++id, "301", "班尼特", 4)
        // Standard 5-star loss on pull 11 (banner 400 -> merged to 301)
        pulls += item(++id, "400", "刻晴", 5)
        // 4 filler + guaranteed limited 5-star on pull 5 (banner 301)
        repeat(4) { pulls += item(++id, "301", "飞天御剑", 3, "武器") }
        pulls += item(++id, "301", "芙宁娜", 5)
        // Direct win on pull 2 (banner 400)
        pulls += item(++id, "400", "黑缨枪", 3, "武器")
        pulls += item(++id, "400", "那维莱特", 5)
        // 3 more filler pulls (current pity = 3)
        repeat(3) { pulls += item(++id, "301", "讨龙英杰谭", 3, "武器") }

        val summary = GachaAnalyzer.analyzeBanner("301", pulls)
        assertEquals(21, summary.totalPulls)
        assertEquals(90, summary.hardPity)
        assertEquals(3, summary.currentFiveStarPity)
        assertEquals(3, summary.fiveStarCount)
        assertEquals(1, summary.fourStarCount)
        // Two 50/50 checks: lost Keqing, won Neuvillette => 50%
        assertEquals(0.5, summary.win5050Rate!!, 0.0001)
        assertFalse(summary.isNextGuaranteed)
        // Average: (11 + 5 + 2) / 3 = 6.0
        assertEquals(6.0, summary.averageFiveStarPulls, 0.0001)

        // Newest first in fiveStarHistory
        assertEquals("那维莱特", summary.fiveStarHistory[0].name)
        assertEquals("芙宁娜", summary.fiveStarHistory[1].name)
        assertTrue(summary.fiveStarHistory[1].isGuaranteed)
        assertEquals("刻晴", summary.fiveStarHistory[2].name)
        assertTrue(summary.fiveStarHistory[2].isStandardLoss)
    }

    @Test
    fun weaponBannerUses80HardPity() {
        val pulls = listOf(
            item(1, "302", "黑缨枪", 3, "武器"),
            item(2, "302", "护摩之杖", 5, "武器")
        )
        val summary = GachaAnalyzer.analyzeBanner("302", pulls)
        assertEquals(80, summary.hardPity)
        assertEquals(1, summary.fiveStarCount)
        assertEquals(null, summary.win5050Rate)
    }

    @Test
    fun uigfV4ExportAndImportRoundTrip() {
        val original = listOf(
            item(1700000000000000001L, "400", "芙宁娜", 5),
            item(1700000000000000002L, "301", "行秋", 4)
        )
        val exported = UigfCodec.exportJson("100000001", original, NetworkClient.json, timezone = 8)
        assertTrue(exported.contains("\"v4.0\""))
        assertTrue(exported.contains("\"uigf_gacha_type\":\"301\""))
        val imported = UigfCodec.importJson(exported, NetworkClient.json)
        val list = imported["100000001"]!!
        assertEquals(2, list.size)
        assertEquals("芙宁娜", list[0].name)
        assertEquals("400", list[0].gachaType)
        assertEquals("301", list[0].uigfGachaType)
        assertEquals(5, list[0].rankType)
    }
}
