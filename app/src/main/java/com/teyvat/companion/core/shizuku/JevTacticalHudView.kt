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
import android.view.View
import android.view.WindowInsets
import android.os.Build
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Pure Android hardware-accelerated Canvas Tactical HUD rendered full-bleed on external displays.
 *
 * Scales EVERY layout region, font, stroke, radar, bar, and joystick proportionally from the actual
 * external display pixel resolution via [HudScaleMetrics.forViewport] — completely immune to
 * mismatched HDMI/USB-C `densityDpi` reports — and budgets 100% of width and height with zero
 * dead voids across 720p, 1080p, 1440p, 4K, ultrawide, portrait, and compact secondary displays.
 */
class JevTacticalHudView(
    context: Context,
    private val assetManager: AssetManager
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
    private var released = false

    private var scale: HudScaleMetrics = HudScaleMetrics.forViewport(1280, 720)
    private fun u(v: Float): Float = v * scale.uiScale

    // Reusable paints (zero per-frame allocations in onDraw)
    private val bgPaint = Paint().apply { color = Color.parseColor("#070C16") }
    private val panelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#0F182A") }
    private val subTilePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#142138") }
    private val panelStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#2A3E63")
    }
    private val headerBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#132038") }
    private val mapTintPaint = Paint().apply { color = Color.parseColor("#4D08101E") }
    private val mapBmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2A4A73A8")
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
        loadAtlasAsync()
    }

    private fun loadAtlasAsync() {
        thread(isDaemon = true, name = "JevHudAtlasLoader") {
            val bmp = runCatching {
                assetManager.open(MinimapLocalizer.ASSET_PATH).use { stream ->
                    BitmapFactory.decodeStream(stream)
                }
            }.getOrNull()
            if (released) {
                bmp?.recycle()
                return@thread
            }
            atlasBitmap = bmp
            postInvalidate()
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
        postInvalidateOnAnimation()
    }

    fun release() {
        released = true
        val bmp = atlasBitmap
        atlasBitmap = null
        runCatching { bmp?.recycle() }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            scale = HudScaleMetrics.forViewport(w, h)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w < 60f || h < 60f) return

        scale = HudScaleMetrics.forViewport(width, height)
        panelStroke.strokeWidth = scale.strokePx
        gridPaint.strokeWidth = max(1f, u(0.9f))
        if (abs(lastDashScale - scale.uiScale) > 0.05f) {
            lastDashScale = scale.uiScale
            dashedPaint.pathEffect = DashPathEffect(floatArrayOf(u(6f), u(4f)), 0f)
        }

        val t = telemetry
        val tier = HudLayoutTier.classify(width, height, resources.displayMetrics.density)

        canvas.drawRect(0f, 0f, w, h, bgPaint)
        val pad = scale.outerPadPx
        val navBottomInset = currentBottomSystemBarInsetPx()
        val headerH = scale.headerHeightPx
        drawHeader(canvas, pad, pad, w - pad * 2f, headerH, t, tier)

        val bodyTop = pad + headerH + pad
        val bodyH = (h - bodyTop - pad - navBottomInset).coerceAtLeast(60f)
        val bodyW = w - pad * 2f

        when (tier) {
            HudLayoutTier.WIDE_COCKPIT -> {
                val mapW = bodyW * 0.49f
                val midW = bodyW * 0.27f
                val mapRight = pad + mapW
                val midLeft = mapRight + pad
                val midRight = midLeft + midW
                val rightLeft = midRight + pad
                drawMapPanel(canvas, RectF(pad, bodyTop, mapRight, bodyTop + bodyH), t, compact = false)
                drawJevBrainPanel(canvas, RectF(midLeft, bodyTop, midRight, bodyTop + bodyH), t, compact = false)
                drawControlAndEvolutionPanel(canvas, RectF(rightLeft, bodyTop, pad + bodyW, bodyTop + bodyH), t, compact = false)
            }

            HudLayoutTier.STACKED_MEDIUM -> {
                val mapH = bodyH * 0.52f
                val botTop = bodyTop + mapH + pad
                val botH = (bodyH - mapH - pad).coerceAtLeast(60f)
                val halfW = (bodyW - pad) * 0.5f
                drawMapPanel(canvas, RectF(pad, bodyTop, pad + bodyW, bodyTop + mapH), t, compact = false)
                drawJevBrainPanel(canvas, RectF(pad, botTop, pad + halfW, botTop + botH), t, compact = true)
                drawControlAndEvolutionPanel(canvas, RectF(pad + halfW + pad, botTop, pad + bodyW, botTop + botH), t, compact = true)
            }

            HudLayoutTier.COMPACT_MINI -> {
                val mapW = bodyW * 0.54f
                drawMapPanel(canvas, RectF(pad, bodyTop, pad + mapW, bodyTop + bodyH), t, compact = true)
                drawCompactRightPanel(canvas, RectF(pad + mapW + pad, bodyTop, pad + bodyW, bodyTop + bodyH), t)
            }
        }
    }

    private fun drawHeader(
        canvas: Canvas,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        t: JevHudTelemetry,
        tier: HudLayoutTier
    ) {
        tmpRect.set(x, y, x + w, y + h)
        canvas.drawRoundRect(tmpRect, scale.cardRadiusPx, scale.cardRadiusPx, headerBgPaint)
        canvas.drawRoundRect(tmpRect, scale.cardRadiusPx, scale.cardRadiusPx, panelStroke)

        val dotColor = when {
            !t.running -> Color.parseColor("#6D82A6")
            t.combatDangerScore >= 0.45f -> Color.parseColor("#FF5C77")
            else -> Color.parseColor("#3EE29A")
        }
        accentPaint.style = Paint.Style.FILL
        accentPaint.color = dotColor
        canvas.drawCircle(x + u(15f), y + h * 0.5f, u(5f), accentPaint)

        titlePaint.textSize = (h * 0.42f).coerceIn(u(11f), u(18f))
        val leftTitle = "✦ JEV-MoE V2 HUD · ${t.missionLabel} [${t.specialistLabel}]"
        val baseline = y + h * 0.5f - (titlePaint.ascent() + titlePaint.descent()) * 0.5f
        canvas.drawText(leftTitle, x + u(28f), baseline, titlePaint)

        textPaint.textSize = (h * 0.34f).coerceIn(u(9.5f), u(14.5f))
        val moeTag = if (t.moeLatencyUs > 0L) "MoE ${t.moeLatencyUs}µs" else "MoE ${t.moeMode.name}"
        val rightInfo = String.format(
            Locale.US,
            "tick=%d | %s | %s | %dx%d",
            t.tick, moeTag, t.postureLabel, width, height
        )
        val rw = textPaint.measureText(rightInfo)
        val rBase = y + h * 0.5f - (textPaint.ascent() + textPaint.descent()) * 0.5f
        if (rw < w * 0.54f) {
            canvas.drawText(rightInfo, x + w - rw - u(14f), rBase, textPaint)
        }
    }

    private fun drawMapPanel(canvas: Canvas, box: RectF, t: JevHudTelemetry, compact: Boolean) {
        drawCardFrame(canvas, box)
        val inset = max(2f, u(3f))
        val inner = RectF(box.left + inset, box.top + inset, box.right - inset, box.bottom - inset)
        canvas.save()
        canvas.clipRect(inner)

        accentPaint.style = Paint.Style.FILL
        accentPaint.color = Color.parseColor("#0B1324")
        canvas.drawRect(inner, accentPaint)

        val vp = TeyvatMapViewport.fitPlayerAndTarget(
            playerX = t.worldX,
            playerY = t.worldY,
            targetX = if (t.hasTarget) t.targetX else null,
            targetY = if (t.hasTarget) t.targetY else null,
            viewWidthPx = inner.width(),
            viewHeightPx = inner.height()
        )

        // 1. Draw calibrated map tiles: mainland atlas inside its bounds, or GatherAtlas tiles (Inazuma/Fontaine/Natlan)
        val atlas = atlasBitmap
        var drewMainland = false
        if (atlas != null && !atlas.isRecycled && t.mapId == 2 && t.layer == 0) {
            val halfWUnits = inner.width() * 0.5f * vp.unitsPerScreenPx
            val halfHUnits = inner.height() * 0.5f * vp.unitsPerScreenPx
            val minWx = vp.centerWorldX - halfWUnits
            val maxWx = vp.centerWorldX + halfWUnits
            val minWy = vp.centerWorldY - halfHUnits
            val maxWy = vp.centerWorldY + halfHUnits

            val atlasMaxWx = MinimapLocalizer.DEFAULT_MIN_X + atlas.width * MinimapLocalizer.DEFAULT_UNITS_PER_ATLAS_PX
            val atlasMaxWy = MinimapLocalizer.DEFAULT_MIN_Y + atlas.height * MinimapLocalizer.DEFAULT_UNITS_PER_ATLAS_PX
            val clipMinWx = max(minWx, MinimapLocalizer.DEFAULT_MIN_X)
            val clipMaxWx = min(maxWx, atlasMaxWx)
            val clipMinWy = max(minWy, MinimapLocalizer.DEFAULT_MIN_Y)
            val clipMaxWy = min(maxWy, atlasMaxWy)

            if (clipMaxWx > clipMinWx && clipMaxWy > clipMinWy) {
                srcRect.set(
                    floor(vp.worldToAtlasPxX(clipMinWx)).toInt().coerceIn(0, atlas.width - 1),
                    floor(vp.worldToAtlasPxY(clipMinWy)).toInt().coerceIn(0, atlas.height - 1),
                    ceil(vp.worldToAtlasPxX(clipMaxWx)).toInt().coerceIn(1, atlas.width),
                    ceil(vp.worldToAtlasPxY(clipMaxWy)).toInt().coerceIn(1, atlas.height)
                )
                dstRect.set(
                    inner.left + vp.worldToScreenX(clipMinWx),
                    inner.top + vp.worldToScreenY(clipMinWy),
                    inner.left + vp.worldToScreenX(clipMaxWx),
                    inner.top + vp.worldToScreenY(clipMaxWy)
                )
                canvas.drawBitmap(atlas, srcRect, dstRect, mapBmpPaint)
                canvas.drawRect(inner, mapTintPaint)
                drewMainland = true
            }
        }
        if (!drewMainland && t.mapId == 2 && t.layer == 0) {
            requestExtendedPatchIfNeeded(vp.centerWorldX, vp.centerWorldY)
            val patch = extendedPatch
            if (patch != null && !patch.bitmap.isRecycled) {
                val halfWUnits = inner.width() * 0.5f * vp.unitsPerScreenPx
                val halfHUnits = inner.height() * 0.5f * vp.unitsPerScreenPx
                val minWx = vp.centerWorldX - halfWUnits
                val maxWx = vp.centerWorldX + halfWUnits
                val minWy = vp.centerWorldY - halfHUnits
                val maxWy = vp.centerWorldY + halfHUnits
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
                    canvas.drawRect(inner, mapTintPaint)
                }
            }
        }

        // 2. Tactical coordinate grid
        val step = TeyvatMapViewport.gridStepUnits(vp.unitsPerScreenPx)
        val halfWU = inner.width() * 0.5f * vp.unitsPerScreenPx
        val halfHU = inner.height() * 0.5f * vp.unitsPerScreenPx
        val startGx = floor((vp.centerWorldX - halfWU) / step) * step
        val endGx = vp.centerWorldX + halfWU
        val startGy = floor((vp.centerWorldY - halfHU) / step) * step
        val endGy = vp.centerWorldY + halfHU
        dimPaint.textSize = u(9.5f)
        var gx = startGx
        while (gx <= endGx) {
            val sx = inner.left + vp.worldToScreenX(gx)
            canvas.drawLine(sx, inner.top, sx, inner.bottom, gridPaint)
            if (!compact) canvas.drawText("${gx.toInt()}", sx + u(3f), inner.bottom - u(5f), dimPaint)
            gx += step
        }
        var gy = startGy
        while (gy <= endGy) {
            val sy = inner.top + vp.worldToScreenY(gy)
            canvas.drawLine(inner.left, sy, inner.right, sy, gridPaint)
            if (!compact) canvas.drawText("${gy.toInt()}", inner.left + u(4f), sy - u(3f), dimPaint)
            gy += step
        }

        // 3. Learned Spatial Experience Memory (green corridor vectors + coral obstacle hotspots)
        for (cell in t.spatialCells) {
            val sx = inner.left + vp.worldToScreenX(cell.worldX)
            val sy = inner.top + vp.worldToScreenY(cell.worldY)
            if (sx < inner.left - u(14f) || sx > inner.right + u(14f) ||
                sy < inner.top - u(14f) || sy > inner.bottom + u(14f)
            ) continue
            if (cell.maxObstacleRisk >= 0.35f) {
                accentPaint.style = Paint.Style.FILL
                accentPaint.color = Color.argb((cell.maxObstacleRisk * 140).toInt().coerceIn(45, 160), 255, 92, 119)
                canvas.drawCircle(sx, sy, u(6f), accentPaint)
            }
            if (cell.corridorConfidence >= 0.08f) {
                linePaint.color = Color.argb((120 + cell.corridorConfidence * 135).toInt().coerceIn(100, 255), 62, 226, 154)
                linePaint.strokeWidth = u(2.2f)
                val len = u(10f)
                canvas.drawLine(sx, sy, sx + cell.corridorCos * len, sy + cell.corridorSin * len, linePaint)
            }
        }

        // 4. Historical GPS Breadcrumb Trail
        if (t.trail.size >= 2) {
            tmpPath.reset()
            t.trail.forEachIndexed { idx, (tx, ty) ->
                val sx = inner.left + vp.worldToScreenX(tx)
                val sy = inner.top + vp.worldToScreenY(ty)
                if (idx == 0) tmpPath.moveTo(sx, sy) else tmpPath.lineTo(sx, sy)
            }
            linePaint.color = Color.parseColor("#B83EE8FF")
            linePaint.strokeWidth = u(2.5f)
            canvas.drawPath(tmpPath, linePaint)
        }

        // 5. Active A* Route Waypoints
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
            linePaint.strokeWidth = u(2.6f)
            canvas.drawPath(tmpPath, linePaint)

            accentPaint.style = Paint.Style.FILL
            accentPaint.color = Color.parseColor("#F0CA7A")
            for (i in t.waypointIndex.coerceAtLeast(0) until t.waypoints.size) {
                val (wx, wy) = t.waypoints[i]
                canvas.drawCircle(inner.left + vp.worldToScreenX(wx), inner.top + vp.worldToScreenY(wy), u(3.5f), accentPaint)
            }
        }

        // 6. Target Beacon
        if (t.hasTarget) {
            val tsx = inner.left + vp.worldToScreenX(t.targetX)
            val tsy = inner.top + vp.worldToScreenY(t.targetY)
            val inBounds = tsx in inner.left..inner.right && tsy in inner.top..inner.bottom
            if (inBounds) {
                accentPaint.style = Paint.Style.STROKE
                accentPaint.strokeWidth = u(2.2f)
                accentPaint.color = Color.parseColor("#FF5C77")
                canvas.drawCircle(tsx, tsy, u(11f), accentPaint)
                accentPaint.style = Paint.Style.FILL
                canvas.drawCircle(tsx, tsy, u(4.5f), accentPaint)
                textPaint.textSize = u(10.5f)
                textPaint.color = Color.parseColor("#FFD2DA")
                canvas.drawText(t.targetName.take(14), tsx + u(14f), tsy + u(4f), textPaint)
                textPaint.color = Color.parseColor("#DCE8FA")
            } else {
                val psx = inner.left + vp.worldToScreenX(t.worldX)
                val psy = inner.top + vp.worldToScreenY(t.worldY)
                val ang = atan2((tsy - psy).toDouble(), (tsx - psx).toDouble())
                val ex = (psx + cos(ang).toFloat() * min(inner.width(), inner.height()) * 0.42f)
                    .coerceIn(inner.left + u(18f), inner.right - u(18f))
                val ey = (psy + sin(ang).toFloat() * min(inner.width(), inner.height()) * 0.42f)
                    .coerceIn(inner.top + u(42f), inner.bottom - u(26f))
                accentPaint.style = Paint.Style.FILL
                accentPaint.color = Color.parseColor("#FF5C77")
                canvas.drawCircle(ex, ey, u(6f), accentPaint)
                textPaint.textSize = u(10f)
                canvas.drawText("→ ${t.remainingDistUnits.toInt()}u", ex + u(8f), ey + u(3.5f), textPaint)
            }
        }

        // 7. Player Marker + View Cone + GPS Confidence Halo
        val psx = inner.left + vp.worldToScreenX(t.worldX)
        val psy = inner.top + vp.worldToScreenY(t.worldY)
        val coneR = u(32f)
        val deg = Math.toDegrees(t.headingRad).toFloat()
        accentPaint.style = Paint.Style.FILL
        accentPaint.color = Color.parseColor("#443EE8FF")
        tmpRect.set(psx - coneR, psy - coneR, psx + coneR, psy + coneR)
        canvas.drawArc(tmpRect, deg - 35f, 70f, true, accentPaint)

        accentPaint.style = Paint.Style.STROKE
        accentPaint.strokeWidth = u(1.8f)
        accentPaint.color = if (t.gpsNcc >= 0.55f) Color.parseColor("#3EE29A") else Color.parseColor("#FFB84D")
        canvas.drawCircle(psx, psy, u(10f), accentPaint)

        val hx = cos(t.headingRad).toFloat()
        val hy = sin(t.headingRad).toFloat()
        val pxPerp = -hy
        val pyPerp = hx
        tmpPath.reset()
        tmpPath.moveTo(psx + hx * u(10f), psy + hy * u(10f))
        tmpPath.lineTo(psx - hx * u(7f) + pxPerp * u(5.5f), psy - hy * u(7f) + pyPerp * u(5.5f))
        tmpPath.lineTo(psx - hx * u(7f) - pxPerp * u(5.5f), psy - hy * u(7f) - pyPerp * u(5.5f))
        tmpPath.close()
        accentPaint.style = Paint.Style.FILL
        accentPaint.color = Color.parseColor("#3EE8FF")
        canvas.drawPath(tmpPath, accentPaint)

        // 8. Map Overlay Telemetry Banner (top-left)
        val bannerH = u(if (compact) 36f else 48f)
        tmpRect.set(inner.left + u(8f), inner.top + u(8f), inner.right - u(8f), inner.top + u(8f) + bannerH)
        accentPaint.style = Paint.Style.FILL
        accentPaint.color = Color.parseColor("#CC0A1120")
        canvas.drawRoundRect(tmpRect, u(6f), u(6f), accentPaint)

        titlePaint.textSize = u(if (compact) 10.5f else 12.5f)
        val gpsLine = if (t.hasGps) {
            String.format(Locale.US, "GPS (%.0f, %.0f) L%d · NCC=%.2f", t.worldX, t.worldY, t.layer, t.gpsNcc)
        } else {
            String.format(Locale.US, "PRIOR (%.0f, %.0f) · 待定位", t.worldX, t.worldY)
        }
        canvas.drawText(gpsLine, tmpRect.left + u(10f), tmpRect.top + bannerH * 0.42f, titlePaint)

        textPaint.textSize = u(if (compact) 9.2f else 11f)
        val tgtLine = if (t.hasTarget) {
            String.format(Locale.US, "目标: %s (%.0f, %.0f) 距 %.0fu", t.targetName.take(14), t.targetX, t.targetY, t.remainingDistUnits)
        } else {
            "目标: 巡检/等待任务 | 空间记忆=${t.spatialCellCount}格"
        }
        canvas.drawText(tgtLine, tmpRect.left + u(10f), tmpRect.top + bannerH * 0.82f, textPaint)

        // 9. Scale Bar (bottom-right)
        val scaleUnits = TeyvatMapViewport.gridStepUnits(vp.unitsPerScreenPx)
        val scalePx = scaleUnits / vp.unitsPerScreenPx.coerceAtLeast(1e-4f)
        val sbRight = inner.right - u(12f)
        val sbY = inner.bottom - u(14f)
        if (scalePx > u(18f) && scalePx < inner.width() * 0.4f) {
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

    /**
     * Middle panel: budgets 100% of card height proportionally across Radar, 4 Vitals,
     * 6-Expert MoE Bars, 12D Traversability Strip, and Bottom Legend (zero empty bottom gap!).
     */
    private fun drawJevBrainPanel(canvas: Canvas, box: RectF, t: JevHudTelemetry, compact: Boolean) {
        drawCardFrame(canvas, box)
        val pad = u(if (compact) 8f else 11f)
        val left = box.left + pad
        val innerW = box.width() - pad * 2f
        val innerH = (box.height() - pad * 2f).coerceAtLeast(u(120f))
        var cy = box.top + pad

        // Section 0: Header Title (5.5%)
        val titleH = innerH * 0.055f
        titlePaint.textSize = (titleH * 0.68f).coerceIn(u(10f), u(14.5f))
        canvas.drawText("JEV 实时感知输入 & MoE 路由", left, cy + titleH * 0.72f, titlePaint)
        cy += titleH + u(4f)

        // Section 1: 5-Sector Clearance Radar + V3D/Posture/Memory/Danger (22%)
        val radarSecH = innerH * (if (compact) 0.24f else 0.22f)
        drawClearanceRadar(canvas, left, cy, innerW * 0.54f, radarSecH, t.clearSectors5)

        val infoX = left + innerW * 0.57f
        val infoLines = if (compact) 3 else 5
        val lineStep = radarSecH / infoLines
        textPaint.textSize = (lineStep * 0.52f).coerceIn(u(8.5f), u(12f))
        textPaint.color = if (t.visGate > 0.1f) Color.parseColor("#3EE29A") else Color.parseColor("#8FA6C8")
        canvas.drawText(String.format(Locale.US, "V3D门控: %.0f%%", t.visGate * 100f), infoX, cy + lineStep * 0.78f, textPaint)
        textPaint.color = Color.parseColor("#DCE8FA")
        canvas.drawText("姿态: ${t.postureLabel}", infoX, cy + lineStep * 1.78f, textPaint)
        canvas.drawText(String.format(Locale.US, "记忆走廊: %.0f%%", t.kinMemCorridorConf * 100f), infoX, cy + lineStep * 2.78f, textPaint)
        if (!compact) {
            canvas.drawText(String.format(Locale.US, "前方障碍: %.0f%%", t.kinMemObstacleAhead * 100f), infoX, cy + lineStep * 3.78f, textPaint)
            canvas.drawText(String.format(Locale.US, "危险度: %.0f%%", t.combatDangerScore * 100f), infoX, cy + lineStep * 4.78f, textPaint)
        }
        cy += radarSecH + u(6f)

        // Section 2: 4 Vital & Motion Bars (24%)
        val barsTotalH = innerH * 0.24f
        val barGap = u(if (compact) 4f else 6f)
        val barH = ((barsTotalH - barGap * 3f) / 4f).coerceAtLeast(u(11f))
        drawLabeledBar(canvas, left, cy, innerW, barH, "HP 血量", t.hpRatio, "#3EE29A")
        cy += barH + barGap
        val stamColor = if (t.staminaRatio < 0.28f) "#FF5C77" else "#F0CA7A"
        val stamTag = String.format(Locale.US, "体力 (游%.0f/爬%.0f)", t.staminaSwimFeasible * 100f, t.staminaClimbFeasible * 100f)
        drawLabeledBar(canvas, left, cy, innerW, barH, stamTag, t.staminaRatio, stamColor)
        cy += barH + barGap
        drawLabeledBar(canvas, left, cy, innerW, barH, "光流 MotionFlow", (t.motionFlow * 2.5f).coerceIn(0f, 1f), "#3EE8FF")
        cy += barH + barGap
        val revColor = if (t.localRevisitDensity >= 0.65f) "#FF5C77" else "#7E9BFF"
        drawLabeledBar(canvas, left, cy, innerW, barH, "绕圈重访 Revisit", t.localRevisitDensity, revColor)
        cy += barH + u(8f)

        // Section 3: MoE 6-Expert Routing Bars (fills remaining height above bottom strip)
        val bottomReserve = if (compact) u(6f) else (innerH * 0.145f).coerceAtLeast(u(54f))
        val moeTitleH = u(if (compact) 13f else 16f)
        titlePaint.textSize = u(if (compact) 9.8f else 11.5f)
        val expTitle = String.format(Locale.US, "MoE 专家路由 [%s · %dµs]", t.moeDomain, t.moeLatencyUs)
        canvas.drawText(expTitle, left, cy + moeTitleH * 0.78f, titlePaint)
        cy += moeTitleH + u(4f)

        val expH = (box.bottom - pad - bottomReserve - cy).coerceAtLeast(u(40f))
        drawExpertBars(canvas, left, cy, innerW, expH, t.moeExpertWeights, t.moeTopExperts, t.moeBanditBiases, !compact)
        cy += expH + u(8f)

        // Section 4: 12D Traversability Strip + Map Legend (anchored cleanly at bottom)
        if (!compact && cy + u(34f) <= box.bottom - pad + u(2f)) {
            dimPaint.textSize = u(9.2f)
            canvas.drawText("12D 自监督视觉可通行预测 (左 → 前 → 右)", left, cy + u(10f), dimPaint)
            val stripTop = cy + u(15f)
            val stripH = u(12f)
            val stripW = innerW / 12f
            for (i in 0 until 12) {
                val p = t.trav12Probs.getOrElse(i) { 0f }.coerceIn(0f, 1f)
                accentPaint.style = Paint.Style.FILL
                accentPaint.color = if (t.trav12Probs.size == 12) {
                    Color.argb((70 + p * 185).toInt(), 62, 232, 255)
                } else {
                    Color.parseColor("#18243A")
                }
                tmpRect.set(left + i * stripW + u(1.5f), stripTop, left + (i + 1) * stripW - u(1.5f), stripTop + stripH)
                canvas.drawRoundRect(tmpRect, u(2.5f), u(2.5f), accentPaint)
            }

            // Legend row pinned neatly at card bottom
            val items = listOf(
                "#3EE8FF" to "轨迹",
                "#F0CA7A" to "A*路径",
                "#FF5C77" to "目标",
                "#3EE29A" to "安全走廊",
                "#FF6B7E" to "障碍"
            )
            dimPaint.textSize = u(9f)
            var lx = left
            val ly = box.bottom - pad - u(2f)
            for ((hex, name) in items) {
                accentPaint.style = Paint.Style.FILL
                accentPaint.color = Color.parseColor(hex)
                canvas.drawRect(lx, ly - u(7.5f), lx + u(7.5f), ly, accentPaint)
                lx += u(10f)
                canvas.drawText(name, lx, ly, dimPaint)
                lx += dimPaint.measureText(name) + u(8f)
                if (lx > left + innerW - u(26f)) break
            }
        }
    }

    /**
     * Right panel: budgets 100% of height proportionally across Dual Sticks, Button LEDs,
     * 2x2 Self-Evolution KPI tiles, Reward Sparkline, and Live Brain Logs.
     */
    private fun drawControlAndEvolutionPanel(canvas: Canvas, box: RectF, t: JevHudTelemetry, compact: Boolean) {
        drawCardFrame(canvas, box)
        val pad = u(if (compact) 8f else 11f)
        val left = box.left + pad
        val innerW = box.width() - pad * 2f
        val innerH = (box.height() - pad * 2f).coerceAtLeast(u(120f))
        var cy = box.top + pad

        // Section 0: Header Title (5.5%)
        val titleH = innerH * 0.055f
        titlePaint.textSize = (titleH * 0.68f).coerceIn(u(10f), u(14.5f))
        val overrideTag = if (t.overriddenByRules) " [规则接管]" else " [直通]"
        canvas.drawText("双摇杆 & 自进化$overrideTag", left, cy + titleH * 0.72f, titlePaint)
        cy += titleH + u(4f)

        // Section 1: Dual Virtual Joysticks (27%)
        val stickSecH = innerH * (if (compact) 0.30f else 0.27f)
        val stickR = min(innerW * 0.21f, stickSecH * 0.39f).coerceAtLeast(u(20f))
        val stickCy = cy + stickSecH * 0.44f
        drawJoystick(canvas, left + innerW * 0.26f, stickCy, stickR, "左摇杆 (移动)", t.rawLx, t.rawLy, t.execLx, t.execLy)
        drawJoystick(canvas, left + innerW * 0.74f, stickCy, stickR, "右摇杆 (转向)", t.rawRx, 0f, t.execRx, 0f)
        cy += stickSecH + u(4f)

        // Section 2: Gamepad Button LEDs (7.5%)
        val buttons = listOf(
            "RB" to ((t.execButtonsMask and 128) != 0),
            "RT" to (t.execRt >= 0.5f),
            "A" to ((t.execButtonsMask and 1) != 0),
            "B" to ((t.execButtonsMask and 2) != 0),
            "X" to ((t.execButtonsMask and 8) != 0),
            "Y" to ((t.execButtonsMask and 16) != 0)
        )
        val btnGap = u(3.5f)
        val bw = (innerW - btnGap * (buttons.size - 1)) / buttons.size
        val bh = (innerH * 0.068f).coerceIn(u(16f), u(30f))
        buttons.forEachIndexed { idx, (lbl, active) ->
            val bx = left + idx * (bw + btnGap)
            tmpRect.set(bx, cy, bx + bw, cy + bh)
            accentPaint.style = Paint.Style.FILL
            accentPaint.color = if (active) Color.parseColor("#E6C27A") else Color.parseColor("#1D2B45")
            canvas.drawRoundRect(tmpRect, u(4.5f), u(4.5f), accentPaint)
            textPaint.textSize = (bh * 0.50f).coerceIn(u(8.5f), u(13f))
            textPaint.color = if (active) Color.parseColor("#0B101D") else Color.parseColor("#8FA6C8")
            val tw = textPaint.measureText(lbl)
            val base = cy + bh * 0.5f - (textPaint.ascent() + textPaint.descent()) * 0.5f
            canvas.drawText(lbl, bx + (bw - tw) * 0.5f, base, textPaint)
        }
        textPaint.color = Color.parseColor("#DCE8FA")
        cy += bh + u(8f)

        // Section 3: 2x2 Self-Evolution KPI Tiles (14.5%)
        val kpiTotalH = (innerH * (if (compact) 0.20f else 0.145f)).coerceAtLeast(u(42f))
        val kpiGap = u(5f)
        val tileW = (innerW - kpiGap) * 0.5f
        val tileH = (kpiTotalH - kpiGap) * 0.5f
        drawKpiTile(canvas, left, cy, tileW, tileH, "采集回执", "${t.gatherReceipts}", "#3EE29A")
        drawKpiTile(canvas, left + tileW + kpiGap, cy, tileW, tileH, "空间记忆格", "${t.spatialCellCount}", "#3EE8FF")
        drawKpiTile(canvas, left, cy + tileH + kpiGap, tileW, tileH, "经验四元组", "${t.experienceCount}", "#F0CA7A")
        drawKpiTile(canvas, left + tileW + kpiGap, cy + tileH + kpiGap, tileW, tileH, "UI 路由表", t.uiRouteSummary.removePrefix("ui_routes="), "#A8B8FF")
        cy += kpiTotalH + u(8f)

        // Section 4: Intrinsic Reward Sparkline (18%)
        val sparkH = (innerH * (if (compact) 0.22f else 0.18f)).coerceAtLeast(u(36f))
        if (cy + sparkH < box.bottom - pad) {
            drawRewardSparkline(canvas, left, cy, innerW, sparkH, t.recentRewards)
            cy += sparkH + u(8f)
        }

        // Section 5: Live Brain Log Tail (fills all remaining height cleanly)
        val logAvailH = box.bottom - pad - cy
        if (!compact && logAvailH > u(22f)) {
            val lineH = u(15.5f)
            dimPaint.textSize = u(9.5f)
            val maxLines = (logAvailH / lineH).toInt().coerceIn(1, 10)
            for (line in t.recentLogs.take(maxLines)) {
                val fitCount = dimPaint.breakText(line, true, innerW - u(4f), null)
                val shown = if (fitCount < line.length && fitCount > 2) {
                    line.substring(0, fitCount - 1) + "…"
                } else {
                    line.substring(0, fitCount)
                }
                canvas.drawText(shown, left, cy + lineH * 0.78f, dimPaint)
                cy += lineH
            }
        }
    }

    private fun drawCompactRightPanel(canvas: Canvas, box: RectF, t: JevHudTelemetry) {
        drawCardFrame(canvas, box)
        val pad = u(8f)
        val left = box.left + pad
        val innerW = box.width() - pad * 2f
        val innerH = (box.height() - pad * 2f).coerceAtLeast(u(100f))
        var cy = box.top + pad

        val barH = (innerH * 0.085f).coerceAtLeast(u(11f))
        drawLabeledBar(canvas, left, cy, innerW, barH, "HP", t.hpRatio, "#3EE29A")
        cy += barH + u(5f)
        drawLabeledBar(canvas, left, cy, innerW, barH, "体力", t.staminaRatio, "#F0CA7A")
        cy += barH + u(8f)

        val stickSecH = innerH * 0.36f
        val stickR = min(innerW * 0.21f, stickSecH * 0.38f).coerceAtLeast(u(16f))
        drawJoystick(canvas, left + innerW * 0.27f, cy + stickSecH * 0.44f, stickR, "L", t.rawLx, t.rawLy, t.execLx, t.execLy)
        drawJoystick(canvas, left + innerW * 0.73f, cy + stickSecH * 0.44f, stickR, "R", t.rawRx, 0f, t.execRx, 0f)
        cy += stickSecH + u(6f)

        val expH = (box.bottom - pad - cy).coerceAtLeast(u(32f))
        drawExpertBars(canvas, left, cy, innerW, expH, t.moeExpertWeights, t.moeTopExperts, t.moeBanditBiases, showRoles = false)
    }

    private fun drawKpiTile(
        canvas: Canvas,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        label: String,
        value: String,
        accentHex: String
    ) {
        tmpRect.set(x, y, x + w, y + h)
        canvas.drawRoundRect(tmpRect, u(5f), u(5f), subTilePaint)
        canvas.drawRoundRect(tmpRect, u(5f), u(5f), panelStroke)
        dimPaint.textSize = (h * 0.30f).coerceIn(u(8f), u(11f))
        canvas.drawText(label, x + u(7f), y + h * 0.38f, dimPaint)
        textPaint.textSize = (h * 0.42f).coerceIn(u(10f), u(15f))
        textPaint.color = Color.parseColor(accentHex)
        canvas.drawText(value.take(10), x + u(7f), y + h * 0.84f, textPaint)
        textPaint.color = Color.parseColor("#DCE8FA")
    }

    private fun drawClearanceRadar(canvas: Canvas, x: Float, y: Float, w: Float, h: Float, sectors: FloatArray) {
        val cx = x + w * 0.5f
        val cy = y + h * 0.90f
        val maxR = min(w * 0.48f, h * 0.84f)
        accentPaint.style = Paint.Style.STROKE
        accentPaint.strokeWidth = max(1f, u(1.2f))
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
                v < 0.35f -> Color.parseColor("#AAFF5C77")
                v < 0.62f -> Color.parseColor("#AAFFB84D")
                else -> Color.parseColor("#993EE29A")
            }
            tmpRect.set(cx - r, cy - r, cx + r, cy + r)
            canvas.drawArc(tmpRect, 180f + i * sweep + 2f, sweep - 4f, true, accentPaint)
        }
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
        textPaint.textSize = (h * 0.56f).coerceIn(u(8.5f), u(13f))
        textPaint.color = Color.parseColor("#F4F8FF")
        val base = y + h * 0.5f - (textPaint.ascent() + textPaint.descent()) * 0.5f
        canvas.drawText(label, x + u(7f), base, textPaint)
        val pct = "${(r * 100f).toInt()}%"
        val pw = textPaint.measureText(pct)
        canvas.drawText(pct, x + w - pw - u(7f), base, textPaint)
    }

    private fun drawExpertBars(
        canvas: Canvas,
        x: Float,
        y: Float,
        w: Float,
        h: Float,
        weights: FloatArray,
        topExperts: IntArray,
        banditBiases: FloatArray,
        showRoles: Boolean = true
    ) {
        val roleNames = arrayOf("巡航", "攀越", "绕障", "采集", "战斗", "脱困")
        val n = max(1, weights.size)
        val slotW = w / n
        val labelH = u(if (showRoles) 27f else 15f)
        val barAreaH = (h - labelH - u(4f)).coerceAtLeast(u(18f))
        val topSet = topExperts.toSet()

        for (i in 0 until n) {
            val bx = x + i * slotW + u(3.5f)
            val bw = (slotW - u(7f)).coerceAtLeast(u(8f))
            val weight = weights[i].coerceIn(0f, 1f)
            val isActive = i in topSet

            tmpRect.set(bx, y, bx + bw, y + barAreaH)
            accentPaint.style = Paint.Style.FILL
            accentPaint.color = Color.parseColor("#162238")
            canvas.drawRoundRect(tmpRect, u(4.5f), u(4.5f), accentPaint)

            val fillH = barAreaH * weight
            if (fillH > u(2f)) {
                tmpRect.set(bx, y + barAreaH - fillH, bx + bw, y + barAreaH)
                accentPaint.color = if (isActive) Color.parseColor("#3EE8FF") else Color.parseColor("#3D5378")
                canvas.drawRoundRect(tmpRect, u(4.5f), u(4.5f), accentPaint)
            }

            // Percentage readout inside upper slot when active
            if (weight >= 0.05f && barAreaH >= u(34f)) {
                dimPaint.textSize = u(8.5f)
                dimPaint.color = if (isActive) Color.parseColor("#F4F8FF") else Color.parseColor("#8FA6C8")
                val pct = "${(weight * 100f).toInt()}%"
                canvas.drawText(pct, bx + (bw - dimPaint.measureText(pct)) * 0.5f, y + u(12f), dimPaint)
            }

            val bias = banditBiases.getOrElse(i) { 0f }
            if (abs(bias) > 0.01f) {
                accentPaint.color = if (bias > 0f) Color.parseColor("#3EE29A") else Color.parseColor("#FF5C77")
                canvas.drawRect(bx, y, bx + bw, y + u(3f), accentPaint)
            }

            dimPaint.textSize = u(9.5f)
            dimPaint.color = if (isActive) Color.parseColor("#F0CA7A") else Color.parseColor("#8FA6C8")
            val tag = "E$i"
            canvas.drawText(tag, bx + (bw - dimPaint.measureText(tag)) * 0.5f, y + barAreaH + u(13f), dimPaint)
            if (showRoles && i < roleNames.size) {
                dimPaint.textSize = u(8.5f)
                val role = roleNames[i]
                canvas.drawText(role, bx + (bw - dimPaint.measureText(role)) * 0.5f, y + barAreaH + u(25f), dimPaint)
            }
        }
        dimPaint.color = Color.parseColor("#8FA6C8")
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
        accentPaint.strokeWidth = u(1.4f)
        accentPaint.color = Color.parseColor("#354C75")
        canvas.drawCircle(cx, cy, r, accentPaint)
        canvas.drawLine(cx - r, cy, cx + r, cy, gridPaint)
        canvas.drawLine(cx, cy - r, cx, cy + r, gridPaint)

        // Raw model suggestion (dashed cyan)
        val rxPx = cx + rawX.coerceIn(-1f, 1f) * (r * 0.85f)
        val ryPx = cy + rawY.coerceIn(-1f, 1f) * (r * 0.85f)
        dashedPaint.strokeWidth = u(1.8f)
        dashedPaint.color = Color.parseColor("#883EE8FF")
        canvas.drawLine(cx, cy, rxPx, ryPx, dashedPaint)
        accentPaint.style = Paint.Style.STROKE
        accentPaint.strokeWidth = u(1.8f)
        accentPaint.color = Color.parseColor("#3EE8FF")
        canvas.drawCircle(rxPx, ryPx, u(4.8f), accentPaint)

        // Executed arbitrated command (solid gold)
        val exPx = cx + execX.coerceIn(-1f, 1f) * (r * 0.85f)
        val eyPx = cy + execY.coerceIn(-1f, 1f) * (r * 0.85f)
        linePaint.strokeWidth = u(2.5f)
        linePaint.color = Color.parseColor("#F0CA7A")
        canvas.drawLine(cx, cy, exPx, eyPx, linePaint)
        accentPaint.style = Paint.Style.FILL
        accentPaint.color = Color.parseColor("#F0CA7A")
        canvas.drawCircle(exPx, eyPx, u(5.2f), accentPaint)

        dimPaint.textSize = u(9.5f)
        canvas.drawText(label, cx - dimPaint.measureText(label) * 0.5f, cy + r + u(13f), dimPaint)
    }

    private fun drawRewardSparkline(canvas: Canvas, x: Float, y: Float, w: Float, h: Float, rewards: List<Float>) {
        tmpRect.set(x, y, x + w, y + h)
        accentPaint.style = Paint.Style.FILL
        accentPaint.color = Color.parseColor("#0D1526")
        canvas.drawRoundRect(tmpRect, u(6f), u(6f), accentPaint)
        canvas.drawRoundRect(tmpRect, u(6f), u(6f), panelStroke)

        val midY = y + h * 0.55f
        canvas.drawLine(x + u(6f), midY, x + w - u(6f), midY, gridPaint)
        dimPaint.textSize = u(9f)
        canvas.drawText("内在奖励 Sparkline", x + u(8f), y + u(12f), dimPaint)

        if (rewards.size < 2) return
        val maxAbs = max(1.0f, rewards.maxOf { abs(it) })
        tmpPath.reset()
        val dx = (w - u(12f)) / (rewards.size - 1).coerceAtLeast(1)
        rewards.forEachIndexed { idx, r ->
            val sx = x + u(6f) + idx * dx
            val sy = midY - (r / maxAbs) * (h * 0.34f)
            if (idx == 0) tmpPath.moveTo(sx, sy) else tmpPath.lineTo(sx, sy)
        }
        linePaint.strokeWidth = u(2.2f)
        linePaint.color = if (rewards.last() >= 0f) Color.parseColor("#3EE29A") else Color.parseColor("#FF5C77")
        canvas.drawPath(tmpPath, linePaint)
    }

    private fun currentBottomSystemBarInsetPx(): Float {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val ins = rootWindowInsets ?: return 0f
            val nav = ins.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).bottom
            val tappable = ins.getInsetsIgnoringVisibility(WindowInsets.Type.tappableElement()).bottom
            val raw = max(nav, tappable)
            // Only reserve space for an actual persistent bottom taskbar/nav bar (capped at 12% height)
            return raw.toFloat().coerceIn(0f, height * 0.12f)
        }
        return 0f
    }

    private fun drawCardFrame(canvas: Canvas, rect: RectF) {
        canvas.drawRoundRect(rect, scale.cardRadiusPx, scale.cardRadiusPx, panelPaint)
        canvas.drawRoundRect(rect, scale.cardRadiusPx, scale.cardRadiusPx, panelStroke)
    }
}
