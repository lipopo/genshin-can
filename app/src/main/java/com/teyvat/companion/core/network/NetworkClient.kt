package com.teyvat.companion.core.network

import com.teyvat.companion.core.crypto.SaltConfig
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

object NetworkClient {
    val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    @OptIn(ExperimentalSerializationApi::class)
    val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        encodeDefaults = true
        explicitNulls = false
    }

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    fun jsonBody(content: String): RequestBody = content.toRequestBody(JSON_MEDIA_TYPE)

    fun Request.Builder.applyMiyousheHeaders(
        saltConfig: SaltConfig,
        deviceId: String,
        deviceFp: String = "",
        clientType: String = "5",
        referer: String = "https://webstatic.mihoyo.com",
        cookie: String = "",
        ds: String = "",
        includeAppId: Boolean = false
    ): Request.Builder {
        header(
            "User-Agent",
            "Mozilla/5.0 (Linux; Android 14; Pixel 8 Build/AP1A.240305.019; wv) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/123.0.0.0 " +
                "Mobile Safari/537.36 miHoYoBBS/${saltConfig.appVersion}"
        )
        header("X-Requested-With", "com.mihoyo.hyperion")
        header("x-rpc-app_version", saltConfig.appVersion)
        header("x-rpc-client_type", clientType)
        header("x-rpc-device_id", deviceId)
        header("x-rpc-sys_version", "14")
        header("x-rpc-channel", "miyousheluodi")
        header("x-rpc-device_name", "Pixel 8")
        header("x-rpc-device_model", "Pixel 8")
        if (deviceFp.isNotBlank()) {
            header("x-rpc-device_fp", deviceFp)
        }
        if (includeAppId) {
            header("x-rpc-app_id", saltConfig.mihoyoAppId)
        }
        if (referer.isNotBlank()) {
            header("Referer", referer)
            val origin = referer.trimEnd('/')
            header("Origin", origin)
        }
        if (cookie.isNotBlank()) {
            header("Cookie", cookie)
        }
        if (ds.isNotBlank()) {
            header("DS", ds)
        }
        return this
    }
}
