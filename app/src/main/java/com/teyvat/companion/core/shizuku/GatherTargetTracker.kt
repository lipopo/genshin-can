package com.teyvat.companion.core.shizuku

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/** Physical attachment surface inferred from real observations (never fabricated). */
enum class GatherAttachmentType {
    GROUND, WALL, TREE, ROOF, CLIFF, WATER_EDGE, UNKNOWN
}

/** Vertical relation between player and candidate gather node (stays UNKNOWN without evidence). */
enum class GatherHeightRelation {
    SAME_LEVEL, ABOVE, BELOW, UNKNOWN
}

/** Explicit phase machine replacing flat coordinate-only approach. */
enum class GatherPhase {
    FAR_MAP_NAV,
    MID_REGION_APPROACH,
    NEAR_VISUAL_SEARCH,
    VISUAL_LOCK,
    FINE_ALIGN,
    INTERACT,
    VERIFY_RECEIPT
}

/** Unified 3D-aware target state for one gather candidate. */
internal data class GatherTargetState(
    val materialId: Int,
    val materialName: String,
    val worldX: Float,
    val worldY: Float,
    val estimatedHeightRelation: GatherHeightRelation = GatherHeightRelation.UNKNOWN,
    val attachmentType: GatherAttachmentType = GatherAttachmentType.UNKNOWN,
    val visualTargetX: Float? = null,
    val visualTargetY: Float? = null,
    val visualConfidence: Float = 0f,
    val estimatedDistance: Float = Float.MAX_VALUE,
    val accessibility: Float = 1f,
    val approachDirectionRad: Double? = null,
    val phase: GatherPhase = GatherPhase.FAR_MAP_NAV,
    val lastSeenTimeMs: Long = 0L,
    val lastInteractionResult: GatherResult? = null,
    val failedApproachCount: Int = 0,
    val uncertainty: Float = 1f
)

/** Control recommendation emitted by [VisualTargetTracker] in near/visual-lock range. */
internal data class VisualServoCommand(
    val lx: Float,
    val ly: Float,
    val rx: Float,
    val holdMs: Long,
    val phase: GatherPhase,
    val fromMemory: Boolean,
    val detail: String
)

/**
 * Short-term visual target tracker + closed-loop visual servoing for gathering.
 *
 * Solves two observed farmer-pad failure modes:
 * 1. Converging real glints (`9048`: x=0.088->0.143->0.215->0.289) being abandoned at cap=4
 *    without rotating the camera toward the item.
 * 2. Stationary false/distant glints (`9046`: stuck at x=0.088 while distance grew 8.6->13.7u)
 *    pulling the character away from the true target.
 */
internal class VisualTargetTracker {
    private var state: GatherTargetState? = null
    private var lockSteps = 0
    private var stagnantVisualSteps = 0
    private var lastVisualX: Float? = null
    private var lastVisualY: Float? = null
    private var smoothedX: Float? = null
    private var smoothedY: Float? = null
    private var lastDistance = Float.MAX_VALUE
    private var memoryFramesUsed = 0
    private var blacklistedX: Float? = null
    private var blacklistedY: Float? = null

    val currentState: GatherTargetState?
        get() = state

    fun reset(node: GatherNode? = null) {
        lockSteps = 0
        stagnantVisualSteps = 0
        lastVisualX = null
        lastVisualY = null
        smoothedX = null
        smoothedY = null
        lastDistance = Float.MAX_VALUE
        memoryFramesUsed = 0
        blacklistedX = null
        blacklistedY = null
        state = node?.let {
            GatherTargetState(
                materialId = it.id,
                materialName = it.material,
                worldX = it.pos.x,
                worldY = it.pos.y,
                estimatedHeightRelation = GatherHeightRelation.UNKNOWN,
                attachmentType = inferPriorAttachment(it.material),
                phase = GatherPhase.FAR_MAP_NAV,
                uncertainty = 1f
            )
        }
    }

    fun updatePhase(
        distance: Float,
        climbing: Boolean,
        promptVisible: Boolean,
        pendingReceipt: Boolean,
        blockedAhead: Float,
        waterRisk: Float,
        nowMs: Long
    ): GatherTargetState? {
        val cur = state ?: return null
        val phase = when {
            pendingReceipt -> GatherPhase.VERIFY_RECEIPT
            promptVisible && distance <= 13f -> GatherPhase.INTERACT
            cur.visualTargetX != null && cur.visualConfidence >= 0.45f && distance <= 14f -> {
                if (abs(cur.visualTargetX - 0.50f) <= 0.14f && (cur.visualTargetY ?: 0f) >= 0.52f) {
                    GatherPhase.FINE_ALIGN
                } else {
                    GatherPhase.VISUAL_LOCK
                }
            }
            distance <= 19f -> GatherPhase.NEAR_VISUAL_SEARCH
            distance <= 48f -> GatherPhase.MID_REGION_APPROACH
            else -> GatherPhase.FAR_MAP_NAV
        }
        val attachment = when {
            climbing -> GatherAttachmentType.WALL
            waterRisk >= 0.45f && distance <= 14f -> GatherAttachmentType.WATER_EDGE
            promptVisible && !climbing && distance <= 8f -> GatherAttachmentType.GROUND
            else -> cur.attachmentType
        }
        val height = when {
            promptVisible && !climbing && distance <= 8f -> GatherHeightRelation.SAME_LEVEL
            climbing && !promptVisible -> GatherHeightRelation.ABOVE
            cur.visualTargetY != null && cur.visualTargetY < 0.36f && blockedAhead > 0.55f -> GatherHeightRelation.ABOVE
            else -> cur.estimatedHeightRelation
        }
        val updated = cur.copy(
            estimatedDistance = distance,
            phase = phase,
            attachmentType = attachment,
            estimatedHeightRelation = height,
            uncertainty = computeUncertainty(distance, cur.visualConfidence, promptVisible),
            lastSeenTimeMs = if (promptVisible) nowMs else cur.lastSeenTimeMs
        )
        state = updated
        return updated
    }

    fun recordInteractionResult(result: GatherResult) {
        val cur = state ?: return
        state = cur.copy(
            lastInteractionResult = result,
            failedApproachCount = if (result == GatherResult.RECEIPT) cur.failedApproachCount else cur.failedApproachCount + 1
        )
    }

    /**
     * Ingests a fresh glint observation (or null if blinked out) and returns a visual-servoing
     * command when a valid converging visual target is tracked. Never authorizes [BTN_X].
     */
    fun observeGlint(
        hint: GatherGlint.Hint?,
        distance: Float,
        blockedAhead: Float,
        nowMs: Long
    ): VisualServoCommand? {
        val cur = state ?: return null
        if (distance > 14f || lockSteps >= MAX_LOCK_STEPS) return null

        if (hint != null) {
            // Reject a glint pinned to a previously rejected stationary spot.
            if (blacklistedX != null && blacklistedY != null &&
                abs(hint.x - blacklistedX!!) < 0.05f && abs(hint.y - blacklistedY!!) < 0.05f
            ) {
                return null
            }

            val prevX = lastVisualX
            val prevY = lastVisualY
            val converged = prevX == null || prevY == null ||
                abs(hint.x - 0.50f) < abs(prevX - 0.50f) - 0.015f ||
                hint.y > prevY + 0.015f ||
                distance < lastDistance - 0.8f

            // If distance grew significantly while the glint did not move toward center, reject it.
            val pulledAway = prevX != null && distance > lastDistance + 1.8f && !converged
            if (pulledAway) {
                blacklistedX = hint.x
                blacklistedY = hint.y
                clearVisualLock()
                return null
            }

            if (converged) {
                stagnantVisualSteps = 0
            } else if (++stagnantVisualSteps >= 2) {
                blacklistedX = hint.x
                blacklistedY = hint.y
                clearVisualLock()
                return null
            }

            lastVisualX = hint.x
            lastVisualY = hint.y
            // Adaptive temporal EMA stabilization: stays responsive (alpha=0.82) on smoothly
            // converging motion while aggressively damping abrupt >0.22 single-frame jumps (alpha=0.28).
            val prevSmX = smoothedX
            val prevSmY = smoothedY
            val jumpX = if (prevSmX != null) abs(hint.x - prevSmX) else 0f
            val alpha = when {
                prevSmX == null -> 1.0f
                jumpX > 0.22f -> 0.28f
                else -> 0.82f
            }
            val sx = if (prevSmX == null) hint.x else prevSmX + alpha * (hint.x - prevSmX)
            val sy = if (prevSmY == null) hint.y else prevSmY + alpha * (hint.y - prevSmY)
            smoothedX = sx
            smoothedY = sy
            lastDistance = distance
            memoryFramesUsed = 0
            lockSteps++

            val conf = (if (converged) 0.82f else 0.58f)
            val height = if (sy < 0.36f && blockedAhead > 0.55f) GatherHeightRelation.ABOVE else cur.estimatedHeightRelation
            state = cur.copy(
                visualTargetX = sx,
                visualTargetY = sy,
                visualConfidence = conf,
                estimatedDistance = distance,
                estimatedHeightRelation = height,
                lastSeenTimeMs = nowMs,
                phase = if (abs(sx - 0.50f) <= 0.14f && sy >= 0.52f) GatherPhase.FINE_ALIGN else GatherPhase.VISUAL_LOCK,
                uncertainty = computeUncertainty(distance, conf, false)
            )
            return buildServo(sx, sy, distance, fromMemory = false)
        }

        // Short-term visual memory: hold heading for up to 2 frames (<= 1.8s) if glint blinks out.
        val vx = cur.visualTargetX
        val vy = cur.visualTargetY
        if (vx != null && vy != null && memoryFramesUsed < 2 &&
            nowMs - cur.lastSeenTimeMs in 0L..MEMORY_TTL_MS && cur.visualConfidence >= 0.55f
        ) {
            memoryFramesUsed++
            val decayed = (cur.visualConfidence * 0.75f).coerceAtLeast(0.35f)
            state = cur.copy(
                visualConfidence = decayed,
                estimatedDistance = distance,
                uncertainty = computeUncertainty(distance, decayed, false)
            )
            return buildServo(vx, vy, distance, fromMemory = true)
        }

        clearVisualLock()
        return null
    }

    private fun clearVisualLock() {
        lastVisualX = null
        lastVisualY = null
        smoothedX = null
        smoothedY = null
        stagnantVisualSteps = 0
        memoryFramesUsed = 0
        state = state?.copy(visualTargetX = null, visualTargetY = null, visualConfidence = 0f)
    }

    private fun buildServo(fx: Float, fy: Float, distance: Float, fromMemory: Boolean): VisualServoCommand {
        val hErr = (fx - 0.50f).coerceIn(-0.50f, 0.50f)
        val angle = atan2((hErr * 1.35f).toDouble(), (0.74f - fy).coerceAtLeast(0.06f).toDouble())
        // Smooth deceleration as target approaches bottom-center so we land inside the ~2.2u [X] bubble
        // without blasting past it!
        val speed = when {
            fromMemory -> 0.50f
            fy >= 0.56f && abs(hErr) <= 0.16f -> 0.44f
            distance <= 4.5f -> 0.52f
            distance <= 8.0f -> 0.66f
            else -> 0.78f
        }
        val lx = (speed * sin(angle)).toFloat().coerceIn(-0.80f, 0.80f)
        val ly = (-speed * cos(angle)).toFloat().coerceIn(-0.85f, 0.25f)
        // Yaw deadzone <= 0.14f prevents camera hunting when already centered on the item.
        val rx = if (abs(hErr) >= 0.14f) (hErr * 0.90f).coerceIn(-0.42f, 0.42f) else 0f
        val holdMs = when {
            fromMemory -> 175L
            fy >= 0.56f && abs(hErr) <= 0.16f -> 150L
            distance <= 4.5f -> 170L
            else -> 240L
        }
        val phase = if (abs(hErr) <= 0.14f && fy >= 0.52f) GatherPhase.FINE_ALIGN else GatherPhase.VISUAL_LOCK
        return VisualServoCommand(
            lx = lx, ly = ly, rx = rx, holdMs = holdMs, phase = phase, fromMemory = fromMemory,
            detail = "fx=%.2f fy=%.2f hErr=%+.2f mem=%s".format(java.util.Locale.US, fx, fy, hErr, fromMemory)
        )
    }

    companion object {
        private const val MAX_LOCK_STEPS = 8
        private const val MEMORY_TTL_MS = 1800L

        private val WALL_MATERIALS = setOf("慕风蘑菇", "琉璃袋", "清心", "塞西莉亚花")
        private val TREE_MATERIALS = setOf("鸟蛋", "日落果", "苹果", "树莓")

        fun inferPriorAttachment(material: String): GatherAttachmentType = when {
            material in WALL_MATERIALS -> GatherAttachmentType.WALL
            material in TREE_MATERIALS -> GatherAttachmentType.UNKNOWN
            else -> GatherAttachmentType.UNKNOWN
        }

        fun isWallCapableMaterial(material: String): Boolean = material in WALL_MATERIALS

        // A pickup prompt proves reachability, not the attachment surface.
        // Keep in sync with GROUND_STAND_MATERIALS in the replay validator.
        private val groundStandMaterials = setOf("甜甜花", "风车菊", "薄荷", "小灯草", "金鱼草", "蘑菇")
        fun isGroundStandMaterial(material: String): Boolean = material in groundStandMaterials

        private fun computeUncertainty(distance: Float, visualConfidence: Float, promptVisible: Boolean): Float {
            if (promptVisible) return 0.05f
            val distFactor = (distance / 25f).coerceIn(0.15f, 1f)
            return (distFactor * (1f - visualConfidence * 0.65f)).coerceIn(0.10f, 1f)
        }
    }
}
