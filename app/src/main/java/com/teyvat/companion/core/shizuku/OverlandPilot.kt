package com.teyvat.companion.core.shizuku

import com.teyvat.companion.core.agent.AgentActionProposal
import com.teyvat.companion.core.agent.NavigationCoreDecision
import org.json.JSONObject
import kotlin.math.*

/** Logistic calibration of the probability of persistent low progress, not a success score. */
class StallModel(private val bias: Double, private val slope: Double) {
    init { require(bias.isFinite() && slope.isFinite() && slope < 0) }

    fun risk(netProgress: Float): Double =
        1.0 / (1.0 + exp(-(bias + slope * min(1.0, abs(netProgress.toDouble()) * 4))))

    companion object {
        const val ASSET = "models/jev_stall.json"
        fun load(text: String): StallModel {
            val json = JSONObject(text)
            require(json.getInt("version") == 1)
            val w = json.getJSONArray("weights")
            require(w.length() == 2)
            return StallModel(w.getDouble(0), w.getDouble(1))
        }
    }
}

/** Only feed accepted fixes. Large optical flow and yaw changes do not count as travel. */
internal class ProgressWatch {
    private var anchor: NavPoint? = null
    private var bestDistance = Float.POSITIVE_INFINITY
    private var lastGain = 0
    var nearTicks = 0
        private set
    var attempts = 0
        private set
    private var ticks = 0

    fun reset() {
        anchor = null
        bestDistance = Float.POSITIVE_INFINITY
        lastGain = 0
        nearTicks = 0
        attempts = 0
        ticks = 0
    }

    enum class State { FOLLOW, ESCAPE, STOP }
    fun observe(pos: NavPoint, distance: Float, highRisk: Boolean, climbing: Boolean): State {
        ticks++
        if (distance < bestDistance - 12f) {
            bestDistance = distance
            lastGain = ticks
        }
        if (ticks - lastGain >= 160) return State.STOP
        if (anchor?.distanceTo(pos)?.let { it >= 15f } != false) {
            anchor = pos
            attempts = 0
            nearTicks = 0
        }
        nearTicks++
        // Climbing can make vertical progress for many observations at a single XY.
        val patience = if (climbing) 23 else if (highRisk) 7 else 10
        if (nearTicks < patience) return State.FOLLOW
        nearTicks = 0
        if (++attempts > 5) return State.STOP
        return State.ESCAPE
    }
}

/** Closed-loop overland controller. Every action ends at neutral before the next fix. */
internal class OverlandPilot(private val model: StallModel?) {
    private val watch = ProgressWatch()
    private var escapeSteps = 0
    private var escapeSide = 1f
    private var dryPos: NavPoint? = null
    private var swimGoal: Double? = null
    private var lastHeading: Double? = null
    private var lastTurn = 0f
    private var yawSpeed = 90.0
    private var previousOrigin: NavPoint? = null
    private var previousHeading = 0.0
    private var alignedSteps = 0
    private var lastJump = -10
    private var lastGliderDeploy = -10
    private var step = 0
    private var swapRequested = false
    private var cliffAnchor: NavPoint? = null
    private var lastCliffPosture = 0 // 0=other, 1=climb, 2=glide
    private var climbGlideFlickers = 0
    private var climbStagnantTicks = 0
    private var trackedWaypointSteps = 0
    private var rejectScanTicks = 0
    private var rejectScanEpisodes = 0
    private var rejectScanAnchor: NavPoint? = null
    private var rejectScanSide = -1f
    var climbStalled = false
        private set
    var stopReason = "自主徒步已停止"
        private set

    fun resetAfterTeleport() {
        climbStalled = false
        watch.reset()
        escapeSteps = 0
        dryPos = null
        swimGoal = null
        lastHeading = null
        lastTurn = 0f
        previousOrigin = null
        alignedSteps = 0
        cliffAnchor = null
        lastCliffPosture = 0
        climbGlideFlickers = 0
        climbStagnantTicks = 0
        rejectScanTicks = 0
        rejectScanEpisodes = 0
        rejectScanAnchor = null
    }

    private fun stop(reason: String): AgentActionProposal? {
        stopReason = reason
        return null
    }

    fun decide(core: NavigationCoreDecision, pos: NavPoint, target: NavPoint,
               grid: TeyvatTerrainCostGrid?, heading: Double, snap: ScreenStateSnapshot,
               waypoint: VisualWaypoint? = null): AgentActionProposal? {
        val f = core.policyInput
        val base = core.arbitratedProposal
        if (!snap.isGamepadReady || !f.isOpenWorld || base.holdMs <= 0 || !heading.isFinite() ||
            !f.toFloatArray().all { it.isFinite() }) return stop("观测无效，停止徒步")
        val risk = model?.risk(f.v8.netProgress10sNorm) ?: 0.0
        val state = watch.observe(pos, pos.distanceTo(target),
            f.v8.localRevisitDensity >= .8f && risk >= .65, f.isClimbing)
        if (state == ProgressWatch.State.STOP) return stop("定位未见有效进展，已停止重复脱困")
        step++
        fun delta(rad: Double) = Math.toDegrees(atan2(sin(rad), cos(rad)))
        val turned = lastHeading?.let { delta(heading - it) }
        if (lastTurn != 0f && turned != null) {
            val measured = turned / lastTurn
            if (measured in 45.0..145.0) yawSpeed = .75 * yawSpeed + .25 * measured
        }
        lastTurn = 0f
        lastHeading = heading
        fun move(label: String, ly: Float = -1f, lx: Float = 0f, rx: Float = 0f,
                 mask: Int = 0, ms: Long = 850): AgentActionProposal {
            if (mask == UhidVirtualGamepad.BTN_A) lastJump = step
            if (rx != 0f) lastTurn = sign(rx) * ms / 1000f
            return base.copy(source = "overland", modeLabel = label, reason = label,
                lx = lx, ly = ly, rx = rx, rt = 0f, buttonsMask = mask, holdMs = ms)
        }
        val allowedAirMask = UhidVirtualGamepad.BTN_A or UhidVirtualGamepad.BTN_RB
        if (f.isDiving) {
            lastCliffPosture = 0
            climbGlideFlickers = 0
            climbStagnantTicks = 0
            return base.copy(rt = 0f, dpad = 0, buttonsMask = base.buttonsMask and allowedAirMask, holdMs = 320)
        }
        if (f.isClimbing || f.isGliding) {
            val curPosture = if (f.isClimbing) 1 else 2
            val movedFromCliff = cliffAnchor?.distanceTo(pos)?.let { it >= 15f } ?: true
            if (movedFromCliff) {
                cliffAnchor = pos
                climbGlideFlickers = 0
                climbStagnantTicks = 0
            } else {
                if (lastCliffPosture != 0 && lastCliffPosture != curPosture) {
                    climbGlideFlickers++
                }
                if (f.isClimbing) climbStagnantTicks++
            }
            lastCliffPosture = curPosture
            if (climbGlideFlickers >= 4) {
                return stop("崖壁攀爬/滑翔姿态抖动且无进展，停止徒步")
            }
        } else {
            lastCliffPosture = 0
            climbGlideFlickers = 0
            climbStagnantTicks = 0
            cliffAnchor = null
        }
        if (f.isAirborne && !f.isGliding) {
            // Accidental fall / jump off ledge: send one crisp [A] tap with 3-tick cooldown to open glider
            // without ever double-tapping [A] and folding an already-open glider!
            val shouldDeploy = (step - lastGliderDeploy) >= 3
            if (shouldDeploy) lastGliderDeploy = step
            return move(
                label = if (shouldDeploy) "坠落自动开翼" else "空中调整姿态",
                ly = -0.80f,
                rx = (core.bearingDeg / 90f).coerceIn(-0.45f, 0.45f),
                mask = if (shouldDeploy) UhidVirtualGamepad.BTN_A else 0,
                ms = if (shouldDeploy) 150L else 260L
            )
        }
        if (f.isGliding) {
            // Emergency freefall recovery if glider folded unexpectedly while falling fast
            if (f.verticalFlow >= 0.26f && (step - lastGliderDeploy) >= 4) {
                lastGliderDeploy = step
                return move("高速坠落补开滑翔伞", ly = -0.80f, mask = UhidVirtualGamepad.BTN_A, ms = 150L)
            }
            return base.copy(rt = 0f, dpad = 0, buttonsMask = 0, holdMs = 320)
        }
        if (f.isClimbing) {
            escapeSteps = 0
            // Never order a blind drop from height.
            if (f.staminaRatio < .16f) return stop("攀爬体力过低，停止继续爬升")
            if (watch.attempts >= 2 || climbStagnantTicks >= 30) {
                climbStalled = true
                return stop("攀爬受阻无进展，停止继续消耗体力")
            }
            return if (state == ProgressWatch.State.ESCAPE)
                move("攀爬侧移", -.15f, if (watch.attempts % 2 == 1) 1f else -1f)
            else move("攀爬登顶", ms = 1150)
        }
        if (f.isSwimming) {
            escapeSteps = 0
            if (swimGoal == null || state == ProgressWatch.State.ESCAPE) {
                val dry = dryPos
                swimGoal = if (dry != null && pos.distanceTo(dry) >= 6f && watch.attempts == 0)
                    atan2((dry.y - pos.y).toDouble(), (dry.x - pos.x).toDouble())
                else grid?.bearingToNearestDryLand(pos.x, pos.y) ?: heading
            }
            val a = swimGoal!! - heading
            return move("低耗返岸", -cos(a).toFloat(), sin(a).toFloat(), ms = 1000)
        }
        swimGoal = null
        if (grid != null && grid.classAtWorld(pos.x, pos.y) < TeyvatTerrainCostGrid.CLASS_SHALLOW_WATER)
            dryPos = pos

        // A rejected visual target must never fall through to a blind escape or sprint.
        if (waypoint != null) {
            previousOrigin = null
            escapeSteps = 0
            if (rejectScanAnchor?.distanceTo(pos)?.let { it >= 15f } == true) {
                rejectScanAnchor = null
                rejectScanEpisodes = 0
            }
            if (waypoint.state == WaypointState.REJECT) {
                val recoverableHazard = waypoint.reason in setOf("water", "blocked", "no_point", "uncertain")
                if (recoverableHazard && trackedWaypointSteps >= 3 && state != ProgressWatch.State.ESCAPE) {
                    if (rejectScanTicks == 0) {
                        if (rejectScanEpisodes >= 2) {
                            return stop("无可靠视觉航点，停止徒步 (${waypoint.reason})")
                        }
                        rejectScanEpisodes++
                        rejectScanAnchor = pos
                        val routeErr = delta(waypoint.routeRad - heading)
                        rejectScanSide = when {
                            abs(routeErr) >= 5.0 -> sign(routeErr).toFloat()
                            else -> if (rejectScanEpisodes % 2 == 1) -1f else 1f
                        }
                    }
                    if (rejectScanTicks < 4) {
                        rejectScanTicks++
                        // Strictly in-place camera scan: zero forward/lateral motion into hazard.
                        return move("安全转向寻路(${waypoint.reason})", ly = 0f, lx = 0f, rx = .84f * rejectScanSide, ms = 340)
                    }
                }
                return stop("无可靠视觉航点，停止徒步 (${waypoint.reason})")
            }
            rejectScanTicks = 0
            if (waypoint.state == WaypointState.TRACK) trackedWaypointSteps++
            if (state == ProgressWatch.State.ESCAPE)
                return stop("视觉航点未产生足够位移，停止徒步")
            val error = core.bearingDeg.toDouble()
            if (!error.isFinite()) return stop("视觉航向无效")
            // Wide turns (>34 deg or offscreen) pivot in place; moderate obstacle-avoidance angles
            // (22..34 deg) advance with lateral stick + gentle camera follow to avoid stop-turn loops.
            if (waypoint.state == WaypointState.TURN || abs(error) > 34) {
                val duration = (1000 * abs(error) / yawSpeed).toLong().coerceIn(115, 440)
                return move("对准视觉通路", 0f, rx = .84f * sign(error).toFloat(), ms = duration)
            }
            if (abs(error) > 22) {
                val gentleRx = (.26f * sign(error)).toFloat()
                return move("绕障追踪航点", -.88f, sin(Math.toRadians(error)).toFloat(), rx = gentleRx, ms = 620)
            }
            return move("追踪视觉航点", -1f, sin(Math.toRadians(error)).toFloat(), ms = 620)
        }

        if (state == ProgressWatch.State.ESCAPE) {
            alignedSteps = 0
            previousOrigin = null
            val rightSafer = f.v7.gridRightSafe + f.clearRight >= f.v7.gridLeftSafe + f.clearLeft
            escapeSide = if (watch.attempts == 1) (if (rightSafer) 1f else -1f) else -escapeSide
            escapeSteps = if (watch.attempts <= 1) 4 else 6
        }
        if (escapeSteps > 0) {
            val n = escapeSteps--
            if (watch.attempts >= 2) {
                // A short sidestep followed immediately by the same route can wedge the
                // character under a bridge again. Commit to a different exit for several fixes.
                val safeDash = f.staminaRatio > .55f && f.v8.cnnDropoffRisk < .4f &&
                    f.lowerDropoffRisk < .15f && f.v7.cnnWaterAheadRisk < .48f
                if (n == 6 && watch.attempts >= 3 && !swapRequested && !snap.combatEngaged &&
                    snap.swapKey(2) != 0 && snap.partySlotHpRatios.getOrNull(2)?.let { it > .65f } == true) {
                    swapRequested = true
                    return move("尝试切换队员脱困", 0f, ms = 160).copy(dpad = snap.swapKey(2))
                }
                val reverse = watch.attempts == 2 || watch.attempts == 5
                if (n == 6 && !reverse) return move("换向脱困", 0f, rx = .84f * escapeSide, ms = 570)
                val x = if (reverse) escapeSide * .18f else escapeSide
                val y = if (reverse) 1f else .2f
                val key = when {
                    n == 4 && safeDash -> UhidVirtualGamepad.BTN_A
                    n == 5 && safeDash -> UhidVirtualGamepad.BTN_RB
                    else -> 0
                }
                return move("持续退出障碍", y, x, mask = key, ms = if (n == 4) 220 else 1080)
            }
            val jump = f.staminaRatio > .35f && f.lowerDropoffRisk < .15f && f.v8.cnnDropoffRisk < .5f
            return when {
                n == 4 && watch.attempts == 1 && jump -> move("越过低障碍", mask = UhidVirtualGamepad.BTN_A, ms = 230)
                n == 4 -> move("退离障碍", .85f, escapeSide * .4f, ms = 720)
                n == 3 -> move("横移寻出口", 0f, escapeSide, ms = 940)
                n == 2 && jump -> move("侧向越障", -.65f, escapeSide * .7f, mask = UhidVirtualGamepad.BTN_A, ms = 230)
                else -> move("确认出口", -.85f, escapeSide * .42f, ms = 800)
            }
        }
        // Verify forward travel against displacement. A moving camera alone cannot validate a heading.
        var error = core.bearingDeg.toDouble()
        val origin = previousOrigin
        if (origin != null && pos.distanceTo(origin) >= 11f) {
            val actual = atan2((pos.y - origin.y).toDouble(), (pos.x - origin.x).toDouble())
            if (abs(delta(heading - previousHeading)) < 18) {
                val correction = delta(heading - actual)
                if (abs(correction) > 22) error = delta(Math.toRadians(error + correction))
            }
            previousOrigin = null
        }
        // Only halt forward motion to pivot in place on sharp reversals (>42 deg); for moderate
        // route bends (10..42 deg), keep walking smoothly forward while turning the camera!
        if (abs(error) > 42 && watch.nearTicks <= 6) {
            previousOrigin = null
            alignedSteps = 0
            val duration = (1000 * abs(error) / yawSpeed).toLong().coerceIn(140, 580)
            return move("对准航点", 0f, rx = if (error > 0) .84f else -.84f, ms = duration)
        }
        if (previousOrigin == null) {
            previousOrigin = pos
            previousHeading = heading
        }
        val danger = f.v8.cnnDropoffRisk > .48f || f.lowerDropoffRisk >= .15f
        val wet = f.v7.gridAheadWater >= .45f || f.v7.cnnWaterAheadRisk >= .55f
        val onRoad = grid?.isRoadAt(pos.x, pos.y) == true
        if (wet && !onRoad && f.staminaRatio < .45f)
            return move("岸边恢复体力", 0f, ms = 600)
        if (!onRoad && (danger || (wet && f.v7.cnnWaterAheadRisk >= .6f))) {
            val side = if (f.v7.gridRightSafe > f.v7.gridLeftSafe) 1f else -1f
            return move("沿边寻找通路", 0f, side * .65f, ms = 410)
        }
        if (!danger && !wet && watch.nearTicks >= 4 && step - lastJump >= 4 &&
            f.staminaRatio > .42f && (f.v8.cnnDeadWallRisk > .55f || f.v8.flowBlockedWhileFwd > .55f))
            return move("跨越障碍", mask = UhidVirtualGamepad.BTN_A, ms = 240)
        alignedSteps++
        val sprint = !danger && !wet && f.staminaRatio > .64f && abs(error) < 12 &&
            alignedSteps % 4 in 1..2 && base.buttonsMask and UhidVirtualGamepad.BTN_RB != 0
        val smoothRx = if (abs(error) > 10.0) (error / 52.0).coerceIn(-0.65, 0.65).toFloat() else 0f
        val smoothLy = if (abs(error) <= 32.0) -1f else -0.84f
        val lateral = (sin(Math.toRadians(error.coerceIn(-40.0, 40.0))) * 0.55 +
            core.rawPolicyDecision.lx.coerceIn(-.18f, .18f) * .35f).toFloat()
        val label = if (abs(error) > 10.0) "行进转向" else "循路推进"
        val stepMs = when {
            abs(error) > 10.0 -> (1000 * abs(error) / yawSpeed).toLong().coerceIn(130, 480)
            danger || wet || pos.distanceTo(target) < 24f -> 560L
            else -> 1120L
        }
        return move(label, smoothLy, lateral, rx = smoothRx, mask = if (sprint) UhidVirtualGamepad.BTN_RB else 0, ms = stepMs)
    }
}
