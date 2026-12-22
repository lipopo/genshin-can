package com.teyvat.companion

import com.teyvat.companion.data.repository.VoiceRepository
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VoiceRepositoryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun parseYattaQuotes_cleansTagsAndPrioritizesGreeting() {
        val repo = VoiceRepository(tmp.newFolder("voices"), OkHttpClient(), json)
        val sample = """
            {
              "data": {
                "quotes": {
                  "10": { "title": "关于我们·测试", "text": "你好{NICKNAME}，<color=#FFD780FF>太阳</color>出来了。", "audio": "2010" },
                  "0": { "title": "初次见面…", "text": "唷，找本堂主有何贵干呀？", "audio": "1000" },
                  "1": { "title": "闲聊·往生堂", "text": "不如去我那儿喝杯茶？", "audio": "1101" }
                }
              }
            }
        """.trimIndent()

        val lines = repo.parseYattaQuotesJson(10000046, sample)
        assertEquals(3, lines.size)
        assertEquals("初次见面…", lines[0].title)
        assertEquals("https://gi.yatta.moe/assets/Audio/CHS/10000046/1000.ogg", lines[0].audioUrl)
        assertEquals("闲聊·往生堂", lines[1].title)
        assertEquals("你好旅行者，太阳出来了。", lines[2].text)
    }

    @Test
    fun parseBiliWikiVoiceHtml_extractsMp3AndText() {
        val repo = VoiceRepository(tmp.newFolder("voices_bili"), OkHttpClient(), json)
        val html = """
            <div style="color:#fff;font-weight:bold">初次见面…</div>
            <div><div class="bikit-audio" data-src="https&#58;//patchwiki.biligame.com/images/ys/3/3f/demo1.mp3"></div></div>
            <div><div class="voice_text_chs vt_active">唷，找本堂主有何贵干呀？往生堂第七十七代堂主就是胡桃我啦！</div></div>
            <div style="color:#fff;font-weight:bold">闲聊·客户</div>
            <div><div class="bikit-audio" data-src="https&#58;//patchwiki.biligame.com/images/ys/e/eb/demo2.mp3"></div></div>
            <div><div class="voice_text_chs vt_active">一个客户，两个客户，三个客户…</div></div>
        """.trimIndent()

        val lines = repo.parseBiliWikiVoiceHtml(html)
        assertEquals(2, lines.size)
        assertEquals("初次见面…", lines[0].title)
        assertEquals("https://patchwiki.biligame.com/images/ys/3/3f/demo1.mp3", lines[0].audioUrl)
        assertTrue(lines[0].text.contains("往生堂"))
    }
}
