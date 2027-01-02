package com.teyvat.companion.core.shizuku

import android.app.Activity
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager

/**
 * Dedicated secondary-display-only Activity that renders [JevTacticalHudView] full-bleed across
 * an external monitor (USB-C DP / HDMI / Wireless Display).
 *
 * Full-screen & focus-preservation guarantees:
 * - Never listed in Launcher, `excludeFromRecents="true"`, `exported="false"`.
 * - Strictly refuses to run on [Display.DEFAULT_DISPLAY] (self-finishes immediately if misrouted).
 * - Sets `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL | FLAG_KEEP_SCREEN_ON | FLAG_LAYOUT_IN_SCREEN |
 *   FLAG_LAYOUT_NO_LIMITS` plus `MATCH_PARENT × MATCH_PARENT` and hides status/nav/caption bars so
 *   the HUD occupies 100% of the external monitor while Genshin on Display 0 keeps input focus.
 * - If an OEM ROM (e.g. Lenovo ZUI PC Mode / Android Freeform) still shrinks the Activity window
 *   below 94% of the physical monitor size, automatically notifies [ExternalHudBus.reportShrunkWindow]
 *   so [ExternalDisplayHudController] promotes a full-bleed `realW × realH` overlay layer over 100%
 *   of the monitor while keeping this Activity alive underneath to keep mirroring disabled.
 */
class ExternalHudActivity : Activity() {

    private var hudView: JevTacticalHudView? = null
    private var boundDisplayId: Int = Display.INVALID_DISPLAY
    private var promotedFullBleed: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val currentDisplay = currentDisplayCompat()
        val displayId = currentDisplay?.displayId ?: Display.DEFAULT_DISPLAY
        if (displayId == Display.DEFAULT_DISPLAY || displayId == Display.INVALID_DISPLAY) {
            Log.w(TAG, "Refusing to show ExternalHudActivity on primary display (id=$displayId)")
            finish()
            return
        }
        boundDisplayId = displayId

        applyFullBleedWindowParams()

        val view = JevTacticalHudView(this, assets).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            updateTelemetry(ExternalHudBus.latestTelemetry)
            addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
                checkWindowFill(r - l, b - t)
            }
        }
        hudView = view
        ExternalHudBus.setInteractiveHandlers(
            onKey = { key -> view.handleHardwareKey(key) },
            onAction = { act -> view.performShortcutAction(act) }
        )
        setContentView(view)
        enterImmersiveFullscreen()

        val (realW, realH) = measureRealDisplaySize(currentDisplay)
        ExternalHudBus.registerActivity(this, displayId, realW, realH)
        Log.i(TAG, "ExternalHudActivity attached on display #$displayId (real=${realW}x${realH})")
    }

    override fun onResume() {
        super.onResume()
        applyFullBleedWindowParams()
        enterImmersiveFullscreen()
        hudView?.updateTelemetry(ExternalHudBus.latestTelemetry)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyFullBleedWindowParams()
        enterImmersiveFullscreen()
        hudView?.requestLayout()
        hudView?.invalidate()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        enterImmersiveFullscreen()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val devName = runCatching { event.device?.name }.getOrNull() ?: "external"
            val captured = CapturedHardwareKey(event.keyCode, event.scanCode, devName)
            if (ExternalHudBus.dispatchHardwareKey(captured)) {
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        ExternalHudBus.unregisterActivity(this, boundDisplayId)
        hudView?.release()
        hudView = null
        super.onDestroy()
    }

    internal fun pushTelemetry(telemetry: JevHudTelemetry) {
        hudView?.updateTelemetry(telemetry)
    }

    internal fun closeFromController() {
        if (!isFinishing && !isDestroyed) {
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    finishAndRemoveTask()
                }
            }
        }
    }

    private fun checkWindowFill(viewW: Int, viewH: Int) {
        if (promotedFullBleed || viewW <= 0 || viewH <= 0) return
        val d = currentDisplayCompat() ?: return
        val (realW, realH) = measureRealDisplaySize(d)
        val loc = IntArray(2)
        hudView?.getLocationOnScreen(loc)
        val cfgStr = resources.configuration.toString()
        val isFreeform = cfgStr.contains("freeform", ignoreCase = true) ||
            cfgStr.contains("inPcmode =1") ||
            cfgStr.contains("inPcmode =2")
        if (isFreeform || ExternalWindowFitCheck.isShrunk(viewW, viewH, realW, realH, loc[0], loc[1])) {
            promotedFullBleed = true
            Log.w(
                TAG,
                "ExternalHudActivity constrained (${viewW}x${viewH} at ${loc[0]},${loc[1]} freeform=$isFreeform vs display ${realW}x${realH}) — promoting full-bleed edge-to-edge HUD"
            )
            ExternalHudBus.reportShrunkWindow(boundDisplayId, viewW, viewH, realW, realH)
        }
    }

    @Suppress("DEPRECATION")
    private fun applyFullBleedWindowParams() {
        window.addFlags(
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_FULLSCREEN
        )
        window.setLayout(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val attrs = window.attributes
            attrs.layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            window.attributes = attrs
        }
    }

    private fun currentDisplayCompat(): Display? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay
        }
    }

    @Suppress("DEPRECATION")
    private fun measureRealDisplaySize(display: Display?): Pair<Int, Int> {
        if (display != null) {
            val mode = runCatching { display.mode }.getOrNull()
            if (mode != null && mode.physicalWidth > 0 && mode.physicalHeight > 0) {
                return mode.physicalWidth to mode.physicalHeight
            }
            val dm = DisplayMetrics()
            runCatching { display.getRealMetrics(dm) }
            if (dm.widthPixels > 0 && dm.heightPixels > 0) {
                return dm.widthPixels to dm.heightPixels
            }
        }
        val resDm = resources.displayMetrics
        return resDm.widthPixels to resDm.heightPixels
    }

    @Suppress("DEPRECATION")
    private fun enterImmersiveFullscreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let { controller ->
                controller.hide(
                    WindowInsets.Type.statusBars() or
                        WindowInsets.Type.navigationBars() or
                        WindowInsets.Type.captionBar()
                )
                controller.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                )
        }
    }

    companion object {
        private const val TAG = "TeyvatExtHud"
    }
}
