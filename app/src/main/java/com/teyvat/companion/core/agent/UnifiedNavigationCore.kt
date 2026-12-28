package com.teyvat.companion.core.agent

import com.teyvat.companion.core.shizuku.GenshinFrameFeatures
import com.teyvat.companion.core.shizuku.JevActionDecision
import com.teyvat.companion.core.shizuku.JevTraversalPolicy
import com.teyvat.companion.core.shizuku.NavPoint
import com.teyvat.companion.core.shizuku.TacticalMode
import com.teyvat.companion.core.shizuku.TeyvatTerrainCostGrid
import com.teyvat.companion.core.shizuku.UhidVirtualGamepad
import com.teyvat.companion.core.shizuku.VisualTraversabilityPrediction
import com.teyvat.companion.core.shizuku.WaypointTraversalHint
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Policy / ablation configuration for unified navigation & A/B benchmarking.
 */
enum class NavigationPolicyVariant(val labelZh: String) {
    JEV_V8_FULL("Jev V8.0-RL (完整融合+记忆)"),
    JEV_V8_RAW("原始 Jev V8.0-RL (无规则仲裁)"),
    JEV_V8_NO_VISION("Jev V8.0-RL (无视觉融合)"),
    JEV_V8_NO_MEMORY("Jev V8.0-RL (无空间记忆)"),
    LEGACY_RULE_ONLY("原始规则策略"),
    IMPROVED_RULE_ONLY("改进后规则策略 (体力/避墙闸门)")
}

data class NavigationCoreInput(
    val features: GenshinFrameFeatures,
    val pred3d: VisualTraversabilityPrediction?,
    val pos: NavPoint,
    val targetPos: NavPoint,
    val waypoints: List<NavPoint>,
    val waypointIndex: Int,
    val terrainGrid: TeyvatTerrainCostGrid?,
    val headingRad: Double,
    val yawRateDeg: Float,
    val consecutiveBlockedTicks: Int,
    val localRevisitDensity: Float,
    val climbTicks: Int,
    val swimTicks: Int,
    val wallFollowTargetRad: Double? = null,
    val wallFollowTicksLeft: Int = 0,
    val variant: NavigationPolicyVariant = NavigationPolicyVariant.JEV_V8_FULL,
    val desiredBearingRad: Double? = null,
    val canLock: Boolean = true
)

data class NavigationCoreDecision(
    val rawPolicyDecision: JevActionDecision,
    val rawProposal: AgentActionProposal,
    val arbitratedProposal: AgentActionProposal,
    val cruiseLocked: Boolean,
    val bearingDeg: Float,
    val lookaheadPoint: NavPoint,
    val modeNote: String,
    val overriddenByRules: Boolean,
    val policyInput: GenshinFrameFeatures
)

/**
 * Single Unified Navigation Decision Core (P0-1 & P2 Fix).
 *
 * Consolidates Corner-Safe Pure Pursuit, `ALIGN ↔ CRUISE_LOCK` hysteresis, PD yaw damping,
 * 3D-CNN depth-gated wall braking, stamina-gated water entry refusal, climb feasibility abort,
 * and A/B ablation variants into ONE pure-Kotlin testable module shared across live execution,
 * [SkillManager], and [EvaluationLab].
 */
class UnifiedNavigationCore(
    private val policy: JevTraversalPolicy
) {
    private var cruiseLocked: Boolean = false
    private var cruiseLockTicks: Int = 0
    private var detourHoldTicks: Int = 0
    private var detourSideDir: Float = 1f

    fun reset() {
        cruiseLocked = false
        cruiseLockTicks = 0
        detourHoldTicks = 0
        detourSideDir = 1f
    }

    fun decide(input: NavigationCoreInput): NavigationCoreDecision {
        val useVision = input.variant != NavigationPolicyVariant.JEV_V8_NO_VISION
        val useMemory = input.variant != NavigationPolicyVariant.JEV_V8_NO_MEMORY
        val effPred3d = if (useVision) input.pred3d else null

        val lookahead = computeCornerSafePurePursuit(
            liveX = input.pos.x,
            liveY = input.pos.y,
            waypoints = input.waypoints,
            wpIdx = input.waypointIndex,
            targetX = input.targetPos.x,
            targetY = input.targetPos.y,
            mapId = input.pos.mapId,
            layer = input.pos.layer,
            z = input.pos.z
        )

        val desiredRad = input.desiredBearingRad ?: when {
            input.wallFollowTicksLeft > 0 && input.wallFollowTargetRad != null -> input.wallFollowTargetRad
            input.features.isSwimming && (input.features.staminaRatio < 0.65f || input.swimTicks >= 6) ->
                input.terrainGrid?.bearingToNearestDryLand(input.pos.x, input.pos.y)
                    ?: atan2((lookahead.y - input.pos.y).toDouble(), (lookahead.x - input.pos.x).toDouble())
            else -> atan2((lookahead.y - input.pos.y).toDouble(), (lookahead.x - input.pos.x).toDouble())
        }

        val bearingDiffRad = normalizeAngle(desiredRad - input.headingRad)
        val bearingDeg = Math.toDegrees(bearingDiffRad).toFloat()
        val bearingNorm = (bearingDiffRad / Math.PI).toFloat().coerceIn(-1f, 1f)

        val gridLa = input.terrainGrid?.sampleDirectionalLookahead(input.pos.x, input.pos.y, input.headingRad)
            ?: TeyvatTerrainCostGrid.DirectionalTerrainLookahead(0f, 0.75f, 0.75f, 0.75f)

        // Prepare feature vector honoring ablation variant
        val base = if (useVision) input.features else input.features.copy(
            clearFarLeft = 0f, clearLeft = 0f, clearCenter = 0f, clearRight = 0f, clearFarRight = 0f,
            upperWallRatio = 0f, lowerDropoffRisk = 0f,
            v8 = input.features.v8.copy(
                cnnDeadWallRisk = 0f, cnnGroundWalkable = 0.7f, cnnCenterOpenness = 0.7f,
                cnnDropoffRisk = 0f, cnnLeftMinusRightOpen = 0f, closeWallLeft = 0f,
                closeWallCenter = 0f, closeWallRight = 0f, torsoObstacleScore = 0f, wallAheadImmediate = 0f
            )
        )
        val f = base.copy(
            targetBearingNorm = bearingNorm,
            v7 = input.features.v7.copy(
                cruiseLockRatio = if (useMemory) (cruiseLockTicks / 10f).coerceIn(0f, 1f) else 0f,
                gridAheadWater = gridLa.aheadWater,
                gridLeftSafe = gridLa.leftSafe,
                gridRightSafe = gridLa.rightSafe,
                cnnWaterAheadRisk = effPred3d?.waterAheadRisk ?: 0f,
                cnnClimbableLedgeScore = effPred3d?.climbableLedgeScore ?: 0f
            ),
            v8 = base.v8.copy(
                cnnDeadWallRisk = effPred3d?.deadWallRisk ?: base.v8.cnnDeadWallRisk,
                cnnGroundWalkable = effPred3d?.groundWalkable ?: base.v8.cnnGroundWalkable,
                cnnCenterOpenness = effPred3d?.centerOpenness ?: base.v8.cnnCenterOpenness,
                cnnDropoffRisk = effPred3d?.dropoffRisk ?: base.v8.cnnDropoffRisk,
                localRevisitDensity = if (useMemory) input.localRevisitDensity else 0f,
                consecutiveBlockedNorm = if (useMemory) (input.consecutiveBlockedTicks / 8f).coerceIn(0f, 1f) else 0f,
                gridForwardSafe = gridLa.forwardSafe
            )
        )

        val ruleOnly = input.variant == NavigationPolicyVariant.LEGACY_RULE_ONLY ||
            input.variant == NavigationPolicyVariant.IMPROVED_RULE_ONLY
        val valid = f.isOpenWorld && f.toFloatArray().all { it.isFinite() } && input.yawRateDeg.isFinite()
        val rawDec = if (!valid || ruleOnly) {
            JevActionDecision(TacticalMode.CRUISE_RUN, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)
        } else policy.decide(f)
        val rawProposal = AgentActionProposal(
            source = if (ruleOnly) "rules" else "jev_policy_${policy.version}",
            modeIndex = rawDec.mode.ordinal,
            modeLabel = rawDec.mode.zhLabel,
            lx = rawDec.lx,
            ly = rawDec.ly,
            rx = rawDec.rx,
            rt = rawDec.nativeRtTrigger,
            buttonsMask = rawDec.nativeButtonsMask,
            holdMs = 240L,
            confidence = rawDec.modeConfidence,
            reason = rawDec.summary()
        )

        if (!valid) {
            reset()
            val stop = AgentActionProposal.neutral(reason = "无效观测")
            return NavigationCoreDecision(rawDec, rawProposal, stop, false, 0f, input.pos, stop.reason, true, f)
        }

        // Variant: Raw Jev V8 without rule arbitration
        if (input.variant == NavigationPolicyVariant.JEV_V8_RAW) {
            return NavigationCoreDecision(
                rawPolicyDecision = rawDec,
                rawProposal = rawProposal,
                arbitratedProposal = rawProposal,
                cruiseLocked = false,
                bearingDeg = bearingDeg,
                lookaheadPoint = lookahead,
                modeNote = "原始Jev输出(${rawDec.mode.zhLabel})",
                overriddenByRules = false, policyInput = f
            )
        }

        // PD-damped bearing steering
        val bearingSteer = if (abs(bearingDeg) <= 7f) 0f else ((bearingDeg / 56f) - (input.yawRateDeg / 95f)).coerceIn(-0.90f, 0.90f)

        // Variant: Legacy rule-only baseline (pre-v8 behavior: naive bearing + no stamina/wall brake)
        if (input.variant == NavigationPolicyVariant.LEGACY_RULE_ONLY) {
            val legacyRx = (bearingDeg / 45f).coerceIn(-0.95f, 0.95f)
            val legacyLy = if (abs(bearingDeg) > 75f) 0f else -1f
            val legacyMask = if (abs(bearingDeg) < 25f) UhidVirtualGamepad.BTN_RB else 0
            val arb = rawProposal.copy(
                source = "legacy_rule",
                lx = 0f, ly = legacyLy, rx = legacyRx, rt = 0f, buttonsMask = legacyMask,
                modeLabel = "旧版规则直行", reason = "legacy_bearing_only"
            )
            return NavigationCoreDecision(rawDec, rawProposal, arb, false, bearingDeg, lookahead, "旧版规则直行", true, f)
        }

        // Unified ActionArbiter (shared by JEV_V8_FULL, JEV_V8_NO_VISION, JEV_V8_NO_MEMORY, IMPROVED_RULE_ONLY)
        val onRoad = !f.isSwimming && (
            input.terrainGrid?.isRoadAt(input.pos.x, input.pos.y) == true ||
                input.waypoints.getOrNull(input.waypointIndex)?.hint == WaypointTraversalHint.ROAD_FOLLOW
            )
        val cnnWall = effPred3d?.deadWallRisk ?: 0f
        val cnnWalk = effPred3d?.groundWalkable ?: 0.75f
        val depthWall = if (useVision) {
            maxOf(
                cnnWall,
                if (effPred3d == null || cnnWall >= 0.32f || cnnWalk < 0.45f || f.v8.flowBlockedWhileFwd >= 0.50f) {
                    f.v8.wallAheadImmediate
                } else 0f
            )
        } else {
            // Without vision fusion, obstacle is only noticed when optical flow physically blocks!
            if (f.v8.flowBlockedWhileFwd >= 0.50f) 0.85f else 0f
        }
        val hardWallAhead = depthWall >= 0.62f || (useMemory && input.consecutiveBlockedTicks >= 3)
        val grounded = !f.isSwimming && !f.isClimbing && !f.isDiving && !f.isGliding && !f.isAirborne
        val lowStamWaterBlock = grounded && maxOf(f.v8.waterEntryRisk, gridLa.aheadWater,
            effPred3d?.waterAheadRisk ?: 0f) >= 0.45f && f.staminaRatio < 0.58f
        val prefAz = (bearingDeg / 55f).coerceIn(-1f, 1f)
        val flankPol = f.v8.cnnLeftMinusRightOpen * 0.50f +
            (f.v8.closeWallLeft - f.v8.closeWallRight) * 0.35f +
            (gridLa.rightSafe - gridLa.leftSafe) * 0.45f
        val openSideDir = if (abs(flankPol) >= 0.08f) (if (flankPol >= 0f) 0.85f else -0.85f) else (if (bearingSteer >= 0f) 0.80f else -0.80f)

        val canCruiseLock = input.canLock && grounded && input.wallFollowTicksLeft == 0 &&
            !f.isAirborne && !f.isGliding && !hardWallAhead && !lowStamWaterBlock &&
            (onRoad || gridLa.aheadWater < 0.45f) && abs(f.v7.nextTurnAngleNorm) < 0.45f
        cruiseLocked = when {
            !canCruiseLock -> false
            cruiseLocked -> abs(bearingDeg) <= 22f
            else -> abs(bearingDeg) <= 12f
        }
        if (cruiseLocked) cruiseLockTicks++ else cruiseLockTicks = 0

        var outLx = rawDec.lx
        var outLy = rawDec.ly
        var outRx = rawDec.rx
        var outMask = rawDec.nativeButtonsMask
        var outRt = rawDec.nativeRtTrigger
        var note = rawDec.mode.zhLabel

        when {
            f.isSwimming && !f.isDiving -> {
                outLx = 0f
                outLy = if (abs(bearingDeg) > 70f) 0.10f else -1f
                outRx = if (depthWall >= 0.50f) (0.40f * bearingSteer + 0.60f * openSideDir).coerceIn(-0.95f, 0.95f) else bearingSteer
                outMask = 0; outRt = 0f
                note = "安全游泳寻岸(体${(f.staminaRatio * 100).toInt()}%)"
            }
            lowStamWaterBlock -> {
                outLx = 0f
                outLy = 0f // pivot in place to dry shore; never step into water with low stamina!
                outRx = openSideDir
                outMask = 0; outRt = 0f
                note = "低体禁水(${(f.staminaRatio * 100).toInt()}%):原地转向干岸"
            }
            f.isClimbing -> {
                val abort = f.staminaRatio < 0.32f || f.v8.staminaClimbFeasible < 0.25f || input.climbTicks >= 12
                if (abort) {
                    outLx = openSideDir * 0.6f; outLy = 0.85f; outRx = openSideDir
                    outMask = UhidVirtualGamepad.BTN_B; outRt = 0f
                    note = "攀爬体力不足/高崖主动松手撤离"
                } else {
                    outLx = 0f; outLy = -1f; outRx = (bearingSteer * 0.45f).coerceIn(-0.55f, 0.55f)
                    outMask = 0; outRt = 0f
                    note = "矮崖攀爬登顶"
                }
            }
            f.isAirborne && !f.isGliding -> {
                outLx = 0f; outLy = -0.8f; outRx = bearingSteer * 0.4f
                outMask = UhidVirtualGamepad.BTN_A; outRt = 0f
                note = "腾空自动开翼"
            }
            f.isGliding -> {
                outLx = 0f; outLy = -1f
                outRx = if (abs(bearingDeg) <= 10f) 0f else (0.70f * bearingSteer + 0.30f * rawDec.rx).coerceIn(-0.75f, 0.75f)
                outMask = 0; outRt = 0f
                note = "滑翔巡航"
            }
            f.isDiving -> {
                outLx = 0f; outLy = -1f; outRx = bearingSteer; outRt = 0f
                outMask = when {
                    f.verticalFlow < -0.15f -> UhidVirtualGamepad.BTN_A
                    f.verticalFlow > 0.15f -> UhidVirtualGamepad.BTN_B
                    else -> 0
                }
                note = "潜水调整"
            }
            hardWallAhead -> {
                if (useMemory && detourHoldTicks == 0) {
                    detourSideDir = if (openSideDir >= 0f) 1f else -1f
                    detourHoldTicks = 5
                }
                val activeDir = if (useMemory) detourSideDir * 0.88f else openSideDir
                outLx = (activeDir * 0.45f).coerceIn(-0.55f, 0.55f)
                outLy = if (f.minimapWater > 0.35f) 0f else 0.15f
                outRx = activeDir
                outMask = 0; outRt = 0f
                note = "近墙/门窗急停转向"
            }
            useMemory && detourHoldTicks > 0 && gridLa.aheadWater < 0.5f && (effPred3d?.waterAheadRisk ?: 0f) < 0.52f -> {
                detourHoldTicks--
                outLx = 0f
                outLy = -0.95f
                outRx = if (depthWall >= 0.32f) detourSideDir * 0.42f else (bearingSteer * 0.25f)
                outMask = if (f.staminaRatio > 0.45f) UhidVirtualGamepad.BTN_RB else 0
                outRt = 0f
                note = "记忆侧绕推进(剩余${detourHoldTicks}步)"
            }
            !onRoad && ((effPred3d != null && effPred3d.waterAheadRisk >= 0.52f) || gridLa.aheadWater >= 0.50f) -> {
                val avoidDir = effPred3d?.bestCorridorSteerNorm(prefAz)?.takeIf { abs(it) >= 0.25f } ?: openSideDir
                outLx = 0f; outLy = 0.05f; outRx = (avoidDir * 0.88f).coerceIn(-0.92f, 0.92f)
                outMask = 0; outRt = 0f
                note = "前瞻避水转向"
            }
            cruiseLocked -> {
                outLx = 0f; outLy = -1f; outRx = 0f
                outMask = if (f.staminaRatio > 0.35f) UhidVirtualGamepad.BTN_RB else 0
                outRt = 0f
                note = "锁航直冲(${cruiseLockTicks}步)"
            }
            input.variant == NavigationPolicyVariant.IMPROVED_RULE_ONLY -> {
                outLx = 0f
                outLy = if (abs(bearingDeg) > 60f) -0.15f else -1f
                outRx = bearingSteer
                outMask = if (f.staminaRatio > 0.35f && abs(bearingDeg) < 24f) UhidVirtualGamepad.BTN_RB else 0
                outRt = 0f
                note = "改进规则巡航"
            }
            else -> {
                if (abs(bearingDeg) > 62f) {
                    // Only pause forward motion on sharp reversals (>62 deg)
                    outLy = 0f
                    outRx = (0.80f * bearingSteer + 0.20f * rawDec.rx).coerceIn(-0.88f, 0.88f)
                    note = "大幅转向对准"
                } else {
                    // Keep walking smoothly while continuously adjusting direction on open terrain
                    if (grounded && outLy > -0.78f) outLy = if (abs(bearingDeg) <= 34f) -0.96f else -0.82f
                    if (abs(bearingDeg) > 10f) {
                        outRx = (0.65f * bearingSteer + 0.35f * rawDec.rx).coerceIn(-0.72f, 0.72f)
                    } else if (abs(rawDec.rx) < 0.28f) {
                        outRx = 0f
                    }
                }
                if (f.staminaRatio < 0.35f) outMask = outMask and UhidVirtualGamepad.BTN_RB.inv()
                outMask = outMask and UhidVirtualGamepad.BTN_B.inv()
            }
        }

        if (grounded && (f.lowerDropoffRisk >= 0.13f || f.v8.cnnDropoffRisk >= 0.5f)) {
            outMask = outMask and UhidVirtualGamepad.BTN_RB.inv()
            outRt = 0f
        }
        val arbitrated = AgentActionProposal(
            source = "unified_nav_arbiter_${input.variant.name}",
            modeIndex = rawDec.mode.ordinal,
            modeLabel = note,
            lx = outLx,
            ly = outLy,
            rx = outRx,
            rt = outRt,
            buttonsMask = outMask,
            holdMs = 240L,
            confidence = rawDec.modeConfidence,
            reason = note
        )
        val overridden = !arbitrated.sameCommand(rawProposal)
        return NavigationCoreDecision(
            rawPolicyDecision = rawDec,
            rawProposal = rawProposal,
            arbitratedProposal = arbitrated,
            cruiseLocked = cruiseLocked,
            bearingDeg = bearingDeg,
            lookaheadPoint = lookahead,
            modeNote = note,
            overriddenByRules = overridden, policyInput = f
        )
    }

    companion object {
        fun normalizeAngle(rad: Double): Double {
            if (!rad.isFinite()) return Double.NaN
            var d = rad % (2.0 * Math.PI)
            while (d > Math.PI) d -= 2.0 * Math.PI
            while (d < -Math.PI) d += 2.0 * Math.PI
            return d
        }

        fun computeCornerSafePurePursuit(
            liveX: Float,
            liveY: Float,
            waypoints: List<NavPoint>,
            wpIdx: Int,
            targetX: Float,
            targetY: Float,
            mapId: Int = 2,
            layer: Int = 0,
            z: Int = 0,
            baseLookaheadUnits: Float = 50f
        ): NavPoint {
            if (waypoints.isEmpty() || wpIdx >= waypoints.size) {
                return NavPoint(targetX, targetY, mapId = mapId, layer = layer, z = z)
            }
            var prevX = liveX
            var prevY = liveY
            var prevAng: Double? = null
            var acc = 0f
            var lx = waypoints.last().x
            var ly = waypoints.last().y
            for (i in wpIdx until waypoints.size) {
                val wp = waypoints[i]
                val segLen = hypot((wp.x - prevX).toDouble(), (wp.y - prevY).toDouble()).toFloat()
                val ang = if (segLen > 1e-3f) atan2((wp.y - prevY).toDouble(), (wp.x - prevX).toDouble()) else prevAng
                if (prevAng != null && ang != null && abs(Math.toDegrees(normalizeAngle(ang - prevAng))) >= 28.0 && acc >= 10f) {
                    lx = prevX; ly = prevY; break
                }
                if (acc + segLen >= baseLookaheadUnits && segLen > 1e-3f) {
                    val t = ((baseLookaheadUnits - acc) / segLen).coerceIn(0f, 1f)
                    lx = prevX + (wp.x - prevX) * t
                    ly = prevY + (wp.y - prevY) * t
                    break
                }
                acc += segLen
                lx = wp.x; ly = wp.y; prevX = wp.x; prevY = wp.y; prevAng = ang
            }
            return NavPoint(lx, ly, mapId = mapId, layer = layer, z = z)
        }
    }
}
