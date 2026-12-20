package com.teyvat.companion.data.api

import com.teyvat.companion.core.crypto.DynamicSecret
import com.teyvat.companion.core.crypto.SaltConfig
import com.teyvat.companion.core.network.NetworkClient
import com.teyvat.companion.core.network.NetworkClient.applyMiyousheHeaders
import com.teyvat.companion.core.storage.AccountTokens
import com.teyvat.companion.core.storage.TokenVault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request

class GameRecordService(
    private val httpClient: OkHttpClient,
    private val json: Json
) {
    suspend fun fetchCharacters(
        tokens: AccountTokens,
        uid: String,
        region: String,
        deviceId: String,
        deviceFp: String,
        saltConfig: SaltConfig
    ): MiyousheCharacterData = withContext(Dispatchers.IO) {
        val bodyStr = json.encodeToString(CharacterReq(roleId = uid, server = region))
        val ds = DynamicSecret.generateDs2(salt = saltConfig.salt4X, body = bodyStr)
        val req = Request.Builder()
            .url("https://api-takumi-record.mihoyo.com/game_record/app/genshin/api/character")
            .post(NetworkClient.jsonBody(bodyStr))
            .applyMiyousheHeaders(
                saltConfig = saltConfig,
                deviceId = deviceId,
                deviceFp = deviceFp,
                clientType = "5",
                referer = "https://webstatic.mihoyo.com",
                cookie = TokenVault.buildWebCookie(tokens),
                ds = ds
            )
            .build()
        val resp = executeDecode<MiyousheCharacterData>(req)
        handleRetcode(resp.retcode, resp.message)
        resp.data ?: MiyousheCharacterData()
    }

    suspend fun fetchSpiralAbyss(
        tokens: AccountTokens,
        uid: String,
        region: String,
        scheduleType: Int,
        deviceId: String,
        deviceFp: String,
        saltConfig: SaltConfig
    ): SpiralAbyssData = withContext(Dispatchers.IO) {
        val query = "role_id=$uid&schedule_type=$scheduleType&server=$region"
        val ds = DynamicSecret.generateDs2(salt = saltConfig.salt4X, query = query)
        val req = Request.Builder()
            .url("https://api-takumi-record.mihoyo.com/game_record/app/genshin/api/spiralAbyss?$query")
            .get()
            .applyMiyousheHeaders(
                saltConfig = saltConfig,
                deviceId = deviceId,
                deviceFp = deviceFp,
                clientType = "5",
                referer = "https://webstatic.mihoyo.com",
                cookie = TokenVault.buildWebCookie(tokens),
                ds = ds
            )
            .build()
        val resp = executeDecode<SpiralAbyssData>(req)
        handleRetcode(resp.retcode, resp.message)
        resp.data ?: SpiralAbyssData()
    }

    suspend fun fetchDailyNote(
        tokens: AccountTokens,
        uid: String,
        region: String,
        deviceId: String,
        deviceFp: String,
        saltConfig: SaltConfig
    ): DailyNoteData = withContext(Dispatchers.IO) {
        val query = "role_id=$uid&server=$region"
        val ds = DynamicSecret.generateDs2(salt = saltConfig.salt4X, query = query)
        val req = Request.Builder()
            .url("https://api-takumi-record.mihoyo.com/game_record/app/genshin/api/dailyNote?$query")
            .get()
            .applyMiyousheHeaders(
                saltConfig = saltConfig,
                deviceId = deviceId,
                deviceFp = deviceFp,
                clientType = "5",
                referer = "https://webstatic.mihoyo.com",
                cookie = TokenVault.buildWebCookie(tokens),
                ds = ds
            )
            .build()
        val resp = executeDecode<DailyNoteData>(req)
        handleRetcode(resp.retcode, resp.message)
        resp.data ?: DailyNoteData()
    }

    private fun handleRetcode(retcode: Int, message: String) {
        if (retcode == 1034) {
            throw CaptchaRequiredException("米游社触发人机验证 (1034)，请在弹窗内完成验证后重试")
        }
        if (retcode != 0) {
            throw MihoyoApiException(retcode, "$message ($retcode)")
        }
    }

    private inline fun <reified T> executeDecode(request: Request): MihoyoResp<T> {
        httpClient.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw MihoyoApiException(resp.code, "战绩接口请求失败: HTTP ${resp.code}")
            }
            val raw = resp.body?.string() ?: throw MihoyoApiException(-1, "战绩接口响应为空")
            return json.decodeFromString(raw)
        }
    }
}
