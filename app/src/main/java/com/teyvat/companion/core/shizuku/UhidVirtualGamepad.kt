package com.teyvat.companion.core.shizuku

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Pure-Kotlin Linux `/dev/uhid` virtual Xbox One S Wireless Controller (VID 0x045e, PID 0x02fd).
 *
 * Works WITHOUT root on Android 12+ when executed inside a Shizuku / ADB Shell (UID 2000) process
 * that carries the `uhid` (3011) supplementary group. Uses plain `read`/`write` on `/dev/uhid`
 * with zero JNI/NDK dependencies, and maps 1:1 to Android's built-in `Vendor_045e_Product_02fd.kl`.
 */
class UhidVirtualGamepad {

    private val lock = Any()
    private val running = AtomicBoolean(false)
    @Volatile
    private var fd: FileDescriptor? = null
    private var readerThread: Thread? = null

    val isConnected: Boolean
        get() = running.get() && fd != null

    /**
     * Opens `/dev/uhid` and registers a kernel HID Xbox Wireless Controller.
     * Safe to call repeatedly; returns true if already connected or newly registered.
     */
    fun connect(): Boolean = synchronized(lock) {
        if (isConnected) return true
        var opened: FileDescriptor? = null
        try {
            opened = Os.open(UHID_PATH, OsConstants.O_RDWR or OsConstants.O_NONBLOCK, 0)
            val createEvent = buildCreate2Event()
            writeFully(opened, createEvent)
            fd = opened
            running.set(true)
            readerThread = Thread({ drainKernelEvents(opened) }, "teyvat-uhid-reader").apply {
                isDaemon = true
                start()
            }
            // Wait briefly for kernel hid-generic probe + EventHub registration, then send neutral frame
            Thread.sleep(180)
            sendStateLocked(0f, 0f, 0f, 0f, 0f, 0f, DPAD_CENTER, 0)
            true
        } catch (t: Throwable) {
            running.set(false)
            fd = null
            if (opened != null) {
                runCatching { Os.close(opened) }
            }
            throw RuntimeException("UHID 虚拟手柄注册失败 (${t.javaClass.simpleName}: ${t.message})", t)
        }
    }

    /**
     * Sends a neutral frame and destroys the virtual UHID controller cleanly.
     */
    fun disconnect() = synchronized(lock) {
        val current = fd ?: return
        running.set(false)
        runCatching { sendStateLocked(0f, 0f, 0f, 0f, 0f, 0f, DPAD_CENTER, 0) }
        runCatching { writeFully(current, buildDestroyEvent()) }
        runCatching { Os.close(current) }
        fd = null
        readerThread = null
    }

    /**
     * Updates the full controller state immediately.
     *
     * @param lx Left stick X in [-1f, 1f] (-1 left, +1 right)
     * @param ly Left stick Y in [-1f, 1f] (-1 up/forward, +1 down/back)
     * @param rx Right stick X in [-1f, 1f] (-1 camera left, +1 camera right)
     * @param ry Right stick Y in [-1f, 1f] (-1 camera up, +1 camera down)
     * @param lt Left trigger in [0f, 1f]
     * @param rt Right trigger in [0f, 1f]
     * @param dpad Hat direction: 0=center, 1=N, 2=NE, 3=E, 4=SE, 5=S, 6=SW, 7=W, 8=NW
     * @param buttonsMask Bitmask of [BTN_A], [BTN_B], [BTN_X], [BTN_Y], [BTN_LB], [BTN_RB],
     *                    [BTN_START], [BTN_SELECT], [BTN_L3], [BTN_R3], [BTN_MODE]
     */
    fun setState(
        lx: Float = 0f,
        ly: Float = 0f,
        rx: Float = 0f,
        ry: Float = 0f,
        lt: Float = 0f,
        rt: Float = 0f,
        dpad: Int = DPAD_CENTER,
        buttonsMask: Int = 0
    ): Boolean = synchronized(lock) {
        if (!isConnected) return false
        sendStateLocked(lx, ly, rx, ry, lt, rt, dpad, buttonsMask)
        true
    }

    fun reset(): Boolean = setState(0f, 0f, 0f, 0f, 0f, 0f, DPAD_CENTER, 0)

    private fun sendStateLocked(
        lx: Float,
        ly: Float,
        rx: Float,
        ry: Float,
        lt: Float,
        rt: Float,
        dpad: Int,
        buttonsMask: Int
    ) {
        val current = fd ?: return
        val report = encodeInputReport(lx, ly, rx, ry, lt, rt, dpad, buttonsMask)
        val event = buildInput2Event(report)
        writeFully(current, event)
    }

    private fun drainKernelEvents(fileDesc: FileDescriptor) {
        val buf = ByteArray(4380)
        while (running.get()) {
            try {
                val n = Os.read(fileDesc, buf, 0, buf.size)
                if (n >= 4) {
                    val type = ByteBuffer.wrap(buf, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
                    if (type == UHID_GET_REPORT && n >= 10) {
                        val reqId = ByteBuffer.wrap(buf, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
                        // Reply EIO (5) for unsupported feature queries so kernel doesn't stall
                        val reply = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).apply {
                            putInt(UHID_GET_REPORT_REPLY)
                            putInt(reqId)
                            putShort(5.toShort()) // EIO
                            putShort(0.toShort())
                        }.array()
                        synchronized(lock) {
                            if (fd === fileDesc) {
                                runCatching { writeFully(fileDesc, reply) }
                            }
                        }
                    } else if (type == UHID_SET_REPORT && n >= 10) {
                        val reqId = ByteBuffer.wrap(buf, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
                        val reply = ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN).apply {
                            putInt(UHID_SET_REPORT_REPLY)
                            putInt(reqId)
                            putShort(0.toShort())
                        }.array()
                        synchronized(lock) {
                            if (fd === fileDesc) {
                                runCatching { writeFully(fileDesc, reply) }
                            }
                        }
                    }
                } else {
                    Thread.sleep(25)
                }
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EAGAIN || e.errno == OsConstants.EINTR) {
                    try {
                        Thread.sleep(25)
                    } catch (_: InterruptedException) {
                        break
                    }
                } else {
                    break
                }
            } catch (_: InterruptedException) {
                break
            } catch (_: Throwable) {
                break
            }
        }
    }

    private fun writeFully(fileDesc: FileDescriptor, data: ByteArray) {
        var offset = 0
        while (offset < data.size) {
            val written = Os.write(fileDesc, data, offset, data.size - offset)
            if (written <= 0) break
            offset += written
        }
    }

    companion object {
        private const val UHID_PATH = "/dev/uhid"

        // Linux UHID event types (<linux/uhid.h>)
        private const val UHID_DESTROY = 1
        private const val UHID_GET_REPORT = 9
        private const val UHID_GET_REPORT_REPLY = 10
        private const val UHID_CREATE2 = 11
        private const val UHID_INPUT2 = 12
        private const val UHID_SET_REPORT = 13
        private const val UHID_SET_REPORT_REPLY = 14

        // Xbox One S Wireless Controller (Model 1708, Bluetooth) -> Android Vendor_045e_Product_02fd.kl
        private const val BUS_BLUETOOTH: Short = 0x0005
        private const val VENDOR_MICROSOFT = 0x045E
        private const val PRODUCT_XBOX_ONE_S_BT = 0x02FD
        private const val VERSION_XBOX_BT = 0x0903

        // Button bitmasks (bits 0..14 -> Bytes 14..15; bit 16 -> Byte 16 AC Back)
        const val BTN_A = 1 shl 0       // Button 1  -> key 304 BUTTON_A
        const val BTN_B = 1 shl 1       // Button 2  -> key 305 BUTTON_B
        const val BTN_X = 1 shl 3       // Button 4  -> key 307 BUTTON_X
        const val BTN_Y = 1 shl 4       // Button 5  -> key 308 BUTTON_Y
        const val BTN_LB = 1 shl 6      // Button 7  -> key 310 BUTTON_L1
        const val BTN_RB = 1 shl 7      // Button 8  -> key 311 BUTTON_R1
        const val BTN_START = 1 shl 11  // Button 12 -> key 315 BUTTON_START
        const val BTN_MODE = 1 shl 12   // Button 13 -> key 316 BUTTON_MODE
        const val BTN_L3 = 1 shl 13     // Button 14 -> key 317 BUTTON_THUMBL
        const val BTN_R3 = 1 shl 14     // Button 15 -> key 318 BUTTON_THUMBR
        const val BTN_SELECT = 1 shl 16 // AC Back   -> key 158 BUTTON_SELECT

        // Hat switch directions (D-Pad)
        const val DPAD_CENTER = 0
        const val DPAD_UP = 1
        const val DPAD_UP_RIGHT = 2
        const val DPAD_RIGHT = 3
        const val DPAD_DOWN_RIGHT = 4
        const val DPAD_DOWN = 5
        const val DPAD_DOWN_LEFT = 6
        const val DPAD_LEFT = 7
        const val DPAD_UP_LEFT = 8

        /**
         * Standard Xbox One S Bluetooth HID Report Descriptor (Report ID 0x01, 17-byte input report).
         */
        internal val XBOX_HID_REPORT_DESCRIPTOR: ByteArray = intArrayOf(
            0x05, 0x01,             // Usage Page (Generic Desktop)
            0x09, 0x05,             // Usage (Game Pad)
            0xA1, 0x01,             // Collection (Application)
            0x85, 0x01,             //   Report ID (1)
            // Left Stick (X, Y) - 16-bit unsigned 0..65535
            0x09, 0x01,             //   Usage (Pointer)
            0xA1, 0x00,             //   Collection (Physical)
            0x09, 0x30,             //     Usage (X)
            0x09, 0x31,             //     Usage (Y)
            0x15, 0x00,             //     Logical Minimum (0)
            0x27, 0xFF, 0xFF, 0x00, 0x00, // Logical Maximum (65535)
            0x95, 0x02,             //     Report Count (2)
            0x75, 0x10,             //     Report Size (16)
            0x81, 0x02,             //     Input (Data, Var, Abs)
            0xC0,                   //   End Collection
            // Right Stick (Z, Rz) - 16-bit unsigned 0..65535
            0x09, 0x01,             //   Usage (Pointer)
            0xA1, 0x00,             //   Collection (Physical)
            0x09, 0x32,             //     Usage (Z)
            0x09, 0x35,             //     Usage (Rz)
            0x15, 0x00,             //     Logical Minimum (0)
            0x27, 0xFF, 0xFF, 0x00, 0x00, // Logical Maximum (65535)
            0x95, 0x02,             //     Report Count (2)
            0x75, 0x10,             //     Report Size (16)
            0x81, 0x02,             //     Input (Data, Var, Abs)
            0xC0,                   //   End Collection
            // Left Trigger (Brake 0xC5) - 10-bit 0..1023 + 6-bit pad
            0x05, 0x02,             //   Usage Page (Simulation Controls)
            0x09, 0xC5,             //   Usage (Brake)
            0x15, 0x00,             //   Logical Minimum (0)
            0x26, 0xFF, 0x03,       //   Logical Maximum (1023)
            0x95, 0x01,             //   Report Count (1)
            0x75, 0x0A,             //   Report Size (10)
            0x81, 0x02,             //   Input (Data, Var, Abs)
            0x15, 0x00,             //   Logical Minimum (0)
            0x25, 0x00,             //   Logical Maximum (0)
            0x75, 0x06,             //   Report Size (6)
            0x95, 0x01,             //   Report Count (1)
            0x81, 0x03,             //   Input (Const, Var, Abs)
            // Right Trigger (Accelerator 0xC4) - 10-bit 0..1023 + 6-bit pad
            0x05, 0x02,             //   Usage Page (Simulation Controls)
            0x09, 0xC4,             //   Usage (Accelerator)
            0x15, 0x00,             //   Logical Minimum (0)
            0x26, 0xFF, 0x03,       //   Logical Maximum (1023)
            0x95, 0x01,             //   Report Count (1)
            0x75, 0x0A,             //   Report Size (10)
            0x81, 0x02,             //   Input (Data, Var, Abs)
            0x15, 0x00,             //   Logical Minimum (0)
            0x25, 0x00,             //   Logical Maximum (0)
            0x75, 0x06,             //   Report Size (6)
            0x95, 0x01,             //   Report Count (1)
            0x81, 0x03,             //   Input (Const, Var, Abs)
            // Hat Switch (D-Pad) - 4-bit 1..8 (null=0) + 4-bit pad
            0x05, 0x01,             //   Usage Page (Generic Desktop)
            0x09, 0x39,             //   Usage (Hat switch)
            0x15, 0x01,             //   Logical Minimum (1)
            0x25, 0x08,             //   Logical Maximum (8)
            0x35, 0x00,             //   Physical Minimum (0)
            0x46, 0x3B, 0x01,       //   Physical Maximum (315)
            0x66, 0x14, 0x00,       //   Unit (Eng Rot: Angular Pos)
            0x75, 0x04,             //   Report Size (4)
            0x95, 0x01,             //   Report Count (1)
            0x81, 0x42,             //   Input (Data, Var, Abs, Null State)
            0x75, 0x04,             //   Report Size (4)
            0x95, 0x01,             //   Report Count (1)
            0x15, 0x00,             //   Logical Minimum (0)
            0x25, 0x00,             //   Logical Maximum (0)
            0x35, 0x00,             //   Physical Minimum (0)
            0x45, 0x00,             //   Physical Maximum (0)
            0x65, 0x00,             //   Unit (None)
            0x81, 0x03,             //   Input (Const, Var, Abs)
            // 15 Gamepad Buttons (1..15) + 1-bit pad
            0x05, 0x09,             //   Usage Page (Button)
            0x19, 0x01,             //   Usage Minimum (1)
            0x29, 0x0F,             //   Usage Maximum (15)
            0x15, 0x00,             //   Logical Minimum (0)
            0x25, 0x01,             //   Logical Maximum (1)
            0x75, 0x01,             //   Report Size (1)
            0x95, 0x0F,             //   Report Count (15)
            0x81, 0x02,             //   Input (Data, Var, Abs)
            0x75, 0x01,             //   Report Size (1)
            0x95, 0x01,             //   Report Count (1)
            0x81, 0x03,             //   Input (Const, Var, Abs)
            // Consumer AC Back (Select / View -> key 158 BUTTON_SELECT) + 7-bit pad
            0x05, 0x0C,             //   Usage Page (Consumer)
            0x0A, 0x24, 0x02,       //   Usage (AC Back)
            0x15, 0x00,             //   Logical Minimum (0)
            0x25, 0x01,             //   Logical Maximum (1)
            0x75, 0x01,             //   Report Size (1)
            0x95, 0x01,             //   Report Count (1)
            0x81, 0x02,             //   Input (Data, Var, Abs)
            0x75, 0x07,             //   Report Size (7)
            0x95, 0x01,             //   Report Count (1)
            0x81, 0x03,             //   Input (Const, Var, Abs)
            0xC0                    // End Collection
        ).map { it.toByte() }.toByteArray()

        internal fun axisFloatToU16(value: Float): Int {
            val clamped = value.coerceIn(-1f, 1f)
            return ((clamped * 32767f) + 32768f).roundToInt().coerceIn(0, 65535)
        }

        internal fun triggerFloatToU10(value: Float): Int {
            return (value.coerceIn(0f, 1f) * 1023f).roundToInt().coerceIn(0, 1023)
        }

        internal fun encodeInputReport(
            lx: Float,
            ly: Float,
            rx: Float,
            ry: Float,
            lt: Float,
            rt: Float,
            dpad: Int,
            buttonsMask: Int
        ): ByteArray {
            val buf = ByteBuffer.allocate(17).order(ByteOrder.LITTLE_ENDIAN)
            buf.put(0x01.toByte()) // Report ID 1
            buf.putShort(axisFloatToU16(lx).toShort())
            buf.putShort(axisFloatToU16(ly).toShort())
            buf.putShort(axisFloatToU16(rx).toShort())
            buf.putShort(axisFloatToU16(ry).toShort())
            buf.putShort(triggerFloatToU10(lt).toShort())
            buf.putShort(triggerFloatToU10(rt).toShort())
            buf.put((dpad.coerceIn(0, 8) and 0x0F).toByte())
            buf.putShort((buttonsMask and 0x7FFF).toShort())
            buf.put(((buttonsMask ushr 16) and 0x01).toByte())
            return buf.array()
        }

        internal fun buildCreate2Event(): ByteArray {
            val rd = XBOX_HID_REPORT_DESCRIPTOR
            // struct uhid_event { u32 type; struct uhid_create2_req { u8 name[128]; u8 phys[64]; u8 uniq[64]; u16 rd_size; u16 bus; u32 vendor; u32 product; u32 version; u32 country; u8 rd_data[rd.size]; } }
            val totalLen = 4 + 128 + 64 + 64 + 2 + 2 + 4 + 4 + 4 + 4 + rd.size
            val buf = ByteBuffer.allocate(totalLen).order(ByteOrder.LITTLE_ENDIAN)
            buf.putInt(UHID_CREATE2)
            putFixedString(buf, "Xbox Wireless Controller", 128)
            putFixedString(buf, "teyvat-uhid-gamepad", 64)
            putFixedString(buf, "00:11:22:33:44:55", 64)
            buf.putShort(rd.size.toShort())
            buf.putShort(BUS_BLUETOOTH)
            buf.putInt(VENDOR_MICROSOFT)
            buf.putInt(PRODUCT_XBOX_ONE_S_BT)
            buf.putInt(VERSION_XBOX_BT)
            buf.putInt(0) // country
            buf.put(rd)
            return buf.array()
        }

        internal fun buildInput2Event(report: ByteArray): ByteArray {
            val buf = ByteBuffer.allocate(4 + 2 + report.size).order(ByteOrder.LITTLE_ENDIAN)
            buf.putInt(UHID_INPUT2)
            buf.putShort(report.size.toShort())
            buf.put(report)
            return buf.array()
        }

        internal fun buildDestroyEvent(): ByteArray {
            return ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(UHID_DESTROY)
                .array()
        }

        private fun putFixedString(buf: ByteBuffer, text: String, length: Int) {
            val bytes = text.toByteArray(StandardCharsets.UTF_8)
            val copyLen = minOf(bytes.size, length - 1)
            buf.put(bytes, 0, copyLen)
            for (i in copyLen until length) {
                buf.put(0)
            }
        }
    }
}
