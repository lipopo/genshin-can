package com.teyvat.companion.core.shizuku

import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max

enum class GatherMovementMode {
    IDLE,
    WALK,
    RUN,
    SPRINT,
    BRAKING,
    TURNING
}

/**
 * Versioned kinematic calibration model (`motion_calibration_v1.json`) mapping stick magnitude
 * and direction to empirical world-unit speed, startup lag, stopping distance, and drift bound.
 */
internal data class GatherMotionCalibration(
    val version: String = DEFAULT_VERSION,
    val deviceProfile: String = "farmer-pad_TB320FC_16x10_xbox",
    val mapUnitsPerAtlasCell: Float = 4.0f,
    val playerCollisionRadiusUnits: Float = 0.65f,
    val stickDeadzone: Float = 0.16f,
    val stickQuantizationStep: Float = 0.035f,
    val keepAliveIntervalMs: Long = 120L,
    val inputResponseDelayMs: Long = 55L,
    val startupTauMs: Float = 115f,
    val releaseCoastTimeMs: Long = 140L,
    val releaseDecelUnitsPerSec2: Float = 28f,
    val turnDelayMs: Long = 65L,
    val cameraYawDegPerSecAtFullRx: Float = 145f,
    val driftRatePerUnit: Float = 0.085f,
    val driftRatePerRadTurn: Float = 0.32f,
    val minimapBaseError95Units: Float = 1.45f,
    val magnitudes: FloatArray = floatArrayOf(0f, 0.16f, 0.20f, 0.35f, 0.50f, 0.65f, 0.80f, 1.00f),
    val walkRunUnitsPerSec: FloatArray = floatArrayOf(0f, 0f, 1.35f, 3.30f, 5.45f, 7.60f, 9.55f, 11.20f),
    val sprintUnitsPerSec: FloatArray = floatArrayOf(0f, 0f, 1.80f, 4.20f, 7.10f, 9.80f, 12.10f, 14.10f),
    val forwardScale: Float = 1.00f,
    val strafeScale: Float = 0.94f,
    val backwardScale: Float = 0.88f,
    val diagonalScale: Float = 0.97f
) {
    init {
        require(magnitudes.size >= 3 && magnitudes.size == walkRunUnitsPerSec.size && magnitudes.size == sprintUnitsPerSec.size) {
            "Invalid speedTable dimensions in GatherMotionCalibration"
        }
    }

    val maxWalkRunSpeed: Float get() = walkRunUnitsPerSec.last()
    val maxSprintSpeed: Float get() = sprintUnitsPerSec.last()

    /** Directional speed multiplier based on relative stick angle (0 = straight forward, PI = backward). */
    fun directionalMultiplier(lx: Float, ly: Float): Float {
        val mag = hypot(lx, ly)
        if (mag <= stickDeadzone) return 1f
        val fwd = (-ly / mag).coerceIn(-1f, 1f)
        val side = abs(lx / mag).coerceIn(0f, 1f)
        return when {
            fwd >= 0.85f -> forwardScale
            fwd <= -0.75f -> backwardScale
            side >= 0.85f -> strafeScale
            else -> diagonalScale
        }
    }

    /** Piecewise-linear steady-state speed (map units / sec) for a given stick vector `(lx, ly)`. */
    fun steadySpeedUnitsPerSec(lx: Float, ly: Float, sprint: Boolean = false): Float {
        val mag = hypot(lx, ly).coerceIn(0f, 1f)
        if (mag <= stickDeadzone) return 0f
        val table = if (sprint) sprintUnitsPerSec else walkRunUnitsPerSec
        var base = table.last()
        for (i in 0 until magnitudes.lastIndex) {
            val m0 = magnitudes[i]
            val m1 = magnitudes[i + 1]
            if (mag in m0..m1) {
                val t = if (m1 > m0) (mag - m0) / (m1 - m0) else 0f
                base = table[i] + t * (table[i + 1] - table[i])
                break
            }
        }
        return base * directionalMultiplier(lx, ly)
    }

    /**
     * Inverse speed lookup with deadzone compensation: maps desired world-unit speed (u/s)
     * back to stick magnitude in `[0f, 1f]`. Speeds below minimum controllable threshold return `0f`.
     */
    fun speedToStickMagnitude(targetSpeedUnitsPerSec: Float, dirMultiplier: Float = 1f, sprint: Boolean = false): Float {
        if (!targetSpeedUnitsPerSec.isFinite() || targetSpeedUnitsPerSec <= 0.15f) return 0f
        val table = if (sprint) sprintUnitsPerSec else walkRunUnitsPerSec
        val effSpeed = (targetSpeedUnitsPerSec / dirMultiplier.coerceAtLeast(0.5f)).coerceIn(0f, table.last())
        // First non-zero knot above deadzone
        var firstActiveIdx = 1
        while (firstActiveIdx < table.lastIndex && table[firstActiveIdx] <= 0.01f) firstActiveIdx++
        if (effSpeed < table[firstActiveIdx] * 0.45f) return 0f
        if (effSpeed <= table[firstActiveIdx]) {
            val prevMag = magnitudes[(firstActiveIdx - 1).coerceAtLeast(0)].coerceAtLeast(stickDeadzone + 0.02f)
            val curMag = magnitudes[firstActiveIdx].coerceAtLeast(prevMag)
            val frac = (effSpeed / table[firstActiveIdx].coerceAtLeast(0.1f)).coerceIn(0f, 1f)
            return (prevMag + frac * (curMag - prevMag)).coerceIn(stickDeadzone + 0.02f, 1f)
        }
        for (i in firstActiveIdx until table.lastIndex) {
            val v0 = table[i]
            val v1 = table[i + 1]
            if (effSpeed <= v1 || i == table.lastIndex - 1) {
                val t = if (v1 > v0) ((effSpeed - v0) / (v1 - v0)).coerceIn(0f, 1f) else 0f
                return (magnitudes[i] + t * (magnitudes[i + 1] - magnitudes[i])).coerceIn(stickDeadzone + 0.02f, 1f)
            }
        }
        return 1f
    }

    /** Braking distance including input-release latency and post-release character coasting. */
    fun stoppingDistanceUnits(currentSpeedUnitsPerSec: Float): Float {
        val v = currentSpeedUnitsPerSec.coerceAtLeast(0f)
        if (v <= 0.05f) return 0f
        val delayDist = v * (inputResponseDelayMs / 1000f)
        val decel = releaseDecelUnitsPerSec2.coerceAtLeast(4f)
        val brakeDist = (v * v) / (2f * decel)
        return delayDist + brakeDist
    }

    /** Stopping settle time in milliseconds from current speed to rest. */
    fun stoppingDurationMs(currentSpeedUnitsPerSec: Float): Long {
        val v = currentSpeedUnitsPerSec.coerceAtLeast(0f)
        if (v <= 0.05f) return 0L
        val decelMs = ((v / releaseDecelUnitsPerSec2.coerceAtLeast(4f)) * 1000f).toLong()
        return inputResponseDelayMs + max(releaseCoastTimeMs, decelMs)
    }

    /** Upper bound on dead-reckoning drift over `[durationMs]` at `[meanSpeed]` and `[totalTurnRad]`. */
    fun driftBoundUnits(durationMs: Long, meanSpeedUnitsPerSec: Float, totalTurnRad: Float = 0f): Float {
        val dtSec = (durationMs.coerceAtLeast(0L)) / 1000f
        val dist = meanSpeedUnitsPerSec.coerceAtLeast(0f) * dtSec
        return dist * driftRatePerUnit + abs(totalTurnRad) * driftRatePerRadTurn + 0.12f * dtSec
    }

    companion object {
        const val DEFAULT_VERSION = "motion_calibration_v1"
        const val ASSET_PATH = "models/motion_calibration_v1.json"

        fun fromJson(jsonText: String): GatherMotionCalibration {
            val root = JSONObject(jsonText)
            val table = root.getJSONObject("speedTable")
            val dir = root.optJSONObject("directionScale")
            fun arr(obj: JSONObject, key: String): FloatArray {
                val a = obj.getJSONArray(key)
                return FloatArray(a.length()) { idx -> a.getDouble(idx).toFloat() }
            }
            return GatherMotionCalibration(
                version = root.optString("version", DEFAULT_VERSION),
                deviceProfile = root.optString("deviceProfile", "unknown"),
                mapUnitsPerAtlasCell = root.optDouble("mapUnitsPerAtlasCell", 4.0).toFloat(),
                playerCollisionRadiusUnits = root.optDouble("playerCollisionRadiusUnits", 0.65).toFloat(),
                stickDeadzone = root.optDouble("stickDeadzone", 0.16).toFloat(),
                stickQuantizationStep = root.optDouble("stickQuantizationStep", 0.035).toFloat(),
                keepAliveIntervalMs = root.optLong("keepAliveIntervalMs", 120L),
                inputResponseDelayMs = root.optLong("inputResponseDelayMs", 55L),
                startupTauMs = root.optDouble("startupTauMs", 115.0).toFloat(),
                releaseCoastTimeMs = root.optLong("releaseCoastTimeMs", 140L),
                releaseDecelUnitsPerSec2 = root.optDouble("releaseDecelUnitsPerSec2", 28.0).toFloat(),
                turnDelayMs = root.optLong("turnDelayMs", 65L),
                cameraYawDegPerSecAtFullRx = root.optDouble("cameraYawDegPerSecAtFullRx", 145.0).toFloat(),
                driftRatePerUnit = root.optDouble("driftRatePerUnit", 0.085).toFloat(),
                driftRatePerRadTurn = root.optDouble("driftRatePerRadTurn", 0.32).toFloat(),
                minimapBaseError95Units = root.optDouble("minimapBaseError95Units", 1.45).toFloat(),
                magnitudes = arr(table, "magnitudes"),
                walkRunUnitsPerSec = arr(table, "walkRunUnitsPerSec"),
                sprintUnitsPerSec = arr(table, "sprintUnitsPerSec"),
                forwardScale = dir?.optDouble("forward", 1.0)?.toFloat() ?: 1.0f,
                strafeScale = dir?.optDouble("strafe", 0.94)?.toFloat() ?: 0.94f,
                backwardScale = dir?.optDouble("backward", 0.88)?.toFloat() ?: 0.88f,
                diagonalScale = dir?.optDouble("diagonal", 0.97)?.toFloat() ?: 0.97f
            )
        }
    }
}
