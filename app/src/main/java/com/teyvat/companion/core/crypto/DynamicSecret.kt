package com.teyvat.companion.core.crypto

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Dynamic Secret (DS) generator for miHoYo / HoYoLAB APIs.
 *
 * - DS1 (client_type 2/4/LK2/K2): md5("salt={salt}&t={t}&r={6-alnum}")
 * - DS2 (client_type 5/4X/6X): md5("salt={salt}&t={t}&r={100001..200000}&b={body}&q={sortedQuery}")
 */
object DynamicSecret {
    private const val ALPHANUMERIC = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
    private val secureRandom = SecureRandom()

    fun generateDs1(
        salt: String,
        timestampSec: Long = System.currentTimeMillis() / 1000L,
        randomStr: String = randomAlphanumeric(6)
    ): String {
        val raw = "salt=$salt&t=$timestampSec&r=$randomStr"
        val hash = md5Hex(raw)
        return "$timestampSec,$randomStr,$hash"
    }

    fun generateDs2(
        salt: String,
        body: String = "",
        query: String = "",
        timestampSec: Long = System.currentTimeMillis() / 1000L,
        randomInt: Int = secureRandom.nextInt(100001) + 100000
    ): String {
        val r = if (randomInt == 100000) 642367 else randomInt
        val sortedQuery = sortQuery(query)
        val raw = "salt=$salt&t=$timestampSec&r=$r&b=$body&q=$sortedQuery"
        val hash = md5Hex(raw)
        return "$timestampSec,$r,$hash"
    }

    fun sortQuery(query: String): String {
        if (query.isBlank()) return ""
        return query
            .removePrefix("?")
            .split("&")
            .filter { it.isNotBlank() }
            .sorted()
            .joinToString("&")
    }

    fun md5Hex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            if (v < 16) sb.append('0')
            sb.append(v.toString(16))
        }
        return sb.toString()
    }

    private fun randomAlphanumeric(length: Int): String {
        val chars = CharArray(length) { ALPHANUMERIC[secureRandom.nextInt(ALPHANUMERIC.length)] }
        return String(chars)
    }
}
