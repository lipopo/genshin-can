package com.teyvat.companion.core.shizuku

import android.graphics.Bitmap
import android.util.Base64
import com.teyvat.companion.core.agent.AgentActionProposal
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** Optional overland experiment. Record only the masked, low-resolution tensor seen by V5. */
internal class WaypointSession(
    val mode: WaypointMode,
    private val model: TinyVisualTraversabilityV5Net?,
    private val output: File?
) {
    private val planner = VisualWaypointPlanner()
    private var previousTick = -1
    private var previousTime = 0L
    private var rgb: ByteArray? = null

    init {
        require(model == null || model.hasWaypointHead)
        model?.resetHistory()
    }

    fun reset() {
        model?.resetHistory()
        planner.reset()
        rgb = null
        previousTick = -1
    }

    fun observe(tick: Int, time: Long, heading: Double, route: Double, frame: Bitmap,
                vision: VisualTraversabilityPrediction?, features: GenshinFrameFeatures,
                onRoad: Boolean = false, gridAheadWater: Float = -1f): VisualWaypoint {
        if (tick != previousTick + 1 || time - previousTime !in 1L..2000L) reset()
        previousTick = tick
        previousTime = time
        val pixels = maskedFrame(frame)
        rgb = pixels
        val heatmap = model?.let {
            val chw = FloatArray(pixels.size) { i ->
                (pixels[3 * (i % 1344) + i / 1344].toInt() and 255) / 127.5f - 1f
            }
            requireNotNull(it.predictFrame(chw, route - heading).waypointProbabilities)
        }
        return planner.select(tick, time, heading, route, vision, features.lowerDropoffRisk, heatmap,
            lowVisibility = lowVisibility(pixels), headingObserved = features.headingObserved,
            onRoad = onRoad, gridAheadWater = gridAheadWater)
    }

    fun record(session: String, tick: Int, ts: Long, time: Long, pos: NavPoint, heading: Double,
               goal: VisualWaypoint, action: AgentActionProposal?, outcome: String) {
        val file = output ?: return
        val row = JSONObject().put("version", 1).put("session", session).put("tick", tick)
            .put("ts", ts).put("mono_ms", time).put("mode", mode.name).put("outcome", outcome)
            .put("x", pos.x).put("y", pos.y).put("heading_rad", heading)
            .put("route_rad", goal.routeRad).put("control_rad", goal.controlRad)
            .put("state", goal.state.name).put("reason", goal.reason)
            .put("rgb48x28", Base64.encodeToString(requireNotNull(rgb), Base64.NO_WRAP))
        val points = JSONArray()
        for (p in goal.candidates) points.put(JSONObject().put("angle_deg", p.angleDeg)
            .put("score", p.score).put("u", p.u).put("v", p.v))
        row.put("candidates", points)
        if (action != null) row.put("command", JSONObject().put("lx", action.lx).put("ly", action.ly)
            .put("rx", action.rx).put("rt", action.rt).put("mask", action.buttonsMask)
            .put("dpad", action.dpad).put("hold_ms", action.holdMs))
        file.appendText(row.toString() + "\n")
    }

    companion object {
        // Conservative quality gate for the experimental ground controller. Darkness is not
        // a wall label. It means V4 alone is unreliable under the current lighting.
        internal fun lowVisibility(rgb: ByteArray): Boolean {
            var dark = 0
            for (y in 13..21) for (x in 10..37) {
                val i = 3 * (y * 48 + x)
                val luminance = 299 * (rgb[i].toInt() and 255) + 587 * (rgb[i + 1].toInt() and 255) +
                    114 * (rgb[i + 2].toInt() and 255)
                if (luminance < 80000) dark++
            }
            return dark >= .8 * 9 * 28
        }

        internal fun maskedFrame(frame: Bitmap): ByteArray {
            val scaled = Bitmap.createScaledBitmap(frame, 48, 28, true)
            val pixels = IntArray(48 * 28)
            try {
                scaled.getPixels(pixels, 0, 48, 0, 0, 48, 28)
            } finally {
                if (scaled !== frame) scaled.recycle()
            }
            return ByteArray(3 * pixels.size) { index ->
                val i = index / 3
                val x = i % 48
                val y = i / 48
                if (y < 4 || y >= 23 || x >= 40 || x < 5 || (x < 15 && y < 12)) 0
                else (pixels[i] ushr (16 - 8 * (index % 3))).toByte()
            }
        }
    }
}
