package com.teyvat.companion.core.shizuku

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.WindowManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.ref.WeakReference

/**
 * Process-local bus connecting [ExternalDisplayHudController] (in [FloatingAgentOverlayService])
 * with [ExternalHudActivity] (rendered on the external display).
 */
internal object ExternalHudBus {
    @Volatile
    var latestTelemetry: JevHudTelemetry = JevHudTelemetry()
        private set

    @Volatile
    private var activeActivityRef: WeakReference<ExternalHudActivity>? = null

    @Volatile
    private var activeDisplayId: Int = Display.INVALID_DISPLAY

    @Volatile
    private var attachListener: ((displayId: Int, widthPx: Int, heightPx: Int) -> Unit)? = null

    @Volatile
    private var detachListener: ((displayId: Int) -> Unit)? = null

    fun setListeners(
        onAttach: (displayId: Int, widthPx: Int, heightPx: Int) -> Unit,
        onDetach: (displayId: Int) -> Unit
    ) {
        attachListener = onAttach
        detachListener = onDetach
    }

    fun clearListeners() {
        attachListener = null
        detachListener = null
    }

    fun publishTelemetry(telemetry: JevHudTelemetry) {
        latestTelemetry = telemetry
        activeActivityRef?.get()?.pushTelemetry(telemetry)
    }

    fun registerActivity(activity: ExternalHudActivity, displayId: Int, widthPx: Int, heightPx: Int) {
        activeActivityRef = WeakReference(activity)
        activeDisplayId = displayId
        attachListener?.invoke(displayId, widthPx, heightPx)
    }

    fun unregisterActivity(activity: ExternalHudActivity, displayId: Int) {
        if (activeActivityRef?.get() === activity) {
            activeActivityRef = null
            activeDisplayId = Display.INVALID_DISPLAY
            detachListener?.invoke(displayId)
        }
    }

    fun isActivityAttachedTo(displayId: Int): Boolean {
        val act = activeActivityRef?.get()
        return act != null && !act.isFinishing && !act.isDestroyed && activeDisplayId == displayId
    }

    fun requestClose() {
        val act = activeActivityRef?.get()
        activeActivityRef = null
        activeDisplayId = Display.INVALID_DISPLAY
        act?.closeFromController()
    }
}

/**
 * Live status of the external-display HUD takeover controller shown inside the Floating Ball.
 */
data class ExternalHudStatus(
    val takeoverEnabled: Boolean = true,
    val active: Boolean = false,
    val displayId: Int = -1,
    val displayName: String = "",
    val widthPx: Int = 0,
    val heightPx: Int = 0,
    val availableCount: Int = 0,
    val modeLabel: String = "",
    val lastError: String = ""
) {
    fun badgeLabel(): String = when {
        active -> "✓ 外屏已投射 (${widthPx}×${heightPx})"
        !takeoverEnabled && availableCount > 0 -> "外屏待抢占 (${availableCount}屏·点击接管)"
        !takeoverEnabled -> "外屏HUD: 关 (点击开启)"
        availableCount == 0 -> "外屏HUD: 待机(未接外屏)"
        lastError.isNotBlank() -> "⚠ 外屏异常: $lastError"
        else -> "外屏HUD: 自动接管中"
    }
}

/**
 * Manages automatic background external-display takeover via [DisplayManager.DisplayListener].
 *
 * Takeover strategy (strictly restricted to `displayId != Display.DEFAULT_DISPLAY`):
 * 1. **Primary (`ExternalHudActivity` via `ActivityOptions.setLaunchDisplayId`)**:
 *    Launches a dedicated, non-focusable, exclude-from-recents Activity onto the external display.
 *    This sets `LogicalDisplay.mHasContent = true` in Android SurfaceFlinger/WindowManager,
 *    immediately breaking mirror mode on HDMI / USB-C DP / wireless / simulated external displays
 *    while Genshin Impact on Display 0 NEVER loses focus or UHID gamepad input.
 * 2. **Fallback (`TYPE_APPLICATION_OVERLAY` bound to `DisplayContext`)**:
 *    If a secondary display refuses Activity launches (e.g. presentation-only cast sink),
 *    automatically falls back to a secondary-display overlay window after 750ms.
 */
class ExternalDisplayHudController(
    private val serviceContext: Context
) {
    private val displayManager = serviceContext.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _status = MutableStateFlow(ExternalHudStatus())
    val status: StateFlow<ExternalHudStatus> = _status.asStateFlow()

    private var activeDisplayId: Int = -1
    private var activeDisplayDesc: DisplayDescriptor? = null
    private var pendingLaunchDisplayId: Int = -1
    private var pendingLaunchAtMs: Long = 0L
    private var activeWindowManager: WindowManager? = null
    private var fallbackHudView: JevTacticalHudView? = null
    private var fallbackRunnable: Runnable? = null
    private var latestTelemetry: JevHudTelemetry = JevHudTelemetry()
    private var started = false

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {
            Log.i(TAG, "External display added: id=$displayId")
            refreshAttachment()
            // Some Android 14/15 HDMI/DP & overlay displays report valid mode 100-400ms after onDisplayAdded.
            mainHandler.postDelayed({
                if (started && _status.value.takeoverEnabled && !_status.value.active) {
                    refreshAttachment()
                }
            }, 350L)
            mainHandler.postDelayed({
                if (started && _status.value.takeoverEnabled && !_status.value.active) {
                    refreshAttachment()
                }
            }, 1000L)
        }

        override fun onDisplayRemoved(displayId: Int) {
            Log.i(TAG, "External display removed: id=$displayId")
            if (displayId == activeDisplayId) detachCurrent()
            refreshAttachment()
        }

        override fun onDisplayChanged(displayId: Int) {
            if (displayId == activeDisplayId) {
                fallbackHudView?.invalidate()
            }
            refreshAttachment()
        }
    }

    fun start(autoTakeover: Boolean = true) {
        if (started) {
            setTakeoverEnabled(autoTakeover)
            return
        }
        started = true
        _status.value = _status.value.copy(takeoverEnabled = autoTakeover)
        ExternalHudBus.setListeners(
            onAttach = { displayId, w, h ->
                mainHandler.post {
                    cancelFallbackTimer()
                    removeFallbackOverlayOnly()
                    val desc = activeDisplayDesc
                    val finalW = if (w > 0) w else (desc?.widthPx ?: 0)
                    val finalH = if (h > 0) h else (desc?.heightPx ?: 0)
                    activeDisplayId = displayId
                    pendingLaunchDisplayId = -1
                    pendingLaunchAtMs = 0L
                    Log.i(TAG, "ExternalHudActivity confirmed on display #$displayId (${finalW}x${finalH}) — mirroring disabled")
                    _status.value = _status.value.copy(
                        active = true,
                        displayId = displayId,
                        displayName = desc?.name ?: "Display#$displayId",
                        widthPx = finalW,
                        heightPx = finalH,
                        modeLabel = "ACTIVITY",
                        lastError = ""
                    )
                }
            },
            onDetach = { displayId ->
                mainHandler.post {
                    if (displayId == activeDisplayId && fallbackHudView == null) {
                        activeDisplayId = -1
                        _status.value = _status.value.copy(active = false, displayId = -1, modeLabel = "")
                    }
                }
            }
        )
        displayManager.registerDisplayListener(displayListener, mainHandler)
        refreshAttachment()
    }

    fun stop() {
        if (!started) return
        started = false
        ExternalHudBus.clearListeners()
        runCatching { displayManager.unregisterDisplayListener(displayListener) }
        detachCurrent()
        _status.value = ExternalHudStatus(takeoverEnabled = _status.value.takeoverEnabled)
    }

    fun setTakeoverEnabled(enabled: Boolean) {
        _status.value = _status.value.copy(takeoverEnabled = enabled, lastError = "")
        if (!enabled) {
            detachCurrent()
        }
        refreshAttachment()
    }

    fun toggleTakeover(): Boolean {
        val next = !_status.value.takeoverEnabled
        setTakeoverEnabled(next)
        return next
    }

    /** Explicitly forces an immediate re-scan & takeover of the best external display. */
    fun forceGrabNow(): Boolean {
        _status.value = _status.value.copy(takeoverEnabled = true, lastError = "")
        detachCurrent()
        refreshAttachment()
        return _status.value.active
    }

    fun updateTelemetry(telemetry: JevHudTelemetry) {
        latestTelemetry = telemetry
        ExternalHudBus.publishTelemetry(telemetry)
        fallbackHudView?.updateTelemetry(telemetry)
    }

    private fun listExternalDescriptors(): Pair<List<DisplayDescriptor>, Map<Int, Display>> {
        val presIds = displayManager
            .getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
            .map { it.displayId }
            .toSet()
        val all = displayManager.displays
        val map = LinkedHashMap<Int, Display>()
        val descriptors = mutableListOf<DisplayDescriptor>()
        for (d in all) {
            map[d.displayId] = d
            val (w, h) = measureDisplay(d)
            descriptors.add(
                DisplayDescriptor(
                    displayId = d.displayId,
                    name = d.name ?: "Display#${d.displayId}",
                    widthPx = w,
                    heightPx = h,
                    isPresentation = d.displayId in presIds,
                    isValid = d.isValid
                )
            )
        }
        return descriptors to map
    }

    private fun refreshAttachment() {
        val (descriptors, displayMap) = listExternalDescriptors()
        val externalCount = descriptors.count {
            it.isValid && it.displayId != Display.DEFAULT_DISPLAY
        }
        val best = ExternalDisplaySelector.pickBestExternal(descriptors)

        if (!_status.value.takeoverEnabled || best == null) {
            if (_status.value.takeoverEnabled && descriptors.size > 1) {
                Log.i(TAG, "No eligible external display yet; descriptors=$descriptors")
            }
            detachCurrent()
            _status.value = _status.value.copy(
                active = false,
                displayId = -1,
                displayName = "",
                widthPx = 0,
                heightPx = 0,
                availableCount = externalCount,
                modeLabel = ""
            )
            return
        }

        val alreadyAttached = activeDisplayId == best.displayId &&
            (ExternalHudBus.isActivityAttachedTo(best.displayId) || fallbackHudView != null)
        if (alreadyAttached) {
            _status.value = _status.value.copy(
                active = true,
                displayId = best.displayId,
                displayName = best.name,
                widthPx = best.widthPx,
                heightPx = best.heightPx,
                availableCount = externalCount,
                lastError = ""
            )
            return
        }

        val now = android.os.SystemClock.elapsedRealtime()
        if (pendingLaunchDisplayId == best.displayId && (now - pendingLaunchAtMs) < LAUNCH_DEBOUNCE_MS) {
            return
        }

        val targetDisplay = displayMap[best.displayId] ?: return
        attachToDisplay(targetDisplay, best, externalCount)
    }

    private fun attachToDisplay(display: Display, desc: DisplayDescriptor, externalCount: Int) {
        detachCurrent()
        activeDisplayDesc = desc
        activeDisplayId = desc.displayId
        ExternalHudBus.publishTelemetry(latestTelemetry)

        val launchedActivity = tryLaunchExternalActivity(desc)
        if (launchedActivity) {
            pendingLaunchDisplayId = desc.displayId
            pendingLaunchAtMs = android.os.SystemClock.elapsedRealtime()
            _status.value = _status.value.copy(
                active = false,
                displayId = desc.displayId,
                displayName = desc.name,
                widthPx = desc.widthPx,
                heightPx = desc.heightPx,
                availableCount = externalCount,
                modeLabel = "LAUNCHING",
                lastError = ""
            )
            scheduleFallbackIfActivityNotAttached(display, desc, externalCount)
        } else {
            attachFallbackOverlay(display, desc, externalCount)
        }
    }

    private fun tryLaunchExternalActivity(desc: DisplayDescriptor): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        return runCatching {
            val intent = Intent(serviceContext, ExternalHudActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                )
            }
            val options = ActivityOptions.makeBasic().setLaunchDisplayId(desc.displayId)
            serviceContext.startActivity(intent, options.toBundle())
            Log.i(TAG, "Requested ExternalHudActivity launch on display #${desc.displayId} (${desc.name} ${desc.widthPx}x${desc.heightPx})")
            true
        }.getOrElse { err ->
            Log.w(TAG, "ExternalHudActivity launch failed on display #${desc.displayId}: ${err.message}; falling back to overlay")
            false
        }
    }

    private fun scheduleFallbackIfActivityNotAttached(
        display: Display,
        desc: DisplayDescriptor,
        externalCount: Int
    ) {
        cancelFallbackTimer()
        val r = Runnable {
            if (!started || !_status.value.takeoverEnabled) return@Runnable
            if (ExternalHudBus.isActivityAttachedTo(desc.displayId)) return@Runnable
            if (activeDisplayId != desc.displayId) return@Runnable
            Log.w(TAG, "ExternalHudActivity did not attach to display #${desc.displayId} within ${ACTIVITY_ATTACH_TIMEOUT_MS}ms; using overlay fallback")
            attachFallbackOverlay(display, desc, externalCount)
        }
        fallbackRunnable = r
        mainHandler.postDelayed(r, ACTIVITY_ATTACH_TIMEOUT_MS)
    }

    private fun cancelFallbackTimer() {
        fallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        fallbackRunnable = null
    }

    private fun attachFallbackOverlay(display: Display, desc: DisplayDescriptor, externalCount: Int) {
        removeFallbackOverlayOnly()
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
        }

        val result = runCatching {
            val displayCtx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                serviceContext.createWindowContext(display, overlayType, null)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                serviceContext.createDisplayContext(display)
                    .createWindowContext(overlayType, null)
            } else {
                serviceContext.createDisplayContext(display)
            }
            val wm = displayCtx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val view = JevTacticalHudView(displayCtx, serviceContext.assets).apply {
                updateTelemetry(latestTelemetry)
            }
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                overlayType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                PixelFormat.OPAQUE
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                title = "TeyvatJevExternalHud"
            }
            wm.addView(view, lp)
            activeDisplayId = display.displayId
            activeWindowManager = wm
            fallbackHudView = view
        }

        if (result.isSuccess) {
            Log.i(TAG, "Attached fallback overlay HUD to external display #${desc.displayId} (${desc.name} ${desc.widthPx}x${desc.heightPx})")
            _status.value = _status.value.copy(
                active = true,
                displayId = desc.displayId,
                displayName = desc.name,
                widthPx = desc.widthPx,
                heightPx = desc.heightPx,
                availableCount = externalCount,
                modeLabel = "OVERLAY",
                lastError = ""
            )
        } else {
            val err = result.exceptionOrNull()?.message ?: "attach failed"
            Log.w(TAG, "Failed to attach JEV HUD to display #${desc.displayId}: $err")
            _status.value = _status.value.copy(
                active = false,
                displayId = -1,
                availableCount = externalCount,
                modeLabel = "",
                lastError = err.take(36)
            )
        }
    }

    private fun removeFallbackOverlayOnly() {
        val v = fallbackHudView
        val wm = activeWindowManager
        fallbackHudView = null
        activeWindowManager = null
        if (v != null && wm != null) {
            runCatching { wm.removeViewImmediate(v) }
                .onFailure { runCatching { wm.removeView(v) } }
        }
        v?.release()
    }

    private fun detachCurrent() {
        cancelFallbackTimer()
        ExternalHudBus.requestClose()
        removeFallbackOverlayOnly()
        activeDisplayId = -1
        activeDisplayDesc = null
        pendingLaunchDisplayId = -1
        pendingLaunchAtMs = 0L
    }

    @Suppress("DEPRECATION")
    private fun measureDisplay(display: Display): Pair<Int, Int> {
        val mode = runCatching { display.mode }.getOrNull()
        if (mode != null && mode.physicalWidth > 0 && mode.physicalHeight > 0) {
            return mode.physicalWidth to mode.physicalHeight
        }
        val dm = DisplayMetrics()
        runCatching { display.getRealMetrics(dm) }
        if (dm.widthPixels > 0 && dm.heightPixels > 0) {
            return dm.widthPixels to dm.heightPixels
        }
        runCatching { display.getMetrics(dm) }
        return dm.widthPixels to dm.heightPixels
    }

    companion object {
        private const val TAG = "TeyvatExtHud"
        private const val ACTIVITY_ATTACH_TIMEOUT_MS = 750L
        private const val LAUNCH_DEBOUNCE_MS = 1500L
    }
}
