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
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Pure Android hardware-accelerated Canvas Tactical HUD rendered on external displays.
 *
 * Automatically adapts to screen size & aspect ratio via [HudLayoutTier]:
 * - [HudLayoutTier.WIDE_COCKPIT]: 3-column tactical cockpit (Map 48% | JEV Input + MoE 28% | Sticks + Evolution 24%)
 * - [HudLayoutTier.STACKED_MEDIUM]: 2-tier stacked HUD (Top Map 52% | Bottom Inputs + MoE + Sticks 48%)
 * - [HudLayoutTier.COMPACT_MINI]: Ultra-clean core Map + Top-2 MoE + Dual Sticks for small secondary displays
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
    private var released = false

    private val density = resources.displayMetrics.density.coerceAtLeast(1f)
    private fun dp(v: Float): Float = v * density
    private fun sp(v: Float): Float = v * density

    // Reusable paints (zero per-frame allocations in onDraw)
    private val bgPaint = Paint().apply { color = Color.parseColor("#080D18") }
    private val panelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#10192B") }
    private val panelStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
        color = Color.parseColor("#273A5C")
    }
    private val headerBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#131F36") }
    private val mapTintPaint = Paint().apply { color = Color.parseColor("#5508101E") }
    private val mapBmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#28446B99")
        strokeWidth = dp(1f)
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
        color = Color.parseColor("#8CA2C4")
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
        pathEffect = DashPathEffect(floatArrayOf(dp(5f), dp(4f)), 0f)
    }

    private val tmpRect = RectF()
    private val srcRect = Rect()
    private val dstRect = RectF()
    private val tmpPath = Path()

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

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w < 60f || h < 60f) return

        val t = telemetry
        val tier = HudLayoutTier.classify(width, height, density)

        canvas.drawRect(0f, 0f, w, h, bgPaint)
        val pad = dp(if (tier == HudLayoutTier.COMPACT_MINI) 6f else 10f)
        val headerH = dp(if (tier == HudLayoutTier.COMPACT_MINI) 28f else 36f)
        drawHeader(canvas, pad, pad, w - pad * 2f, headerH, t, tier)

        val bodyTop = pad + headerH + pad
        val bodyH = (h - bodyTop - pad).coerceAtLeast(60f)
        val bodyW = w - pad * 2f

        when (tier) {
            HudLayoutTier.WIDE_COCKPIT -> {
                val mapW = bodyW * 0.47f
                val midW = bodyW * 0.28f
                val rightW = bodyW - mapW - midW - pad * 2f
                drawMapPanel(canvas, RectF(pad, bodyTop, pad + mapW, bodyTop + bodyH), t, compact = false)
                drawJevBrainPanel(canvas, RectF(pad + mapW + pad, bodyTop, pad + mapW + pad + midW, bodyTop + bodyH), t, compact = false)
                drawControlAndEvolutionPanel(canvas, RectF(pad + mapW + pad + midW + pad, bodyTop, pad + bodyW, bodyTop + bodyH), t, compact = false)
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
                val mapW = bodyW * 0.52f
                val rightW = bodyW - mapW - pad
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
        canvas.drawRoundRect(tmpRect, dp(8f), dp(8f), headerBgPaint)
        canvas.drawRoundRect(tmpRect, dp(8f), dp(8f), panelStroke)

        val dotColor = when {
            !t.running -> Color.parseColor("#6D82A6")
            t.combatDangerScore >= 0.45f -> Color.parseColor("#FF5C77")
            else -> Color.parseColor("#3EE29A")
        }
        accentPaint.style = Paint.Style.FILL
        accentPaint.color = dotColor
        canvas.drawCircle(x + dp(14f), y + h * 0.5f, dp(4.5f), accentPaint)

        titlePaint.textSize = sp(if (tier == HudLayoutTier.COMPACT_MINI) 11f else 13.5f)
        val leftTitle = "✦ JEV-MoE V2 HUD · ${t.missionLabel} [${t.specialistLabel}]"
        canvas.drawText(leftTitle, x + dp(25f), y + h * 0.64f, titlePaint)

        textPaint.textSize = sp(if (tier == HudLayoutTier.COMPACT_MINI) 9.5f else 11f)
        val moeTag = if (t.moeLatencyUs > 0L) "MoE ${t.moeLatencyUs}µs" else "MoE ${t.moeMode.name}"
        val rightInfo = String.format(
            Locale.US,
            "tick=%d | %s | %s | %dx%d",
            t.tick, moeTag, t.postureLabel, width, height
        )
        val rw = textPaint.measureText(rightInfo)
        if (rw < w * 0.55f) {
            canvas.drawText(rightInfo, x + w - rw - dp(12f), y + h * 0.63f, textPaint)
        }
    }

    private fun drawMapPanel(canvas: Canvas, box: RectF, t: JevHudTelemetry, compact: Boolean) {
        drawCardFrame(canvas, box)
        val inner = RectF(box.left + dp(6f), box.top + dp(6f), box.right - dp(6f), box.bottom - dp(6f))
        canvas.save()
        canvas.clipRect(inner)

        // Deep tactical map canvas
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

        // 1. Draw calibrated Teyvat surface atlas bitmap wherever viewport intersects atlas bounds
        val atlas = atlasBitmap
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
            }
        }

        // 2. Tactical world-unit coordinate grid (guarantees crisp map even in Inazuma/outer islands!)
        val step = TeyvatMapViewport.gridStepUnits(vp.unitsPerScreenPx)
        val halfWU = inner.width() * 0.5f * vp.unitsPerScreenPx
        val halfHU = inner.height() * 0.5f * vp.unitsPerScreenPx
        val startGx = floor((vp.centerWorldX - halfWU) / step) * step
        val endGx = vp.centerWorldX + halfWU
        val startGy = floor((vp.centerWorldY - halfHU) / step) * step
        val endGy = vp.centerWorldY + halfHU
        dimPaint.textSize = sp(8.5f)
        var gx = startGx
        while (gx <= endGx) {
            val sx = inner.left + vp.worldToScreenX(gx)
            canvas.drawLine(sx, inner.top, sx, inner.bottom, gridPaint)
            if (!compact) canvas.drawText("${gx.toInt()}", sx + dp(2f), inner.bottom - dp(4f), dimPaint)
            gx += step
        }
        var gy = startGy
        while (gy <= endGy) {
            val sy = inner.top + vp.worldToScreenY(gy)
            canvas.drawLine(inner.left, sy, inner.right, sy, gridPaint)
            if (!compact) canvas.drawText("${gy.toInt()}", inner.left + dp(3f), sy - dp(2f), dimPaint)
            gy += step
        }

        // 3. Learned Spatial Experience Memory (green corridor vectors + coral obstacle hotspots)
        for (cell in t.spatialCells) {
            val sx = inner.left + vp.worldToScreenX(cell.worldX)
            val sy = inner.top + vp.worldToScreenY(cell.worldY)
            if (sx < inner.left - dp(12f) || sx > inner.right + dp(12f) ||
                sy < inner.top - dp(12f) || sy > inner.bottom + dp(12f)
            ) continue
            if (cell.maxObstacleRisk >= 0.35f) {
                accentPaint.style = Paint.Style.FILL
                accentPaint.color = Color.argb((cell.maxObstacleRisk * 140).toInt().coerceIn(45, 160), 255, 92, 119)
                canvas.drawCircle(sx, sy, dp(5.5f), accentPaint)
            }
            if (cell.corridorConfidence >= 0.08f) {
                linePaint.color = Color.argb((120 + cell.corridorConfidence * 135).toInt().coerceIn(100, 255), 62, 226, 154)
                linePaint.strokeWidth = dp(2f)
                val len = dp(9f)
                canvas.drawLine(sx, sy, sx + cell.corridorCos * len, sy + cell.corridorSin * len, linePaint)
            }
        }

        // 4. Historical GPS Breadcrumb Trail (cyan)
        if (t.trail.size >= 2) {
            tmpPath.reset()
            t.trail.forEachIndexed { idx, (tx, ty) ->
                val sx = inner.left + vp.worldToScreenX(tx)
                val sy = inner.top + vp.worldToScreenY(ty)
                if (idx == 0) tmpPath.moveTo(sx, sy) else tmpPath.lineTo(sx, sy)
            }
            linePaint.color = Color.parseColor("#B03EE8FF")
            linePaint.strokeWidth = dp(2.2f)
            canvas.drawPath(tmpPath, linePaint)
        }

        // 5. Active A* Route Waypoints (golden polyline + active node)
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
            linePaint.strokeWidth = dp(2.4f)
            canvas.drawPath(tmpPath, linePaint)

            accentPaint.style = Paint.Style.FILL
            accentPaint.color = Color.parseColor("#F0CA7A")
            for (i in t.waypointIndex.coerceAtLeast(0) until t.waypoints.size) {
                val (wx, wy) = t.waypoints[i]
                canvas.drawCircle(inner.left + vp.worldToScreenX(wx), inner.top + vp.worldToScreenY(wy), dp(3f), accentPaint)
            }
        }

        // 6. Target Beacon (pulsing coral-red crosshair + offscreen edge direction indicator)
        if (t.hasTarget) {
            val tsx = inner.left + vp.worldToScreenX(t.targetX)
            val tsy = inner.top + vp.worldToScreenY(t.targetY)
            val inBounds = tsx in inner.left..inner.right && tsy in inner.top..inner.bottom
            if (inBounds) {
                accentPaint.style = Paint.Style.STROKE
                accentPaint.strokeWidth = dp(2f)
                accentPaint.color = Color.parseColor("#FF5C77")
                canvas.drawCircle(tsx, tsy, dp(10f), accentPaint)
                accentPaint.style = Paint.Style.FILL
                canvas.drawCircle(tsx, tsy, dp(4f), accentPaint)
                textPaint.textSize = sp(9.5f)
                textPaint.color = Color.parseColor("#FFD2DA")
                canvas.drawText(t.targetName.take(12), tsx + dp(12f), tsy + dp(3f), textPaint)
                textPaint.color = Color.parseColor("#DCE8FA")
            } else {
                // Draw edge bearing arrow pointing toward distant target
                val psx = inner.left + vp.worldToScreenX(t.worldX)
                val psy = inner.top + vp.worldToScreenY(t.worldY)
                val ang = atan2((tsy - psy).toDouble(), (tsx - psx).toDouble())
                val ex = (psx + cos(ang).toFloat() * min(inner.width(), inner.height()) * 0.42f)
                    .coerceIn(inner.left + dp(16f), inner.right - dp(16f))
                val ey = (psy + sin(ang).toFloat() * min(inner.width(), inner.height()) * 0.42f)
                    .coerceIn(inner.top + dp(32f), inner.bottom - dp(24f))
                accentPaint.style = Paint.Style.FILL
                accentPaint.color = Color.parseColor("#FF5C77")
                canvas.drawCircle(ex, ey, dp(5.5f), accentPaint)
                textPaint.textSize = sp(9f)
                canvas.drawText("→ ${t.remainingDistUnits.toInt()}u", ex + dp(7f), ey + dp(3f), textPaint)
            }
        }

        // 7. Live Player Position + Camera View Cone + Heading Arrow
        val psx = inner.left + vp.worldToScreenX(t.worldX)
        val psy = inner.top + vp.worldToScreenY(t.worldY)
        val coneR = dp(28f)
        val deg = Math.toDegrees(t.headingRad).toFloat()
        accentPaint.style = Paint.Style.FILL
        accentPaint.color = Color.parseColor("#443EE8FF")
        tmpRect.set(psx - coneR, psy - coneR, psx + coneR, psy + coneR)
        canvas.drawArc(tmpRect, deg - 35f, 70f, true, accentPaint)

        // GPS confidence halo
        accentPaint.style = Paint.Style.STROKE
        accentPaint.strokeWidth = dp(1.5f)
        accentPaint.color = if (t.gpsNcc >= 0.55f) Color.parseColor("#3EE29A") else Color.parseColor("#FFB84D")
        canvas.drawCircle(psx, psy, dp(9f), accentPaint)

        // Player arrow core
        val hx = cos(t.headingRad).toFloat()
        val hy = sin(t.headingRad).toFloat()
        val pxPerp = -hy
        val pyPerp = hx
        tmpPath.reset()
        tmpPath.moveTo(psx + hx * dp(9f), psy + hy * dp(9f))
        tmpPath.lineTo(psx - hx * dp(6f) + pxPerp * dp(5f), psy - hy * dp(6f) + pyPerp * dp(5f))
        tmpPath.lineTo(psx - hx * dp(6f) - pxPerp * dp(5f), psy - hy * dp(6f) - pyPerp * dp(5f))
        tmpPath.close()
        accentPaint.style = Paint.Style.FILL
        accentPaint.color = Color.parseColor("#3EE8FF")
        canvas.drawPath(tmpPath, accentPaint)

        // 8. Map Overlay Telemetry Banner (top-left)
        val bannerH = dp(if (compact) 32f else 42f)
        tmpRect.set(inner.left + dp(6f), inner.top + dp(6f), inner.right - dp(6f), inner.top + dp(6f) + bannerH)
        accentPaint.style = Paint.Style.FILL
        accentPaint.color = Color.parseColor("#CC0A1120")
        canvas.drawRoundRect(tmpRect, dp(6f), dp(6f), accentPaint)

        titlePaint.textSize = sp(if (compact) 9.5f else 11f)
        val gpsLine = if (t.hasGps) {
            String.format(Locale.US, "GPS (%.0f, %.0f) L%d · NCC=%.2f", t.worldX, t.worldY, t.layer, t.gpsNcc)
        } else {
            String.format(Locale.US, "PRIOR (%.0f, %.0f) · 待定位", t.worldX, t.worldY)
        }
        canvas.drawText(gpsLine, tmpRect.left + dp(8f), tmpRect.top + dp(if (compact) 13f else 16f), titlePaint)

        textPaint.textSize = sp(if (compact) 8.5f else 10f)
        val tgtLine = if (t.hasTarget) {
            String.format(Locale.US, "目标: %s (%.0f, %.0f) 距 %.0fu", t.targetName.take(14), t.targetX, t.targetY, t.remainingDistUnits)
        } else {
            "目标: 巡检/等待任务 | 空间记忆=${t.spatialCellCount}格"
        }
        canvas.drawText(tgtLine, tmpRect.left + dp(8f), tmpRect.top + dp(if (compact) 26f else 33f), textPaint)

        // 9. Compact Scale Bar & North Compass (bottom-right of map)
        val scaleUnits = TeyvatMapViewport.gridStepUnits(vp.unitsPerScreenPx)
        val scalePx = scaleUnits / vp.unitsPerScreenPx.coerceAtLeast(1e-4f)
        val sbRight = inner.right - dp(10f)
        val sbY = inner.bottom - dp(12f)
        if (scalePx > dp(16f) && scalePx < inner.width() * 0.4f) {
            linePaint.strokeWidth = dp(2f)
            linePaint.color = Color.parseColor("#E6C27A")
            canvas.drawLine(sbRight - scalePx, sbY, sbRight, sbY, linePaint)
            canvas.drawLine(sbRight - scalePx, sbY - dp(3f), sbRight - scalePx, sbY + dp(3f), linePaint)
            canvas.drawLine(sbRight, sbY - dp(3f), sbRight, sbY + dp(3f), linePaint)
            dimPaint.textSize = sp(8.5f)
            val sLabel = "${scaleUnits.toInt()}u"
            canvas.drawText(sLabel, sbRight - scalePx * 0.5f - dimPaint.measureText(sLabel) * 0.5f, sbY - dp(5f), dimPaint)
        }

        canvas.restore()
    }

    private fun drawJevBrainPanel(canvas: Canvas, box: RectF, t: JevHudTelemetry, compact: Boolean) {
        drawCardFrame(canvas, box)
        val pad = dp(10f)
        var cy = box.top + pad + dp(10f)
        val left = box.left + pad
        val innerW = box.width() - pad * 2f

        titlePaint.textSize = sp(if (compact) 10.5f else 12f)
        canvas.drawText("JEV 实时感知输入 & MoE 路由", left, cy, titlePaint)
        cy += dp(8f)

        // 1. 5-Sector Front Clearance Radar Fan + V3D Freshness Badge
        val radarH = dp(if (compact) 58f else 78f)
        drawClearanceRadar(canvas, left, cy, innerW * 0.56f, radarH, t.clearSectors5)

        // Right of radar: V3D gate + posture + combat danger + memory corridor
        val infoX = left + innerW * 0.60f
        textPaint.textSize = sp(if (compact) 8.5f else 9.8f)
        val v3dColor = if (t.visGate > 0.1f) Color.parseColor("#3EE29A") else Color.parseColor("#8CA2C4")
        textPaint.color = v3dColor
        canvas.drawText(String.format(Locale.US, "V3D门控: %.0f%%", t.visGate * 100f), infoX, cy + dp(14f), textPaint)
        textPaint.color = Color.parseColor("#DCE8FA")
        canvas.drawText("姿态: ${t.postureLabel}", infoX, cy + dp(29f), textPaint)
        canvas.drawText(String.format(Locale.US, "记忆走廊: %.0f%%", t.kinMemCorridorConf * 100f), infoX, cy + dp(44f), textPaint)
        if (!compact) {
            canvas.drawText(String.format(Locale.US, "前方障碍: %.0f%%", t.kinMemObstacleAhead * 100f), infoX, cy + dp(59f), textPaint)
            canvas.drawText(String.format(Locale.US, "危险度: %.0f%%", t.combatDangerScore * 100f), infoX, cy + dp(74f), textPaint)
        }
        cy += radarH + dp(8f)

        // 2. Vital & Motion Input Bars (HP, Stamina, MotionFlow, Revisit)
        val barH = dp(if (compact) 11f else 13f)
        val gap = dp(if (compact) 5f else 7f)
        drawLabeledBar(canvas, left, cy, innerW, barH, "HP 血量", t.hpRatio, "#3EE29A")
        cy += barH + gap
        val stamColor = if (t.staminaRatio < 0.28f) "#FF5C77" else "#F0CA7A"
        val stamTag = String.format(Locale.US, "体力 (游%.0f/爬%.0f)", t.staminaSwimFeasible * 100f, t.staminaClimbFeasible * 100f)
        drawLabeledBar(canvas, left, cy, innerW, barH, stamTag, t.staminaRatio, stamColor)
        cy += barH + gap
        drawLabeledBar(canvas, left, cy, innerW, barH, "光流 MotionFlow", (t.motionFlow * 2.5f).coerceIn(0f, 1f), "#3EE8FF")
        cy += barH + gap
        val revColor = if (t.localRevisitDensity >= 0.65f) "#FF5C77" else "#7E9BFF"
        drawLabeledBar(canvas, left, cy, innerW, barH, "绕圈重访 Revisit", t.localRevisitDensity, revColor)
        cy += barH + dp(10f)

        // 3. MoE 6-Expert Routing Bars (E0..E5) + Bandit Bias + Latency
        titlePaint.textSize = sp(if (compact) 9.5f else 11f)
        val expTitle = String.format(Locale.US, "MoE 专家路由 [%s · %dµs]", t.moeDomain, t.moeLatencyUs)
        canvas.drawText(expTitle, left, cy, titlePaint)
        cy += dp(6f)
        val reserveBottom = dp(if (compact) 12f else 64f)
        val expH = (box.bottom - cy - reserveBottom).coerceIn(dp(42f), dp(112f))
        drawExpertBars(canvas, left, cy, innerW, expH, t.moeExpertWeights, t.moeTopExperts, t.moeBanditBiases, !compact)
        cy += expH + dp(8f)

        // 4. 12D Self-Supervised Traversability Strip (always rendered when space permits)
        if (!compact && cy + dp(28f) < box.bottom) {
            dimPaint.textSize = sp(8.5f)
            canvas.drawText("12D 自监督视觉可通行预测 (左 → 前 → 右)", left, cy + dp(8f), dimPaint)
            val stripW = innerW / 12f
            for (i in 0 until 12) {
                val p = t.trav12Probs.getOrElse(i) { 0f }.coerceIn(0f, 1f)
                accentPaint.style = Paint.Style.FILL
                accentPaint.color = if (t.trav12Probs.size == 12) {
                    Color.argb((70 + p * 185).toInt(), 62, 232, 255)
                } else {
                    Color.parseColor("#18243A")
                }
                tmpRect.set(left + i * stripW + dp(1.5f), cy + dp(12f), left + (i + 1) * stripW - dp(1.5f), cy + dp(22f))
                canvas.drawRoundRect(tmpRect, dp(2f), dp(2f), accentPaint)
            }
            cy += dp(30f)
        }

        // 5. Compact Map Legend Strip at Bottom of Middle Card
        if (!compact && cy + dp(16f) < box.bottom) {
            val items = listOf(
                "#3EE8FF" to "轨迹",
                "#F0CA7A" to "A*路径",
                "#FF5C77" to "目标",
                "#3EE29A" to "安全走廊",
                "#FF6B7E" to "障碍记忆"
            )
            dimPaint.textSize = sp(8.2f)
            var lx = left
            val ly = box.bottom - dp(10f)
            for ((hex, name) in items) {
                accentPaint.style = Paint.Style.FILL
                accentPaint.color = Color.parseColor(hex)
                canvas.drawRect(lx, ly - dp(6.5f), lx + dp(6.5f), ly, accentPaint)
                lx += dp(9f)
                canvas.drawText(name, lx, ly, dimPaint)
                lx += dimPaint.measureText(name) + dp(8f)
                if (lx > left + innerW - dp(24f)) break
            }
        }
    }

    private fun drawControlAndEvolutionPanel(canvas: Canvas, box: RectF, t: JevHudTelemetry, compact: Boolean) {
        drawCardFrame(canvas, box)
        val pad = dp(10f)
        var cy = box.top + pad + dp(10f)
        val left = box.left + pad
        val innerW = box.width() - pad * 2f

        titlePaint.textSize = sp(if (compact) 10.5f else 12f)
        val overrideTag = if (t.overriddenByRules) " [规则接管]" else " [直通]"
        canvas.drawText("双摇杆 & 自进化$overrideTag", left, cy, titlePaint)
        cy += dp(8f)

        // 1. Dual Virtual Joysticks (Dashed Cyan = Raw Model, Solid Gold = Executed)
        val stickR = dp(if (compact) 28f else 36f)
        val stickCy = cy + stickR + dp(4f)
        drawJoystick(canvas, left + innerW * 0.27f, stickCy, stickR, "左摇杆 (移动)", t.rawLx, t.rawLy, t.execLx, t.execLy)
        drawJoystick(canvas, left + innerW * 0.73f, stickCy, stickR, "右摇杆 (转向)", t.rawRx, 0f, t.execRx, 0f)
        cy = stickCy + stickR + dp(18f)

        // 2. Gamepad Button Indicators
        val buttons = listOf(
            "RB" to ((t.execButtonsMask and 128) != 0),
            "RT" to (t.execRt >= 0.5f),
            "A" to ((t.execButtonsMask and 1) != 0),
            "B" to ((t.execButtonsMask and 2) != 0),
            "X" to ((t.execButtonsMask and 8) != 0),
            "Y" to ((t.execButtonsMask and 16) != 0)
        )
        val bw = (innerW - dp(15f)) / buttons.size
        val bh = dp(18f)
        buttons.forEachIndexed { idx, (lbl, active) ->
            val bx = left + idx * (bw + dp(3f))
            tmpRect.set(bx, cy, bx + bw, cy + bh)
            accentPaint.style = Paint.Style.FILL
            accentPaint.color = if (active) Color.parseColor("#E6C27A") else Color.parseColor("#1D2A42")
            canvas.drawRoundRect(tmpRect, dp(4f), dp(4f), accentPaint)
            textPaint.textSize = sp(9f)
            textPaint.color = if (active) Color.parseColor("#0B101D") else Color.parseColor("#8CA2C4")
            val tw = textPaint.measureText(lbl)
            canvas.drawText(lbl, bx + (bw - tw) * 0.5f, cy + bh * 0.70f, textPaint)
        }
        textPaint.color = Color.parseColor("#DCE8FA")
        cy += bh + dp(10f)

        // 3. Self-Evolution & UI Route Counters
        textPaint.textSize = sp(if (compact) 8.8f else 9.8f)
        canvas.drawText("采集回执: ${t.gatherReceipts}  |  空间网格: ${t.spatialCellCount}", left, cy + dp(10f), textPaint)
        cy += dp(15f)
        canvas.drawText("经验四元组: ${t.experienceCount}  |  ${t.uiRouteSummary}", left, cy + dp(10f), textPaint)
        cy += dp(18f)

        // 4. Intrinsic Reward Sparkline (last 40 steps)
        val sparkH = dp(if (compact) 36f else 48f)
        if (cy + sparkH < box.bottom - dp(8f)) {
            drawRewardSparkline(canvas, left, cy, innerW, sparkH, t.recentRewards)
            cy += sparkH + dp(8f)
        }

        // 5. Compact Live Brain Log Tail (pixel-accurate width truncation, never clips)
        if (!compact && cy + dp(24f) < box.bottom) {
            dimPaint.textSize = sp(8.5f)
            val maxLines = ((box.bottom - cy - dp(6f)) / dp(13f)).toInt().coerceIn(1, 8)
            for (line in t.recentLogs.take(maxLines)) {
                val fitCount = dimPaint.breakText(line, true, innerW - dp(4f), null)
                val shown = if (fitCount < line.length && fitCount > 2) {
                    line.substring(0, fitCount - 1) + "…"
                } else {
                    line.substring(0, fitCount)
                }
                canvas.drawText(shown, left, cy + dp(10f), dimPaint)
                cy += dp(13f)
            }
        }
    }

    private fun drawCompactRightPanel(canvas: Canvas, box: RectF, t: JevHudTelemetry) {
        drawCardFrame(canvas, box)
        val pad = dp(8f)
        val left = box.left + pad
        val innerW = box.width() - pad * 2f
        var cy = box.top + pad + dp(10f)

        drawLabeledBar(canvas, left, cy, innerW, dp(10f), "HP", t.hpRatio, "#3EE29A")
        cy += dp(15f)
        drawLabeledBar(canvas, left, cy, innerW, dp(10f), "体力", t.staminaRatio, "#F0CA7A")
        cy += dp(18f)

        val stickR = dp(22f)
        drawJoystick(canvas, left + innerW * 0.28f, cy + stickR, stickR, "L", t.rawLx, t.rawLy, t.execLx, t.execLy)
        drawJoystick(canvas, left + innerW * 0.72f, cy + stickR, stickR, "R", t.rawRx, 0f, t.execRx, 0f)
        cy += stickR * 2f + dp(16f)

        val expH = (box.bottom - cy - dp(10f)).coerceIn(dp(28f), dp(64f))
        drawExpertBars(canvas, left, cy, innerW, expH, t.moeExpertWeights, t.moeTopExperts, t.moeBanditBiases, false)
    }

    private fun drawClearanceRadar(canvas: Canvas, x: Float, y: Float, w: Float, h: Float, sectors: FloatArray) {
        val cx = x + w * 0.5f
        val cy = y + h * 0.92f
        val maxR = min(w * 0.48f, h * 0.86f)
        accentPaint.style = Paint.Style.STROKE
        accentPaint.strokeWidth = dp(1f)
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
        canvas.drawRoundRect(tmpRect, dp(4f), dp(4f), accentPaint)

        if (r > 0.01f) {
            tmpRect.set(x, y, x + w * r, y + h)
            accentPaint.color = Color.parseColor(colorHex)
            canvas.drawRoundRect(tmpRect, dp(4f), dp(4f), accentPaint)
        }
        textPaint.textSize = sp(8.5f)
        textPaint.color = Color.parseColor("#F4F8FF")
        canvas.drawText(label, x + dp(5f), y + h * 0.78f, textPaint)
        val pct = "${(r * 100f).toInt()}%"
        val pw = textPaint.measureText(pct)
        canvas.drawText(pct, x + w - pw - dp(5f), y + h * 0.78f, textPaint)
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
        val labelH = dp(if (showRoles) 23f else 13f)
        val barAreaH = (h - labelH - dp(4f)).coerceAtLeast(dp(14f))
        val topSet = topExperts.toSet()

        for (i in 0 until n) {
            val bx = x + i * slotW + dp(3f)
            val bw = (slotW - dp(6f)).coerceAtLeast(dp(6f))
            val weight = weights[i].coerceIn(0f, 1f)
            val isActive = i in topSet

            // Background slot
            tmpRect.set(bx, y, bx + bw, y + barAreaH)
            accentPaint.style = Paint.Style.FILL
            accentPaint.color = Color.parseColor("#162238")
            canvas.drawRoundRect(tmpRect, dp(4f), dp(4f), accentPaint)

            // Active weight fill
            val fillH = barAreaH * weight
            if (fillH > dp(1.5f)) {
                tmpRect.set(bx, y + barAreaH - fillH, bx + bw, y + barAreaH)
                accentPaint.color = if (isActive) Color.parseColor("#3EE8FF") else Color.parseColor("#3D5378")
                canvas.drawRoundRect(tmpRect, dp(4f), dp(4f), accentPaint)
            }

            // Bandit bias tick (tiny emerald/coral indicator at top)
            val bias = banditBiases.getOrElse(i) { 0f }
            if (kotlin.math.abs(bias) > 0.01f) {
                accentPaint.color = if (bias > 0f) Color.parseColor("#3EE29A") else Color.parseColor("#FF5C77")
                canvas.drawRect(bx, y, bx + bw, y + dp(2.5f), accentPaint)
            }

            dimPaint.textSize = sp(8.5f)
            dimPaint.color = if (isActive) Color.parseColor("#F0CA7A") else Color.parseColor("#8CA2C4")
            val tag = "E$i"
            canvas.drawText(tag, bx + (bw - dimPaint.measureText(tag)) * 0.5f, y + barAreaH + dp(11f), dimPaint)
            if (showRoles && i < roleNames.size) {
                dimPaint.textSize = sp(7.5f)
                val role = roleNames[i]
                canvas.drawText(role, bx + (bw - dimPaint.measureText(role)) * 0.5f, y + barAreaH + dp(21f), dimPaint)
            }
        }
        dimPaint.color = Color.parseColor("#8CA2C4")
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
        accentPaint.strokeWidth = dp(1.2f)
        accentPaint.color = Color.parseColor("#354C75")
        canvas.drawCircle(cx, cy, r, accentPaint)
        canvas.drawLine(cx - r, cy, cx + r, cy, gridPaint)
        canvas.drawLine(cx, cy - r, cx, cy + r, gridPaint)

        // Raw model suggestion (dashed cyan)
        val rxPx = cx + rawX.coerceIn(-1f, 1f) * (r * 0.85f)
        val ryPx = cy + rawY.coerceIn(-1f, 1f) * (r * 0.85f)
        dashedPaint.strokeWidth = dp(1.5f)
        dashedPaint.color = Color.parseColor("#803EE8FF")
        canvas.drawLine(cx, cy, rxPx, ryPx, dashedPaint)
        accentPaint.style = Paint.Style.STROKE
        accentPaint.strokeWidth = dp(1.5f)
        accentPaint.color = Color.parseColor("#3EE8FF")
        canvas.drawCircle(rxPx, ryPx, dp(4f), accentPaint)

        // Executed arbitrated command (solid gold)
        val exPx = cx + execX.coerceIn(-1f, 1f) * (r * 0.85f)
        val eyPx = cy + execY.coerceIn(-1f, 1f) * (r * 0.85f)
        linePaint.strokeWidth = dp(2.2f)
        linePaint.color = Color.parseColor("#F0CA7A")
        canvas.drawLine(cx, cy, exPx, eyPx, linePaint)
        accentPaint.style = Paint.Style.FILL
        accentPaint.color = Color.parseColor("#F0CA7A")
        canvas.drawCircle(exPx, eyPx, dp(4.5f), accentPaint)

        dimPaint.textSize = sp(8.5f)
        canvas.drawText(label, cx - dimPaint.measureText(label) * 0.5f, cy + r + dp(11f), dimPaint)
    }

    private fun drawRewardSparkline(canvas: Canvas, x: Float, y: Float, w: Float, h: Float, rewards: List<Float>) {
        tmpRect.set(x, y, x + w, y + h)
        accentPaint.style = Paint.Style.FILL
        accentPaint.color = Color.parseColor("#0D1526")
        canvas.drawRoundRect(tmpRect, dp(6f), dp(6f), accentPaint)
        canvas.drawRoundRect(tmpRect, dp(6f), dp(6f), panelStroke)

        val midY = y + h * 0.5f
        canvas.drawLine(x + dp(4f), midY, x + w - dp(4f), midY, gridPaint)
        dimPaint.textSize = sp(8f)
        canvas.drawText("内在奖励 Sparkline", x + dp(6f), y + dp(10f), dimPaint)

        if (rewards.size < 2) return
        val maxAbs = max(1.0f, rewards.maxOf { kotlin.math.abs(it) })
        tmpPath.reset()
        val dx = (w - dp(10f)) / (rewards.size - 1).coerceAtLeast(1)
        rewards.forEachIndexed { idx, r ->
            val sx = x + dp(5f) + idx * dx
            val sy = midY - (r / maxAbs) * (h * 0.36f)
            if (idx == 0) tmpPath.moveTo(sx, sy) else tmpPath.lineTo(sx, sy)
        }
        linePaint.strokeWidth = dp(1.8f)
        linePaint.color = if (rewards.last() >= 0f) Color.parseColor("#3EE29A") else Color.parseColor("#FF5C77")
        canvas.drawPath(tmpPath, linePaint)
    }

    private fun drawCardFrame(canvas: Canvas, rect: RectF) {
        canvas.drawRoundRect(rect, dp(10f), dp(10f), panelPaint)
        canvas.drawRoundRect(rect, dp(10f), dp(10f), panelStroke)
    }
}
