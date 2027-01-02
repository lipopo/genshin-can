package com.teyvat.companion.core.shizuku

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Display
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager

/**
 * Dedicated secondary-display-only Activity that renders [JevTacticalHudView] on an external
 * monitor (USB-C DP / HDMI / Wireless Display / simulated secondary display).
 *
 * Why an Activity instead of only `TYPE_APPLICATION_OVERLAY`:
 * On Android 12–15, `DisplayContent.hasContent` intentionally ignores `TYPE_APPLICATION_OVERLAY`
 * so floating chat heads do not break screen mirroring. Launching a non-focusable Activity onto
 * `displayId != Display.DEFAULT_DISPLAY` marks `LogicalDisplay.mHasContent = true`, immediately
 * breaking mirror mode and handing the entire external display over to the JEV Tactical HUD while
 * Genshin Impact on Display 0 keeps foreground focus and UHID gamepad input!
 *
 * Safety invariants:
 * - Never listed in Launcher, `excludeFromRecents="true"`, `exported="false"`.
 * - Strictly refuses to run on [Display.DEFAULT_DISPLAY] (self-finishes immediately if misrouted).
 * - Sets `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL | FLAG_KEEP_SCREEN_ON`.
 */
class ExternalHudActivity : Activity() {

    private var hudView: JevTacticalHudView? = null
    private var boundDisplayId: Int = Display.INVALID_DISPLAY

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

        window.addFlags(
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        )

        val view = JevTacticalHudView(this, assets).apply {
            updateTelemetry(ExternalHudBus.latestTelemetry)
        }
        hudView = view
        setContentView(view)
        enterImmersiveFullscreen()

        val dm = resources.displayMetrics
        ExternalHudBus.registerActivity(this, displayId, dm.widthPixels, dm.heightPixels)
        Log.i(TAG, "ExternalHudActivity attached on display #$displayId (${dm.widthPixels}x${dm.heightPixels})")
    }

    override fun onResume() {
        super.onResume()
        enterImmersiveFullscreen()
        hudView?.updateTelemetry(ExternalHudBus.latestTelemetry)
    }

    override fun onDestroy() {
        ExternalHudBus.unregisterActivity(this, boundDisplayId)
        hudView?.release()
        hudView = null
        super.onDestroy()
    }

    internal fun pushTelemetry(telemetry: JevHudTelemetry) {
        val v = hudView ?: return
        v.updateTelemetry(telemetry)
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

    private fun currentDisplayCompat(): Display? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay
        }
    }

    @Suppress("DEPRECATION")
    private fun enterImmersiveFullscreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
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
