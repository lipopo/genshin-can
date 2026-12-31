package com.teyvat.companion.core.shizuku

import android.graphics.Bitmap
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.Closeable
import java.io.File
import java.util.Base64
import java.util.Locale

/**
 * Versioned (`schema = 1`), privacy-desensitized spatial annotation & replay logger
 * conforming to `docs/GATHER_3D_VISION.md`.
 *
 * - Deduplicates strictly by `(session, track, frame)`.
 * - Preserves `nodeId = null` when neighboring same-material catalog points create ID ambiguity.
 * - Optional compact visual crops mask out UID, chat, party names, and obtained-item toasts
 *   so post-hoc pickup toasts NEVER leak into observation-time visual inputs.
 */
internal class GatherSpatialReplayLogger(
    private val outputFile: File,
    private val saveMaskedThumbnails: Boolean = true,
    private val maxDedupKeys: Int = 4096
) : Closeable {
    private val seenKeys = LinkedHashSet<String>()
    var rowsWritten: Int = 0
        private set

    data class ActionOutcomeRecord(
        val lx: Float,
        val ly: Float,
        val rx: Float,
        val durationMs: Long,
        val postPos: NavPoint?,
        val promptAppeared: Boolean,
        val pressedInteract: Boolean,
        val receiptDelta: Int?,
        val collision: Boolean = false,
        val enteredClimb: Boolean = false,
        val hpDropped: Boolean = false,
        val triggeredRetreat: Boolean = false,
        val completedGather: Boolean = false,
        val schedulerState: String = "EXPLORE",
        val controlMode: GatherControlMode = GatherControlMode.LEGACY
    )

    @Synchronized
    fun record(
        session: String,
        obs: GatherSpatialObservation,
        target: GatherSpatialTarget,
        action: ActionOutcomeRecord,
        frameBitmap: Bitmap? = null
    ): Boolean {
        if (session.isBlank()) return false
        val dedupKey = "$session:${target.trackId}:${obs.frameSeq}"
        if (!seenKeys.add(dedupKey)) return false
        while (seenKeys.size > maxDedupKeys) {
            val first = seenKeys.iterator().next()
            seenKeys.remove(first)
        }

        val resolvedNodeId: Int? = if (target.ambiguousIdentity || obs.nearbySameMaterialCount > 1) {
            null
        } else {
            target.nodeId
        }

        val row = buildJsonObject {
            put("schema", SCHEMA_VERSION)
            put("session", session)
            put("frame", obs.frameSeq)
            put("tMs", obs.observedAtMonoMs)
            put("mapId", target.mapId)
            put("layer", target.layerId)
            put("originXY", jsonFloatPair(target.originX, target.originY))
            put("playerXY", jsonFloatPair(obs.playerPos.x, obs.playerPos.y))
            put("ncc", round4(obs.minimapNcc))
            put("headingObserved", obs.headingObserved)
            put("modelUsed", obs.usedSpatialModel)
            put("inferMs", obs.modelInferMs)
            put("hazard", obs.hasTerrainHazard)
            put("captureMs", obs.observedAtMonoMs)
            put("neighbors", obs.nearbySameMaterialCount)
            put("yawRad", round4(obs.cameraYawRad.toFloat()))
            put("headingRad", round4(obs.playerHeadingRad.toFloat()))
            put("posture", obs.posture.name)
            put("track", target.trackId)
            if (resolvedNodeId != null) put("nodeId", resolvedNodeId) else put("nodeId", JsonNull)
            put("ambiguous", resolvedNodeId == null)
            put("material", target.materialName)
            put("catalogOffsetXY", jsonFloatPair(target.worldX - obs.playerPos.x, target.worldY - obs.playerPos.y))
            if (target.anchorU != null && target.anchorV != null) {
                put("anchorUV", jsonFloatPair(target.anchorU, target.anchorV))
            } else put("anchorUV", JsonNull)
            if (target.screenX != null && target.screenY != null) {
                put("screenUV", jsonFloatPair(target.screenX, target.screenY))
            } else put("screenUV", JsonNull)
            put("visibility", target.visibility.name)
            put("occlusion", round4(target.occlusionRatio))
            put("surface", target.attachmentType.name)
            put("height", target.heightRelation.name)
            if (target.relativeZ != null) put("heightUnits", round4(target.relativeZ)) else put("heightUnits", JsonNull)
            if (target.relativeDepth != null) put("relDepth", round4(target.relativeDepth)) else put("relDepth", JsonNull)
            put("accessibility", target.accessibility.name)
            put("scaleSource", target.scaleSource.name)
            if (resolvedNodeId != null && target.targetOffsetX != null && target.targetOffsetY != null && target.scaleSource.isMetricReliable) {
                put("targetXY", jsonFloatPair(target.targetOffsetX, target.targetOffsetY))
            } else put("targetXY", JsonNull)
            // Predictions are telemetry, never training truth. The offline annotator
            // joins eligible pre-action observations to a verified same-track receipt.
            put("standXY", JsonNull)
            put("standSource", "UNVERIFIED")
            if (resolvedNodeId != null && target.standOffsetX != null && target.standOffsetY != null && target.scaleSource.isMetricReliable) {
                put("proposedStandXY", jsonFloatPair(target.standOffsetX, target.standOffsetY))
            }
            put("clearLength", round4(target.safeCorridorLength))
            put("halfWidth", round4(target.safeCorridorHalfWidth))
            put("confidence", round4(target.confidence))
            if (target.positionUncertainty.isFinite() && target.positionUncertainty < 1e6f) {
                put("error95", round4(target.positionUncertainty))
            } else put("error95", JsonNull)
            put("yawErrorRad", round4(target.yawErrorRad))
            put("observedAtMs", target.observationTimestampMs)
            put("validUntilMs", target.validUntilTimestampMs)
            put("prompt", action.promptAppeared)
            put("pressedX", action.pressedInteract)
            if (action.receiptDelta != null) put("receiptDelta", action.receiptDelta) else put("receiptDelta", JsonNull)
            put("action", buildJsonObject {
                put("proposalOnly", action.controlMode == GatherControlMode.SPATIAL_SHADOW && !action.pressedInteract)
                put("lx", round4(action.lx))
                put("ly", round4(action.ly))
                put("rx", round4(action.rx))
                put("dtMs", action.durationMs)
                put("mode", action.controlMode.name)
                put("sched", action.schedulerState)
            })
            if (action.postPos != null) put("postXY", jsonFloatPair(action.postPos.x, action.postPos.y))
            else put("postXY", JsonNull)
            put("flags", buildJsonObject {
                put("collision", action.collision)
                put("climb", action.enteredClimb)
                put("hpDrop", action.hpDropped)
                put("retreat", action.triggeredRetreat)
                put("success", action.completedGather)
            })
            if (saveMaskedThumbnails && frameBitmap != null && !frameBitmap.isRecycled) {
                val enc = Base64.getEncoder()
                val masked = maskContext48x28WithoutToast(frameBitmap)
                put("rgb48x28", enc.encodeToString(masked))
                val cropCenterU = target.anchorU ?: target.screenX
                val cropCenterV = target.anchorV ?: target.screenY
                if (cropCenterU != null && cropCenterV != null) {
                    val roi = extractDesensitizedRoi24x24(frameBitmap, cropCenterU, cropCenterV) { geometry ->
                        put("roiGeometry", JsonArray(geometry.map { JsonPrimitive(it) }))
                    }
                    put("roi24x24", enc.encodeToString(roi))
                }
            }
        }

        runCatching {
            outputFile.parentFile?.mkdirs()
            outputFile.appendText(row.toString() + "\n")
            rowsWritten++
        }.onFailure { return false }
        return true
    }

    override fun close() {
        synchronized(this) {
            seenKeys.clear()
        }
    }

    companion object {
        const val SCHEMA_VERSION = 1

        private fun round4(v: Float): Double =
            if (!v.isFinite()) 0.0 else String.format(Locale.US, "%.4f", v).toDouble()

        private fun jsonFloatPair(a: Float, b: Float): JsonArray =
            buildJsonArray {
                add(JsonPrimitive(round4(a)))
                add(JsonPrimitive(round4(b)))
            }

        /**
         * Produces a privacy-safe 48x28 RGB byte tensor that zeroes out:
         * - Top/bottom HUD & UID/chat strips (`y < 4 || y >= 23`)
         * - Right party/combat HUD (`x >= 39`)
         * - Top-left minimap (`x < 12 && y < 11`)
         * - Left obtained-item toast strip (`x < 18 && y in 8..21`) so post-pickup toasts
         *   never leak as input features during visual model training!
         */
        internal fun maskContext48x28WithoutToast(frame: Bitmap): ByteArray {
            val scaled = if (frame.width == 48 && frame.height == 28) frame
                else Bitmap.createScaledBitmap(frame, 48, 28, true)
            val pixels = IntArray(48 * 28)
            try {
                scaled.getPixels(pixels, 0, 48, 0, 0, 48, 28)
            } finally {
                if (scaled !== frame) scaled.recycle()
            }
            val out = ByteArray(3 * pixels.size)
            for (i in pixels.indices) {
                val x = i % 48
                val y = i / 48
                val maskedHud = y < 4 || y >= 23 || x >= 39 || x < 4 ||
                    (x < 12 && y < 11) || (x < 18 && y in 8..21)
                if (!maskedHud) {
                    val c = pixels[i]
                    out[3 * i] = (c ushr 16 and 255).toByte()
                    out[3 * i + 1] = (c ushr 8 and 255).toByte()
                    out[3 * i + 2] = (c and 255).toByte()
                }
            }
            return out
        }

        /**
         * Extracts a high-detail 24x24 RGB crop centered on `(u, v)` while blacking out any
         * pixels that overlap UID, chat, party names, or the obtained-item toast zone.
         */
        internal fun extractDesensitizedRoi24x24(
            frame: Bitmap, u: Float, v: Float, reportBounds: ((IntArray) -> Unit)? = null
        ): ByteArray {
            val w = frame.width
            val h = frame.height
            val box = (minOf(w, h) * 0.22f).toInt().coerceAtLeast(24)
            val half = box / 2
            val cx = (u.coerceIn(0.1f, 0.9f) * w).toInt()
            val cy = (v.coerceIn(0.1f, 0.9f) * h).toInt()
            val x0 = (cx - half).coerceIn(0, (w - box).coerceAtLeast(0))
            val y0 = (cy - half).coerceIn(0, (h - box).coerceAtLeast(0))
            val cropW = box.coerceAtMost(w - x0)
            val cropH = box.coerceAtMost(h - y0)
            reportBounds?.invoke(intArrayOf(x0, y0, cropW, cropH, w, h))
            val sub = Bitmap.createBitmap(frame, x0, y0, cropW, cropH)
            val scaled = Bitmap.createScaledBitmap(sub, 24, 24, true)
            if (sub !== frame && sub !== scaled) sub.recycle()
            val px = IntArray(24 * 24)
            try {
                scaled.getPixels(px, 0, 24, 0, 0, 24, 24)
            } finally {
                if (scaled !== frame) scaled.recycle()
            }
            val out = ByteArray(24 * 24 * 3)
            for (i in px.indices) {
                val gx = (x0 + (i % 24 + 0.5f) * cropW / 24f) / w
                val gy = (y0 + (i / 24 + 0.5f) * cropH / 24f) / h
                val sensitive = gy < 0.12f || gy > 0.84f || gx > 0.81f ||
                    (gx < 0.24f && gy < 0.36f) || (gx < 0.38f && gy in 0.28f..0.76f)
                if (!sensitive) {
                    val c = px[i]
                    out[3 * i] = (c ushr 16 and 255).toByte()
                    out[3 * i + 1] = (c ushr 8 and 255).toByte()
                    out[3 * i + 2] = (c and 255).toByte()
                }
            }
            return out
        }
    }
}
