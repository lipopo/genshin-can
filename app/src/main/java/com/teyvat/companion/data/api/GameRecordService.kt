package com.teyvat.companion.data.api

import android.util.Log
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
        val cookie = TokenVault.buildWebCookie(tokens)

        // Try modern /character/list first, fallback to legacy /character if unavailable
        val listResult = runCatching {
            val ds = DynamicSecret.generateDs2(salt = saltConfig.salt4X, body = bodyStr)
            val req = Request.Builder()
                .url("https://api-takumi-record.mihoyo.com/game_record/app/genshin/api/character/list")
                .post(NetworkClient.jsonBody(bodyStr))
                .applyMiyousheHeaders(
                    saltConfig = saltConfig,
                    deviceId = deviceId,
                    deviceFp = deviceFp,
                    clientType = "5",
                    referer = "https://webstatic.mihoyo.com",
                    cookie = cookie,
                    ds = ds
                )
                .build()
            val resp = executeDecode<MiyousheCharacterData>(req)
            Log.d(TAG, "character/list retcode=${resp.retcode} count=${resp.data?.allAvatars()?.size ?: 0}")
            handleRetcode(resp.retcode, resp.message)
            resp.data ?: MiyousheCharacterData()
        }
        listResult.getOrNull()?.takeIf { it.allAvatars().isNotEmpty() }?.let { return@withContext it }
        listResult.exceptionOrNull()?.let { err ->
            if (err is CaptchaRequiredException || (err is MihoyoApiException && (err.retcode == -100 || err.retcode == 10001))) {
                throw err
            }
            Log.w(TAG, "character/list fallback to legacy /character: ${err.message}")
        }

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
                cookie = cookie,
                ds = ds
            )
            .build()
        val resp = executeDecode<MiyousheCharacterData>(req)
        Log.d(TAG, "character(legacy) retcode=${resp.retcode} count=${resp.data?.allAvatars()?.size ?: 0}")
        handleRetcode(resp.retcode, resp.message)
        resp.data ?: MiyousheCharacterData()
    }

    suspend fun fetchCharacterDetails(
        tokens: AccountTokens,
        uid: String,
        region: String,
        characterIds: List<Int>,
        deviceId: String,
        deviceFp: String,
        saltConfig: SaltConfig
    ): MiyousheCharacterDetailData = withContext(Dispatchers.IO) {
        if (characterIds.isEmpty()) return@withContext MiyousheCharacterDetailData()
        val bodyStr = json.encodeToString(
            CharacterDetailReq(roleId = uid, server = region, characterIds = characterIds)
        )
        val ds = DynamicSecret.generateDs2(salt = saltConfig.salt4X, body = bodyStr)
        val req = Request.Builder()
            .url("https://api-takumi-record.mihoyo.com/game_record/app/genshin/api/character/detail")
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
        val resp = executeDecode<MiyousheCharacterDetailData>(req)
        Log.d(TAG, "character/detail(ids=${characterIds.size}) retcode=${resp.retcode} list=${resp.data?.list?.size ?: 0}")
        handleRetcode(resp.retcode, resp.message)
        resp.data ?: MiyousheCharacterDetailData()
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
        Log.d(TAG, "spiralAbyss(type=$scheduleType) retcode=${resp.retcode} scheduleId=${resp.data?.scheduleId ?: 0}")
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
        Log.d(TAG, "dailyNote retcode=${resp.retcode} resin=${resp.data?.currentResin ?: -1}")
        handleRetcode(resp.retcode, resp.message)
        resp.data ?: DailyNoteData()
    }

    private fun handleRetcode(retcode: Int, message: String) {
        if (retcode == 1034 || retcode == 5003 || retcode == 10035) {
            throw CaptchaRequiredException("米游社触发人机验证 ($retcode)，请在弹窗内完成验证后重试")
        }
        if (retcode != 0) {
            throw MihoyoApiException(retcode, "$message ($retcode)")
        }
    }

    private inline fun <reified T> executeDecode(request: Request): MihoyoResp<T> {
        httpClient.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.w(TAG, "HTTP ${resp.code} for ${request.url.encodedPath}")
                throw MihoyoApiException(resp.code, "战绩接口请求失败: HTTP ${resp.code}")
            }
            val raw = resp.body?.string() ?: throw MihoyoApiException(-1, "战绩接口响应为空")
            return json.decodeFromString(raw)
        }
    }

    companion object {
        private const val TAG = "TeyvatRecord"
    }
}
