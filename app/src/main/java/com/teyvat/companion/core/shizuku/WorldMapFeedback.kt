package com.teyvat.companion.core.shizuku

import kotlin.math.*

/** Coordinates refer to the map under the crosshair, never to the moving character. */
internal data class MapFix(val center: NavPoint, val pxPerUnit: Float, val score: Float)
internal data class PanPulse(val lx: Float, val ly: Float, val ms: Long)

/** Registers the full map against the same atlas used by the HUD localizer.
 * The prior bounds the search only. It is never accepted as an observation. */
internal class WorldMapRegistration(
    private val width: Int, private val height: Int, private val red: FloatArray,
    private val green: FloatArray, private val blue: FloatArray,
    private val minX: Float, private val minY: Float, private val units: Float
) {
    fun locate(p: IntArray, w: Int, h: Int, prior: NavPoint, scaleHint: Float? = null,
               radius: Float = 220f): MapFix? {
        if (w < 480 || h < 270 || prior.layer != 0 || prior.mapId != 2) return null
        val dx = FloatArray(1400)
        val dy = FloatArray(dx.size)
        val colors = IntArray(dx.size)
        val offsets = IntArray(dx.size)
        val xs = IntArray(dx.size)
        val ys = IntArray(dx.size)
        var n = 0
        val stride = (w / 44).coerceAtLeast(1)
        for (y in h/7 until h*6/7 step stride) for (x in w/6 until w*9/10 step stride) {
            val c = p[y*w+x]
            val r = c shr 16 and 255
            val g = c shr 8 and 255
            val b = c and 255
            if (maxOf(r,g,b) > 210 || maxOf(r,g,b) < 48 || n >= dx.size) continue
            dx[n] = x - w/2f
            dy[n] = y - h/2f
            colors[n++] = c
        }
        if (n < 160) return null
        // Flat ocean, blank loading screens and uniform panels cannot constrain a 2D fix.
        var sum = 0.0
        var squares = 0.0
        for (i in 0 until n) {
            val c = colors[i]
            val chroma = ((c and 255) - (c shr 16 and 255)).toDouble()
            sum += chroma
            squares += chroma * chroma
        }
        if (squares/n - (sum/n).pow(2) < 64.0) return null
        var best = -1f
        var bestX = 0
        var bestY = 0
        var bestScale = 0f
        fun scan(scale: Float, cx: Int, cy: Int, range: Int, step: Int, sampleStep: Int) {
            val k = 1f / (scale * units)
            val padX = (w * .42f * k).toInt() + 2
            val padY = (h * .37f * k).toInt() + 2
            for (i in 0 until n step sampleStep) {
                xs[i] = (dx[i] * k).roundToInt()
                ys[i] = (dy[i] * k).roundToInt()
                offsets[i] = ys[i]*width + xs[i]
            }
            for (ay in cy-range..cy+range step step) for (ax in cx-range..cx+range step step) {
                if (ax !in 0 until width || ay !in 0 until height) continue
                val border = ax !in padX until width-padX || ay !in padY until height-padY
                var err = 0f
                var count = 0
                val base = ay*width+ax
                for (i in 0 until n step sampleStep) {
                    if (border && (ax + xs[i] !in 0 until width || ay + ys[i] !in 0 until height)) continue
                    val j = base + offsets[i]
                    val c = colors[i]
                    val dr = red[j] - (c shr 16 and 255)
                    val dg = green[j] - (c shr 8 and 255)
                    val db = blue[j] - (c and 255)
                    // The world-map vignette darkens the edges of the same atlas.
                    val shade = ((dr+dg+db)*.26f).coerceIn(-8f, 32f)
                    err += min(100f, abs(dr-shade)+abs(dg-shade)+abs(db-shade))
                    count++
                }
                if (count*sampleStep < .60f*n) continue
                val score = 1f - err / (100f * count)
                if (score > best) {
                    best = score
                    bestX = ax
                    bestY = ay
                    bestScale = scale
                }
            }
        }
        val cx = ((prior.x-minX)/units).roundToInt()
        val cy = ((prior.y-minY)/units).roundToInt()
        // The region selector preserves a zoomed-out map (~0.29 px/u at 1280).
        // Search the extra scales only during acquisition, never while tracking.
        val scales = if (scaleHint == null) floatArrayOf(.36f,.42f,.49f,.54f,.59f,.65f,.71f,.78f,.86f,.96f,1.06f,
            .265f,.29f,.315f,.335f).map { it * w / 1280f } else listOf(scaleHint)
        val overview = units >= 32f
        for (scale in scales) scan(scale, cx, cy, (radius/units).roundToInt(),
            if (overview) 2 else 4, if (overview) 14 else 5)
        if (bestScale <= 0f) return null
        val rough = bestScale
        val bx = bestX
        val by = bestY
        best = -1f
        for (i in -5..5) scan(rough * (1f + i * .01f), bx, by, 6, 1, 1)
        if (best < (if (overview) .46f else .62f)) return null
        return MapFix(NavPoint(minX + bestX*units, minY + bestY*units), bestScale, best)
    }
}

/** Feedback controller. Travel per millisecond is learned from verified displacement only. */
internal class WorldMapController(private val goal: NavPoint, private val smallWaypoint: Boolean = false) {
    private var previous: MapFix? = null
    private var pulse: PanPulse? = null
    private var speed = .68f
    private var stalled = 0
    var blocked = false
        private set

    fun next(fix: MapFix): PanPulse? {
        val dx = (goal.x-fix.center.x)*fix.pxPerUnit
        val dy = (goal.y-fix.center.y)*fix.pxPerUnit
        val dist = hypot(dx,dy)
        // The small waypoint diamond missed selection at 9–11 px on farmer-pad.
        if (blocked || dist <= (if (smallWaypoint) 6f else 11f)) return null
        val prev = previous
        val last = pulse
        if (prev != null && last != null) {
            val vx = (fix.center.x-prev.center.x)*fix.pxPerUnit
            val vy = (fix.center.y-prev.center.y)*fix.pxPerUnit
            val mag = hypot(last.lx,last.ly)
            val advance = (vx*last.lx + vy*last.ly)/mag
            if (advance > 4f) speed = .55f*speed + .45f*(advance/(last.ms*mag)).coerceIn(.22f,1.5f)
            val improvement = goal.distanceTo(prev.center)*fix.pxPerUnit - dist
            stalled = if (improvement < 1.5f) stalled+1 else 0
            if (stalled >= 4 || advance < -45f) {
                blocked = true
                return null
            }
        }
        val baseMag = when {
            dist > 160f -> 1f
            dist > 52f -> .78f
            smallWaypoint && dist <= 14f -> .38f
            else -> .52f
        }
        // If a low-magnitude micro-nudge fell inside the map joystick deadzone, escalate cleanly past deadzone on retry.
        val mag = if (stalled > 0) (baseMag + stalled * .14f).coerceAtMost(.72f) else baseMag
        val baseMs = (dist * .84f / (mag*speed)).roundToLong().coerceIn(45L, 460L)
        val ms = if (stalled > 0) maxOf(baseMs, 75L + stalled * 15L) else baseMs
        previous = fix
        return PanPulse(dx/dist*mag,dy/dist*mag,ms).also { pulse = it }
    }
}

// The region picker is only a recovery path for an explicitly requested surface
// statue in Mondstadt. A map search hint is never a player position.
internal fun canRecoverGatherStart(goal: NavPoint, allowTeleport: Boolean, coldAfterMapRescue: Boolean,
                                   ready: Boolean, grounded: Boolean, combat: Boolean): Boolean =
    allowTeleport && coldAfterMapRescue && ready && grounded && !combat &&
        goal.mapId == 2 && goal.layer == 0 && goal.distanceTo(NavPoint(250f, 150f)) < 1200f
