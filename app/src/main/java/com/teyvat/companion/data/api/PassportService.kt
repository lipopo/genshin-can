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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.UUID

sealed class QrPollResult {
    data object Init : QrPollResult()
    data object Scanned : QrPollResult()
    data class Confirmed(val uid: String, val gameToken: String) : QrPollResult()
    data object Expired : QrPollResult()
    data class Failed(val message: String) : QrPollResult()
}

data class QrSession(val url: String, val ticket: String)

class MihoyoApiException(val retcode: Int, message: String) : RuntimeException(message)
class CaptchaRequiredException(message: String = "触发米游社人机验证 (1034)") :
    RuntimeException(message)

class PassportService(
    private val httpClient: OkHttpClient,
    private val json: Json
) {
    suspend fun fetchQrCode(deviceId: String): QrSession = withContext(Dispatchers.IO) {
        val bodyStr = json.encodeToString(QrFetchReq(appId = "4", device = deviceId))
        val req = Request.Builder()
            .url("https://hk4e-sdk.mihoyo.com/hk4e_cn/combo/panda/qrcode/fetch")
            .post(NetworkClient.jsonBody(bodyStr))
            .build()
        val resp = executeDecode<QrFetchData>(req)
        val url = resp.data?.url ?: throw MihoyoApiException(resp.retcode, "未返回二维码地址")
        val ticket = url.toHttpUrlOrNull()?.queryParameter("ticket")
            ?: throw MihoyoApiException(-1, "二维码地址缺少 ticket 参数")
        QrSession(url = url, ticket = ticket)
    }

    suspend fun queryQrCode(deviceId: String, ticket: String): QrPollResult =
        withContext(Dispatchers.IO) {
            val bodyStr = json.encodeToString(QrQueryReq(appId = "4", device = deviceId, ticket = ticket))
            val req = Request.Builder()
                .url("https://hk4e-sdk.mihoyo.com/hk4e_cn/combo/panda/qrcode/query")
                .post(NetworkClient.jsonBody(bodyStr))
                .build()
            val raw = executeRaw(req)
            val resp = json.decodeFromString<MihoyoResp<QrQueryData>>(raw)
            when {
                resp.retcode == -106 -> QrPollResult.Expired
                resp.retcode != 0 -> QrPollResult.Failed("${resp.message} (${resp.retcode})")
                resp.data?.stat == "Init" -> QrPollResult.Init
                resp.data?.stat == "Scanned" -> QrPollResult.Scanned
                resp.data?.stat == "Confirmed" -> {
                    val rawJson = resp.data.payload?.raw.orEmpty()
                    val acct = json.decodeFromString<QrRawAccount>(rawJson)
                    if (acct.uid.isBlank() || acct.token.isBlank()) {
                        QrPollResult.Failed("扫码已确认但未解析到账号凭据")
                    } else {
                        QrPollResult.Confirmed(uid = acct.uid, gameToken = acct.token)
                    }
                }
                else -> QrPollResult.Failed("未知二维码状态: ${resp.data?.stat}")
            }
        }

    suspend fun getStokenByGameToken(
        accountId: String,
        gameToken: String,
        deviceId: String,
        saltConfig: SaltConfig
    ): AccountTokens = withContext(Dispatchers.IO) {
        val aidLong = accountId.toLongOrNull()
            ?: throw MihoyoApiException(-1, "无效的米游社账号 ID")
        val bodyStr = json.encodeToString(
            GetTokenByGameTokenReq(accountId = aidLong, gameToken = gameToken)
        )
        val req = Request.Builder()
            .url("https://api-takumi.mihoyo.com/account/ma-cn-session/app/getTokenByGameToken")
            .post(NetworkClient.jsonBody(bodyStr))
            .applyMiyousheHeaders(
                saltConfig = saltConfig,
                deviceId = deviceId,
                clientType = "2",
                referer = "https://app.mihoyo.com",
                includeAppId = true
            )
            .build()
        val resp = executeDecode<TokenByGameTokenData>(req)
        if (resp.retcode != 0) {
            throw MihoyoApiException(resp.retcode, "换取 SToken 失败: ${resp.message} (${resp.retcode})")
        }
        val stoken = resp.data?.token?.token.orEmpty()
        val mid = resp.data?.userInfo?.mid.orEmpty()
        val aid = resp.data?.userInfo?.aid?.ifBlank { accountId } ?: accountId
        if (stoken.isBlank()) {
            throw MihoyoApiException(-1, "返回结果中 SToken 为空")
        }
        AccountTokens(aid = aid, mid = mid, stoken = stoken)
    }

    /**
     * Exchanges v2 SToken for LToken v2 (dst_token_type=2) and CookieToken v2 (dst_token_type=4)
     * via the 2026-verified ma-cn-session/app/exchange endpoint, with legacy v1 fallbacks.
     */
    suspend fun exchangeTokens(
        base: AccountTokens,
        deviceId: String,
        deviceFp: String,
        saltConfig: SaltConfig
    ): AccountTokens = withContext(Dispatchers.IO) {
        var result = base
        val stokenCookie = TokenVault.buildStokenCookie(base)

        // LToken v2
        runCatching {
            val body = json.encodeToString(ExchangeTokenReq(dstTokenType = 2))
            val req = Request.Builder()
                .url("https://passport-api.mihoyo.com/account/ma-cn-session/app/exchange")
                .post(NetworkClient.jsonBody(body))
                .applyMiyousheHeaders(
                    saltConfig = saltConfig,
                    deviceId = deviceId,
                    deviceFp = deviceFp,
                    clientType = "2",
                    referer = "https://app.mihoyo.com",
                    cookie = stokenCookie,
                    includeAppId = true
                )
                .build()
            val resp = executeDecode<ExchangeTokenData>(req)
            if (resp.retcode == 0) {
                val lt = resp.data?.token?.token?.ifBlank { resp.data.ltoken }.orEmpty()
                if (lt.isNotBlank()) {
                    result = result.copy(ltokenV2 = lt)
                }
            }
        }

        // CookieToken v2
        runCatching {
            val body = json.encodeToString(ExchangeTokenReq(dstTokenType = 4))
            val req = Request.Builder()
                .url("https://passport-api.mihoyo.com/account/ma-cn-session/app/exchange")
                .post(NetworkClient.jsonBody(body))
                .applyMiyousheHeaders(
                    saltConfig = saltConfig,
                    deviceId = deviceId,
                    deviceFp = deviceFp,
                    clientType = "2",
                    referer = "https://app.mihoyo.com",
                    cookie = stokenCookie,
                    includeAppId = true
                )
                .build()
            val resp = executeDecode<ExchangeTokenData>(req)
            if (resp.retcode == 0) {
                val ct = resp.data?.token?.token?.ifBlank { resp.data.cookieToken }.orEmpty()
                if (ct.isNotBlank()) {
                    result = result.copy(cookieTokenV2 = ct)
                }
            }
        }

        // Legacy fallbacks if exchange didn't populate cookies
        if (result.cookieTokenV2.isBlank() && result.cookieToken.isBlank()) {
            runCatching {
                val req = Request.Builder()
                    .url(
                        "https://api-takumi.mihoyo.com/auth/api/getCookieAccountInfoBySToken" +
                            "?stoken=${base.stoken}&uid=${base.aid}"
                    )
                    .get()
                    .applyMiyousheHeaders(
                        saltConfig = saltConfig,
                        deviceId = deviceId,
                        deviceFp = deviceFp,
                        cookie = stokenCookie
                    )
                    .build()
                val resp = executeDecode<CookieAccountInfoData>(req)
                if (resp.retcode == 0 && resp.data?.cookieToken?.isNotBlank() == true) {
                    result = result.copy(cookieToken = resp.data.cookieToken)
                }
            }
        }

        if (result.ltokenV2.isBlank() && result.ltoken.isBlank()) {
            runCatching {
                val req = Request.Builder()
                    .url("https://passport-api.mihoyo.com/account/auth/api/getLTokenBySToken")
                    .get()
                    .applyMiyousheHeaders(
                        saltConfig = saltConfig,
                        deviceId = deviceId,
                        deviceFp = deviceFp,
                        cookie = stokenCookie,
                        includeAppId = true
                    )
                    .build()
                val resp = executeDecode<LTokenData>(req)
                if (resp.retcode == 0 && resp.data?.ltoken?.isNotBlank() == true) {
                    result = result.copy(ltoken = resp.data.ltoken)
                }
            }
        }

        result
    }

    suspend fun fetchDeviceFp(deviceId: String): String = withContext(Dispatchers.IO) {
        val hexDeviceId = deviceId.replace("-", "").lowercase().take(16).ifBlank { "2d356b22f39b708c" }
        val extFields = """{"cpuType":"arm64-v8a","romCapacity":"512","productName":"shiba","romRemain":"412","manufacturer":"Google","appMemory":"512","hostname":"google","screenSize":"1080x2400","osVersion":"14","aaid":"","vendor":"中国电信","accelerometer":"0.05x0.82x9.81","buildTags":"release-keys","model":"Pixel 8","brand":"google","oaid":"","hardware":"shiba","deviceType":"shiba","devId":"REL","serialNumber":"unknown","buildTime":"1709600000000","buildUser":"android-build","ramCapacity":"8192","magnetometer":"20.1x-12.3x40.5","display":"AP1A.240305.019 release-keys","ramRemain":"4096","deviceInfo":"google/shiba/shiba:14/AP1A.240305.019/11445699:user/release-keys","gyroscope":"0.001x-0.001x0.0005","vaid":"","buildType":"user","sdkVersion":"34","board":"shiba"}"""
        val bodyStr = json.encodeToString(
            DeviceFpReq(
                deviceId = hexDeviceId,
                seedId = UUID.randomUUID().toString(),
                seedTime = System.currentTimeMillis().toString(),
                extFields = extFields,
                bbsDeviceId = deviceId
            )
        )
        val req = Request.Builder()
            .url("https://public-data-api.mihoyo.com/device-fp/api/getFp")
            .post(NetworkClient.jsonBody(bodyStr))
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36")
            .build()
        val resp = executeDecode<DeviceFpData>(req)
        val data = resp.data ?: throw MihoyoApiException(resp.retcode, "getFp 返回为空: ${resp.message}")
        if (resp.retcode != 0 || data.code != 200 || data.deviceFp.isBlank()) {
            throw MihoyoApiException(
                data.code,
                "getFp 失败: ${data.msg} (retcode=${resp.retcode}, code=${data.code})"
            )
        }
        data.deviceFp
    }

    suspend fun getBoundGenshinRoles(
        tokens: AccountTokens,
        deviceId: String,
        deviceFp: String,
        saltConfig: SaltConfig
    ): List<GameRoleItem> = withContext(Dispatchers.IO) {
        val cookie = TokenVault.buildWebCookie(tokens).ifBlank { TokenVault.buildStokenCookie(tokens) }
        val req = Request.Builder()
            .url("https://api-takumi.mihoyo.com/binding/api/getUserGameRolesByCookie?game_biz=hk4e_cn")
            .get()
            .applyMiyousheHeaders(
                saltConfig = saltConfig,
                deviceId = deviceId,
                deviceFp = deviceFp,
                cookie = cookie
            )
            .build()
        val resp = executeDecode<UserGameRolesData>(req)
        if (resp.retcode != 0) {
            throw MihoyoApiException(resp.retcode, "查询绑定角色失败: ${resp.message} (${resp.retcode})")
        }
        resp.data?.list.orEmpty()
    }

    suspend fun genGachaAuthKey(
        tokens: AccountTokens,
        uid: String,
        region: String,
        deviceId: String,
        deviceFp: String,
        saltConfig: SaltConfig
    ): GenAuthKeyData = withContext(Dispatchers.IO) {
        if (!tokens.hasStoken()) {
            throw MihoyoApiException(-100, "当前账号缺少 SToken，请先使用米游社扫码登录")
        }
        val uidInt = uid.toIntOrNull()
            ?: throw MihoyoApiException(-1, "UID 格式不正确: $uid")
        val bodyStr = json.encodeToString(
            GenAuthKeyReq(
                authAppId = "webview_gacha",
                gameBiz = "hk4e_cn",
                gameUid = uidInt,
                region = region
            )
        )
        val ds = DynamicSecret.generateDs1(saltConfig.saltLK2)
        val req = Request.Builder()
            .url("https://api-takumi.miyoushe.com/binding/api/genAuthKey")
            .post(NetworkClient.jsonBody(bodyStr))
            .applyMiyousheHeaders(
                saltConfig = saltConfig,
                deviceId = deviceId,
                deviceFp = deviceFp,
                clientType = "5",
                referer = "https://app.mihoyo.com",
                cookie = TokenVault.buildStokenCookie(tokens),
                ds = ds,
                includeAppId = true
            )
            .build()
        val resp = executeDecode<GenAuthKeyData>(req)
        if (resp.retcode != 0) {
            throw MihoyoApiException(
                resp.retcode,
                "签发抽卡 authkey 失败: ${resp.message} (${resp.retcode})"
            )
        }
        resp.data ?: throw MihoyoApiException(-1, "未返回 authkey 数据")
    }

    private inline fun <reified T> executeDecode(request: Request): MihoyoResp<T> {
        val raw = executeRaw(request)
        return json.decodeFromString(raw)
    }

    private fun executeRaw(request: Request): String {
        httpClient.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw MihoyoApiException(resp.code, "网络请求失败: HTTP ${resp.code}")
            }
            return resp.body?.string() ?: throw MihoyoApiException(-1, "服务器响应为空")
        }
    }
}
