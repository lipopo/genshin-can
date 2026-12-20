package com.teyvat.companion

import com.teyvat.companion.core.crypto.DynamicSecret
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DynamicSecretTest {

    @Test
    fun ds1MatchesReferenceMd5() {
        val salt = "ZSHlXeQUBis52qD1kEgKt5lUYed4b7Bb"
        val t = 1700000000L
        val r = "Ab12Cd"
        val expectedHash = DynamicSecret.md5Hex("salt=$salt&t=$t&r=$r")
        val actual = DynamicSecret.generateDs1(salt = salt, timestampSec = t, randomStr = r)
        assertEquals("$t,$r,$expectedHash", actual)
        assertEquals(32, expectedHash.length)
        assertTrue(expectedHash.all { it in '0'..'9' || it in 'a'..'f' })
    }

    @Test
    fun ds2SortsQueryParametersLexicographically() {
        val sorted = DynamicSecret.sortQuery("?server=cn_gf01&role_id=123456789&schedule_type=1")
        assertEquals("role_id=123456789&schedule_type=1&server=cn_gf01", sorted)

        val salt = "xV8v4Qu54lUKrEYFZkJhB8cuOh9Asafs"
        val t = 1703331929L
        val r = 123456
        val ds = DynamicSecret.generateDs2(
            salt = salt,
            body = "",
            query = "server=cn_gf01&role_id=123456789",
            timestampSec = t,
            randomInt = r
        )
        val expectedHash = DynamicSecret.md5Hex(
            "salt=$salt&t=$t&r=$r&b=&q=role_id=123456789&server=cn_gf01"
        )
        assertEquals("$t,$r,$expectedHash", ds)
    }

    @Test
    fun ds2Replaces100000With642367() {
        val salt = "xV8v4Qu54lUKrEYFZkJhB8cuOh9Asafs"
        val t = 1700000001L
        val body = """{"role_id":"100000001","server":"cn_gf01"}"""
        val ds = DynamicSecret.generateDs2(
            salt = salt,
            body = body,
            query = "",
            timestampSec = t,
            randomInt = 100000
        )
        val expectedHash = DynamicSecret.md5Hex("salt=$salt&t=$t&r=642367&b=$body&q=")
        assertEquals("$t,642367,$expectedHash", ds)
    }
}
