package com.teyvat.companion.core.shizuku

import android.util.Base64
import android.util.Log
import kotlinx.coroutines.delay
import com.teyvat.companion.core.agent.AgentControlHub
import com.teyvat.companion.core.agent.ControlLeaseManager
import com.teyvat.companion.core.agent.MissionOutcome
import com.teyvat.companion.core.agent.NavigationCoreInput
import com.teyvat.companion.core.agent.NavigationPolicyVariant
import com.teyvat.companion.core.agent.UnifiedNavigationCore
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin

data class GuidedNavigationProgress(
    val phase: String, // "PLANNING", "PINNING", "TELEPORTING", "RUNNING", "GLIDING", "CLIMBING", "ARRIVED", "FAILED"
    val step: Int,
    val maxSteps: Int,
    val waypointIndex: Int,
    val totalWaypoints: Int,
    val estimatedPos: NavPoint,
    val remainingUnits: Float,
    val bearingDeg: Float,
    val decision: JevActionDecision?,
    val detail: String
)

data class GuidedNavigationResult(
    val arrived: Boolean,
    val teleported: Boolean,
    val pinPlaced: Boolean,
    val stepsExecuted: Int,
    val gliderDeploys: Int,
    val climbSteps: Int,
    val detourSteps: Int,
    val finalEstimatedPos: NavPoint,
    val finalRemainingUnits: Float,
    val detail: String,
    val outcome: MissionOutcome = if (arrived) MissionOutcome.SUCCESS else MissionOutcome.TIMEOUT
)

/**
 * End-to-end 2.5D Point-to-Point Teyvat Navigator combining:
 * 1. [TeyvatNavigationPlanner] (2.5D Grid A* with Wind Current / Phase Gate shortcuts, steep cliff penalties,
 *    Teleport-vs-Run decision, and locked-anchor automatic fallback)
 * 2. [ScriptedMapTeleporter] (Native Xbox Controller Map Teleport + optional Custom Map Pin placement)
 * 3. [GenshinFrameFeatureExtractor] (24D features: 60° camera cone heading, calibrated HUD Climbing/Gliding/Airborne
 *    posture detection, upper cliff wall height, lower drop-off lookahead, wind current updrafts)
 * 4. Colab-trained [JevTraversalPolicy] v2 (explicit Climb vs Detour vs Auto-Glider vs Wind-Current tactical modes
 *    + 9-bin Soft-Argmax quantitative steering + 6 concurrent Native Xbox buttons)
 */
class GuidedJevNavigator(
    private val executor: ShizukuExecutor,
    private val planner: TeyvatNavigationPlanner,
    private val policy: JevTraversalPolicy,
    private val minimapLocalizer: MinimapLocalizer? = null,
    private val leaseManager: ControlLeaseManager = AgentControlHub.leaseManager
) {
    private val unifiedNavCore = UnifiedNavigationCore(policy)
    suspend fun navigateToTarget(
        packageName: String,
        currentPos: NavPoint,
        targetPos: NavPoint,
        targetLabel: String,
        lockedAnchorIds: Set<Int> = emptySet(),
        placeMapPinFirst: Boolean = false,
        noTeleportOverland: Boolean = false,
        relocalizeIntervalSteps: Int = 0,
        maxRunSteps: Int = 55,
        stepHoldMs: Long = 380L,
        onProgress: (GuidedNavigationProgress) -> Unit = {}
    ): GuidedNavigationResult {
        val blockedCells = mutableSetOf<Pair<Int, Int>>()
        val steepCliffCells = mutableSetOf<Pair<Int, Int>>()
        val lease = leaseManager.acquire("GuidedJevNavigator", "nav:$targetLabel")
        unifiedNavCore.reset()
        var plan = planner.planRoute(
            currentPos = currentPos,
            targetPos = targetPos,
            targetLabel = targetLabel,
            lockedAnchorIds = lockedAnchorIds,
            blockedCells = blockedCells,
            steepCliffCells = steepCliffCells,
            pinTargetOnMap = placeMapPinFirst,
            teleportThresholdUnits = if (noTeleportOverland) 1_000_000f else TeyvatNavigationPlanner.DEFAULT_TELEPORT_THRESHOLD_UNITS,
            allowTeleport = !noTeleportOverland
        )
        if (!plan.isFeasible) {
            leaseManager.release(lease)
            val reason = plan.infeasibleReason ?: "路径不可行（跨子图且禁止传送）"
            return GuidedNavigationResult(
                arrived = false, teleported = false, pinPlaced = false,
                stepsExecuted = 0, gliderDeploys = 0, climbSteps = 0, detourSteps = 0,
                finalEstimatedPos = currentPos, finalRemainingUnits = plan.directDistanceUnits,
                detail = reason, outcome = MissionOutcome.BLOCKED
            )
        }

        val navLog: (String) -> Unit = { msg ->
            runCatching { Log.i("TeyvatNav", msg) }
        }
        navLog("PHASE=PLANNING target=$targetLabel start=(${currentPos.x.roundToInt()},${currentPos.y.roundToInt()}) goal=(${targetPos.x.roundToInt()},${targetPos.y.roundToInt()}) summary=${plan.summary()}")
        onProgress(
            GuidedNavigationProgress(
                phase = "PLANNING",
                step = 0,
                maxSteps = maxRunSteps,
                waypointIndex = 0,
                totalWaypoints = plan.waypoints.size,
                estimatedPos = currentPos,
                remainingUnits = plan.directDistanceUnits,
                bearingDeg = 0f,
                decision = null,
                detail = plan.summary()
            )
        )

        runCatching { executor.execShell("settings put system hid_events_mapping_enabled 0", 3_000L) }
        if (!executor.gamepadIsConnected()) {
            if (!executor.gamepadConnect()) {
                return GuidedNavigationResult(false, false, false, 0, 0, 0, 0, currentPos, plan.directDistanceUnits, "虚拟 Xbox 手柄连接失败")
            }
        }
        executor.execShell(
            "monkey -p ${com.teyvat.companion.data.repository.ShizukuAutomationRepository.shellQuote(packageName)} -c android.intent.category.LAUNCHER 1",
            6_000L
        )
        delay(2200)

        val extractor = GenshinFrameFeatureExtractor()
        val teleporter = ScriptedMapTeleporter(executor, extractor)
        var estPos = currentPos
        var teleported = false
        var pinPlaced = false

        // Stage 1: Scripted Map Teleport first if target is far and an unlocked anchor saves travel
        if (plan.shouldTeleport && plan.teleportAnchor != null) {
            val anchor = plan.teleportAnchor!!
            navLog("PHASE=TELEPORT_START anchor=${anchor.displayName}")
            val tpRes = teleporter.teleportToAnchor(estPos, anchor) { msg ->
                navLog("PHASE=TELEPORTING detail=$msg")
                onProgress(
                    GuidedNavigationProgress(
                        phase = "TELEPORTING",
                        step = 0,
                        maxSteps = maxRunSteps,
                        waypointIndex = 0,
                        totalWaypoints = plan.waypoints.size,
                        estimatedPos = estPos,
                        remainingUnits = plan.groundRunDistanceUnits,
                        bearingDeg = 0f,
                        decision = null,
                        detail = msg
                    )
                )
            }
            navLog("PHASE=TELEPORT_DONE success=${tpRes.success} detail=${tpRes.detail}")
            if (tpRes.success) {
                estPos = tpRes.landedPos
                teleported = true
                plan = planner.planRoute(
                    currentPos = estPos,
                    targetPos = targetPos,
                    targetLabel = targetLabel,
                    lockedAnchorIds = lockedAnchorIds,
                    blockedCells = blockedCells,
                    steepCliffCells = steepCliffCells,
                    pinTargetOnMap = placeMapPinFirst
                )
            } else {
                onProgress(
                    GuidedNavigationProgress(
                        phase = "RUNNING",
                        step = 0,
                        maxSteps = maxRunSteps,
                        waypointIndex = 0,
                        totalWaypoints = plan.waypoints.size,
                        estimatedPos = estPos,
                        remainingUnits = estPos.distanceTo(targetPos),
                        bearingDeg = 0f,
                        decision = null,
                        detail = "${tpRes.detail}，转为地面直跑"
                    )
                )
            }
        }

        // Optional Stage 1.5: Place a Custom Map Pin on the World Map at the target resource coordinate.
        // Executing after teleport ensures pinpoint local panning (~40-80px from landed anchor) and puts
        // the Pin icon directly on the player's Minimap during the Jev v2 resource run!
        if (placeMapPinFirst && estPos.distanceTo(targetPos) > ARRIVAL_RADIUS_UNITS) {
            navLog("PHASE=PINNING_START target=(${targetPos.x.roundToInt()},${targetPos.y.roundToInt()})")
            pinPlaced = teleporter.placeCustomMapPin(estPos, targetPos) { msg ->
                navLog("PHASE=PINNING detail=$msg")
                onProgress(
                    GuidedNavigationProgress(
                        phase = "PINNING",
                        step = 0,
                        maxSteps = maxRunSteps,
                        waypointIndex = 0,
                        totalWaypoints = plan.waypoints.size,
                        estimatedPos = estPos,
                        remainingUnits = estPos.distanceTo(targetPos),
                        bearingDeg = 0f,
                        decision = null,
                        detail = msg
                    )
                )
            }
            navLog("PHASE=PINNING_DONE placed=$pinPlaced")
            delay(400)
        }

        if (estPos.distanceTo(targetPos) <= ARRIVAL_RADIUS_UNITS) {
            executor.gamepadReset()
            val msg = "已抵达「$targetLabel」（剩余 ${estPos.distanceTo(targetPos).roundToInt()} 单位）"
            onProgress(
                GuidedNavigationProgress(
                    phase = "ARRIVED", step = 0, maxSteps = maxRunSteps,
                    waypointIndex = plan.waypoints.size, totalWaypoints = plan.waypoints.size,
                    estimatedPos = estPos, remainingUnits = estPos.distanceTo(targetPos),
                    bearingDeg = 0f, decision = null, detail = msg
                )
            )
            return GuidedNavigationResult(true, teleported, pinPlaced, 0, 0, 0, 0, estPos, estPos.distanceTo(targetPos), msg)
        }

        // Stage 2: 2.5D Guided Jev v2 Closed-Loop Traversal (Run / Glide / Climb / Detour / Wind Current)
        var waypoints = plan.waypoints
        var wpIdx = 0
        var prevLy = 0f
        var prevRx = 0f
        var consecutiveStuck = 0
        var consecutiveNonOpenWorld = 0
        var consecutiveClimbSteps = 0
        var stepsSinceMinimapFix = 0
        var needGlobalSnap = true
        var lastGpsProgressPos = estPos
        var lastGpsProgressStep = 0
        var gpsEscapeCount = 0
        var wallFollowStepsLeft = 0
        var wallFollowScanDir = 1f
        var executed = 0
        var gliderDeploys = 0
        var climbSteps = 0
        var detourSteps = 0
        var collectedCount = 0
        val replayLogger = JevRlReplayLogger().also { it.open() }
        var terminationReason = EpisodeTerminationReason.TIMEOUT_TRUNCATED
        var terminatedNaturally = false
        var lastGuidedFeat: GenshinFrameFeatures? = null
        var lastRawFeat: GenshinFrameFeatures? = null
        extractor.reset()

        try {
        for (step in 1..maxRunSteps) {
            if (!leaseManager.isValid(lease)) {
                terminationReason = EpisodeTerminationReason.USER_CANCELLED
                executor.gamepadReset()
                break
            }
            // World-Map Constellation GPS fallback ONLY if Minimap NCC hasn't locked recently (e.g. underground/fog)
            val needWorldMapGps = relocalizeIntervalSteps > 0 && step > 1 &&
                step % relocalizeIntervalSteps == 0 &&
                (minimapLocalizer == null || stepsSinceMinimapFix >= relocalizeIntervalSteps)
            if (needWorldMapGps) {
                executor.gamepadReset()
                delay(200)
                val gpsPos = teleporter.relocalizeViaWorldMap(estPos, planner.anchors) { msg ->
                    navLog("PHASE=GPS_FIX step=$step detail=$msg")
                }
                if (gpsPos != null) {
                    val drift = estPos.distanceTo(gpsPos)
                    estPos = gpsPos
                    stepsSinceMinimapFix = 0
                    waypoints = planner.runGridAStar(estPos, targetPos, blockedCells, steepCliffCells).first.ifEmpty { listOf(targetPos) }
                    wpIdx = 0
                    navLog("PHASE=GPS_LOCKED step=$step pos=(${estPos.x.roundToInt()},${estPos.y.roundToInt()}) drift=${drift.roundToInt()} rem=${estPos.distanceTo(targetPos).roundToInt()}")
                }
            }

            val activeWp = waypoints.getOrElse(wpIdx) { targetPos }
            val distToWp = estPos.distanceTo(activeWp)
            val distToGoal = estPos.distanceTo(targetPos)

            if (distToGoal <= ARRIVAL_RADIUS_UNITS) {
                // Close-range PICKUP_SWEEP for resource gathering targets (~6m spiral scan for [X] interact prompt)
                if (targetPos.hint == WaypointTraversalHint.PICKUP_RESOURCE && collectedCount == 0) {
                    collectedCount += runCloseRangePickupSweep(extractor, navLog, onProgress, estPos, distToGoal, executed, maxRunSteps, waypoints.size)
                }
                executor.gamepadReset()
                val msg = buildArrivalSummary(targetLabel, executed, distToGoal, gliderDeploys, climbSteps, detourSteps, pinPlaced, collectedCount)
                navLog("PHASE=ARRIVED steps=$executed rem=${distToGoal.roundToInt()} pickups=$collectedCount detail=$msg")
                terminationReason = EpisodeTerminationReason.NATURAL_TERMINATION
                terminatedNaturally = true
                onProgress(
                    GuidedNavigationProgress(
                        phase = "ARRIVED", step = executed, maxSteps = maxRunSteps,
                        waypointIndex = waypoints.size, totalWaypoints = waypoints.size,
                        estimatedPos = estPos, remainingUnits = distToGoal,
                        bearingDeg = 0f, decision = null, detail = msg
                    )
                )
                return GuidedNavigationResult(true, teleported, pinPlaced, executed, gliderDeploys, climbSteps, detourSteps, estPos, distToGoal, msg, MissionOutcome.SUCCESS)
            }

            if (distToWp <= WAYPOINT_REACH_UNITS && wpIdx < waypoints.lastIndex) {
                wpIdx++
            }
            val currentWp = waypoints.getOrElse(wpIdx) { targetPos }

            val b64 = executor.captureScreenBase64Jpeg(1280, 80)
            if (b64.isBlank()) {
                executor.gamepadReset()
                prevLy = 0f
                prevRx = 0f
                delay(180)
                continue
            }
            val jpegBytes = Base64.decode(b64, Base64.DEFAULT)
            val rawFeat = extractor.extractFromJpeg(jpegBytes, targetBearingNorm = 0f, prevLy = prevLy, prevRx = prevRx)
                ?: continue

            if (!rawFeat.isOpenWorld) {
                executor.gamepadReset()
                prevLy = 0f
                prevRx = 0f
                consecutiveNonOpenWorld++
                // Distinguish network reconnect dialog (wait calmly) vs accidental menu/Paimon/dialogue (tap A to exit!)
                val bmp = android.graphics.BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
                if (bmp != null) {
                    val (isReconnect, isDialogue) = try {
                        ScriptedMapTeleporter.isCenterReconnectDialogVisible(bmp) to extractor.isDialogueOrPopupVisible(bmp)
                    } finally {
                        bmp.recycle()
                    }
                    if (!isReconnect && isDialogue) {
                        // P0-7 Fix: Only advance explicit confirmed dialogue/popup; NEVER blindly press BTN_B on UNKNOWN UI!
                        navLog("PHASE=UI_RECOVER step=$step detail=检测到已知对话/菜单弹窗(连续${consecutiveNonOpenWorld}帧)，保守按 A 退出")
                        executor.gamepadSetState(buttonsMask = UhidVirtualGamepad.BTN_A)
                        delay(160)
                        executor.gamepadReset()
                        if (consecutiveNonOpenWorld >= 5) needGlobalSnap = true
                    } else if (!isReconnect && consecutiveNonOpenWorld >= 3) {
                        navLog("PHASE=UI_HOLD step=$step detail=非大世界未知界面(连续${consecutiveNonOpenWorld}帧)，保守停止输入等待恢复")
                        executor.gamepadReset()
                    }
                }
                delay(480)
                continue
            }
            consecutiveNonOpenWorld = 0

            val headingRad = atan2(rawFeat.headingSin.toDouble(), rawFeat.headingCos.toDouble())
            stepsSinceMinimapFix++
            // Real-time top-left Minimap NCC Template Matching (cold/revive lock + every 6 steps, < 6ms!)
            if (minimapLocalizer != null && (needGlobalSnap || step % 6 == 0) && estPos.mapId == 2 && estPos.layer == 0) {
                val frameBmp = android.graphics.BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
                if (frameBmp != null) {
                    val fix = try {
                        minimapLocalizer.localize(frameBmp, estPos, headingRad, forceGlobal = needGlobalSnap)
                    } finally {
                        frameBmp.recycle()
                    }
                    if (fix != null) {
                        val jump = estPos.distanceTo(fix.pos)
                        // Allow global cold-start/revive lock when NCC >= 0.70, otherwise guard against >115u outliers
                        val acceptFix = jump <= 115f || (fix.ncc >= 0.70f && (needGlobalSnap || stepsSinceMinimapFix >= 18))
                        if (acceptFix) {
                            val wasGlobalSnap = jump > 115f || needGlobalSnap
                            needGlobalSnap = false
                            estPos = fix.pos
                            stepsSinceMinimapFix = 0
                            if (wasGlobalSnap) {
                                lastGpsProgressPos = estPos
                                lastGpsProgressStep = step
                                waypoints = planner.runGridAStar(estPos, targetPos, blockedCells, steepCliffCells).first.ifEmpty { listOf(targetPos) }
                                wpIdx = 0
                                navLog("PHASE=MINIMAP_GPS step=$step pos=(${estPos.x.roundToInt()},${estPos.y.roundToInt()}) ncc=${"%.2f".format(fix.ncc)} dt=${fix.elapsedMs}ms rem=${estPos.distanceTo(targetPos).roundToInt()} wp=1/${waypoints.size} globalSnap=true")
                            }
                            // GPS-Displacement Progress Monitor: catches house eaves, wooden fences & trees where optical flow > 0!
                            // NEVER interrupt an active vertical cliff climb (2D x/y stays constant while climbing +Z!).
                            if (estPos.distanceTo(lastGpsProgressPos) >= 16f || (rawFeat.isClimbing && rawFeat.motionFlow >= 0.10f)) {
                                if (estPos.distanceTo(lastGpsProgressPos) >= 16f) {
                                    lastGpsProgressPos = estPos
                                    gpsEscapeCount = 0
                                }
                                lastGpsProgressStep = step
                            } else if (step - lastGpsProgressStep >= 18) {
                                gpsEscapeCount++
                                // Hold same bypass side for 2 consecutive escapes (prevents ±5m left/right ping-pong!)
                                val escSide = if (((gpsEscapeCount - 1) / 2) % 2 == 0) 1f else -1f
                                val lateralSprintMs = 1100L + ((gpsEscapeCount - 1).coerceIn(0, 2) * 700L)
                                navLog("PHASE=UNSTUCK_GPS step=$step pos=(${estPos.x.roundToInt()},${estPos.y.roundToInt()}) esc=#$gpsEscapeCount side=${if (escSide > 0) "R" else "L"} ms=$lateralSprintMs swim=${rawFeat.isSwimming} detail=小地图GPS位移停滞(>=18步<16单位)，执行安全绕行脱困")
                                if (rawFeat.isSwimming) {
                                    // Swimming-safe escape: NEVER spam RB/A in water! Gently turn & swim along open channel!
                                    executor.gamepadSetState(lx = 0f, ly = -0.85f, rx = escSide * 0.90f, buttonsMask = 0)
                                    delay(950)
                                    executor.gamepadSetState(lx = 0f, ly = -0.85f, rx = 0f, buttonsMask = 0)
                                    delay(1000)
                                    executor.gamepadReset()
                                } else {
                                    // Beat 0: Always tap B first in case clinging to house eaves/wall/tree trunk!
                                    executor.gamepadSetState(buttonsMask = UhidVirtualGamepad.BTN_B)
                                    delay(160)
                                    executor.gamepadReset()
                                    delay(240)
                                    // Beat 1: Walk firmly backward (~5m clear of wall/ruin) while turning ~110° away!
                                    executor.gamepadSetState(lx = 0f, ly = 1.0f, rx = escSide * 0.95f)
                                    delay(900)
                                    // Beat 2: Escalating lateral sprint (~10m -> 16m -> 22m!) along newly turned open heading!
                                    executor.gamepadSetState(lx = 0f, ly = -1.0f, rx = 0f, buttonsMask = UhidVirtualGamepad.BTN_RB or UhidVirtualGamepad.BTN_A)
                                    delay(200)
                                    executor.gamepadSetState(lx = 0f, ly = -1.0f, rx = 0f, buttonsMask = UhidVirtualGamepad.BTN_RB)
                                    delay(lateralSprintMs)
                                    executor.gamepadReset()
                                    // Hand off immediately into sticky Visual Ground-Trail Following (~16 steps around cliff!)
                                    wallFollowStepsLeft = 16
                                    wallFollowScanDir = escSide
                                }
                                // Mark obstacle cluster ahead as blocked & immediately replan Road-Aware A* around it!
                                markCliffAndReplan(estPos, headingRad, targetPos, blockedCells, steepCliffCells)?.let {
                                    waypoints = it
                                    wpIdx = 0
                                }
                                lastGpsProgressStep = step
                                lastGpsProgressPos = estPos
                                consecutiveClimbSteps = 0
                                consecutiveStuck = 0
                                continue
                            }
                            // Advance waypoint index if we already passed current waypoint, or re-route if far off corridor
                            while (wpIdx < waypoints.lastIndex && estPos.distanceTo(waypoints[wpIdx]) <= WAYPOINT_REACH_UNITS * 1.15f) {
                                wpIdx++
                            }
                            if (estPos.distanceTo(waypoints.getOrElse(wpIdx) { targetPos }) > 145f) {
                                waypoints = planner.runGridAStar(estPos, targetPos, blockedCells, steepCliffCells).first.ifEmpty { listOf(targetPos) }
                                wpIdx = 0
                            }
                            if (step % 18 == 0) {
                                navLog("PHASE=MINIMAP_GPS step=$step pos=(${estPos.x.roundToInt()},${estPos.y.roundToInt()}) ncc=${"%.2f".format(fix.ncc)} dt=${fix.elapsedMs}ms rem=${estPos.distanceTo(targetPos).roundToInt()} wp=${wpIdx + 1}/${waypoints.size}")
                            }
                        }
                    }
                }
            }
            val liveWp = waypoints.getOrElse(wpIdx) { targetPos }
            val desiredRad = atan2((liveWp.y - estPos.y).toDouble(), (liveWp.x - estPos.x).toDouble())
            val bearingRad = normalizeAnglePi(desiredRad - headingRad)
            val bearingDeg = Math.toDegrees(bearingRad).toFloat()
            val bearingNorm = (bearingRad / PI).toFloat().coerceIn(-1f, 1f)

            // If A* specifically routed through a Wind Current waypoint nearby, boost wind hint gently
            val windBoost = if (currentWp.hint == WaypointTraversalHint.WIND_CURRENT && distToWp < 70f) {
                maxOf(rawFeat.windCurrentScore, 0.70f)
            } else {
                rawFeat.windCurrentScore
            }

            val guidedFeat = rawFeat.copy(
                targetBearingNorm = bearingNorm,
                windCurrentScore = windBoost
            )
            // Delegate core navigation & tactical arbitration to UnifiedNavigationCore (P0-1 unification)
            val navCoreDecision = unifiedNavCore.decide(
                NavigationCoreInput(
                    features = guidedFeat,
                    pred3d = null,
                    pos = estPos,
                    targetPos = targetPos,
                    waypoints = waypoints,
                    waypointIndex = wpIdx,
                    terrainGrid = planner.terrainGrid,
                    headingRad = headingRad,
                    yawRateDeg = 0f,
                    consecutiveBlockedTicks = consecutiveStuck,
                    localRevisitDensity = 0f,
                    climbTicks = consecutiveClimbSteps,
                    swimTicks = if (rawFeat.isSwimming) 1 else 0,
                    wallFollowTicksLeft = wallFollowStepsLeft,
                    variant = NavigationPolicyVariant.JEV_V8_FULL
                )
            )
            val jevDec = navCoreDecision.rawPolicyDecision

            // Safety & 2.5D Tactical Arbitration anchored on UnifiedNavigationCore output
            val bearingSteer = (bearingDeg / 50f).coerceIn(-1f, 1f)
            var outLx = navCoreDecision.arbitratedProposal.lx
            var outLy = navCoreDecision.arbitratedProposal.ly
            var outRx = navCoreDecision.arbitratedProposal.rx
            var outMask = navCoreDecision.arbitratedProposal.buttonsMask
            var outRt = navCoreDecision.arbitratedProposal.rt
            var effectiveHoldMs = stepHoldMs
            var phaseTag = "RUNNING"

            when (jevDec.mode) {
                TacticalMode.DEPLOY_GLIDER -> {
                    // CRITICAL CLIFF ANTI-FALL REFLEX: suppress RB/RT immediately and pulse A to open Wind Glider!
                    phaseTag = "GLIDING"
                    gliderDeploys++
                    outRx = (0.45f * jevDec.rx + 0.55f * bearingSteer).coerceIn(-0.85f, 0.85f)
                    outLy = -0.85f
                    outLx = 0f
                    outRt = 0f
                    outMask = UhidVirtualGamepad.BTN_A
                    effectiveHoldMs = 170L // Crisp A tap to deploy glider cleanly without cancelling it!
                }
                TacticalMode.GLIDE_CRUISE -> {
                    // Already gliding: NEVER press A (which would cancel the Wind Glider and cause fall damage!)
                    phaseTag = "GLIDING"
                    outRx = (0.45f * jevDec.rx + 0.55f * bearingSteer).coerceIn(-0.85f, 0.85f)
                    outLy = -1.0f
                    outLx = 0f
                    outRt = 0f
                    outMask = 0 // Zero button presses while gliding safely!
                }
                TacticalMode.RIDE_WIND_CURRENT -> {
                    phaseTag = "GLIDING"
                    gliderDeploys++
                    outRx = (0.45f * jevDec.rx + 0.55f * bearingSteer).coerceIn(-0.75f, 0.75f)
                    outLy = -1.0f
                    outRt = 0f
                    outMask = UhidVirtualGamepad.BTN_A
                    effectiveHoldMs = 180L
                }
                TacticalMode.CLIMB_WALL -> {
                    if (abs(bearingDeg) > 45f) {
                        // Road/waypoint is off to the side or behind — NEVER walk into or climb a wall! Detach & turn!
                        phaseTag = "RUNNING"
                        detourSteps++
                        consecutiveClimbSteps = 0
                        outRx = bearingSteer.coerceIn(-0.95f, 0.95f)
                        outLy = if (abs(bearingDeg) > 95f) 0.55f else 0.15f
                        outLx = 0f
                        outRt = 0f
                        outMask = if (rawFeat.isClimbing) UhidVirtualGamepad.BTN_B else 0
                        effectiveHoldMs = if (rawFeat.isClimbing) 170L else stepHoldMs
                    } else {
                        phaseTag = "CLIMBING"
                        climbSteps++
                        consecutiveClimbSteps++
                        outRx = (0.50f * jevDec.rx + 0.30f * bearingSteer).coerceIn(-0.45f, 0.45f)
                        outLy = -1.0f
                        outLx = 0f
                        outRt = 0f
                        // Only climb-hop with A if stamina is healthy (>0.62)
                        outMask = if (jevDec.climbDashProb >= 0.5f && rawFeat.staminaRatio > 0.60f) UhidVirtualGamepad.BTN_A else 0
                    }
                }
                TacticalMode.CLIMB_ABORT_DROP -> {
                    // Stamina critical on tall cliff: drop safely with B -> next frame airborne reflex opens glider!
                    phaseTag = "CLIMBING"
                    detourSteps++
                    consecutiveClimbSteps = 0
                    outRx = 0f
                    outLy = 0.2f
                    outLx = 0f
                    outRt = 0f
                    outMask = UhidVirtualGamepad.BTN_B
                    effectiveHoldMs = 160L
                    // Mark cliff cell ahead as steep cliff and re-plan 2.5D A* detour!
                    markCliffAndReplan(estPos, headingRad, targetPos, blockedCells, steepCliffCells)?.let {
                        waypoints = it
                        wpIdx = 0
                    }
                }
                TacticalMode.DETOUR_LEFT, TacticalMode.DETOUR_RIGHT -> {
                    phaseTag = "RUNNING"
                    detourSteps++
                    consecutiveClimbSteps = 0
                    outRt = 0f // Never blind E-dash into a cliff/water detour
                    // Keep Jev's learned detour steering intact
                }
                TacticalMode.CRUISE_RUN -> {
                    phaseTag = "RUNNING"
                    consecutiveClimbSteps = 0
                    val roadCenterBias = if (liveWp.hint == WaypointTraversalHint.ROAD_FOLLOW) {
                        ((rawFeat.roadAheadRight - rawFeat.roadAheadLeft) * 0.30f).coerceIn(-0.28f, 0.28f)
                    } else 0f
                    outRx = when {
                        abs(bearingDeg) > 40f && rawFeat.clearCenter > 0.52f ->
                            (0.28f * jevDec.rx + 0.72f * bearingSteer).coerceIn(-1f, 1f)
                        else ->
                            (0.65f * jevDec.rx + 0.35f * bearingSteer + roadCenterBias).coerceIn(-1f, 1f)
                    }
                    outLy = when {
                        abs(bearingDeg) > 75f -> -0.18f
                        abs(bearingDeg) > 40f -> -0.55f
                        distToGoal < 55f -> -0.68f
                        else -> jevDec.ly
                    }
                    // Reserve >= 35% stamina for emergency Wind Glider deployment & suppress burst near cliff edges!
                    if (rawFeat.staminaRatio < 0.36f) {
                        outMask = outMask and UhidVirtualGamepad.BTN_RB.inv()
                    }
                    if (rawFeat.lowerDropoffRisk >= 0.13f) {
                        outRt = 0f
                        outMask = outMask and UhidVirtualGamepad.BTN_RB.inv()
                    }
                    // Auto-pickup when approaching target resource cluster and [X] interact prompt appears
                    if (rawFeat.interactScore >= 0.5f && distToGoal <= 52f) {
                        outMask = outMask or UhidVirtualGamepad.BTN_X
                        outLy = outLy.coerceAtLeast(-0.45f)
                        collectedCount++
                        navLog("PHASE=PICKUP step=$step dist=${distToGoal.roundToInt()} pickups=$collectedCount")
                    }
                }
                TacticalMode.SWIM_SAFE -> {
                    // ANTI-DROWNING SAFETY: Never spam RB fast-swim when stamina < 48%, steer steadily toward shore/target!
                    phaseTag = "SWIMMING"
                    outRx = (0.45f * jevDec.rx + 0.55f * bearingSteer).coerceIn(-0.80f, 0.80f)
                    outLy = -0.88f
                    outLx = 0f
                    outRt = 0f
                    outMask = if (rawFeat.staminaRatio > 0.52f) UhidVirtualGamepad.BTN_RB else 0
                }
                TacticalMode.EVADE_COMBAT -> {
                    // COMBAT AGGRO EVASION: Weave + sprint away from aggro zone without engaging!
                    phaseTag = "EVADING"
                    detourSteps++
                    outRx = (0.50f * jevDec.rx + 0.50f * bearingSteer).coerceIn(-0.90f, 0.90f)
                    outLy = -1.0f
                    outLx = if (rawFeat.clearRight >= rawFeat.clearLeft) 0.35f else -0.35f
                    outRt = 0f
                    outMask = if (rawFeat.staminaRatio > 0.35f) UhidVirtualGamepad.BTN_RB else 0
                }
                TacticalMode.DIVE_UNDERWATER -> {
                    // FONTAINE UNDERWATER DIVING: zero drowning risk, RB underwater dash + A ascend / B descend!
                    phaseTag = "DIVING"
                    outRx = (0.45f * jevDec.rx + 0.55f * bearingSteer).coerceIn(-0.85f, 0.85f)
                    outLy = -1.0f
                    outLx = 0f
                    outRt = 0f
                    outMask = when {
                        rawFeat.verticalFlow < -0.15f -> UhidVirtualGamepad.BTN_A // Ascend
                        rawFeat.verticalFlow > 0.15f -> UhidVirtualGamepad.BTN_B  // Descend
                        rawFeat.staminaRatio > 0.30f -> UhidVirtualGamepad.BTN_RB // Underwater dash
                        else -> 0
                    }
                }
            }

            // Hard safety overrides regardless of neural mode:
            // 1. Swimming posture anti-drowning override (+ grid-guided dry-shore escape below 45% stamina!)
            if (rawFeat.isSwimming) {
                phaseTag = "SWIMMING"
                if (rawFeat.staminaRatio < 0.55f) {
                    outMask = outMask and UhidVirtualGamepad.BTN_RB.inv()
                    outRt = 0f
                }
                if (rawFeat.staminaRatio < 0.45f) {
                    val landRad = planner.terrainGrid?.bearingToNearestDryLand(estPos.x, estPos.y)
                    val shoreSteer = if (landRad != null) {
                        val shoreErrDeg = Math.toDegrees(normalizeAnglePi(landRad - headingRad)).toFloat()
                        (shoreErrDeg / 45f).coerceIn(-0.90f, 0.90f)
                    } else {
                        if (rawFeat.clearRight >= rawFeat.clearLeft) 0.65f else -0.65f
                    }
                    outRx = shoreSteer
                    outLy = -0.95f
                    outMask = 0
                    navLog("PHASE=SWIM_SHORE_SAVE step=$step stam=${(rawFeat.staminaRatio * 100).roundToInt()}% steer=${"%.2f".format(shoreSteer)} grid=${landRad != null}")
                }
            }
            // 2. Active grapple prompt near Electrogranum/Sigil waypoint
            if (currentWp.hint == WaypointTraversalHint.ELECTROGRANUM && distToWp < 42f && rawFeat.staminaRatio > 0.35f) {
                outMask = outMask or UhidVirtualGamepad.BTN_LB or UhidVirtualGamepad.BTN_X
            }

            // 3. Tangent-Bug Visual Horizon Scan & Unmapped Ground-Trail Following (`WALL_FOLLOW`):
            //    When a sheer 3D cliff/wall blocks the 2D A* vector, actively pan to SEE open ground/trails
            //    not drawn on the 2D map and follow the visible ground path around the obstacle!
            val inCriticalAirOrWater = rawFeat.isAirborne || rawFeat.isGliding || rawFeat.isSwimming || rawFeat.isDiving ||
                jevDec.mode == TacticalMode.DEPLOY_GLIDER || jevDec.mode == TacticalMode.GLIDE_CRUISE ||
                jevDec.mode == TacticalMode.SWIM_SAFE || jevDec.mode == TacticalMode.DIVE_UNDERWATER ||
                jevDec.mode == TacticalMode.EVADE_COMBAT
            val sheerWallBlocking = !inCriticalAirOrWater && rawFeat.clearCenter < 0.42f && rawFeat.upperWallRatio > 0.36f
            if (sheerWallBlocking && wallFollowStepsLeft == 0) {
                val rightOpen = rawFeat.clearRight + rawFeat.clearFarRight + rawFeat.roadAheadRight * 0.6f
                val leftOpen = rawFeat.clearLeft + rawFeat.clearFarLeft + rawFeat.roadAheadLeft * 0.6f
                wallFollowScanDir = if (rightOpen >= leftOpen) 1f else -1f
                wallFollowStepsLeft = 14
                navLog("PHASE=WALL_FOLLOW_START step=$step dir=${if (wallFollowScanDir > 0) "R" else "L"} clrC=${"%.2f".format(rawFeat.clearCenter)} wallU=${"%.2f".format(rawFeat.upperWallRatio)} detail=前方3D岩壁遮挡，切换视觉寻路扫描地面通路")
            }
            if (!inCriticalAirOrWater && wallFollowStepsLeft > 0) {
                if (abs(bearingDeg) < 28f && rawFeat.clearCenter > 0.72f && rawFeat.upperWallRatio < 0.18f) {
                    wallFollowStepsLeft = 0
                } else {
                    wallFollowStepsLeft--
                    if (rawFeat.clearCenter < 0.56f || rawFeat.upperWallRatio > 0.34f) {
                        // Phase A: Active Visual Horizon Pan Scan — stop bumping wall, detach if climbing, pan to see open trail!
                        phaseTag = "WALL_SCAN"
                        outRx = wallFollowScanDir * 0.88f
                        outLy = if (rawFeat.isClimbing) 0.45f else 0.25f
                        outLx = 0f
                        outRt = 0f
                        outMask = if (rawFeat.isClimbing) UhidVirtualGamepad.BTN_B else 0
                        effectiveHoldMs = if (rawFeat.isClimbing) 170L else 320L
                    } else {
                        // Phase B: Follow the visible open ground / unmapped dirt trail around the cliff!
                        phaseTag = "WALL_FOLLOW"
                        val visualGapSteer = (
                            (rawFeat.clearRight - rawFeat.clearLeft) * 0.72f +
                                (rawFeat.clearFarRight - rawFeat.clearFarLeft) * 0.42f +
                                (rawFeat.roadAheadRight - rawFeat.roadAheadLeft) * 0.55f +
                                bearingSteer * 0.14f
                            ).coerceIn(-0.85f, 0.85f)
                        outRx = visualGapSteer
                        outLy = -1.0f
                        outLx = 0f
                        outRt = 0f
                        outMask = if (rawFeat.staminaRatio > 0.36f) UhidVirtualGamepad.BTN_RB else 0
                    }
                }
            }

            // Execute Native Xbox Controller state
            executor.gamepadSetState(
                lx = outLx,
                ly = outLy,
                rx = outRx,
                ry = 0f,
                lt = 0f,
                rt = outRt,
                dpad = UhidVirtualGamepad.DPAD_CENTER,
                buttonsMask = outMask
            )
            delay(effectiveHoldMs)

            // Immediately release transient tap buttons (A glider/jump, RT skill, B drop, X interact)
            // while keeping continuous forward glide/sprint fluid!
            val keepMask = if (jevDec.mode == TacticalMode.CRUISE_RUN && (outMask and UhidVirtualGamepad.BTN_RB) != 0) {
                UhidVirtualGamepad.BTN_RB
            } else {
                0
            }
            if (outMask != keepMask || outRt > 0f) {
                executor.gamepadSetState(
                    lx = outLx,
                    ly = outLy,
                    rx = outRx,
                    ry = 0f,
                    lt = 0f,
                    rt = 0f,
                    dpad = UhidVirtualGamepad.DPAD_CENTER,
                    buttonsMask = keepMask
                )
            }

            // Real-device calibrated Visual-Inertial Odometry (HA1XTDAB Genshin 7.3.0: ~1.1m / official map_unit)
            val dtSec = (effectiveHoldMs + 140L) / 1000f
            val baseSpeedUnitsPerSec = when {
                rawFeat.isSwimming || jevDec.mode == TacticalMode.SWIM_SAFE -> 2.8f
                rawFeat.isGliding || jevDec.mode == TacticalMode.GLIDE_CRUISE -> 6.8f
                rawFeat.isClimbing || jevDec.mode == TacticalMode.CLIMB_WALL -> 1.8f
                outRt > 0.5f -> 11.0f
                (outMask and UhidVirtualGamepad.BTN_RB) != 0 -> 8.2f
                else -> 5.2f
            }
            val forwardRatio = (-outLy).coerceIn(0f, 1f)
            val motionFactor = if (rawFeat.stuckScore > 0.55f && !rawFeat.isGliding) {
                0.10f
            } else {
                (0.45f + 0.55f * rawFeat.motionFlow.coerceIn(0f, 1f))
            }
            val movedUnits = baseSpeedUnitsPerSec * dtSec * forwardRatio * motionFactor

            // Preserve mapId, layer, z on odometry dead-reckoning (P0-6 Fix)
            estPos = estPos.copy(
                x = estPos.x + (cos(headingRad) * movedUnits).toFloat(),
                y = estPos.y + (sin(headingRad) * movedUnits).toFloat()
            )

            // Dynamic 3D A* re-planning + physical 2-beat UNSTUCK_MANEUVER (never interrupt real uphill climbs!)
            val climbStuckTrap = consecutiveClimbSteps >= 14 && rawFeat.motionFlow < 0.16f
            if (rawFeat.stuckScore > 0.55f || climbStuckTrap) {
                consecutiveStuck++
                if (consecutiveStuck >= 3 || climbStuckTrap) {
                    val sideSign = if (rawFeat.clearRight >= rawFeat.clearLeft) 1f else -1f
                    if (rawFeat.isClimbing || climbStuckTrap) {
                        // Tree-trunk / sheer-cliff climb-trap release: press B to detach FIRST, then sidestep clear!
                        navLog("PHASE=UNSTUCK step=$step detail=连续攀爬卡树干/峭壁，先按 B 松手脱离再侧绕重算")
                        executor.gamepadSetState(buttonsMask = UhidVirtualGamepad.BTN_B)
                        delay(150)
                        executor.gamepadSetState(lx = sideSign * 0.90f, ly = 0.50f, rx = sideSign * 0.55f)
                        delay(340)
                        executor.gamepadReset()
                    } else if (!rawFeat.isGliding && !rawFeat.isSwimming && !rawFeat.isDiving) {
                        navLog("PHASE=UNSTUCK step=$step detail=检测到地形卡死，执行后退侧移+跳跃脱困微动作")
                        // Beat 1: step back & sidestep out of root/fence pocket
                        executor.gamepadSetState(lx = sideSign * 0.85f, ly = 0.72f, rx = sideSign * 0.45f)
                        delay(300)
                        // Beat 2: jump forward-diagonal over low lip/stone
                        executor.gamepadSetState(lx = sideSign * 0.45f, ly = -0.95f, buttonsMask = UhidVirtualGamepad.BTN_A)
                        delay(180)
                        executor.gamepadSetState(lx = sideSign * 0.45f, ly = -0.95f)
                        delay(260)
                        executor.gamepadReset()
                    }
                    markCliffAndReplan(estPos, headingRad, targetPos, blockedCells, steepCliffCells)?.let {
                        waypoints = it
                        wpIdx = 0
                    }
                    consecutiveStuck = 0
                    consecutiveClimbSteps = 0
                }
            } else {
                consecutiveStuck = 0
            }

            prevLy = outLy
            prevRx = outRx
            executed = step

            val rem = estPos.distanceTo(targetPos)
            lastGuidedFeat = guidedFeat
            lastRawFeat = rawFeat
            replayLogger.recordStep(
                stateVec = guidedFeat.toFloatArray(),
                decision = jevDec,
                outRx = outRx,
                outLy = outLy,
                outMask = outMask,
                estPos = estPos,
                distToGoal = rem,
                features = rawFeat,
                terrainGrid = planner.terrainGrid,
                triggeredUnstuck = (consecutiveStuck == 0 && rawFeat.stuckScore > 0.55f),
                done = rem <= ARRIVAL_RADIUS_UNITS,
                outLx = outLx,
                actionDurationMs = effectiveHoldMs,
                sessionId = lease.leaseId,
                specialistId = "GuidedJevNavigator",
                overriddenByRules = navCoreDecision.overriddenByRules
            )
            if (step == 1 || step % 4 == 0 || phaseTag != "RUNNING") {
                navLog("PHASE=$phaseTag step=$step/$maxRunSteps wp=${wpIdx + 1}/${waypoints.size} rem=${rem.roundToInt()} bearing=${bearingDeg.roundToInt()} mode=${jevDec.mode.name} posture=${rawFeat.postureLabel} stam=${(rawFeat.staminaRatio * 100).roundToInt()}% V=${"%.2f".format(jevDec.stateValue)} R=${"%.1f".format(replayLogger.episodeReturn)}")
            }
            onProgress(
                GuidedNavigationProgress(
                    phase = phaseTag,
                    step = step,
                    maxSteps = maxRunSteps,
                    waypointIndex = wpIdx + 1,
                    totalWaypoints = waypoints.size,
                    estimatedPos = estPos,
                    remainingUnits = rem,
                    bearingDeg = bearingDeg,
                    decision = jevDec.copy(rx = outRx, ly = outLy),
                    detail = "航点 ${wpIdx + 1}/${waypoints.size} · 剩余 ${rem.roundToInt()} · 航向差 ${bearingDeg.roundToInt()}° · ${jevDec.summary()}"
                )
            )
        }
        } finally {
            val termFeat = lastRawFeat
            val termGuided = lastGuidedFeat
            if (termFeat != null && termGuided != null) {
                replayLogger.finishEpisode(
                    terminalStateVec = termGuided.toFloatArray(),
                    terminalPos = estPos,
                    terminalDistToGoal = estPos.distanceTo(targetPos),
                    terminalFeatures = termFeat,
                    terrainGrid = planner.terrainGrid,
                    terminated = terminatedNaturally,
                    truncated = !terminatedNaturally,
                    reason = terminationReason
                )
            }
            replayLogger.close()
            leaseManager.release(lease)
        }

        executor.gamepadReset()
        val finalRem = estPos.distanceTo(targetPos)
        val arrived = finalRem <= ARRIVAL_RADIUS_UNITS && terminationReason != EpisodeTerminationReason.USER_CANCELLED
        val finalOutcome = when {
            terminationReason == EpisodeTerminationReason.USER_CANCELLED -> MissionOutcome.CANCELLED
            arrived -> MissionOutcome.SUCCESS
            else -> MissionOutcome.TIMEOUT
        }
        if (arrived && targetPos.hint == WaypointTraversalHint.PICKUP_RESOURCE && collectedCount == 0) {
            collectedCount += runCloseRangePickupSweep(extractor, navLog, onProgress, estPos, finalRem, executed, maxRunSteps, waypoints.size)
            executor.gamepadReset()
        }
        val msg = if (arrived) {
            buildArrivalSummary(targetLabel, executed, finalRem, gliderDeploys, climbSteps, detourSteps, pinPlaced, collectedCount)
        } else {
            "已执行 $executed 步 2.5D Jev 导航（距目标 ${finalRem.roundToInt()} 单位 · 开翼 $gliderDeploys 次 / 攀爬 $climbSteps 步 / 绕行 $detourSteps 步，已安全回中）"
        }
        navLog("PHASE=${if (arrived) "ARRIVED" else "STOPPED"} steps=$executed rem=${finalRem.roundToInt()} pickups=$collectedCount detail=$msg")
        onProgress(
            GuidedNavigationProgress(
                phase = if (arrived) "ARRIVED" else "RUNNING",
                step = executed, maxSteps = maxRunSteps,
                waypointIndex = wpIdx + 1, totalWaypoints = waypoints.size,
                estimatedPos = estPos, remainingUnits = finalRem,
                bearingDeg = 0f, decision = null, detail = msg
            )
        )
        return GuidedNavigationResult(arrived, teleported, pinPlaced, executed, gliderDeploys, climbSteps, detourSteps, estPos, finalRem, msg, finalOutcome)
    }

    /**
     * Last-10m close-range spiral micro-search (`PICKUP_SWEEP`): slowly scans a compact 8-step
     * clover pattern around the resource arrival coordinate; the instant Genshin's `[X]` pickup
     * prompt appears (`interactScore >= 0.5`), stops and pulses `BTN_X` 3x to harvest the cluster.
     */
    private suspend fun runCloseRangePickupSweep(
        extractor: GenshinFrameFeatureExtractor,
        navLog: (String) -> Unit,
        onProgress: (GuidedNavigationProgress) -> Unit,
        estPos: NavPoint,
        rem: Float,
        executed: Int,
        maxRunSteps: Int,
        totalWaypoints: Int
    ): Int {
        navLog("PHASE=PICKUP_SWEEP rem=${rem.roundToInt()} detail=进入最后10m螺旋微搜，扫描 [X] 采集交互条...")
        onProgress(
            GuidedNavigationProgress(
                phase = "PICKUP_SWEEP",
                step = executed,
                maxSteps = maxRunSteps,
                waypointIndex = totalWaypoints,
                totalWaypoints = totalWaypoints,
                estimatedPos = estPos,
                remainingUnits = rem,
                bearingDeg = 0f,
                decision = null,
                detail = "抵达资源区，执行贴脸螺旋微搜并检测 [X] 拾取..."
            )
        )
        // Compact 8-beat expanding clover pattern (lx, ly, holdMs) covering ~6m radius gently
        val sweepPattern = arrayOf(
            Triple(0f, -0.58f, 260L),
            Triple(0.60f, -0.35f, 280L),
            Triple(0.65f, 0.35f, 280L),
            Triple(0f, 0.65f, 300L),
            Triple(-0.65f, 0.35f, 300L),
            Triple(-0.65f, -0.45f, 320L),
            Triple(0f, -0.72f, 340L),
            Triple(0.55f, -0.55f, 340L)
        )
        var picked = 0
        for ((idx, move) in sweepPattern.withIndex()) {
            val b64 = executor.captureScreenBase64Jpeg(1280, 78)
            if (b64.isNotBlank()) {
                val feat = extractor.extractFromJpeg(Base64.decode(b64, Base64.DEFAULT))
                if (feat != null && feat.isOpenWorld && feat.interactScore >= 0.5f) {
                    executor.gamepadReset()
                    delay(80)
                    repeat(3) {
                        executor.gamepadSetState(buttonsMask = UhidVirtualGamepad.BTN_X)
                        delay(110)
                        executor.gamepadReset()
                        delay(110)
                    }
                    picked++
                    navLog("PHASE=PICKUP sweepStep=${idx + 1} pickups=$picked detail=检测到 [X] 交互提示，已连点 X 完成贴脸采集")
                    break
                }
            }
            executor.gamepadSetState(lx = move.first, ly = move.second, rx = 0.25f)
            delay(move.third)
            executor.gamepadReset()
            delay(110)
        }
        return picked
    }

    private fun markCliffAndReplan(
        estPos: NavPoint,
        headingRad: Double,
        targetPos: NavPoint,
        blockedCells: MutableSet<Pair<Int, Int>>,
        steepCliffCells: MutableSet<Pair<Int, Int>>
    ): List<NavPoint>? {
        // Soft local-only nudge (never drop a 120u permanent wall across narrow mountain passes!)
        blockedCells.clear()
        if (steepCliffCells.size >= 4) {
            steepCliffCells.remove(steepCliffCells.first())
        }
        val aheadX = estPos.x + (cos(headingRad) * 20f).toFloat()
        val aheadY = estPos.y + (sin(headingRad) * 20f).toFloat()
        val cell = floor((aheadX / TeyvatNavigationPlanner.DEFAULT_GRID_CELL_UNITS).toDouble()).toInt() to
            floor((aheadY / TeyvatNavigationPlanner.DEFAULT_GRID_CELL_UNITS).toDouble()).toInt()
        steepCliffCells.add(cell)
        return planner.runGridAStar(estPos, targetPos, blockedCells, steepCliffCells).first.takeIf { it.isNotEmpty() }
    }

    private fun buildArrivalSummary(
        targetLabel: String,
        steps: Int,
        rem: Float,
        gliders: Int,
        climbs: Int,
        detours: Int,
        pinPlaced: Boolean,
        pickups: Int = 0
    ): String = buildString {
        append("2.5D Jev 循迹抵达「$targetLabel」（$steps 步 · 误差 ${rem.roundToInt()} 单位")
        if (pinPlaced) append(" · 已打地图标")
        if (pickups > 0) append(" · 交互采集 ${pickups} 次")
        append(" · 开翼防摔 $gliders 次 / 攀爬 $climbs 步 / 绕障 $detours 步）")
    }

    companion object {
        const val ARRIVAL_RADIUS_UNITS = 18f
        const val WAYPOINT_REACH_UNITS = 24f

        internal fun normalizeAnglePi(rad: Double): Double {
            var a = rad
            while (a > PI) a -= 2.0 * PI
            while (a < -PI) a += 2.0 * PI
            return a
        }
    }
}
