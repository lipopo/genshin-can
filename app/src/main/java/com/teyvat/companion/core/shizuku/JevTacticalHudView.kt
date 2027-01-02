package com.teyvat.companion.core.shizuku

import android.content.Context
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowInsets
import java.io.File
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * JEV External Tactical HUD V2 — Full-Bleed, Title-Bar-Less, Interactive HD Cockpit.
 *
 * Key upgrades over V1:
 * 1. **No pure-display title bar**: 100% of vertical screen height goes to map & telemetry.
 * 2. **Expanded Interactive HD Big Map (62% width)**:
 *    - On-demand cached official MiHoYo HD tiles (`1u/px` & `2u/px`, 4x sharper) with seamless
 *      offline `teyvat_minimap_atlas.jpg` + `GatherAtlas` (`4u/px`) instant backdrop.
 *    - Interactive zoom (`+`/`-`, mouse wheel, pinch), drag-pan, auto-follow toggle,
 *      built-in 18,435 resource points & teleport anchors with material filter cycling.
 *    - **Drag Box-Selection Auto-Planner**: drag a rectangle -> auto-orders points via
 *      Nearest-Neighbor + 2-opt + A* -> tap any numbered stop to toggle/tweak -> one-tap execute.
 *    - Distinct visualization of Long-Range Macro Target, Short-Term Local Target, and full path.
 * 3. **Feature-Value-First Right Panel (38% width, Scenario-Adaptive)**:
 *    - Focuses on exact numeric JEV input feature values (navigation, 3D vision, terrain, kinematics,
 *      spatial memory) with compact 1-line MoE status instead of oversized expert bars.
 *    - Automatically adapts view for `OVERLAND_TACTICAL`, `COMBAT_TACTICAL`, and `STORY_DIALOG`.
 */
class JevTacticalHudView(
    context: Context,
    private val assetManager: AssetManager,
    cacheDir: File = context.cacheDir
) : View(context) {

    @Volatile
    private var telemetry: JevHudTelemetry = JevHudTelemetry()

    @Volatile
    private var atlasBitmap: Bitmap? = null

    @Volatile
    private var extendedPatch: GatherAtlas.TilePatch? = null

    @Volatile
    private var loadingExtendedKey: Pair<Int, Int>? = null

    @Volatile
    private var resourceCatalog: HudMapResourceCatalog? = null

    @Volatile
    private var released = false

    private val hdTileCache = HudHdTileCache(cacheDir)
    private val mapIconCache = HudMapIconCache(cacheDir)
    private val shortcutPrefs = context.getSharedPreferences("jev_hud_shortcuts", Context.MODE_PRIVATE)
    private val shortcutMapper = HudShortcutMapper(
        HudShortcutMapper.importBindings(shortcutPrefs.getString("custom_bindings", null))
    )
    private var scale: HudScaleMetrics = HudScaleMetrics.forViewport(1280, 720)
    private fun u(v: Float): Float = v * scale.uiScale

    // Interactive map camera & tool state (default CLEAN map: official Waypoints/Statues only!)
    private var zoomSpanUnits: Float = 420f
    private var followPlayer: Boolean = true
    private var manualCenterX: Float = -173.5f
    private var manualCenterY: Float = 475.5f
    private var showResources: Boolean = false
    private var materialFilterIndex: Int = 0 // defaults to first curated specialty when enabled
    private var boxSelectMode: Boolean = false
    private var keyCaptureMode: Boolean = false
    private var lastCapturedKey: CapturedHardwareKey? = null
    private var toastText: String = ""
    private var toastUntilMs: Long = 0L
    private var boxDragging: Boolean = false
    private var boxStartScreenX: Float = 0f
    private var boxStartScreenY: Float = 0f
    private var boxCurScreenX: Float = 0f
    private var boxCurScreenY: Float = 0f
    private var activeBoxPlan: HudBoxRoutePlan? = null
    private var activeHdZoomLabel: String = "离线4u"

    // Double-buffered touch hit targets so redraws while moving NEVER clear active buttons!
    private var lastMapInner = RectF()
    private var lastMapViewport: TeyvatMapViewport? = null
    @Volatile
    private var activeHitButtons: List<Pair<RectF, () -> Unit>> = emptyList()
    private val pendingHitButtons = ArrayList<Pair<RectF, () -> Unit>>(16)
    @Volatile
    private var activeStopHitTargets: List<Pair<RectF, Int>> = emptyList()
    private val pendingStopHitTargets = ArrayList<Pair<RectF, Int>>(32)
    private var draggingPan = false
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var touchMoved = false

    private val pinchDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val factor = detector.scaleFactor.coerceIn(0.6f, 1.6f)
                zoomSpanUnits = (zoomSpanUnits / factor).coerceIn(MIN_ZOOM_SPAN, MAX_ZOOM_SPAN)
                invalidate()
                return true
            }
        }
    )

    // Reusable paints (zero per-frame allocations in onDraw)
    private val bgPaint = Paint().apply { color = Color.parseColor("#070C16") }
    private val panelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#0F182A") }
    private val subTilePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#142138") }
    private val panelStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#2A3E63")
    }
    private val mapTintPaint = Paint().apply { color = Color.parseColor("#2608101E") }
    private val mapBmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#244A73A8")
    }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F2CF82")
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#DCE8FA")
        typeface = Typeface.MONOSPACE
    }
    private val dimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#8FA6C8")
        typeface = Typeface.MONOSPACE
    }
    private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val dashedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    private val tmpRect = RectF()
    private val srcRect = Rect()
    private val dstRect = RectF()
    private val tmpPath = Path()
    private var lastDashScale = -1f

    init {
        loadAssetsAsync()
    }

    private fun loadAssetsAsync() {
        thread(isDaemon = true, name = "JevHudAssetsLoader") {
            val bmp = runCatching {
                assetManager.open(MinimapLocalizer.ASSET_PATH).use { BitmapFactory.decodeStream(it) }
            }.getOrNull()
            if (released) {
                bmp?.recycle()
                return@thread
            }
            atlasBitmap = bmp
            postInvalidate()

            val csv = runCatching {
                assetManager.open("map/gather_surface.csv").bufferedReader().use { it.readText() }
            }.getOrNull()
            val meta = runCatching {
                assetManager.open("map/teyvat_world_meta.json").bufferedReader().use { it.readText() }
            }.getOrNull()
            if (!released && !csv.isNullOrBlank()) {
                resourceCatalog = HudMapResourceCatalog.parse(csv, meta)
                postInvalidate()
            }
        }
    }

    private fun requestExtendedPatchIfNeeded(wx: Float, wy: Float) {
        val provider = ExternalHudBus.extendedMapPatchProvider ?: return
        val cur = extendedPatch
        if (cur != null && !cur.bitmap.isRecycled &&
            wx in (cur.minX + 320f)..(cur.minX + cur.bitmap.width * cur.unitsPerPx - 320f) &&
            wy in (cur.minY + 320f)..(cur.minY + cur.bitmap.height * cur.unitsPerPx - 320f)
        ) {
            return
        }
        val key = (floor(wx / 1024f).toInt()) to (floor(wy / 1024f).toInt())
        if (loadingExtendedKey == key) return
        loadingExtendedKey = key
        thread(isDaemon = true, name = "JevHudTilePatch") {
            val patch = runCatching { provider(wx, wy) }.getOrNull()
            if (!released && patch != null) {
                extendedPatch = patch
                postInvalidate()
            }
        }
    }

    fun updateTelemetry(next: JevHudTelemetry) {
        telemetry = next
        if (followPlayer) {
            manualCenterX = next.worldX
            manualCenterY = next.worldY
        }
        postInvalidateOnAnimation()
    }

    fun release() {
        released = true
        hdTileCache.release()
        mapIconCache.release()
        val bmp = atlasBitmap
        atlasBitmap = null
        runCatching { bmp?.recycle() }
    }

    private fun showHudToast(msg: String) {
        toastText = msg
        toastUntilMs = System.currentTimeMillis() + 2200L
        postInvalidate()
    }

    fun handleHardwareKey(key: CapturedHardwareKey): Boolean {
        android.util.Log.i("TeyvatExtHud", "KEY_CAPTURE ${key.shortLabel()} captureMode=$keyCaptureMode")
        if (keyCaptureMode) {
            lastCapturedKey = key
            showHudToast("捕获按键: ${key.shortLabel()}")
            return true
        }
        val action = shortcutMapper.resolve(key.keyCode, key.scanCode)
        if (action != null) {
            performShortcutAction(action)
            return true
        }
        // Even outside capture mode, show a subtle hint when an unmapped external side-key arrives
        lastCapturedKey = key
        showHudToast("未映射侧键 ${key.shortLabel()} · 点「⌨键位」绑定")
        return false
    }

    fun performShortcutAction(action: HudShortcutAction) {
        post {
            when (action) {
                HudShortcutAction.ZOOM_IN -> {
                    zoomSpanUnits = (zoomSpanUnits * 0.72f).coerceIn(MIN_ZOOM_SPAN, MAX_ZOOM_SPAN)
                    showHudToast("🔍 放大 · 视野 ${zoomSpanUnits.toInt()}u")
                }
                HudShortcutAction.ZOOM_OUT -> {
                    zoomSpanUnits = (zoomSpanUnits * 1.40f).coerceIn(MIN_ZOOM_SPAN, MAX_ZOOM_SPAN)
                    showHudToast("🔍 缩小 · 视野 ${zoomSpanUnits.toInt()}u")
                }
                HudShortcutAction.TOGGLE_FOLLOW -> {
                    followPlayer = !followPlayer
                    if (followPlayer) {
                        manualCenterX = telemetry.worldX
                        manualCenterY = telemetry.worldY
                    }
                    showHudToast(if (followPlayer) "⌖ 已切回角色跟随" else "✋ 自由浏览模式")
                }
                HudShortcutAction.CYCLE_RESOURCE -> {
                    cycleMaterialFilter()
                }
                HudShortcutAction.TOGGLE_BOX_SELECT -> {
                    boxSelectMode = !boxSelectMode
                    showHudToast(if (boxSelectMode) "▢ 拖框选择区域自动规划" else "已退出框选模式")
                }
                HudShortcutAction.EMERGENCY_STOP -> {
                    ExternalHudBus.onEmergencyStop?.invoke()
                    showHudToast("■ 已触发急停")
                }
            }
            invalidate()
        }
    }

    private fun cycleMaterialFilter() {
        val cat = resourceCatalog
        if (cat == null) {
            showResources = !showResources
        } else if (!showResources) {
            showResources = true
            materialFilterIndex = 0
        } else if (materialFilterIndex < min(11, cat.materialFilterOptions.lastIndex)) {
            materialFilterIndex++
        } else {
            showResources = false
            materialFilterIndex = 0
        }
        val lbl = if (!showResources) "资源标点: 关 (仅锚点)" else "资源标点: ${currentMaterialFilter() ?: "全部"}"
        showHudToast("🌿 $lbl")
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            scale = HudScaleMetrics.forViewport(w, h)
        }
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if ((event.source and InputDevice.SOURCE_CLASS_POINTER) != 0 &&
            event.action == MotionEvent.ACTION_SCROLL
        ) {
            val vScroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
            if (abs(vScroll) > 0.01f) {
                val factor = if (vScroll > 0f) 0.80f else 1.25f
                zoomSpanUnits = (zoomSpanUnits * factor).coerceIn(MIN_ZOOM_SPAN, MAX_ZOOM_SPAN)
                invalidate()
                return true
            }
        }
        return super.onGenericMotionEvent(event)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        pinchDetector.onTouchEvent(event)
        if (pinchDetector.isInProgress) {
            draggingPan = false
            boxDragging = false
            return true
        }
        val x = event.x
        val y = event.y
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchMoved = false
                lastTouchX = x
                lastTouchY = y
                // Two-pass double-buffered button hit test: exact rect first, then tight slop so
                // vertically stacked dock buttons never steal each other's taps.
                val buttons = activeHitButtons
                val exactHit = buttons.firstOrNull { (rect, _) -> rect.contains(x, y) }
                if (exactHit != null) {
                    exactHit.second()
                    invalidate()
                    return true
                }
                val slopX = u(10f)
                val slopY = u(2.5f)
                val slopHit = buttons.firstOrNull { (rect, _) ->
                    x >= rect.left - slopX && x <= rect.right + slopX &&
                        y >= rect.top - slopY && y <= rect.bottom + slopY
                }
                if (slopHit != null) {
                    slopHit.second()
                    invalidate()
                    return true
                }
                if (lastMapInner.contains(x, y)) {
                    if (boxSelectMode) {
                        boxDragging = true
                        boxStartScreenX = x
                        boxStartScreenY = y
                        boxCurScreenX = x
                        boxCurScreenY = y
                        invalidate()
                    } else {
                        draggingPan = true
                    }
                    return true
                }
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = x - lastTouchX
                val dy = y - lastTouchY
                if (hypot(dx.toDouble(), dy.toDouble()) > u(6f)) {
                    touchMoved = true
                }
                if (boxDragging) {
                    boxCurScreenX = x.coerceIn(lastMapInner.left, lastMapInner.right)
                    boxCurScreenY = y.coerceIn(lastMapInner.top, lastMapInner.bottom)
                    invalidate()
                    return true
                }
                if (draggingPan && touchMoved) {
                    val vp = lastMapViewport
                    if (vp != null) {
                        followPlayer = false
                        manualCenterX -= dx * vp.unitsPerScreenPx
                        manualCenterY -= dy * vp.unitsPerScreenPx
                        invalidate()
                    }
                    lastTouchX = x
                    lastTouchY = y
                    return true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (boxDragging) {
                    boxDragging = false
                    if (hypot((boxCurScreenX - boxStartScreenX).toDouble(), (boxCurScreenY - boxStartScreenY).toDouble()) > u(18f)) {
                        finalizeBoxSelection()
                    }
                    boxSelectMode = false
                    invalidate()
                    return true
                }
                if (draggingPan && !touchMoved) {
                    // Tap on any planned stop circle toggles include/exclude (micro-tweak!)
                    val plan = activeBoxPlan
                    val cat = resourceCatalog
                    if (plan != null && cat != null) {
                        for ((rect, nodeId) in activeStopHitTargets) {
                            if (rect.contains(x, y)) {
                                val t = telemetry
                                activeBoxPlan = cat.toggleStop(
                                    plan = plan,
                                    nodeId = nodeId,
                                    startX = t.worldX,
                                    startY = t.worldY,
                                    segmentPlanner = ExternalHudBus.segmentPlannerProvider
                                )
                                invalidate()
                                return true
                            }
                        }
                    }
                }
                draggingPan = false
            }
        }
        return true
    }

    private fun finalizeBoxSelection() {
        val cat = resourceCatalog ?: return
        val vp = lastMapViewport ?: return
        val wx0 = vp.centerWorldX + (boxStartScreenX - lastMapInner.left - vp.viewWidthPx * 0.5f) * vp.unitsPerScreenPx
        val wy0 = vp.centerWorldY + (boxStartScreenY - lastMapInner.top - vp.viewHeightPx * 0.5f) * vp.unitsPerScreenPx
        val wx1 = vp.centerWorldX + (boxCurScreenX - lastMapInner.left - vp.viewWidthPx * 0.5f) * vp.unitsPerScreenPx
        val wy1 = vp.centerWorldY + (boxCurScreenY - lastMapInner.top - vp.viewHeightPx * 0.5f) * vp.unitsPerScreenPx
        val t = telemetry
        val matFilter = currentMaterialFilter()
        // Run A* segment planning off-main-thread so HUD stays 60fps smooth
        thread(isDaemon = true, name = "JevHudBoxPlanner") {
            val plan = cat.planBoxRoute(
                rawX0 = wx0,
                rawY0 = wy0,
                rawX1 = wx1,
                rawY1 = wy1,
                startX = t.worldX,
                startY = t.worldY,
                materialFilter = matFilter,
                maxStops = 28,
                segmentPlanner = ExternalHudBus.segmentPlannerProvider
            )
            if (!released) {
                activeBoxPlan = plan
                postInvalidate()
            }
        }
    }

    private fun currentMaterialFilter(): String? {
        if (!showResources) return null
        val cat = resourceCatalog ?: return null
        return cat.materialFilterOptions.getOrNull(materialFilterIndex)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w < 60f || h < 60f) return

        scale = HudScaleMetrics.forViewport(width, height)
        panelStroke.strokeWidth = scale.strokePx
        gridPaint.strokeWidth = max(1f, u(0.85f))
        if (abs(lastDashScale - scale.uiScale) > 0.05f) {
            lastDashScale = scale.uiScale
            dashedPaint.pathEffect = DashPathEffect(floatArrayOf(u(6f), u(4f)), 0f)
        }
        pendingHitButtons.clear()
        pendingStopHitTargets.clear()

        val t = telemetry
        val tier = HudLayoutTier.classify(width, height, resources.displayMetrics.density)
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        // Title-bar-less full-bleed layout!
        val pad = scale.outerPadPx
        val navBottomInset = currentBottomSystemBarInsetPx()
        val bodyTop = pad
        val bodyH = (h - bodyTop - pad - navBottomInset).coerceAtLeast(60f)
        val bodyW = w - pad * 2f

        when (tier) {
            HudLayoutTier.WIDE_COCKPIT -> {
                val mapFrac = when (t.sceneMode) {
                    HudSceneMode.COMBAT_TACTICAL -> 0.48f
                    HudSceneMode.STORY_DIALOG -> 0.54f
                    HudSceneMode.OVERLAND_TACTICAL -> 0.62f
                }
                val mapW = bodyW * mapFrac
                drawMapPanel(canvas, RectF(pad, bodyTop, pad + mapW, bodyTop + bodyH), t, compact = false)
                drawFeatureRightPanel(canvas, RectF(pad + mapW + pad, bodyTop, pad + bodyW, bodyTop + bodyH), t, compact = false)
            }

            HudLayoutTier.STACKED_MEDIUM -> {
                val mapH = bodyH * 0.56f
                drawMapPanel(canvas, RectF(pad, bodyTop, pad + bodyW, bodyTop + mapH), t, compact = false)
                drawFeatureRightPanel(canvas, RectF(pad, bodyTop + mapH + pad, pad + bodyW, bodyTop + bodyH), t, compact = true)
            }

            HudLayoutTier.COMPACT_MINI -> {
                val mapW = bodyW * 0.56f
                drawMapPanel(canvas, RectF(pad, bodyTop, pad + mapW, bodyTop + bodyH), t, compact = true)
                drawFeatureRightPanel(canvas, RectF(pad + mapW + pad, bodyTop, pad + bodyW, bodyTop + bodyH), t, compact = true)
            }
        }
        // Atomically swap hit targets at end of frame so concurrent touches NEVER hit an empty list!
        activeHitButtons = pendingHitButtons.toList()
        activeStopHitTargets = pendingStopHitTargets.toList()
    }

    private fun drawMapPanel(canvas: Canvas, box: RectF, t: JevHudTelemetry, compact: Boolean) {
        drawCardFrame(canvas, box)
        val inset = max(2f, u(2.5f))
        val inner = RectF(box.left + inset, box.top + inset, box.right - inset, box.bottom - inset)
        lastMapInner.set(inner)
        canvas.save()
        canvas.clipRect(inner)

        accentPaint.style = Paint.Style.FILL
        accentPaint.color = Color.parseColor("#0B1324")
        canvas.drawRect(inner, accentPaint)

        val centerX = if (followPlayer) t.worldX else manualCenterX
        val centerY = if (followPlayer) t.worldY else manualCenterY
        val minSide = min(inner.width(), inner.height()).coerceAtLeast(100f)
        val vp = TeyvatMapViewport(
            centerWorldX = centerX,
            centerWorldY = centerY,
            unitsPerScreenPx = zoomSpanUnits / minSide,
            viewWidthPx = inner.width(),
            viewHeightPx = inner.height()
        )
        lastMapViewport = vp

        val halfWU = inner.width() * 0.5f * vp.unitsPerScreenPx
        val halfHU = inner.height() * 0.5f * vp.unitsPerScreenPx
        val minWx = vp.centerWorldX - halfWU
        val maxWx = vp.centerWorldX + halfWU
        val minWy = vp.centerWorldY - halfHU
        val maxWy = vp.centerWorldY + halfHU

        // 1a. Offline immediate backdrop (mainland atlas or GatherAtlas 4u/px)
        drawOfflineMapBackdrop(canvas, inner, vp, t, minWx, maxWx, minWy, maxWy)

        // 1b. Sharp HD cached MiHoYo tiles (1u/px or 2u/px) composited seamlessly on top!
        val hdHits = drawHdTileOverlay(canvas, inner, vp, t, minWx, maxWx, minWy, maxWy)
        activeHdZoomLabel = hdHits

        // 2. Crisp tactical world-unit coordinate grid
        val step = TeyvatMapViewport.gridStepUnits(vp.unitsPerScreenPx)
        val startGx = floor(minWx / step) * step
        val startGy = floor(minWy / step) * step
        dimPaint.textSize = u(9f)
        var gx = startGx
        while (gx <= maxWx) {
            val sx = inner.left + vp.worldToScreenX(gx)
            canvas.drawLine(sx, inner.top, sx, inner.bottom, gridPaint)
            if (!compact) canvas.drawText("${gx.toInt()}", sx + u(3f), inner.bottom - u(4f), dimPaint)
            gx += step
        }
        var gy = startGy
        while (gy <= maxWy) {
            val sy = inner.top + vp.worldToScreenY(gy)
            canvas.drawLine(inner.left, sy, inner.right, sy, gridPaint)
            if (!compact) canvas.drawText("${gy.toInt()}", inner.left + u(4f), sy - u(3f), dimPaint)
            gy += step
        }

        // 3. Official Real-Game Teleport Waypoints / Statues of the Seven / Domains (clean default map!)
        val cat = resourceCatalog
        if (cat != null && t.mapId == 2 && t.layer == 0) {
            val visAnchors = cat.queryAnchors(minWx, minWy, maxWx, maxWy)
            for (anc in visAnchors) {
                val ax = inner.left + vp.worldToScreenX(anc.x)
                val ay = inner.top + vp.worldToScreenY(anc.y)
                val iconLabel = when (anc.kind) {
                    "statue" -> "七天神像"
                    "domain" -> "秘境"
                    else -> "传送锚点"
                }
                val iconBmp = mapIconCache.getIconOrFetch(iconLabel) { postInvalidate() }
                val iconHalf = u(if (anc.kind == "statue") 13f else 10.5f)
                if (iconBmp != null && !iconBmp.isRecycled) {
                    // Subtle dark halo behind official PNG so it pops sharply on any terrain
                    accentPaint.style = Paint.Style.FILL
                    accentPaint.color = Color.parseColor("#8808111F")
                    canvas.drawCircle(ax, ay, iconHalf + u(1.5f), accentPaint)
                    srcRect.set(0, 0, iconBmp.width, iconBmp.height)
                    dstRect.set(ax - iconHalf, ay - iconHalf, ax + iconHalf, ay + iconHalf)
                    canvas.drawBitmap(iconBmp, srcRect, dstRect, mapBmpPaint)
                } else {
                    val r = u(if (anc.kind == "statue") 7.5f else 5.5f)
                    tmpPath.reset()
                    tmpPath.moveTo(ax, ay - r); tmpPath.lineTo(ax + r, ay)
                    tmpPath.lineTo(ax, ay + r); tmpPath.lineTo(ax - r, ay); tmpPath.close()
                    accentPaint.style = Paint.Style.FILL
                    accentPaint.color = if (anc.kind == "statue") Color.parseColor("#FFE082") else Color.parseColor("#7CE8FF")
                    canvas.drawPath(tmpPath, accentPaint)
                    accentPaint.style = Paint.Style.STROKE
                    accentPaint.strokeWidth = u(1.2f)
                    accentPaint.color = Color.parseColor("#0A1324")
                    canvas.drawPath(tmpPath, accentPaint)
                }
            }

            // 4. Official Material Icon Pins (shown ONLY when toggled ON, decluttered so icons never pile up!)
            if (showResources) {
                val matFilter = currentMaterialFilter()
                val resNodes = cat.queryViewport(minWx, minWy, maxWx, maxWy, matFilter, limit = 220)
                val pinR = u(if (zoomSpanUnits <= 520f) 10.5f else 8.0f)
                val minSpacingSq = (pinR * 2.15f) * (pinR * 2.15f)
                val placedX = FloatArray(resNodes.size)
                val placedY = FloatArray(resNodes.size)
                var placedCnt = 0
                val showNames = !compact && zoomSpanUnits <= 420f && matFilter != null
                textPaint.textSize = u(8.2f)
                for (node in resNodes) {
                    val nx = inner.left + vp.worldToScreenX(node.x)
                    val ny = inner.top + vp.worldToScreenY(node.y)
                    // Screen-space decluttering: skip overlapping pins when zoomed far out
                    var tooClose = false
                    for (k in 0 until placedCnt) {
                        val dx = nx - placedX[k]
                        val dy = ny - placedY[k]
                        if (dx * dx + dy * dy < minSpacingSq) {
                            tooClose = true
                            break
                        }
                    }
                    if (tooClose) continue
                    placedX[placedCnt] = nx
                    placedY[placedCnt] = ny
                    placedCnt++

                    val iconBmp = mapIconCache.getIconOrFetch(node.material) { postInvalidate() }
                    accentPaint.style = Paint.Style.FILL
                    accentPaint.color = Color.parseColor("#E6142033")
                    canvas.drawCircle(nx, ny, pinR, accentPaint)
                    accentPaint.style = Paint.Style.STROKE
                    accentPaint.strokeWidth = u(1.4f)
                    accentPaint.color = materialColor(node.material)
                    canvas.drawCircle(nx, ny, pinR, accentPaint)
                    if (iconBmp != null && !iconBmp.isRecycled) {
                        val ir = pinR * 0.78f
                        srcRect.set(0, 0, iconBmp.width, iconBmp.height)
                        dstRect.set(nx - ir, ny - ir, nx + ir, ny + ir)
                        canvas.drawBitmap(iconBmp, srcRect, dstRect, mapBmpPaint)
                    } else {
                        accentPaint.style = Paint.Style.FILL
                        accentPaint.color = materialColor(node.material)
                        canvas.drawCircle(nx, ny, pinR * 0.42f, accentPaint)
                    }
                    if (showNames && placedCnt <= 28) {
                        textPaint.color = Color.parseColor("#EFF6FF")
                        canvas.drawText(node.material.take(4), nx + pinR + u(3f), ny + u(3f), textPaint)
                    }
                }
                textPaint.color = Color.parseColor("#DCE8FA")
            }
        }

        // 5. Learned Spatial Experience Memory (green corridor arrows + coral obstacles)
        for (cell in t.spatialCells) {
            val sx = inner.left + vp.worldToScreenX(cell.worldX)
            val sy = inner.top + vp.worldToScreenY(cell.worldY)
            if (sx < inner.left - u(12f) || sx > inner.right + u(12f) ||
                sy < inner.top - u(12f) || sy > inner.bottom + u(12f)
            ) continue
            if (cell.maxObstacleRisk >= 0.35f) {
                accentPaint.style = Paint.Style.FILL
                accentPaint.color = Color.argb((cell.maxObstacleRisk * 140).toInt().coerceIn(45, 160), 255, 92, 119)
                canvas.drawCircle(sx, sy, u(5.5f), accentPaint)
            }
            if (cell.corridorConfidence >= 0.08f) {
                linePaint.color = Color.argb((130 + cell.corridorConfidence * 125).toInt().coerceIn(110, 255), 62, 226, 154)
                linePaint.strokeWidth = u(2.2f)
                val len = u(10f)
                canvas.drawLine(sx, sy, sx + cell.corridorCos * len, sy + cell.corridorSin * len, linePaint)
            }
        }

        // 6. Interactive Box-Selected Auto-Planned Route (box rect + A*/NN polyline + numbered toggleable stops)
        val plan = activeBoxPlan
        if (plan != null) {
            val bx0 = inner.left + vp.worldToScreenX(plan.minX)
            val by0 = inner.top + vp.worldToScreenY(plan.minY)
            val bx1 = inner.left + vp.worldToScreenX(plan.maxX)
            val by1 = inner.top + vp.worldToScreenY(plan.maxY)
            tmpRect.set(min(bx0, bx1), min(by0, by1), max(bx0, bx1), max(by0, by1))
            accentPaint.style = Paint.Style.FILL
            accentPaint.color = Color.parseColor("#183EE8FF")
            canvas.drawRect(tmpRect, accentPaint)
            dashedPaint.strokeWidth = u(1.6f)
            dashedPaint.color = Color.parseColor("#BB3EE8FF")
            canvas.drawRect(tmpRect, dashedPaint)

            if (plan.polyline.size >= 2) {
                tmpPath.reset()
                plan.polyline.forEachIndexed { idx, (px, py) ->
                    val sx = inner.left + vp.worldToScreenX(px)
                    val sy = inner.top + vp.worldToScreenY(py)
                    if (idx == 0) tmpPath.moveTo(sx, sy) else tmpPath.lineTo(sx, sy)
                }
                linePaint.color = Color.parseColor("#F5C96B")
                linePaint.strokeWidth = u(2.8f)
                canvas.drawPath(tmpPath, linePaint)
            }
            val hitPad = u(14f)
            textPaint.textSize = u(9f)
            for (stop in plan.stops) {
                val sx = inner.left + vp.worldToScreenX(stop.node.x)
                val sy = inner.top + vp.worldToScreenY(stop.node.y)
                val r = u(if (stop.enabled) 9.5f else 6.5f)
                accentPaint.style = Paint.Style.FILL
                accentPaint.color = if (stop.enabled) Color.parseColor("#FF7A45") else Color.parseColor("#555F70")
                canvas.drawCircle(sx, sy, r, accentPaint)
                accentPaint.style = Paint.Style.STROKE
                accentPaint.strokeWidth = u(1.5f)
                accentPaint.color = Color.parseColor("#FFF5E0")
                canvas.drawCircle(sx, sy, r, accentPaint)
                if (stop.enabled) {
                    val lbl = "${stop.orderIndex}"
                    textPaint.color = Color.parseColor("#0A101D")
                    canvas.drawText(lbl, sx - textPaint.measureText(lbl) * 0.5f, sy + u(3.2f), textPaint)
                }
                pendingStopHitTargets.add(RectF(sx - hitPad, sy - hitPad, sx + hitPad, sy + hitPad) to stop.node.id)
            }
            textPaint.color = Color.parseColor("#DCE8FA")
        }

        // 7. Historical GPS Breadcrumb Trail (cyan)
        if (t.trail.size >= 2) {
            tmpPath.reset()
            t.trail.forEachIndexed { idx, (tx, ty) ->
                val sx = inner.left + vp.worldToScreenX(tx)
                val sy = inner.top + vp.worldToScreenY(ty)
                if (idx == 0) tmpPath.moveTo(sx, sy) else tmpPath.lineTo(sx, sy)
            }
            linePaint.color = Color.parseColor("#C03EE8FF")
            linePaint.strokeWidth = u(2.4f)
            canvas.drawPath(tmpPath, linePaint)
        }

        // 8. Active Mission Planned Path (golden polyline)
        if (t.waypoints.isNotEmpty()) {
            tmpPath.reset()
            val px = inner.left + vp.worldToScreenX(t.worldX)
            val py = inner.top + vp.worldToScreenY(t.worldY)
            tmpPath.moveTo(px, py)
            for (i in t.waypointIndex.coerceAtLeast(0) until t.waypoints.size) {
                val (wx, wy) = t.waypoints[i]
                tmpPath.lineTo(inner.left + vp.worldToScreenX(wx), inner.top + vp.worldToScreenY(wy))
            }
            linePaint.color = Color.parseColor("#E6F0CA7A")
            linePaint.strokeWidth = u(2.8f)
            canvas.drawPath(tmpPath, linePaint)
        }

        // 9. Long-Range Macro Target (magenta-gold diamond + dashed guide)
        if (t.hasMacroTarget && (t.macroTargetX != 0f || t.macroTargetY != 0f)) {
            val msx = inner.left + vp.worldToScreenX(t.macroTargetX)
            val msy = inner.top + vp.worldToScreenY(t.macroTargetY)
            val psx = inner.left + vp.worldToScreenX(t.worldX)
            val psy = inner.top + vp.worldToScreenY(t.worldY)
            dashedPaint.strokeWidth = u(1.4f)
            dashedPaint.color = Color.parseColor("#88E07BFF")
            canvas.drawLine(psx, psy, msx, msy, dashedPaint)
            if (msx in inner.left..inner.right && msy in inner.top..inner.bottom) {
                val r = u(11f)
                tmpPath.reset()
                tmpPath.moveTo(msx, msy - r); tmpPath.lineTo(msx + r, msy)
                tmpPath.lineTo(msx, msy + r); tmpPath.lineTo(msx - r, msy); tmpPath.close()
                accentPaint.style = Paint.Style.STROKE
                accentPaint.strokeWidth = u(2.2f)
                accentPaint.color = Color.parseColor("#E07BFF")
                canvas.drawPath(tmpPath, accentPaint)
                textPaint.textSize = u(9.5f)
                textPaint.color = Color.parseColor("#F4CCFF")
                canvas.drawText("远:${t.macroTargetName.take(10)}", msx + u(13f), msy + u(3.5f), textPaint)
            } else {
                val ang = atan2((msy - psy).toDouble(), (msx - psx).toDouble())
                val ex = (psx + cos(ang).toFloat() * min(inner.width(), inner.height()) * 0.44f)
                    .coerceIn(inner.left + u(22f), inner.right - u(60f))
                val ey = (psy + sin(ang).toFloat() * min(inner.width(), inner.height()) * 0.44f)
                    .coerceIn(inner.top + u(46f), inner.bottom - u(32f))
                accentPaint.style = Paint.Style.FILL
                accentPaint.color = Color.parseColor("#E07BFF")
                canvas.drawCircle(ex, ey, u(5.5f), accentPaint)
                textPaint.textSize = u(9f)
                textPaint.color = Color.parseColor("#F4CCFF")
                canvas.drawText("远→${t.macroDistUnits.toInt()}u", ex + u(8f), ey + u(3.5f), textPaint)
            }
            textPaint.color = Color.parseColor("#DCE8FA")
        }

        // 10. Short-Term Local Target Reticle (coral red)
        if (t.hasTarget) {
            val tsx = inner.left + vp.worldToScreenX(t.targetX)
            val tsy = inner.top + vp.worldToScreenY(t.targetY)
            if (tsx in inner.left..inner.right && tsy in inner.top..inner.bottom) {
                accentPaint.style = Paint.Style.STROKE
                accentPaint.strokeWidth = u(2.2f)
                accentPaint.color = Color.parseColor("#FF5C77")
                canvas.drawCircle(tsx, tsy, u(10.5f), accentPaint)
                accentPaint.style = Paint.Style.FILL
                canvas.drawCircle(tsx, tsy, u(4f), accentPaint)
                textPaint.textSize = u(9.5f)
                textPaint.color = Color.parseColor("#FFD2DA")
                canvas.drawText("近:${t.targetName.take(12)}", tsx + u(13f), tsy + u(3.5f), textPaint)
                textPaint.color = Color.parseColor("#DCE8FA")
            }
        }

        // 11. Live Player Marker + Camera View Cone
        val psx = inner.left + vp.worldToScreenX(t.worldX)
        val psy = inner.top + vp.worldToScreenY(t.worldY)
        val coneR = u(30f)
        val deg = Math.toDegrees(t.headingRad).toFloat()
        accentPaint.style = Paint.Style.FILL
        accentPaint.color = Color.parseColor("#443EE8FF")
        tmpRect.set(psx - coneR, psy - coneR, psx + coneR, psy + coneR)
        canvas.drawArc(tmpRect, deg - 35f, 70f, true, accentPaint)

        accentPaint.style = Paint.Style.STROKE
        accentPaint.strokeWidth = u(1.8f)
        accentPaint.color = if (t.gpsNcc >= 0.55f) Color.parseColor("#3EE29A") else Color.parseColor("#FFB84D")
        canvas.drawCircle(psx, psy, u(9.5f), accentPaint)

        val hx = cos(t.headingRad).toFloat()
        val hy = sin(t.headingRad).toFloat()
        tmpPath.reset()
        tmpPath.moveTo(psx + hx * u(10f), psy + hy * u(10f))
        tmpPath.lineTo(psx - hx * u(7f) - hy * u(5.5f), psy - hy * u(7f) + hx * u(5.5f))
        tmpPath.lineTo(psx - hx * u(7f) + hy * u(5.5f), psy - hy * u(7f) - hx * u(5.5f))
        tmpPath.close()
        accentPaint.style = Paint.Style.FILL
        accentPaint.color = Color.parseColor("#3EE8FF")
        canvas.drawPath(tmpPath, accentPaint)

        // 12. Active Dragging Selection Box
        if (boxDragging) {
            tmpRect.set(
                min(boxStartScreenX, boxCurScreenX),
                min(boxStartScreenY, boxCurScreenY),
                max(boxStartScreenX, boxCurScreenX),
                max(boxStartScreenY, boxCurScreenY)
            )
            accentPaint.style = Paint.Style.FILL
            accentPaint.color = Color.parseColor("#2A3EE8FF")
            canvas.drawRect(tmpRect, accentPaint)
            linePaint.color = Color.parseColor("#3EE8FF")
            linePaint.strokeWidth = u(2f)
            canvas.drawRect(tmpRect, linePaint)
        }

        // 13. Floating Top-Left Compact GPS & Target Status Chip (no full-width title bar!)
        drawMapTopChip(canvas, inner, t, compact)

        // 14. Floating Top-Right Interactive Controls (+ / - / 跟随 / 资源筛选 / 框选规划)
        drawMapControls(canvas, inner, compact)

        // 15. Floating Bottom-Left Box-Plan Action Strip or Key-Capture Binding Bar
        if (keyCaptureMode) {
            drawKeyCaptureBindingBar(canvas, inner)
        } else if (plan != null) {
            drawBoxPlanActionBar(canvas, inner, plan)
        }

        // 15b. Instant Action Feedback Toast Pill (center-top below controls)
        if (toastText.isNotBlank() && System.currentTimeMillis() < toastUntilMs) {
            textPaint.textSize = u(10.5f)
            val tw = textPaint.measureText(toastText) + u(24f)
            val th = u(26f)
            val cx = inner.centerX()
            val ty = inner.top + u(64f)
            tmpRect.set(cx - tw * 0.5f, ty, cx + tw * 0.5f, ty + th)
            accentPaint.style = Paint.Style.FILL
            accentPaint.color = Color.parseColor("#E8162C4A")
            canvas.drawRoundRect(tmpRect, u(13f), u(13f), accentPaint)
            panelStroke.color = Color.parseColor("#3EE8FF")
            canvas.drawRoundRect(tmpRect, u(13f), u(13f), panelStroke)
            panelStroke.color = Color.parseColor("#2A3E63")
            textPaint.color = Color.parseColor("#F4FAFF")
            val base = tmpRect.centerY() - (textPaint.ascent() + textPaint.descent()) * 0.5f
            canvas.drawText(toastText, cx - textPaint.measureText(toastText) * 0.5f, base, textPaint)
            textPaint.color = Color.parseColor("#DCE8FA")
        }

        // 16. Scale Bar (bottom-right)
        val scaleUnits = TeyvatMapViewport.gridStepUnits(vp.unitsPerScreenPx)
        val scalePx = scaleUnits / vp.unitsPerScreenPx.coerceAtLeast(1e-4f)
        val sbRight = inner.right - u(12f)
        val sbY = inner.bottom - u(14f)
        if (scalePx > u(18f) && scalePx < inner.width() * 0.35f) {
            linePaint.strokeWidth = u(2.2f)
            linePaint.color = Color.parseColor("#E6C27A")
            canvas.drawLine(sbRight - scalePx, sbY, sbRight, sbY, linePaint)
            canvas.drawLine(sbRight - scalePx, sbY - u(3.5f), sbRight - scalePx, sbY + u(3.5f), linePaint)
            canvas.drawLine(sbRight, sbY - u(3.5f), sbRight, sbY + u(3.5f), linePaint)
            dimPaint.textSize = u(9.5f)
            val sLabel = "${scaleUnits.toInt()}u"
            canvas.drawText(sLabel, sbRight - scalePx * 0.5f - dimPaint.measureText(sLabel) * 0.5f, sbY - u(6f), dimPaint)
        }

        canvas.restore()
    }

    private fun drawOfflineMapBackdrop(
        canvas: Canvas,
        inner: RectF,
        vp: TeyvatMapViewport,
        t: JevHudTelemetry,
        minWx: Float,
        maxWx: Float,
        minWy: Float,
        maxWy: Float
    ) {
        if (t.mapId != 2 || t.layer != 0) return
        val atlas = atlasBitmap
        var drewMainland = false
        if (atlas != null && !atlas.isRecycled) {
            val atlasMaxWx = MinimapLocalizer.DEFAULT_MIN_X + atlas.width * MinimapLocalizer.DEFAULT_UNITS_PER_ATLAS_PX
            val atlasMaxWy = MinimapLocalizer.DEFAULT_MIN_Y + atlas.height * MinimapLocalizer.DEFAULT_UNITS_PER_ATLAS_PX
            val cMinWx = max(minWx, MinimapLocalizer.DEFAULT_MIN_X)
            val cMaxWx = min(maxWx, atlasMaxWx)
            val cMinWy = max(minWy, MinimapLocalizer.DEFAULT_MIN_Y)
            val cMaxWy = min(maxWy, atlasMaxWy)
            if (cMaxWx > cMinWx && cMaxWy > cMinWy) {
                srcRect.set(
                    floor(vp.worldToAtlasPxX(cMinWx)).toInt().coerceIn(0, atlas.width - 1),
                    floor(vp.worldToAtlasPxY(cMinWy)).toInt().coerceIn(0, atlas.height - 1),
                    ceil(vp.worldToAtlasPxX(cMaxWx)).toInt().coerceIn(1, atlas.width),
                    ceil(vp.worldToAtlasPxY(cMaxWy)).toInt().coerceIn(1, atlas.height)
                )
                dstRect.set(
                    inner.left + vp.worldToScreenX(cMinWx),
                    inner.top + vp.worldToScreenY(cMinWy),
                    inner.left + vp.worldToScreenX(cMaxWx),
                    inner.top + vp.worldToScreenY(cMaxWy)
                )
                canvas.drawBitmap(atlas, srcRect, dstRect, mapBmpPaint)
                drewMainland = true
            }
        }
        if (!drewMainland) {
            requestExtendedPatchIfNeeded(vp.centerWorldX, vp.centerWorldY)
            val patch = extendedPatch
            if (patch != null && !patch.bitmap.isRecycled) {
                val pMaxWx = patch.minX + patch.bitmap.width * patch.unitsPerPx
                val pMaxWy = patch.minY + patch.bitmap.height * patch.unitsPerPx
                val cMinWx = max(minWx, patch.minX)
                val cMaxWx = min(maxWx, pMaxWx)
                val cMinWy = max(minWy, patch.minY)
                val cMaxWy = min(maxWy, pMaxWy)
                if (cMaxWx > cMinWx && cMaxWy > cMinWy) {
                    srcRect.set(
                        floor((cMinWx - patch.minX) / patch.unitsPerPx).toInt().coerceIn(0, patch.bitmap.width - 1),
                        floor((cMinWy - patch.minY) / patch.unitsPerPx).toInt().coerceIn(0, patch.bitmap.height - 1),
                        ceil((cMaxWx - patch.minX) / patch.unitsPerPx).toInt().coerceIn(1, patch.bitmap.width),
                        ceil((cMaxWy - patch.minY) / patch.unitsPerPx).toInt().coerceIn(1, patch.bitmap.height)
                    )
                    dstRect.set(
                        inner.left + vp.worldToScreenX(cMinWx),
                        inner.top + vp.worldToScreenY(cMinWy),
                        inner.left + vp.worldToScreenX(cMaxWx),
                        inner.top + vp.worldToScreenY(cMaxWy)
                    )
                    canvas.drawBitmap(patch.bitmap, srcRect, dstRect, mapBmpPaint)
                }
            }
        }
    }

    private fun drawHdTileOverlay(
        canvas: Canvas,
        inner: RectF,
        vp: TeyvatMapViewport,
        t: JevHudTelemetry,
        minWx: Float,
        maxWx: Float,
        minWy: Float,
        maxWy: Float
    ): String {
        if (t.mapId != 2 || t.layer != 0) return "离线"
        val scheme = hdTileCache.currentScheme { postInvalidate() } ?: return "离线4u"
        val zoom = scheme.chooseZoom(vp.unitsPerScreenPx)
        val tx0 = scheme.worldToTileX(minWx, zoom)
        val tx1 = scheme.worldToTileX(maxWx, zoom)
        val ty0 = scheme.worldToTileY(minWy, zoom)
        val ty1 = scheme.worldToTileY(maxWy, zoom)
        // Guard against extreme zoomed-out view spawning too many tile fetches at once
        if ((tx1 - tx0 + 1) * (ty1 - ty0 + 1) > 48) return "离线4u"

        var drawn = 0
        var requested = 0
        for (ty in ty0..ty1) {
            for (tx in tx0..tx1) {
                val spec = scheme.buildTileSpec(zoom, tx, ty) ?: continue
                requested++
                val bmp = hdTileCache.getTileOrFetch(spec) { postInvalidate() } ?: continue
                srcRect.set(0, 0, bmp.width, bmp.height)
                dstRect.set(
                    inner.left + vp.worldToScreenX(spec.worldMinX),
                    inner.top + vp.worldToScreenY(spec.worldMinY),
                    inner.left + vp.worldToScreenX(spec.worldMinX + spec.worldSize),
                    inner.top + vp.worldToScreenY(spec.worldMinY + spec.worldSize)
                )
                canvas.drawBitmap(bmp, srcRect, dstRect, mapBmpPaint)
                drawn++
            }
        }
        canvas.drawRect(inner, mapTintPaint)
        val uLabel = when (zoom) {
            0 -> "HD 1u"
            -1 -> "HD 2u"
            else -> "HD 4u"
        }
        return if (drawn > 0) "$uLabel($drawn/$requested)" else "加载$uLabel"
    }

    private fun drawMapTopChip(canvas: Canvas, inner: RectF, t: JevHudTelemetry, compact: Boolean) {
        val chipW = min(inner.width() * 0.50f, u(350f))
        val chipH = u(if (compact) 34f else 44f)
        tmpRect.set(inner.left + u(8f), inner.top + u(8f), inner.left + u(8f) + chipW, inner.top + u(8f) + chipH)
        accentPaint.style = Paint.Style.FILL
        accentPaint.color = Color.parseColor("#D40A1120")
        canvas.drawRoundRect(tmpRect, u(7f), u(7f), accentPaint)
        canvas.drawRoundRect(tmpRect, u(7f), u(7f), panelStroke)

        titlePaint.textSize = u(if (compact) 9.8f else 11.5f)
        val gpsText = if (t.hasGps) {
            String.format(Locale.US, "GPS (%.0f, %.0f) NCC=%.2f · %s", t.worldX, t.worldY, t.gpsNcc, activeHdZoomLabel)
        } else {
            String.format(Locale.US, "PRIOR (%.0f, %.0f) · %s", t.worldX, t.worldY, activeHdZoomLabel)
        }
        canvas.drawText(gpsText, tmpRect.left + u(9f), tmpRect.top + chipH * 0.43f, titlePaint)

        textPaint.textSize = u(if (compact) 8.5f else 9.8f)
        val subLine = if (t.hasMacroTarget && t.hasTarget) {
            String.format(Locale.US, "远:%s(%.0fu) | 近:%s", t.macroTargetName.take(8), t.macroDistUnits, t.targetName.take(10))
        } else if (t.hasTarget) {
            String.format(Locale.US, "目标:%s 距%.0fu | 资源库=%d", t.targetName.take(10), t.remainingDistUnits, resourceCatalog?.nodes?.size ?: 0)
        } else {
            "状态:${t.missionLabel.take(14)} | 视野:${zoomSpanUnits.toInt()}u"
        }
        canvas.drawText(subLine, tmpRect.left + u(9f), tmpRect.top + chipH * 0.83f, textPaint)
    }

    private fun drawMapControls(canvas: Canvas, inner: RectF, compact: Boolean) {
        // Place interactive controls safely BELOW Lenovo ZUI's top 0..52px StatusBar2 / caption-touch zone!
        val topSafe = max(u(40f), 58f)
        val btnH = u(if (compact) 28f else 34f)
        val gap = u(6f)
        val rightEdge = inner.right - u(10f)
        var curTop = inner.top + topSafe

        // Vertical right-edge tactile dock: [＋], [－], [⌖跟随], [🌿资源], [▢框选], [⌨键位]
        // (guaranteed outside top 0..52px system gesture strip and bottom taskbar dock!)
        fun addDockBtn(label: String, active: Boolean, bgHex: String, onClick: () -> Unit) {
            textPaint.textSize = u(if (compact) 9.5f else 10.5f)
            val bw = max(u(54f), textPaint.measureText(label) + u(18f))
            val r = RectF(rightEdge - bw, curTop, rightEdge, curTop + btnH)
            accentPaint.style = Paint.Style.FILL
            accentPaint.color = Color.parseColor(if (active) "#24577A" else bgHex)
            canvas.drawRoundRect(r, u(7f), u(7f), accentPaint)
            panelStroke.color = Color.parseColor(if (active) "#3EE8FF" else "#3B5585")
            canvas.drawRoundRect(r, u(7f), u(7f), panelStroke)
            panelStroke.color = Color.parseColor("#2A3E63")
            textPaint.color = Color.parseColor(if (active) "#F2FBFF" else "#E2EEFF")
            val base = r.centerY() - (textPaint.ascent() + textPaint.descent()) * 0.5f
            canvas.drawText(label, r.centerX() - textPaint.measureText(label) * 0.5f, base, textPaint)
            textPaint.color = Color.parseColor("#DCE8FA")
            pendingHitButtons.add(r to onClick)
            curTop = r.bottom + gap
        }

        addDockBtn("＋ 放大", false, "#DD111E36") {
            performShortcutAction(HudShortcutAction.ZOOM_IN)
        }
        addDockBtn("－ 缩小", false, "#DD111E36") {
            performShortcutAction(HudShortcutAction.ZOOM_OUT)
        }
        addDockBtn(if (followPlayer) "⌖ 跟随" else "✋ 自由", followPlayer, "#DD111E36") {
            performShortcutAction(HudShortcutAction.TOGGLE_FOLLOW)
        }
        val filterLbl = when {
            !showResources -> "🌿 资源:关"
            else -> "🌿 ${currentMaterialFilter()?.take(4) ?: "全部"}"
        }
        addDockBtn(filterLbl, showResources, "#DD111E36") {
            cycleMaterialFilter()
        }
        addDockBtn(if (boxSelectMode) "▢ 拖框中" else "▢ 框选", boxSelectMode, "#DD111E36") {
            performShortcutAction(HudShortcutAction.TOGGLE_BOX_SELECT)
        }
        addDockBtn(if (keyCaptureMode) "⌨ 采集中" else "⌨ 键位", keyCaptureMode, "#DD111E36") {
            keyCaptureMode = !keyCaptureMode
            if (keyCaptureMode) {
                showHudToast("⌨ 键位采集已开 · 正在监听4秒外屏侧键/快捷键")
                ExternalHudBus.onRequestKeyScan?.invoke()
            } else {
                showHudToast("已退出键位采集")
            }
        }
    }

    private fun drawKeyCaptureBindingBar(canvas: Canvas, inner: RectF) {
        val barH = u(34f)
        val bot = inner.bottom - u(8f)
        val left = inner.left + u(8f)
        val totalW = (inner.width() - u(132f)).coerceAtLeast(u(220f))
        tmpRect.set(left, bot - barH, left + totalW, bot)
        accentPaint.style = Paint.Style.FILL
        accentPaint.color = Color.parseColor("#EC101E36")
        canvas.drawRoundRect(tmpRect, u(7f), u(7f), accentPaint)
        panelStroke.color = Color.parseColor("#3EE8FF")
        canvas.drawRoundRect(tmpRect, u(7f), u(7f), panelStroke)
        panelStroke.color = Color.parseColor("#2A3E63")

        val cap = lastCapturedKey
        val info = if (cap != null) {
            "捕获 ${cap.shortLabel()} → 点右侧绑定:"
        } else {
            "⌨ 键位采集已开 (已绑${shortcutMapper.customCount()}键) · 请按外屏侧键"
        }
        textPaint.textSize = u(9.2f)
        val base = tmpRect.centerY() - (textPaint.ascent() + textPaint.descent()) * 0.5f

        var rx = tmpRect.right - u(5f)
        fun addBindBtn(lbl: String, bg: String, onClick: () -> Unit) {
            val bw = textPaint.measureText(lbl) + u(12f)
            val r = RectF(rx - bw, tmpRect.top + u(4f), rx, tmpRect.bottom - u(4f))
            accentPaint.style = Paint.Style.FILL
            accentPaint.color = Color.parseColor(bg)
            canvas.drawRoundRect(r, u(5f), u(5f), accentPaint)
            textPaint.color = Color.parseColor("#F4FAFF")
            canvas.drawText(lbl, r.centerX() - textPaint.measureText(lbl) * 0.5f, base, textPaint)
            pendingHitButtons.add(r to onClick)
            rx = r.left - u(4f)
        }

        addBindBtn("完成", "#3B2230") { keyCaptureMode = false }
        addBindBtn("扫侧键", "#274D3C") {
            showHudToast("⌨ 正在监听 4 秒硬件侧键，请立即按下...")
            ExternalHudBus.onRequestKeyScan?.invoke()
        }
        if (cap != null) {
            val bindTargets = listOf(
                "框选" to HudShortcutAction.TOGGLE_BOX_SELECT,
                "资源" to HudShortcutAction.CYCLE_RESOURCE,
                "跟随" to HudShortcutAction.TOGGLE_FOLLOW,
                "缩小" to HudShortcutAction.ZOOM_OUT,
                "放大" to HudShortcutAction.ZOOM_IN
            )
            for ((lbl, act) in bindTargets) {
                addBindBtn(lbl, "#1E4C6E") {
                    shortcutMapper.bind(cap, act)
                    shortcutPrefs.edit().putString("custom_bindings", shortcutMapper.exportBindings()).apply()
                    showHudToast("✓ 已绑定 ${cap.shortLabel()} → ${act.labelZh}")
                }
            }
        }
        val availW = (rx - left - u(12f)).coerceAtLeast(u(40f))
        textPaint.color = Color.parseColor("#DCE8FA")
        val fit = textPaint.breakText(info, true, availW, null)
        canvas.drawText(info.substring(0, fit), left + u(8f), base, textPaint)
    }

    private fun drawBoxPlanActionBar(canvas: Canvas, inner: RectF, plan: HudBoxRoutePlan) {
        val barH = u(28f)
        val bot = inner.bottom - u(8f)
        val left = inner.left + u(8f)
        val activeCnt = plan.activeStops.size
        val algo = if (plan.usesAStar) "A*+2opt" else "NN+2opt"
        val info = "规划:${activeCnt}/${plan.stops.size}点 · ${plan.totalDistanceUnits.toInt()}u ($algo) 点序号可微调"
        textPaint.textSize = u(9.2f)
        val infoW = textPaint.measureText(info) + u(16f)
        val execW = u(74f)
        val clrW = u(46f)
        val totalW = min(inner.width() - u(100f), infoW + execW + clrW + u(16f))

        tmpRect.set(left, bot - barH, left + totalW, bot)
        accentPaint.style = Paint.Style.FILL
        accentPaint.color = Color.parseColor("#E00D172B")
        canvas.drawRoundRect(tmpRect, u(7f), u(7f), accentPaint)
        canvas.drawRoundRect(tmpRect, u(7f), u(7f), panelStroke)

        val base = tmpRect.centerY() - (textPaint.ascent() + textPaint.descent()) * 0.5f
        val availInfoW = (totalW - execW - clrW - u(20f)).coerceAtLeast(u(40f))
        val fit = textPaint.breakText(info, true, availInfoW, null)
        canvas.drawText(info.substring(0, fit), left + u(8f), base, textPaint)

        val clrRect = RectF(tmpRect.right - clrW - u(5f), tmpRect.top + u(3f), tmpRect.right - u(5f), tmpRect.bottom - u(3f))
        accentPaint.color = Color.parseColor("#3B2230")
        canvas.drawRoundRect(clrRect, u(5f), u(5f), accentPaint)
        textPaint.color = Color.parseColor("#FFB4BE")
        canvas.drawText("清除", clrRect.centerX() - textPaint.measureText("清除") * 0.5f, base, textPaint)
        pendingHitButtons.add(clrRect to { activeBoxPlan = null })

        val execRect = RectF(clrRect.left - execW - u(5f), tmpRect.top + u(3f), clrRect.left - u(5f), tmpRect.bottom - u(3f))
        accentPaint.color = if (activeCnt > 0) Color.parseColor("#216E50") else Color.parseColor("#2A3548")
        canvas.drawRoundRect(execRect, u(5f), u(5f), accentPaint)
        textPaint.color = Color.parseColor("#E9FFF6")
        canvas.drawText("▶ 执行规划", execRect.centerX() - textPaint.measureText("▶ 执行规划") * 0.5f, base, textPaint)
        if (activeCnt > 0) {
            pendingHitButtons.add(execRect to { ExternalHudBus.onExecutePlannedRoute?.invoke(plan) })
        }
        textPaint.color = Color.parseColor("#DCE8FA")
    }

    /**
     * Right Panel (38% width) — Scenario-Adaptive JEV Feature-Value Cockpit!
     */
    private fun drawFeatureRightPanel(canvas: Canvas, box: RectF, t: JevHudTelemetry, compact: Boolean) {
        drawCardFrame(canvas, box)
        when (t.sceneMode) {
            HudSceneMode.COMBAT_TACTICAL -> drawCombatFeaturePanel(canvas, box, t, compact)
            HudSceneMode.STORY_DIALOG -> drawStoryDialogPanel(canvas, box, t, compact)
            HudSceneMode.OVERLAND_TACTICAL -> drawOverlandFeaturePanel(canvas, box, t, compact)
        }
    }

    private fun drawOverlandFeaturePanel(canvas: Canvas, box: RectF, t: JevHudTelemetry, compact: Boolean) {
        val pad = u(if (compact) 7f else 10f)
        val left = box.left + pad
        val innerW = box.width() - pad * 2f
        val innerH = (box.height() - pad * 2f).coerceAtLeast(u(140f))
        var cy = box.top + pad

        // 1. Compact Status Strip (scene + control mode + compact 1-line MoE routing summary)
        val stripH = innerH * 0.062f
        tmpRect.set(left, cy, left + innerW, cy + stripH)
        canvas.drawRoundRect(tmpRect, u(6f), u(6f), subTilePaint)
        val dotColor = if (t.running) Color.parseColor("#3EE29A") else Color.parseColor("#FFB84D")
        accentPaint.style = Paint.Style.FILL
        accentPaint.color = dotColor
        canvas.drawCircle(left + u(10f), tmpRect.centerY(), u(4f), accentPaint)

        titlePaint.textSize = (stripH * 0.44f).coerceIn(u(9.5f), u(13f))
        val moeTopStr = if (t.moeTopExperts.isNotEmpty()) {
            "MoE E${t.moeTopExperts.joinToString("+")} ${t.moeLatencyUs}µs"
        } else {
            "MoE ${t.moeMode.name}"
        }
        val stripText = "JEV 特征监控 · ${t.controlModeLabel} · $moeTopStr"
        val base = tmpRect.centerY() - (titlePaint.ascent() + titlePaint.descent()) * 0.5f
        val fit = titlePaint.breakText(stripText, true, innerW - u(24f), null)
        canvas.drawText(stripText.substring(0, fit), left + u(19f), base, titlePaint)
        cy += stripH + u(6f)

        // 2. Navigation & Kinematic Numeric Feature Grid (2 rows x 4 cells = 8 exact numeric inputs!)
        val gridH = innerH * (if (compact) 0.22f else 0.19f)
        val headingDeg = ((Math.toDegrees(t.headingRad) % 360.0) + 360.0) % 360.0
        val navMetrics = listOf(
            FeatureCell("航向角 Heading", String.format(Locale.US, "%.0f°", headingDeg), (headingDeg / 360.0).toFloat(), "#3EE8FF"),
            FeatureCell("目标偏角 Bearing", String.format(Locale.US, "%+.2f", t.targetBearingNorm), (t.targetBearingNorm + 1f) * 0.5f, "#F0CA7A"),
            FeatureCell("光流 MotionFlow", String.format(Locale.US, "%.3f", t.motionFlow), (t.motionFlow * 2.2f).coerceIn(0f, 1f), "#3EE8FF"),
            FeatureCell("贴墙 WallImm", String.format(Locale.US, "%.2f", t.speedNorm), t.speedNorm, if (t.speedNorm > 0.45f) "#FF5C77" else "#3EE29A"),
            FeatureCell("净进展 Prog10s", String.format(Locale.US, "%+.2f", t.netProgress10s), (t.netProgress10s + 1f) * 0.5f, "#3EE29A"),
            FeatureCell("卡死 StuckScore", String.format(Locale.US, "%.2f", t.stuckScore), t.stuckScore, if (t.stuckScore > 0.5f) "#FF5C77" else "#7E9BFF"),
            FeatureCell("重访 Revisit", String.format(Locale.US, "%.2f", t.localRevisitDensity), t.localRevisitDensity, if (t.localRevisitDensity > 0.6f) "#FF5C77" else "#7E9BFF"),
            FeatureCell("记忆走廊 CorrConf", String.format(Locale.US, "%.2f", t.kinMemCorridorConf), t.kinMemCorridorConf, "#3EE29A")
        )
        drawFeatureGrid(canvas, left, cy, innerW, gridH, navMetrics, cols = 4)
        cy += gridH + u(6f)

        // 3. 3D Vision & Terrain Numeric Feature Block (5-sector radar + exact 5 floats + wall/drop/water/road/vis3d)
        val visH = innerH * (if (compact) 0.25f else 0.24f)
        val radarW = innerW * 0.42f
        drawClearanceRadarWithNumbers(canvas, left, cy, radarW, visH, t.clearSectors5)

        val terX = left + radarW + u(6f)
        val terW = innerW - radarW - u(6f)
        val terMetrics = listOf(
            FeatureCell("上墙 UpperWall", String.format(Locale.US, "%.2f", t.upperWallRatio), t.upperWallRatio, if (t.upperWallRatio > 0.45f) "#FF5C77" else "#8FA6C8"),
            FeatureCell("崖落 Dropoff", String.format(Locale.US, "%.2f", t.lowerDropoffRisk), t.lowerDropoffRisk, if (t.lowerDropoffRisk > 0.4f) "#FF5C77" else "#FFB84D"),
            FeatureCell("前方水面 Water", String.format(Locale.US, "%.2f", t.waterAheadRatio), t.waterAheadRatio, "#3EE8FF"),
            FeatureCell("路面 RoadAhead", String.format(Locale.US, "%.2f", t.roadAheadCenter), t.roadAheadCenter, "#3EE29A"),
            FeatureCell("3D壁/落/地", String.format(Locale.US, "%.1f/%.1f/%.1f", t.vis3dWallProb, t.vis3dDropProb, t.vis3dGroundProb), t.vis3dGroundProb, "#A8B8FF"),
            FeatureCell("V3D门控/前障", String.format(Locale.US, "%.0f%%/%.0f%%", t.visGate * 100f, t.kinMemObstacleAhead * 100f), t.visGate, "#F0CA7A")
        )
        drawFeatureGrid(canvas, terX, cy, terW, visH, terMetrics, cols = 2)
        cy += visH + u(6f)

        // 4. Vitals (HP & Stamina + swim/climb feasibility)
        val vitalsH = innerH * 0.115f
        val barGap = u(4f)
        val barH = (vitalsH - barGap) * 0.5f
        drawLabeledBar(canvas, left, cy, innerW, barH, "HP 血量 (${t.postureLabel})", t.hpRatio, "#3EE29A")
        cy += barH + barGap
        val stamLbl = String.format(Locale.US, "体力 (游%.2f / 爬%.2f · 空间%d格)", t.staminaSwimFeasible, t.staminaClimbFeasible, t.spatialCellCount)
        drawLabeledBar(canvas, left, cy, innerW, barH, stamLbl, t.staminaRatio, if (t.staminaRatio < 0.28f) "#FF5C77" else "#F0CA7A")
        cy += barH + u(6f)

        // 5. Compact Dual Joysticks + Button LEDs + Reward Sparkline (side by side)
        val ctrlH = innerH * (if (compact) 0.24f else 0.21f)
        val sticksW = innerW * 0.52f
        val stickR = min(sticksW * 0.21f, ctrlH * 0.34f).coerceAtLeast(u(15f))
        val stickCy = cy + stickR + u(4f)
        drawJoystick(canvas, left + sticksW * 0.26f, stickCy, stickR, "左摇杆", t.rawLx, t.rawLy, t.execLx, t.execLy)
        drawJoystick(canvas, left + sticksW * 0.74f, stickCy, stickR, "右摇杆", t.rawRx, 0f, t.execRx, 0f)
        drawButtonLeds(canvas, left, cy + ctrlH - u(17f), sticksW, u(16f), t.execButtonsMask, t.execRt)

        val sparkX = left + sticksW + u(6f)
        drawRewardSparkline(canvas, sparkX, cy, innerW - sticksW - u(6f), ctrlH, t.recentRewards)
        cy += ctrlH + u(6f)

        // 6. Live Event / Box-Route Summary Tail (fills remaining bottom area cleanly)
        val remainH = box.bottom - pad - cy
        if (remainH > u(18f)) {
            val lines = ArrayList<String>(8)
            activeBoxPlan?.let { p ->
                val names = p.activeStops.take(4).joinToString("→") { "${it.orderIndex}.${it.node.material}" }
                lines.add("★ 框选路径(${p.activeStops.size}点 ${p.totalDistanceUnits.toInt()}u): $names")
            }
            lines.addAll(t.recentLogs)
            if (lines.isEmpty()) {
                lines.add("待命监控中 · ${t.statusLine}")
                lines.add("提示: 地图右上可缩放/筛资源/框选自动规划路径")
            }
            val lineH = u(14f)
            dimPaint.textSize = u(9.2f)
            val maxLines = (remainH / lineH).toInt().coerceIn(1, 6)
            for (line in lines.take(maxLines)) {
                val fitLen = dimPaint.breakText(line, true, innerW - u(4f), null)
                val shown = if (fitLen < line.length && fitLen > 2) line.substring(0, fitLen - 1) + "…" else line.substring(0, fitLen)
                canvas.drawText(shown, left, cy + lineH * 0.78f, dimPaint)
                cy += lineH
            }
        }
    }

    private fun drawCombatFeaturePanel(canvas: Canvas, box: RectF, t: JevHudTelemetry, compact: Boolean) {
        val pad = u(10f)
        val left = box.left + pad
        val innerW = box.width() - pad * 2f
        val innerH = (box.height() - pad * 2f).coerceAtLeast(u(140f))
        var cy = box.top + pad

        // Combat header banner
        val hdrH = innerH * 0.08f
        tmpRect.set(left, cy, left + innerW, cy + hdrH)
        accentPaint.style = Paint.Style.FILL
        accentPaint.color = Color.parseColor("#4A1826")
        canvas.drawRoundRect(tmpRect, u(6f), u(6f), accentPaint)
        titlePaint.textSize = u(12.5f)
        titlePaint.color = Color.parseColor("#FFD2DA")
        val base = tmpRect.centerY() - (titlePaint.ascent() + titlePaint.descent()) * 0.5f
        canvas.drawText("⚔ 战斗态势特征监控 · 危险度 ${(t.combatDangerScore * 100f).toInt()}%", left + u(10f), base, titlePaint)
        titlePaint.color = Color.parseColor("#F2CF82")
        cy += hdrH + u(8f)

        // Active & Party HP bars
        val barH = u(18f)
        drawLabeledBar(canvas, left, cy, innerW, barH, "场上角色 HP", t.hpRatio, "#3EE29A")
        cy += barH + u(5f)
        for (i in 0 until min(3, t.partyHpRatios.size)) {
            val hp = t.partyHpRatios[i]
            drawLabeledBar(canvas, left, cy, innerW, u(13f), "后台位 #${i + 2} HP", hp, if (hp < 0.35f) "#FF5C77" else "#6CC8FF")
            cy += u(17f)
        }
        cy += u(4f)

        // Combat feature cells (Enemy Bearing, E Ready, Q Ready, Stamina)
        val cMetrics = listOf(
            FeatureCell("敌方方位 Bearing", String.format(Locale.US, "%+.2f", t.enemyBearingHint), (t.enemyBearingHint + 1f) * 0.5f, "#FF5C77"),
            FeatureCell("元素战技 E", if (t.skillEReady) "就绪" else "冷却", if (t.skillEReady) 1f else 0.15f, "#3EE29A"),
            FeatureCell("元素爆发 Q", if (t.burstQReady) "就绪" else "充能", if (t.burstQReady) 1f else 0.15f, "#F0CA7A"),
            FeatureCell("体力 Stamina", "${(t.staminaRatio * 100).toInt()}%", t.staminaRatio, "#3EE8FF")
        )
        drawFeatureGrid(canvas, left, cy, innerW, innerH * 0.22f, cMetrics, cols = 2)
        cy += innerH * 0.22f + u(8f)

        // Dual sticks & button LEDs
        val stickH = innerH * 0.26f
        val stickR = min(innerW * 0.19f, stickH * 0.38f).coerceAtLeast(u(18f))
        drawJoystick(canvas, left + innerW * 0.26f, cy + stickR + u(4f), stickR, "左摇杆 (走位)", t.rawLx, t.rawLy, t.execLx, t.execLy)
        drawJoystick(canvas, left + innerW * 0.74f, cy + stickR + u(4f), stickR, "右摇杆 (索敌)", t.rawRx, 0f, t.execRx, 0f)
        cy += stickR * 2f + u(22f)
        drawButtonLeds(canvas, left, cy, innerW, u(22f), t.execButtonsMask, t.execRt)
        cy += u(28f)

        // Live combat log tail
        val lineH = u(14.5f)
        dimPaint.textSize = u(9.5f)
        for (line in t.recentLogs.take(5)) {
            if (cy + lineH > box.bottom - pad) break
            val fit = dimPaint.breakText(line, true, innerW - u(4f), null)
            canvas.drawText(line.substring(0, fit), left, cy + lineH * 0.8f, dimPaint)
            cy += lineH
        }
    }

    private fun drawStoryDialogPanel(canvas: Canvas, box: RectF, t: JevHudTelemetry, compact: Boolean) {
        val pad = u(12f)
        val left = box.left + pad
        val innerW = box.width() - pad * 2f
        var cy = box.top + pad

        // Clean distraction-free story header
        tmpRect.set(left, cy, left + innerW, cy + u(38f))
        accentPaint.style = Paint.Style.FILL
        accentPaint.color = Color.parseColor("#1A2845")
        canvas.drawRoundRect(tmpRect, u(8f), u(8f), accentPaint)
        titlePaint.textSize = u(13f)
        canvas.drawText("❖ 剧情 / 对话精简模式 [${t.screenStateLabel}]", left + u(10f), cy + u(24f), titlePaint)
        cy += u(48f)

        textPaint.textSize = u(10.5f)
        canvas.drawText("当前位置锚点: (${t.worldX.toInt()}, ${t.worldY.toInt()}) · ${t.controlModeLabel}", left, cy, textPaint)
        cy += u(20f)
        canvas.drawText("UI 路由记忆: ${t.uiRouteSummary} · 空间网格: ${t.spatialCellCount}", left, cy, textPaint)
        cy += u(22f)

        drawLabeledBar(canvas, left, cy, innerW, u(16f), "角色血量 HP", t.hpRatio, "#3EE29A")
        cy += u(26f)

        titlePaint.textSize = u(10.5f)
        canvas.drawText("剧情推进与事件记录", left, cy, titlePaint)
        cy += u(16f)
        val lineH = u(16f)
        dimPaint.textSize = u(9.8f)
        val logs = if (t.recentLogs.isEmpty()) listOf(t.statusLine) else t.recentLogs
        for (line in logs) {
            if (cy + lineH > box.bottom - pad) break
            val fit = dimPaint.breakText(line, true, innerW - u(4f), null)
            canvas.drawText(line.substring(0, fit), left, cy + lineH * 0.78f, dimPaint)
            cy += lineH
        }
    }

    private data class FeatureCell(
        val label: String,
        val value: String,
        val barRatio: Float,
        val colorHex: String
    )

    private fun drawFeatureGrid(
        canvas: Canvas,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        cells: List<FeatureCell>,
        cols: Int
    ) {
        if (cells.isEmpty() || cols <= 0) return
        val rows = ceil(cells.size.toFloat() / cols).toInt().coerceAtLeast(1)
        val gap = u(4f)
        val cellW = (w - gap * (cols - 1)) / cols
        val cellH = (h - gap * (rows - 1)) / rows
        cells.forEachIndexed { idx, cell ->
            val r = idx / cols
            val c = idx % cols
            val cx = x + c * (cellW + gap)
            val cy = y + r * (cellH + gap)
            tmpRect.set(cx, cy, cx + cellW, cy + cellH)
            canvas.drawRoundRect(tmpRect, u(5f), u(5f), subTilePaint)
            canvas.drawRoundRect(tmpRect, u(5f), u(5f), panelStroke)

            // Bottom micro heat bar
            val ratio = cell.barRatio.coerceIn(0f, 1f)
            val barY = cy + cellH - u(4f)
            accentPaint.style = Paint.Style.FILL
            accentPaint.color = Color.parseColor("#1D2C48")
            canvas.drawRect(cx + u(3f), barY, cx + cellW - u(3f), cy + cellH - u(1.5f), accentPaint)
            accentPaint.color = Color.parseColor(cell.colorHex)
            canvas.drawRect(cx + u(3f), barY, cx + u(3f) + (cellW - u(6f)) * ratio, cy + cellH - u(1.5f), accentPaint)

            dimPaint.textSize = (cellH * 0.25f).coerceIn(u(7.5f), u(10f))
            val fitLbl = dimPaint.breakText(cell.label, true, cellW - u(8f), null)
            canvas.drawText(cell.label.substring(0, fitLbl), cx + u(5f), cy + cellH * 0.34f, dimPaint)

            textPaint.textSize = (cellH * 0.34f).coerceIn(u(9f), u(13.5f))
            textPaint.color = Color.parseColor(cell.colorHex)
            canvas.drawText(cell.value, cx + u(5f), cy + cellH * 0.76f, textPaint)
        }
        textPaint.color = Color.parseColor("#DCE8FA")
    }

    private fun drawClearanceRadarWithNumbers(
        canvas: Canvas,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        sectors: FloatArray
    ) {
        tmpRect.set(x, y, x + w, y + h)
        canvas.drawRoundRect(tmpRect, u(6f), u(6f), subTilePaint)
        canvas.drawRoundRect(tmpRect, u(6f), u(6f), panelStroke)

        dimPaint.textSize = u(8.5f)
        canvas.drawText("5扇区净空特征", x + u(6f), y + u(11f), dimPaint)

        val cx = x + w * 0.5f
        val cy = y + h * 0.78f
        val maxR = min(w * 0.44f, h * 0.56f)
        accentPaint.style = Paint.Style.STROKE
        accentPaint.strokeWidth = max(1f, u(1f))
        accentPaint.color = Color.parseColor("#2B4168")
        tmpRect.set(cx - maxR, cy - maxR, cx + maxR, cy + maxR)
        canvas.drawArc(tmpRect, 180f, 180f, false, accentPaint)
        tmpRect.set(cx - maxR * 0.5f, cy - maxR * 0.5f, cx + maxR * 0.5f, cy + maxR * 0.5f)
        canvas.drawArc(tmpRect, 180f, 180f, false, accentPaint)

        val sweep = 180f / 5f
        for (i in 0 until min(5, sectors.size)) {
            val v = sectors[i].coerceIn(0.08f, 1f)
            val r = maxR * v
            accentPaint.style = Paint.Style.FILL
            accentPaint.color = when {
                v < 0.35f -> Color.parseColor("#BBFF5C77")
                v < 0.62f -> Color.parseColor("#BBFFB84D")
                else -> Color.parseColor("#AA3EE29A")
            }
            tmpRect.set(cx - r, cy - r, cx + r, cy + r)
            canvas.drawArc(tmpRect, 180f + i * sweep + 2f, sweep - 4f, true, accentPaint)
        }

        // Exact numeric readout of all 5 clearance floats at bottom of radar card
        textPaint.textSize = u(8.2f)
        val numLine = (0 until min(5, sectors.size)).joinToString(" ") {
            String.format(Locale.US, "%.2f", sectors[it])
        }
        canvas.drawText(numLine, cx - textPaint.measureText(numLine) * 0.5f, y + h - u(6f), textPaint)
    }

    private fun drawButtonLeds(
        canvas: Canvas,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        mask: Int,
        rt: Float
    ) {
        val buttons = listOf(
            "RB" to ((mask and 128) != 0),
            "RT" to (rt >= 0.5f),
            "A" to ((mask and 1) != 0),
            "B" to ((mask and 2) != 0),
            "X" to ((mask and 8) != 0),
            "Y" to ((mask and 16) != 0)
        )
        val gap = u(3f)
        val bw = (w - gap * (buttons.size - 1)) / buttons.size
        buttons.forEachIndexed { idx, (lbl, active) ->
            val bx = x + idx * (bw + gap)
            tmpRect.set(bx, y, bx + bw, y + h)
            accentPaint.style = Paint.Style.FILL
            accentPaint.color = if (active) Color.parseColor("#E6C27A") else Color.parseColor("#1D2B45")
            canvas.drawRoundRect(tmpRect, u(4f), u(4f), accentPaint)
            textPaint.textSize = (h * 0.54f).coerceIn(u(7.5f), u(11f))
            textPaint.color = if (active) Color.parseColor("#0B101D") else Color.parseColor("#8FA6C8")
            val base = tmpRect.centerY() - (textPaint.ascent() + textPaint.descent()) * 0.5f
            canvas.drawText(lbl, bx + (bw - textPaint.measureText(lbl)) * 0.5f, base, textPaint)
        }
        textPaint.color = Color.parseColor("#DCE8FA")
    }

    private fun drawLabeledBar(
        canvas: Canvas,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        label: String,
        ratio: Float,
        colorHex: String
    ) {
        val r = ratio.coerceIn(0f, 1f)
        tmpRect.set(x, y, x + w, y + h)
        accentPaint.style = Paint.Style.FILL
        accentPaint.color = Color.parseColor("#18243A")
        canvas.drawRoundRect(tmpRect, u(4.5f), u(4.5f), accentPaint)
        if (r > 0.01f) {
            tmpRect.set(x, y, x + w * r, y + h)
            accentPaint.color = Color.parseColor(colorHex)
            canvas.drawRoundRect(tmpRect, u(4.5f), u(4.5f), accentPaint)
        }
        textPaint.textSize = (h * 0.56f).coerceIn(u(8.2f), u(12f))
        textPaint.color = Color.parseColor("#F4F8FF")
        val base = y + h * 0.5f - (textPaint.ascent() + textPaint.descent()) * 0.5f
        canvas.drawText(label, x + u(7f), base, textPaint)
        val pct = "${(r * 100f).toInt()}%"
        canvas.drawText(pct, x + w - textPaint.measureText(pct) - u(7f), base, textPaint)
    }

    private fun drawJoystick(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        r: Float,
        label: String,
        rawX: Float,
        rawY: Float,
        execX: Float,
        execY: Float
    ) {
        accentPaint.style = Paint.Style.FILL
        accentPaint.color = Color.parseColor("#141F33")
        canvas.drawCircle(cx, cy, r, accentPaint)
        accentPaint.style = Paint.Style.STROKE
        accentPaint.strokeWidth = u(1.3f)
        accentPaint.color = Color.parseColor("#354C75")
        canvas.drawCircle(cx, cy, r, accentPaint)
        canvas.drawLine(cx - r, cy, cx + r, cy, gridPaint)
        canvas.drawLine(cx, cy - r, cx, cy + r, gridPaint)

        val rxPx = cx + rawX.coerceIn(-1f, 1f) * (r * 0.85f)
        val ryPx = cy + rawY.coerceIn(-1f, 1f) * (r * 0.85f)
        dashedPaint.strokeWidth = u(1.6f)
        dashedPaint.color = Color.parseColor("#883EE8FF")
        canvas.drawLine(cx, cy, rxPx, ryPx, dashedPaint)
        accentPaint.style = Paint.Style.STROKE
        accentPaint.strokeWidth = u(1.6f)
        accentPaint.color = Color.parseColor("#3EE8FF")
        canvas.drawCircle(rxPx, ryPx, u(4f), accentPaint)

        val exPx = cx + execX.coerceIn(-1f, 1f) * (r * 0.85f)
        val eyPx = cy + execY.coerceIn(-1f, 1f) * (r * 0.85f)
        linePaint.strokeWidth = u(2.2f)
        linePaint.color = Color.parseColor("#F0CA7A")
        canvas.drawLine(cx, cy, exPx, eyPx, linePaint)
        accentPaint.style = Paint.Style.FILL
        accentPaint.color = Color.parseColor("#F0CA7A")
        canvas.drawCircle(exPx, eyPx, u(4.5f), accentPaint)

        dimPaint.textSize = u(8.5f)
        canvas.drawText(label, cx - dimPaint.measureText(label) * 0.5f, cy + r + u(11f), dimPaint)
    }

    private fun drawRewardSparkline(canvas: Canvas, x: Float, y: Float, w: Float, h: Float, rewards: List<Float>) {
        tmpRect.set(x, y, x + w, y + h)
        accentPaint.style = Paint.Style.FILL
        accentPaint.color = Color.parseColor("#0D1526")
        canvas.drawRoundRect(tmpRect, u(6f), u(6f), accentPaint)
        canvas.drawRoundRect(tmpRect, u(6f), u(6f), panelStroke)

        val midY = y + h * 0.56f
        canvas.drawLine(x + u(5f), midY, x + w - u(5f), midY, gridPaint)
        dimPaint.textSize = u(8.5f)
        canvas.drawText("内在奖励 Sparkline", x + u(7f), y + u(11f), dimPaint)

        if (rewards.size < 2) return
        val maxAbs = max(1.0f, rewards.maxOf { abs(it) })
        tmpPath.reset()
        val dx = (w - u(10f)) / (rewards.size - 1).coerceAtLeast(1)
        rewards.forEachIndexed { idx, r ->
            val sx = x + u(5f) + idx * dx
            val sy = midY - (r / maxAbs) * (h * 0.34f)
            if (idx == 0) tmpPath.moveTo(sx, sy) else tmpPath.lineTo(sx, sy)
        }
        linePaint.strokeWidth = u(2f)
        linePaint.color = if (rewards.last() >= 0f) Color.parseColor("#3EE29A") else Color.parseColor("#FF5C77")
        canvas.drawPath(tmpPath, linePaint)
    }

    private fun materialColor(name: String): Int = when {
        name.contains("风车") || name.contains("甜甜") || name.contains("日落") -> Color.parseColor("#FFB84D")
        name.contains("薄荷") || name.contains("清心") || name.contains("莲") -> Color.parseColor("#4CE6A8")
        name.contains("樱") || name.contains("琉璃") || name.contains("霓裳") -> Color.parseColor("#FF79B8")
        name.contains("菇") || name.contains("蛋") || name.contains("果") -> Color.parseColor("#7CC8FF")
        else -> Color.parseColor("#D6E870")
    }

    private fun currentBottomSystemBarInsetPx(): Float {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val ins = rootWindowInsets ?: return 0f
            val nav = ins.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).bottom
            val tappable = ins.getInsetsIgnoringVisibility(WindowInsets.Type.tappableElement()).bottom
            val raw = max(nav, tappable)
            return raw.toFloat().coerceIn(0f, height * 0.12f)
        }
        return 0f
    }

    private fun drawCardFrame(canvas: Canvas, rect: RectF) {
        canvas.drawRoundRect(rect, scale.cardRadiusPx, scale.cardRadiusPx, panelPaint)
        canvas.drawRoundRect(rect, scale.cardRadiusPx, scale.cardRadiusPx, panelStroke)
    }

    companion object {
        private const val MIN_ZOOM_SPAN = 160f
        private const val MAX_ZOOM_SPAN = 4096f
    }
}
