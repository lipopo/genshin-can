package com.teyvat.companion

import com.teyvat.companion.data.api.GachaUrlParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class GachaUrlParserTest {

    @Test
    fun parsesChinaUrlFromMessyText() {
        val raw = """
            复制的链接如下：
            https://webstatic.mihoyo.com/hk4e/event/e20190909gacha-v3/index.html?win_mode=fullscreen&authkey_ver=1&sign_type=2&auth_appid=webview_gacha&lang=zh-cn&game_biz=hk4e_cn&authkey=abc%2B123%2Fdef%3D%3D#/log
            祝你十连出金！
        """.trimIndent()

        val parsed = GachaUrlParser.parse(raw)
        assertNotNull(parsed)
        assertEquals("https://public-operation-hk4e.mihoyo.com/gacha_info/api/getGachaLog", parsed!!.apiBaseUrl)
        assertEquals("hk4e_cn", parsed.gameBiz)
        assertEquals("abc+123/def==", parsed.authkey)
        assertEquals("zh-cn", parsed.lang)
    }

    @Test
    fun parsesGlobalHoyoverseUrl() {
        val url = "https://gs.hoyoverse.com/genshin/event/e20190909gacha-v3/index.html?authkey_ver=1&sign_type=2&lang=en&game_biz=hk4e_global&authkey=XYZ999#/log"
        val parsed = GachaUrlParser.parse(url)
        assertNotNull(parsed)
        assertEquals("https://public-operation-hk4e-sg.hoyoverse.com/gacha_info/api/getGachaLog", parsed!!.apiBaseUrl)
        assertEquals("hk4e_global", parsed.gameBiz)
        assertEquals("XYZ999", parsed.authkey)
        assertEquals("en", parsed.lang)
    }

    @Test
    fun returnsNullWhenNoAuthkeyPresent() {
        assertNull(GachaUrlParser.parse("https://example.com/no-key-here"))
        assertNull(GachaUrlParser.parse("纯文本没有链接"))
    }
}
