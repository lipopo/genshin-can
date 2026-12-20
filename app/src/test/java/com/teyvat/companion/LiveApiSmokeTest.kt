package com.teyvat.companion

import com.teyvat.companion.core.network.NetworkClient
import com.teyvat.companion.data.api.PassportService
import com.teyvat.companion.data.api.QrPollResult
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.util.UUID

class LiveApiSmokeTest {

    private fun requireLiveEnabled() {
        Assume.assumeTrue(
            "Set -DrunLiveApiTests=true to run live API tests",
            System.getProperty("runLiveApiTests") == "true"
        )
    }

    @Test
    fun liveQrFetchAndQueryReturnsInit() = runBlocking {
        requireLiveEnabled()
        val service = PassportService(NetworkClient.httpClient, NetworkClient.json)
        val deviceId = UUID.randomUUID().toString().lowercase()

        val session = service.fetchQrCode(deviceId)
        println("QR fetch url=${session.url} ticketLen=${session.ticket.length}")
        assertTrue("QR URL should start with https://", session.url.startsWith("https://"))
        assertTrue("QR ticket should be non-blank", session.ticket.isNotBlank())

        val poll = service.queryQrCode(deviceId, session.ticket)
        println("QR poll result=$poll")
        assertEquals(QrPollResult.Init, poll)
    }

    @Test
    fun liveDeviceFpFetchReturnsNonBlank() = runBlocking {
        requireLiveEnabled()
        val service = PassportService(NetworkClient.httpClient, NetworkClient.json)
        val deviceId = UUID.randomUUID().toString().lowercase()

        val fp = service.fetchDeviceFp(deviceId)
        println("Device FP=$fp")
        assertTrue("device_fp should be non-blank, got: '$fp'", fp.isNotBlank())
        assertTrue("device_fp should not echo placeholder", fp != "38d7efe8b7f79")
    }

    @Test
    fun liveEnkaMetadataResolution() {
        requireLiveEnabled()
        val charsUrl = "https://raw.githubusercontent.com/EnkaNetwork/API-docs/master/store/characters.json"
        val locUrl = "https://raw.githubusercontent.com/EnkaNetwork/API-docs/master/store/loc.json"

        val charsRaw = NetworkClient.httpClient.newCall(Request.Builder().url(charsUrl).get().build())
            .execute().use { resp ->
                assertTrue("characters.json HTTP ${resp.code}", resp.isSuccessful)
                resp.body!!.string()
            }
        val locRaw = NetworkClient.httpClient.newCall(Request.Builder().url(locUrl).get().build())
            .execute().use { resp ->
                assertTrue("loc.json HTTP ${resp.code}", resp.isSuccessful)
                resp.body!!.string()
            }

        val charsObj = NetworkClient.json.parseToJsonElement(charsRaw).jsonObject
        val locRoot = NetworkClient.json.parseToJsonElement(locRaw).jsonObject
        val locObj = (locRoot["zh-cn"] ?: locRoot["zh-CN"])!!.jsonObject

        val furinaHash = charsObj["10000089"]!!.jsonObject["NameTextMapHash"]!!.jsonPrimitive.content
        val ayakaHash = charsObj["10000002"]!!.jsonObject["NameTextMapHash"]!!.jsonPrimitive.content
        val furinaName = locObj[furinaHash]?.jsonPrimitive?.content
        val ayakaName = locObj[ayakaHash]?.jsonPrimitive?.content
        println("Resolved Enka names: 10000089=$furinaName, 10000002=$ayakaName")

        assertEquals("芙宁娜", furinaName)
        assertEquals("神里绫华", ayakaName)
    }
}
