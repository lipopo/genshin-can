package com.teyvat.companion.core.shizuku

import android.content.Context
import android.graphics.Bitmap
import android.os.Process
import android.util.Base64
import androidx.annotation.Keep
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Runs inside Shizuku's privileged process (ADB Shell UID 2000 or Root UID 0).
 * Keep constructors intact so Shizuku can instantiate via reflection (v13 Context ctor or no-arg ctor).
 */
class ShizukuShellUserService : IShizukuShellService.Stub {

    @Keep
    constructor()

    @Keep
    @Suppress("UNUSED_PARAMETER")
    constructor(context: Context)

    private val virtualGamepad = UhidVirtualGamepad()

    override fun destroy() {
        runCatching { virtualGamepad.disconnect() }
        exitProcess(0)
    }

    override fun exit() {
        destroy()
    }

    override fun getUid(): Int = Process.myUid()

    override fun execShell(command: String?, timeoutMs: Long): String {
        val cmd = command?.trim().orEmpty()
        if (cmd.isEmpty()) {
            return encodeResult(exitCode = -1, stdout = "", stderr = "Empty command", durationMs = 0L)
        }
        val effectiveTimeout = timeoutMs.coerceIn(1_000L, 120_000L)
        val started = System.currentTimeMillis()
        return try {
            val process = ProcessBuilder("/system/bin/sh", "-c", cmd).start()
            val stdoutBytes = ByteArrayOutputStream()
            val stderrBytes = ByteArrayOutputStream()

            val outThread = Thread {
                copyCapped(process.inputStream, stdoutBytes, MAX_OUTPUT_BYTES)
            }.apply { isDaemon = true; start() }

            val errThread = Thread {
                copyCapped(process.errorStream, stderrBytes, MAX_OUTPUT_BYTES / 2)
            }.apply { isDaemon = true; start() }

            val finished = process.waitFor(effectiveTimeout, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                outThread.join(500)
                errThread.join(500)
                return encodeResult(
                    exitCode = 124,
                    stdout = stdoutBytes.toString(StandardCharsets.UTF_8.name()),
                    stderr = "Command timed out after ${effectiveTimeout}ms",
                    durationMs = System.currentTimeMillis() - started
                )
            }
            outThread.join(1_500)
            errThread.join(1_500)
            encodeResult(
                exitCode = process.exitValue(),
                stdout = stdoutBytes.toString(StandardCharsets.UTF_8.name()),
                stderr = stderrBytes.toString(StandardCharsets.UTF_8.name()),
                durationMs = System.currentTimeMillis() - started
            )
        } catch (t: Throwable) {
            encodeResult(
                exitCode = -1,
                stdout = "",
                stderr = "${t.javaClass.simpleName}: ${t.message.orEmpty()}",
                durationMs = System.currentTimeMillis() - started
            )
        }
    }

    override fun readTextFile(path: String?, maxBytes: Int): String {
        val target = path?.trim()?.let { File(it) } ?: return ""
        if (!target.exists() || !target.isFile || !target.canRead()) return ""
        val cap = maxBytes.coerceIn(1024, MAX_READ_BYTES)
        return try {
            val len = target.length()
            val bytes = if (len <= cap) {
                target.readBytes()
            } else {
                // Read the tail of large cache/log files where the newest URLs live
                java.io.RandomAccessFile(target, "r").use { raf ->
                    raf.seek((len - cap).coerceAtLeast(0L))
                    ByteArray(cap).also { buf ->
                        var offset = 0
                        while (offset < cap) {
                            val n = raf.read(buf, offset, cap - offset)
                            if (n <= 0) break
                            offset += n
                        }
                    }
                }
            }
            String(bytes, StandardCharsets.ISO_8859_1)
        } catch (_: Throwable) {
            ""
        }
    }

    override fun listDir(path: String?): String {
        val dir = path?.trim()?.let { File(it) } ?: return "[]"
        if (!dir.exists() || !dir.isDirectory) return "[]"
        return try {
            val arr = JSONArray()
            dir.listFiles()?.sortedByDescending { it.lastModified() }?.take(200)?.forEach { f ->
                arr.put(
                    JSONObject().apply {
                        put("name", f.name)
                        put("path", f.absolutePath)
                        put("isDir", f.isDirectory)
                        put("size", if (f.isFile) f.length() else 0L)
                        put("lastModified", f.lastModified())
                    }
                )
            }
            arr.toString()
        } catch (_: Throwable) {
            "[]"
        }
    }

    override fun copyFile(srcPath: String?, dstPath: String?): Boolean {
        val src = srcPath?.trim()?.let { File(it) } ?: return false
        val dst = dstPath?.trim()?.let { File(it) } ?: return false
        if (!src.exists() || !src.isFile || !src.canRead()) return false
        return try {
            dst.parentFile?.mkdirs()
            FileInputStream(src).use { input ->
                FileOutputStream(dst).use { output ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                    }
                    output.flush()
                }
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    override fun gamepadConnect(): Boolean {
        return runCatching { virtualGamepad.connect() }.getOrDefault(false)
    }

    override fun gamepadDisconnect() {
        runCatching { virtualGamepad.disconnect() }
    }

    override fun gamepadIsConnected(): Boolean = virtualGamepad.isConnected

    override fun gamepadSetState(
        lx: Float,
        ly: Float,
        rx: Float,
        ry: Float,
        lt: Float,
        rt: Float,
        dpad: Int,
        buttonsMask: Int
    ): Boolean {
        return runCatching {
            virtualGamepad.setState(lx, ly, rx, ry, lt, rt, dpad, buttonsMask)
        }.getOrDefault(false)
    }

    override fun gamepadReset(): Boolean {
        return runCatching { virtualGamepad.reset() }.getOrDefault(false)
    }

    override fun captureScreenBase64Jpeg(maxWidth: Int, quality: Int): String {
        return runCatching {
            val jpeg = captureFastJpeg(maxWidth.coerceIn(320, 1920), quality.coerceIn(40, 95))
            if (jpeg.isEmpty()) "" else Base64.encodeToString(jpeg, Base64.NO_WRAP)
        }.getOrDefault("")
    }

    @Volatile
    private var cachedPrimaryDisplayId: String? = null

    private fun resolvePrimaryDisplayId(): String? {
        cachedPrimaryDisplayId?.let { return it }
        val resolved = runCatching {
            val proc = ProcessBuilder("/system/bin/dumpsys", "SurfaceFlinger", "--display-id").start()
            val out = proc.inputStream.bufferedReader().use { it.readText() }
            proc.waitFor(2, TimeUnit.SECONDS)
            // Prefer explicit HWC display 0 (built-in screen), never external HDMI/DP displays!
            Regex("""Display\s+(\d+)\s+\(HWC display 0\)""").find(out)?.groupValues?.getOrNull(1)
                ?: Regex("""Display\s+(\d+)\b""").find(out)?.groupValues?.getOrNull(1)
        }.getOrNull()
        if (!resolved.isNullOrBlank()) {
            cachedPrimaryDisplayId = resolved
        }
        return resolved
    }

    internal fun captureFastJpeg(maxWidth: Int, quality: Int): ByteArray {
        val primaryId = resolvePrimaryDisplayId()
        val cmd = if (!primaryId.isNullOrBlank()) {
            listOf("/system/bin/screencap", "-d", primaryId)
        } else {
            listOf("/system/bin/screencap")
        }
        val process = ProcessBuilder(cmd).start()
        val raw = process.inputStream.use { it.readBytes() }
        process.waitFor(5, TimeUnit.SECONDS)
        if (raw.size < 16) return ByteArray(0)
        val hdr = ByteBuffer.wrap(raw, 0, 12).order(ByteOrder.LITTLE_ENDIAN)
        val w = hdr.int
        val h = hdr.int
        if (w <= 0 || h <= 0) return ByteArray(0)
        val pixelBytes = w * h * 4
        // Android screencap raw header is 12 bytes (Android <=13) or 16 bytes (Android 14+ with colorSpace)
        val headerOffset = when {
            raw.size >= 16 + pixelBytes -> 16
            raw.size >= 12 + pixelBytes -> 12
            else -> return ByteArray(0)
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

    private fun copyCapped(input: java.io.InputStream, out: ByteArrayOutputStream, maxBytes: Int) {
        try {
            val buf = ByteArray(4096)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                val allowed = (maxBytes - total).coerceAtLeast(0)
                if (allowed > 0) {
                    out.write(buf, 0, minOf(n, allowed))
                    total += minOf(n, allowed)
                }
            }
        } catch (_: Throwable) {
            // Stream closed on process termination
        }
    }

    private fun encodeResult(exitCode: Int, stdout: String, stderr: String, durationMs: Long): String {
        return JSONObject().apply {
            put("exitCode", exitCode)
            put("stdout", stdout)
            put("stderr", stderr)
            put("durationMs", durationMs)
        }.toString()
    }

    companion object {
        private const val MAX_OUTPUT_BYTES = 180 * 1024
        private const val MAX_READ_BYTES = 400 * 1024
    }
}
