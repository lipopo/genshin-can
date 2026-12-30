package com.teyvat.companion.core.shizuku

import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream
import kotlin.math.abs
import kotlin.math.floor

/** 4 units per sample. Keep just one 3x3 tile window decompressed on the device. */
internal class GatherAtlas(private val data: ByteArray) {
    private val input = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    private val ox = input.int
    private val oy = input.int
    private val count = input.int
    private val chunks = HashMap<Pair<Int,Int>, Pair<Int,Int>>()
    private var last: MinimapLocalizer? = null
    private var overview: WorldMapRegistration? = null

    init {
        require(count in 1..4096)
        var pos = 12 + 8*count
        repeat(count) {
            val key = input.short.toInt() to input.short.toInt()
            val len = input.int
            require(len in 1..200000 && pos + len <= data.size)
            chunks[key] = pos to len
            pos += len
        }
        require(pos == data.size)
    }

    /** One 32-unit preview for cold starts. Only the subsequent full-resolution fix is usable. */
    @Synchronized
    fun recover(base: MinimapLocalizer, pixels: IntArray, width: Int, height: Int): MapFix? {
        val left = chunks.keys.minOf { it.first }
        val top = chunks.keys.minOf { it.second }
        val w = (chunks.keys.maxOf { it.first } - left + 1) * 32
        val h = (chunks.keys.maxOf { it.second } - top + 1) * 32
        val x = left*1024 - ox
        val y = top*1024 - oy
        require(w in 1..2048 && h in 1..2048)
        val coarse = overview ?: run {
            val r = FloatArray(w*h)
            val g = FloatArray(w*h)
            val b = FloatArray(w*h)
            for ((key, span) in chunks) {
                val bytes = inflate(span.first, span.second)
                val start = (key.first-left)*32 + (key.second-top)*32*w
                for (j in 0..31) for (i in 0..31)
                    unpack(bytes, (j*256+i)*8, start+j*w+i, r, g, b)
            }
            base.fillOverview(x,y,w,r,g,b)
            WorldMapRegistration(w,h,r,g,b,x.toFloat(),y.toFloat(),32f).also { overview = it }
        }
        val center = NavPoint((x+w*16).toFloat(), (y+h*16).toFloat())
        val seed = coarse.locate(pixels, width, height, center, radius = maxOf(w,h)*16f) ?: return null
        return base.region(seed.center).worldMap.locate(pixels, width, height, seed.center, radius = 160f)
            ?.takeIf { it.score >= .69f }
    }

    private fun inflate(at: Int, len: Int) =
        GZIPInputStream(ByteArrayInputStream(data,at,len)).use { it.readBytes() }
            .also { check(it.size == 131072) }

    private fun unpack(bytes: ByteArray, k: Int, index: Int, r: FloatArray, g: FloatArray, b: FloatArray) {
        val v = (bytes[2*k].toInt() and 255) or ((bytes[2*k+1].toInt() and 255) shl 8)
        r[index] = ((v shr 11)*8).toFloat()
        g[index] = ((v shr 5 and 63)*4).toFloat()
        b[index] = ((v and 31)*8).toFloat()
    }

    @Synchronized
    fun around(p: NavPoint, base: MinimapLocalizer): MinimapLocalizer {
        val col = floor((p.x+ox)/1024).toInt()
        val row = floor((p.y+oy)/1024).toInt()
        last?.let {
            if (abs(p.x-it.minX-1536)<700 && abs(p.y-it.minY-1536)<700) return it
        }
        if (col to row !in chunks) return base
        val w = 768
        val r = FloatArray(w*w)
        val g = FloatArray(w*w)
        val b = FloatArray(w*w)
        for (j in 0..2) for (i in 0..2) {
            val (at, len) = chunks[col+i-1 to row+j-1] ?: continue
            val bytes = inflate(at,len)
            for (k in 0 until 65536) {
                val index = (j*256+k/256)*w+i*256+k%256
                unpack(bytes, k, index, r, g, b)
            }
        }
        return MinimapLocalizer(w,w,r,g,b, ((col-1)*1024-ox).toFloat(),
            ((row-1)*1024-oy).toFloat()).also { last = it }
    }
}
