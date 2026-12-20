package com.teyvat.companion.data.api

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request

class EnkaService(
    private val httpClient: OkHttpClient,
    private val json: Json
) {
    suspend fun fetchShowcase(uid: String): EnkaResponse = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("https://enka.network/api/uid/$uid")
            .get()
            .header("User-Agent", "TeyvatCompanion/1.0 (Android)")
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                val hint = when (resp.code) {
                    400 -> "UID 格式错误"
                    404 -> "未找到该 UID 的展柜数据"
                    424 -> "游戏服务器正在维护"
                    429 -> "Enka 请求过于频繁，请稍后再试"
                    else -> "Enka 查询失败: HTTP ${resp.code}"
                }
                error(hint)
            }
            val raw = resp.body?.string() ?: error("Enka 响应为空")
            json.decodeFromString<EnkaResponse>(raw)
        }
    }
}
