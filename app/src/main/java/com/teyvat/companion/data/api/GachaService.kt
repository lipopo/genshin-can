package com.teyvat.companion.data.api

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

data class GachaAuthParams(
    val apiBaseUrl: String,
    val authkey: String,
    val authkeyVer: String = "1",
    val signType: String = "2",
    val gameBiz: String = "hk4e_cn",
    val lang: String = "zh-cn"
)

object GachaUrlParser {
    private val URL_REGEX = Regex("""https?://[^\s"'<>]+""")

    fun parse(rawInput: String): GachaAuthParams? {
        val candidates = URL_REGEX.findAll(rawInput.trim()).map { it.value }.toList()
        val chosen = candidates.lastOrNull { it.contains("authkey=") } ?: return null
        val httpUrl = chosen.toHttpUrlOrNull() ?: return null
        val authkey = httpUrl.queryParameter("authkey")?.takeIf { it.isNotBlank() } ?: return null
        val gameBiz = httpUrl.queryParameter("game_biz")?.takeIf { it.isNotBlank() }
            ?: if (httpUrl.host.contains("hoyoverse") || httpUrl.host.contains("hoyolab")) {
                "hk4e_global"
            } else {
                "hk4e_cn"
            }
        val apiBaseUrl = if (gameBiz == "hk4e_global" || httpUrl.host.contains("hoyoverse")) {
            "https://public-operation-hk4e-sg.hoyoverse.com/gacha_info/api/getGachaLog"
        } else {
            "https://public-operation-hk4e.mihoyo.com/gacha_info/api/getGachaLog"
        }
        return GachaAuthParams(
            apiBaseUrl = apiBaseUrl,
            authkey = authkey,
            authkeyVer = httpUrl.queryParameter("authkey_ver") ?: "1",
            signType = httpUrl.queryParameter("sign_type") ?: "2",
            gameBiz = gameBiz,
            lang = httpUrl.queryParameter("lang") ?: "zh-cn"
        )
    }
}

class GachaService(
    private val httpClient: OkHttpClient,
    private val json: Json
) {
    suspend fun fetchGachaPage(
        params: GachaAuthParams,
        gachaType: String,
        endId: String = "0",
        size: Int = 20
    ): GachaLogData = withContext(Dispatchers.IO) {
        val base = params.apiBaseUrl.toHttpUrlOrNull()
            ?: throw MihoyoApiException(-1, "无效的抽卡 API 地址")
        val url: HttpUrl = base.newBuilder()
            .addQueryParameter("win_mode", "fullscreen")
            .addQueryParameter("authkey_ver", params.authkeyVer)
            .addQueryParameter("sign_type", params.signType)
            .addQueryParameter("auth_appid", "webview_gacha")
            .addQueryParameter("lang", params.lang)
            .addQueryParameter("game_biz", params.gameBiz)
            .addQueryParameter("gacha_type", gachaType)
            .addQueryParameter("size", size.toString())
            .addQueryParameter("end_id", endId)
            .addQueryParameter("authkey", params.authkey)
            .build()

        val req = Request.Builder()
            .url(url)
            .header(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Mobile Safari/537.36"
            )
            .get()
            .build()

        var attempt = 0
        while (attempt <= 2) {
            val decoded = httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw MihoyoApiException(resp.code, "拉取抽卡记录失败: HTTP ${resp.code}")
                }
                val raw = resp.body?.string() ?: throw MihoyoApiException(-1, "抽卡响应为空")
                json.decodeFromString<MihoyoResp<GachaLogData>>(raw)
            }
            if (decoded.retcode == -110 && attempt < 2) {
                attempt++
                Log.w(TAG, "getGachaLog rate limited (-110) on banner=$gachaType, retry #$attempt")
                delay(1200L * attempt)
                continue
            }
            if (decoded.retcode != 0) {
                Log.w(TAG, "getGachaLog retcode=${decoded.retcode} banner=$gachaType message=${decoded.message}")
                val hint = when (decoded.retcode) {
                    -101 -> "authkey 已过期，请重新同步"
                    -110 -> "请求过于频繁，请稍后再试"
                    else -> "${decoded.message} (${decoded.retcode})"
                }
                throw MihoyoApiException(decoded.retcode, hint)
            }
            return@withContext decoded.data ?: GachaLogData()
        }
        GachaLogData()
    }

    companion object {
        private const val TAG = "TeyvatGacha"
    }
}
