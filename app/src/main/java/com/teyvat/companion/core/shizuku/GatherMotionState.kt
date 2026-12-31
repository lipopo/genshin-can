package com.teyvat.companion.core.shizuku

import kotlin.math.PI

/**
 * Unified monotonic kinematic state for lightweight coordinate prediction and smooth trajectories.
 *
 * All timestamps (`*MonoMs`) MUST come from `System.nanoTime() / 1_000_000L` — never wall clock
 * and never assumed fixed frame-rate intervals.
 */
internal data class GatherMotionState(
    val positionX: Float,
    val positionY: Float,
    val velocityX: Float = 0f,
    val velocityY: Float = 0f,
    val headingRad: Double = 0.0,
    val cameraYawRad: Double = 0.0,
    val cameraPitchEst: Float = 0f,
    val joystickX: Float = 0f,
    val joystickY: Float = 0f,
    val actualSpeed: Float = 0f,
    val acceleration: Float = 0f,
    val angularVelocityRadPerSec: Float = 0f,
    val movementMode: GatherMovementMode = GatherMovementMode.IDLE,
    val predictedX: Float = positionX,
    val predictedY: Float = positionY,
    /** Horizontal position variance in map units² (never zero). */
    val positionVariance: Float = 2.25f,
    /** Heading/yaw variance in radians². */
    val headingVariance: Float = 0.04f,
    val lastReliableFixMonoMs: Long = 0L,
    val lastVisualObservationMonoMs: Long = 0L,
    val movementStartMonoMs: Long = 0L,
    val currentTrajectoryId: Long = 0L,
    val trajectoryProgress: Float = 0f,
    val remainingDistance: Float = 0f,
    val stoppingDistance: Float = 0f,
    val movementConfidence: Float = 0f,
    val updatedAtMonoMs: Long = 0L
) {
    fun predictedNavPoint(mapId: Int = 2, layerId: Int = 0): NavPoint =
        NavPoint(predictedX, predictedY, mapId = mapId, layer = layerId)

    companion object {
        /** Shortest signed angle `(targetRad - currentRad)` wrapped strictly into `[-PI, PI]`. */
        fun wrapAngleRad(angleRad: Double): Double {
            var a = angleRad % (2.0 * PI)
            if (a <= -PI) a += 2.0 * PI
            if (a > PI) a -= 2.0 * PI
            return a
        }

        fun shortestAngleDiffRad(fromRad: Double, toRad: Double): Double =
            wrapAngleRad(toRad - fromRad)
    }
}
