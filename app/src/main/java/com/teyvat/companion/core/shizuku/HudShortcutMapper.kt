package com.teyvat.companion.core.shizuku

import android.view.KeyEvent

/**
 * Actions controllable via external monitor side keys, USB HID buttons, or keyboard shortcuts.
 */
enum class HudShortcutAction(val labelZh: String) {
    ZOOM_IN("地图放大"),
    ZOOM_OUT("地图缩小"),
    TOGGLE_FOLLOW("切换跟随"),
    CYCLE_RESOURCE("切换资源层"),
    TOGGLE_BOX_SELECT("框选规划"),
    EMERGENCY_STOP("急停任务")
}

/**
 * Captured hardware key descriptor shown in HUD key-capture mode for side-key discovery & binding.
 */
data class CapturedHardwareKey(
    val keyCode: Int,
    val scanCode: Int,
    val deviceName: String,
    val timestampMs: Long = System.currentTimeMillis()
) {
    val compositeId: String get() = "k${keyCode}_s${scanCode}"
    fun shortLabel(): String = "code=$keyCode scan=$scanCode [${deviceName.take(14)}]"
}

/**
 * Pure key-to-action mapper + custom side-key binding registry (100% JVM unit-testable).
 *
 * Supports:
 * - Built-in defaults for standard keyboard / monitor HID / tablet side keys (`+`, `-`,
 *   `ZOOM_IN/OUT`, `PAGE_UP/DOWN`, `DPAD`, `F`/`R`/`B`/`ESC`).
 * - Custom learned `(keyCode, scanCode)` bindings captured live from external monitor side buttons
 *   and serialized as compact `key=ACTION` strings for SharedPreferences persistence.
 */
class HudShortcutMapper(
    initialCustomBindings: Map<String, HudShortcutAction> = emptyMap()
) {
    private val customBindings = LinkedHashMap<String, HudShortcutAction>(initialCustomBindings)

    fun resolve(keyCode: Int, scanCode: Int = 0): HudShortcutAction? {
        // 1. Exact (keyCode, scanCode) custom binding wins first
        customBindings["k${keyCode}_s${scanCode}"]?.let { return it }
        // 2. ScanCode-only or KeyCode-only custom binding
        if (scanCode > 0) customBindings["s$scanCode"]?.let { return it }
        if (keyCode > 0) customBindings["k$keyCode"]?.let { return it }
        // 3. Built-in default shortcuts
        return defaultActionForKeyCode(keyCode)
    }

    fun bind(key: CapturedHardwareKey, action: HudShortcutAction) {
        val id = if (key.keyCode > 0) key.compositeId else "s${key.scanCode}"
        customBindings[id] = action
    }

    fun clearCustomBindings() {
        customBindings.clear()
    }

    fun exportBindings(): String =
        customBindings.entries.joinToString(";") { "${it.key}=${it.value.name}" }

    fun customCount(): Int = customBindings.size

    companion object {
        fun importBindings(raw: String?): Map<String, HudShortcutAction> {
            if (raw.isNullOrBlank()) return emptyMap()
            val out = LinkedHashMap<String, HudShortcutAction>()
            for (token in raw.split(';')) {
                val idx = token.indexOf('=')
                if (idx <= 0 || idx >= token.lastIndex) continue
                val k = token.substring(0, idx).trim()
                val act = runCatching { HudShortcutAction.valueOf(token.substring(idx + 1).trim()) }.getOrNull()
                if (k.isNotEmpty() && act != null) out[k] = act
            }
            return out
        }

        fun defaultActionForKeyCode(keyCode: Int): HudShortcutAction? = when (keyCode) {
            KeyEvent.KEYCODE_ZOOM_IN,
            KeyEvent.KEYCODE_PLUS,
            KeyEvent.KEYCODE_EQUALS,
            KeyEvent.KEYCODE_NUMPAD_ADD,
            KeyEvent.KEYCODE_PAGE_UP,
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_F1 -> HudShortcutAction.ZOOM_IN

            KeyEvent.KEYCODE_ZOOM_OUT,
            KeyEvent.KEYCODE_MINUS,
            KeyEvent.KEYCODE_NUMPAD_SUBTRACT,
            KeyEvent.KEYCODE_PAGE_DOWN,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_F2 -> HudShortcutAction.ZOOM_OUT

            KeyEvent.KEYCODE_F,
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_F3 -> HudShortcutAction.TOGGLE_FOLLOW

            KeyEvent.KEYCODE_R,
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_F4 -> HudShortcutAction.CYCLE_RESOURCE

            KeyEvent.KEYCODE_B,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_F5 -> HudShortcutAction.TOGGLE_BOX_SELECT

            KeyEvent.KEYCODE_ESCAPE,
            KeyEvent.KEYCODE_F6 -> HudShortcutAction.EMERGENCY_STOP

            else -> null
        }

        /**
         * Parses a single line of Linux `getevent -q` (`EV_KEY` key-down events: `0001 <hex_scan> 00000001`)
         * for background side-key capture without stealing Display 0 focus.
         */
        fun parseLinuxEvKeyDownScanCode(line: String): Int? {
            val parts = line.trim().split(Regex("\\s+"))
            // Format: "/dev/input/eventX: 0001 0073 00000001" OR "0001 0073 00000001"
            val offset = if (parts.size >= 4 && parts[0].endsWith(":")) 1 else 0
            if (parts.size < offset + 3) return null
            if (parts[offset] != "0001") return null
            val value = parts[offset + 2].toIntOrNull(16) ?: return null
            if (value != 1) return null // key-down only
            return parts[offset + 1].toIntOrNull(16)
        }
    }
}
