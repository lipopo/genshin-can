package com.teyvat.companion.core.shizuku

import android.graphics.Bitmap
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Lightweight local loopback bridge (`127.0.0.1:27199`) that runs inside ADB Shell / Shizuku
 * `app_process` so external vision-action agents can drive [UhidVirtualGamepad] with <1ms latency
 * while keeping `/dev/uhid` registered continuously across frames.
 */
object UhidGamepadBridge {

    @JvmStatic
    fun main(args: Array<String>) {
        val port = args.firstOrNull()?.toIntOrNull() ?: 27199
        val gamepad = UhidVirtualGamepad()
        try {
            gamepad.connect()
            println("UHID_GAMEPAD_READY port=$port")
            System.out.flush()
        } catch (t: Throwable) {
            System.err.println("UHID_GAMEPAD_FAILED: ${t.message}")
            t.printStackTrace(System.err)
            return
        }

        val server = ServerSocket(port, 4, InetAddress.getByName("127.0.0.1"))
        Runtime.getRuntime().addShutdownHook(Thread {
            runCatching { gamepad.disconnect() }
            runCatching { server.close() }
        })

        var keepRunning = true
        while (keepRunning) {
            val client = try {
                server.accept()
            } catch (_: Throwable) {
                break
            }
            client.use { sock ->
                val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                val writer = PrintWriter(sock.getOutputStream(), true)
                while (true) {
                    val line = reader.readLine() ?: break
                    val trimmed = line.trim()
                    if (trimmed.isEmpty()) continue
                    val parts = trimmed.split(Regex("\\s+"))
                    val cmd = parts[0].lowercase(Locale.US)
                    val response = try {
                        when (cmd) {
                            "ping" -> "OK pong connected=${gamepad.isConnected}"
                            "reset" -> {
                                gamepad.reset()
                                "OK reset"
                            }
                            "state" -> {
                                val lx = parts.getOrNull(1)?.toFloatOrNull() ?: 0f
                                val ly = parts.getOrNull(2)?.toFloatOrNull() ?: 0f
                                val rx = parts.getOrNull(3)?.toFloatOrNull() ?: 0f
                                val ry = parts.getOrNull(4)?.toFloatOrNull() ?: 0f
                                val lt = parts.getOrNull(5)?.toFloatOrNull() ?: 0f
                                val rt = parts.getOrNull(6)?.toFloatOrNull() ?: 0f
                                val dpad = parts.getOrNull(7)?.toIntOrNull() ?: 0
                                val btns = parts.getOrNull(8)?.toIntOrNull() ?: 0
                                gamepad.setState(lx, ly, rx, ry, lt, rt, dpad, btns)
                                "OK state"
                            }
                            "tap" -> {
                                val btnName = parts.getOrNull(1)?.uppercase(Locale.US).orEmpty()
                                val holdMs = parts.getOrNull(2)?.toLongOrNull()?.coerceIn(30L, 3000L) ?: 130L
                                performTap(gamepad, btnName, holdMs)
                                "OK tap $btnName ${holdMs}ms"
                            }
                            "move" -> {
                                // move lx ly rx ry sprint(0/1) durationMs [btnName]
                                val lx = parts.getOrNull(1)?.toFloatOrNull() ?: 0f
                                val ly = parts.getOrNull(2)?.toFloatOrNull() ?: 0f
                                val rx = parts.getOrNull(3)?.toFloatOrNull() ?: 0f
                                val ry = parts.getOrNull(4)?.toFloatOrNull() ?: 0f
                                val sprint = (parts.getOrNull(5)?.toIntOrNull() ?: 0) != 0
                                val durationMs = parts.getOrNull(6)?.toLongOrNull()?.coerceIn(50L, 15_000L) ?: 1000L
                                val extraBtn = parts.getOrNull(7)?.uppercase(Locale.US).orEmpty()
                                val extraMask = buttonNameToMask(extraBtn)
                                // Start moving first, then pulse RB sprint if requested
                                val baseMask = extraMask
                                gamepad.setState(lx, ly, rx, ry, 0f, 0f, 0, baseMask)
                                if (sprint) {
                                    Thread.sleep(60)
                                    // Hold RB (sprint/dash in Genshin controller layout)
                                    gamepad.setState(lx, ly, rx, ry, 0f, 0f, 0, baseMask or UhidVirtualGamepad.BTN_RB)
                                    val remain = (durationMs - 60L).coerceAtLeast(40L)
                                    Thread.sleep(remain)
                                } else {
                                    Thread.sleep(durationMs)
                                }
                                gamepad.reset()
                                "OK move lx=$lx ly=$ly rx=$rx ry=$ry sprint=$sprint ${durationMs}ms"
                            }
                            "cap" -> {
                                val outPath = parts.getOrNull(1) ?: "/data/local/tmp/pad_frame.jpg"
                                val maxWidth = parts.getOrNull(2)?.toIntOrNull()?.coerceIn(320, 1920) ?: 1280
                                val quality = parts.getOrNull(3)?.toIntOrNull()?.coerceIn(40, 95) ?: 82
                                val t0 = System.currentTimeMillis()
                                val bytes = captureFastJpeg(maxWidth, quality)
                                File(outPath).writeBytes(bytes)
                                val elapsed = System.currentTimeMillis() - t0
                                "OK cap $outPath bytes=${bytes.size} ms=$elapsed"
                            }
                            "quit" -> {
                                keepRunning = false
                                "OK quit"
                            }
                            else -> "ERR unknown command: $cmd"
                        }
                    } catch (t: Throwable) {
                        "ERR ${t.javaClass.simpleName}: ${t.message}"
                    }
                    writer.println(response)
                    if (!keepRunning) break
                }
            }
        }
        gamepad.disconnect()
        runCatching { server.close() }
    }

    private fun performTap(gamepad: UhidVirtualGamepad, name: String, holdMs: Long) {
        when (name) {
            "LT" -> {
                gamepad.setState(lt = 1f)
                Thread.sleep(holdMs)
                gamepad.reset()
            }
            "RT" -> {
                gamepad.setState(rt = 1f)
                Thread.sleep(holdMs)
                gamepad.reset()
            }
            "UP", "DPAD_UP" -> {
                gamepad.setState(dpad = UhidVirtualGamepad.DPAD_UP)
                Thread.sleep(holdMs)
                gamepad.reset()
            }
            "RIGHT", "DPAD_RIGHT" -> {
                gamepad.setState(dpad = UhidVirtualGamepad.DPAD_RIGHT)
                Thread.sleep(holdMs)
                gamepad.reset()
            }
            "DOWN", "DPAD_DOWN" -> {
                gamepad.setState(dpad = UhidVirtualGamepad.DPAD_DOWN)
                Thread.sleep(holdMs)
                gamepad.reset()
            }
            "LEFT", "DPAD_LEFT" -> {
                gamepad.setState(dpad = UhidVirtualGamepad.DPAD_LEFT)
                Thread.sleep(holdMs)
                gamepad.reset()
            }
            else -> {
                val mask = buttonNameToMask(name)
                if (mask == 0) error("Unknown button: $name")
                gamepad.setState(buttonsMask = mask)
                Thread.sleep(holdMs)
                gamepad.reset()
            }
        }
    }

    private fun buttonNameToMask(name: String): Int = when (name) {
        "A" -> UhidVirtualGamepad.BTN_A
        "B" -> UhidVirtualGamepad.BTN_B
        "X" -> UhidVirtualGamepad.BTN_X
        "Y" -> UhidVirtualGamepad.BTN_Y
        "LB", "L1" -> UhidVirtualGamepad.BTN_LB
        "RB", "R1" -> UhidVirtualGamepad.BTN_RB
        "START", "MENU" -> UhidVirtualGamepad.BTN_START
        "SELECT", "VIEW", "BACK" -> UhidVirtualGamepad.BTN_SELECT
        "L3" -> UhidVirtualGamepad.BTN_L3
        "R3" -> UhidVirtualGamepad.BTN_R3
        "MODE", "XBOX" -> UhidVirtualGamepad.BTN_MODE
        else -> 0
    }

    private fun captureFastJpeg(maxWidth: Int, quality: Int): ByteArray {
        val process = ProcessBuilder("/system/bin/screencap").start()
        val raw = process.inputStream.use { it.readBytes() }
        process.waitFor(5, TimeUnit.SECONDS)
        if (raw.size < 16) error("Empty screencap")
        val hdr = ByteBuffer.wrap(raw, 0, 12).order(ByteOrder.LITTLE_ENDIAN)
        val w = hdr.int
        val h = hdr.int
        val pixelBytes = w * h * 4
        val headerOffset = when {
            raw.size >= 16 + pixelBytes -> 16
            raw.size >= 12 + pixelBytes -> 12
            else -> error("Unexpected raw screencap size=${raw.size} for ${w}x${h}")
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(ByteBuffer.wrap(raw, headerOffset, pixelBytes))
        val scaled = if (w > maxWidth) {
            val dstH = (h.toLong() * maxWidth / w).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(bmp, maxWidth, dstH, true).also {
                if (it !== bmp) bmp.recycle()
            }
        } else {
            bmp
        }
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
        scaled.recycle()
        return out.toByteArray()
    }
}
