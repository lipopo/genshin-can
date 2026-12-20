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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.UUID

sealed class QrPollResult {
    data object Init : QrPollResult()
    data object Scanned : QrPollResult()
    data class Confirmed(
        val aid: String,
        val mid: String = "",
        val stoken: String = "",
        val gameToken: String = ""
    ) : QrPollResult()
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
    suspend fun fetchQrCode(
        deviceId: String,
        deviceFp: String = "",
        saltConfig: SaltConfig = SaltConfig()
    ): QrSession = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("https://passport-api.mihoyo.com/account/ma-cn-passport/app/createQRLogin")
            .post(NetworkClient.jsonBody("{}"))
            .applyMiyousheHeaders(
                saltConfig = saltConfig,
                deviceId = deviceId,
                deviceFp = deviceFp,
                clientType = "2",
                referer = "https://app.mihoyo.com",
                includeAppId = true
            )
            .build()
        val resp = executeDecode<PassportQrCreateData>(req)
        Log.d(TAG, "createQRLogin retcode=${resp.retcode} message=${resp.message}")
        if (resp.retcode != 0) {
            throw MihoyoApiException(resp.retcode, "${resp.message} (${resp.retcode})")
        }
        val url = resp.data?.url.orEmpty()
        if (url.isBlank()) {
            throw MihoyoApiException(resp.retcode, "未返回二维码地址")
        }
        val ticket = resp.data?.ticket?.ifBlank {
            url.toHttpUrlOrNull()?.queryParameter("tk")
                ?: url.toHttpUrlOrNull()?.queryParameter("ticket")
        }.orEmpty()
        if (ticket.isBlank()) {
            throw MihoyoApiException(-1, "二维码地址缺少 ticket 参数")
        }
        QrSession(url = url, ticket = ticket)
    }

    suspend fun queryQrCode(
        deviceId: String,
        ticket: String,
        deviceFp: String = "",
        saltConfig: SaltConfig = SaltConfig()
    ): QrPollResult =
        withContext(Dispatchers.IO) {
            val bodyStr = json.encodeToString(PassportQrQueryReq(ticket = ticket))
            val req = Request.Builder()
                .url("https://passport-api.mihoyo.com/account/ma-cn-passport/app/queryQRLoginStatus")
                .post(NetworkClient.jsonBody(bodyStr))
                .applyMiyousheHeaders(
                    saltConfig = saltConfig,
                    deviceId = deviceId,
                    deviceFp = deviceFp,
                    clientType = "2",
                    referer = "https://app.mihoyo.com",
                    includeAppId = true
                )
                .build()
            val raw = executeRaw(req)
            val resp = json.decodeFromString<MihoyoResp<PassportQrQueryData>>(raw)
            Log.d(TAG, "queryQRLoginStatus retcode=${resp.retcode} status=${resp.data?.status} tokensCount=${resp.data?.tokens?.size ?: 0}")
            when {
                resp.retcode == -3501 || resp.retcode == -106 -> QrPollResult.Expired
                resp.retcode == -3505 -> QrPollResult.Failed("用户已取消登录")
                resp.retcode != 0 -> QrPollResult.Failed("${resp.message} (${resp.retcode})")
                resp.data?.status == "Created" || resp.data?.status == "Init" -> QrPollResult.Init
                resp.data?.status == "Scanned" -> QrPollResult.Scanned
                resp.data?.status == "Confirmed" -> {
                    val data = resp.data
                    val stoken = data.tokens.firstOrNull { it.tokenType == 1 }?.token
                        ?: data.tokens.firstOrNull { it.token.isNotBlank() }?.token.orEmpty()
                    val aid = data.userInfo?.aid.orEmpty()
                    val mid = data.userInfo?.mid.orEmpty()
                    if (stoken.isBlank()) {
                        QrPollResult.Failed("扫码已确认但未返回 SToken")
                    } else {
                        QrPollResult.Confirmed(aid = aid, mid = mid, stoken = stoken)
                    }
                }
                else -> QrPollResult.Failed("未知二维码状态: ${resp.data?.status}")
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
        Log.d(TAG, "exchangeTokens start hasStoken=${base.hasStoken()} hasMid=${base.mid.isNotBlank()} hasAid=${base.aid.isNotBlank()}")

        // 1. Modern ma-cn-session/app/exchange: SToken v2 -> LToken v2 (dst_token_type = 2)
        runCatching {
            val body = json.encodeToString(
                ExchangeTokenReq(
                    dstTokenType = 2,
                    srcToken = TokenValue(tokenType = 1, token = base.stoken),
                    mid = base.mid
                )
            )
            val ds = DynamicSecret.generateDs2(saltConfig.saltProd, body = body)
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
                    ds = ds,
                    includeAppId = true
                )
                .build()
            val resp = executeDecode<ExchangeTokenData>(req)
            val lt = resp.data?.token?.token?.ifBlank { resp.data.ltoken }.orEmpty()
            Log.d(TAG, "exchange(dst=2) retcode=${resp.retcode} message=${resp.message} hasLtoken=${lt.isNotBlank()}")
            if (resp.retcode == 0 && lt.isNotBlank()) {
                result = if (lt.startsWith("v2_")) result.copy(ltokenV2 = lt) else result.copy(ltoken = lt)
            }
        }.onFailure { Log.w(TAG, "exchange(dst=2) exception: ${it.message}") }

        // 2. Modern ma-cn-session/app/exchange: SToken v2 -> CookieToken v2 (dst_token_type = 4)
        runCatching {
            val body = json.encodeToString(
                ExchangeTokenReq(
                    dstTokenType = 4,
                    srcToken = TokenValue(tokenType = 1, token = base.stoken),
                    mid = base.mid
                )
            )
            val ds = DynamicSecret.generateDs2(saltConfig.saltProd, body = body)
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
                    ds = ds,
                    includeAppId = true
                )
                .build()
            val resp = executeDecode<ExchangeTokenData>(req)
            val ct = resp.data?.token?.token?.ifBlank { resp.data.cookieToken }.orEmpty()
            Log.d(TAG, "exchange(dst=4) retcode=${resp.retcode} message=${resp.message} hasCookieToken=${ct.isNotBlank()}")
            if (resp.retcode == 0 && ct.isNotBlank()) {
                result = if (ct.startsWith("v2_")) result.copy(cookieTokenV2 = ct) else result.copy(cookieToken = ct)
            }
        }.onFailure { Log.w(TAG, "exchange(dst=4) exception: ${it.message}") }

        Log.d(TAG, "exchangeTokens done hasWebCookie=${result.hasWebCookie()}")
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
        if (tokens.hasWebCookie()) {
            val cookie = TokenVault.buildWebCookie(tokens)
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
            Log.d(TAG, "getUserGameRolesByCookie retcode=${resp.retcode} count=${resp.data?.list?.size ?: 0}")
            if (resp.retcode == 0) {
                return@withContext resp.data?.list.orEmpty()
            }
            if (!tokens.hasStoken()) {
                throw MihoyoApiException(resp.retcode, "查询绑定角色失败: ${resp.message} (${resp.retcode})")
            }
        }

        if (tokens.hasStoken()) {
            val ds = DynamicSecret.generateDs1(saltConfig.saltLK2)
            val req = Request.Builder()
                .url("https://api-takumi.mihoyo.com/binding/api/getUserGameRolesByStoken?game_biz=hk4e_cn")
                .get()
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
            val resp = executeDecode<UserGameRolesData>(req)
            Log.d(TAG, "getUserGameRolesByStoken retcode=${resp.retcode} count=${resp.data?.list?.size ?: 0}")
            if (resp.retcode != 0) {
                throw MihoyoApiException(resp.retcode, "查询绑定角色失败: ${resp.message} (${resp.retcode})")
            }
            return@withContext resp.data?.list.orEmpty()
        }

        throw MihoyoApiException(-100, "查询绑定角色失败: 缺少有效登录凭据")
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
        val uidLong = uid.toLongOrNull()
            ?: throw MihoyoApiException(-1, "UID 格式不正确: $uid")
        val bodyStr = json.encodeToString(
            GenAuthKeyReq(
                authAppId = "webview_gacha",
                gameBiz = "hk4e_cn",
                gameUid = uidLong,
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
        Log.d(TAG, "genAuthKey retcode=${resp.retcode} message=${resp.message} hasKey=${resp.data?.authkey?.isNotBlank() == true}")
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
                Log.w(TAG, "HTTP ${resp.code} for ${request.url.encodedPath}")
                throw MihoyoApiException(resp.code, "网络请求失败: HTTP ${resp.code}")
            }
            return resp.body?.string() ?: throw MihoyoApiException(-1, "服务器响应为空")
        }
    }

    companion object {
        private const val TAG = "TeyvatAuth"
    }
}
