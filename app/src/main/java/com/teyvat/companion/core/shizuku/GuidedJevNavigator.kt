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
    executor: ShizukuExecutor,
    private val planner: TeyvatNavigationPlanner,
    private val policy: JevTraversalPolicy,
    private val minimapLocalizer: MinimapLocalizer? = null,
    private val leaseManager: ControlLeaseManager = AgentControlHub.leaseManager
) {
    private val executor = SessionGamepad(executor, leaseManager)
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
        val lease = leaseManager.acquire("GuidedJevNavigator", "nav:$targetLabel")
        val session = InputSession(lease, packageName)
        return try {
            kotlinx.coroutines.withContext(session) {
                navigateSession(session, currentPos, targetPos, targetLabel, lockedAnchorIds, placeMapPinFirst,
                    noTeleportOverland, relocalizeIntervalSteps, maxRunSteps, stepHoldMs, onProgress)
            }
        } finally {
            executor.finish(lease)
        }
    }

    private suspend fun navigateSession(
        session: InputSession, currentPos: NavPoint, targetPos: NavPoint, targetLabel: String,
        lockedAnchorIds: Set<Int>, placeMapPinFirst: Boolean, noTeleportOverland: Boolean,
        relocalizeIntervalSteps: Int, maxRunSteps: Int, stepHoldMs: Long,
        onProgress: (GuidedNavigationProgress) -> Unit
    ): GuidedNavigationResult {
        val lease = session.lease
        val packageName = session.pkg
        val unifiedNavCore = UnifiedNavigationCore(policy)
        val blockedCells = mutableSetOf<Pair<Int, Int>>()
        val steepCliffCells = mutableSetOf<Pair<Int, Int>>()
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
        val teleporter = ScriptedMapTeleporter(executor, extractor, minimapLocalizer)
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
        var consecutiveClimbSteps = 0
        var stepsSinceMinimapFix = 0
        var needGlobalSnap = true
        var lastGpsProgressPos = estPos
        var lastGpsProgressStep = 0
        var gpsEscapeCount = 0
        var swimSteps = 0
        var executed = 0
        var gliderDeploys = 0
        var climbSteps = 0
        var detourSteps = 0
        var collectedCount = 0
        val replayLogger = JevRlReplayLogger().also { it.open() }
        var terminationReason = EpisodeTerminationReason.TIMEOUT_TRUNCATED
        suspend fun observeEnd(arrived: Boolean) {
            if (!leaseManager.isValid(lease)) return
            executor.gamepadReset()
            session.beginFrame()
            val time = System.currentTimeMillis()
            val b64 = executor.captureScreenBase64Jpeg(1280, 80)
            if (b64.isBlank()) return
            val last = session.classifyFrame(Base64.decode(b64, Base64.DEFAULT), extractor, prevLy, prevRx) ?: return
            if (!last.isOpenWorld || !leaseManager.isValid(lease)) return
            replayLogger.finishEpisode(
                last.toFloatArray(), estPos, estPos.distanceTo(targetPos), last, planner.terrainGrid, arrived, !arrived,
                if (arrived) EpisodeTerminationReason.NATURAL_TERMINATION else EpisodeTerminationReason.TIMEOUT_TRUNCATED, time
            )
        }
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
                replayLogger.discardPending()
                unifiedNavCore.reset()
                session.navigation = false
                session.snapshot = null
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
                observeEnd(true)
                if (targetPos.hint == WaypointTraversalHint.PICKUP_RESOURCE && collectedCount == 0) {
                    collectedCount += runCloseRangePickupSweep(extractor, navLog, onProgress, estPos, distToGoal, executed, maxRunSteps, waypoints.size)
                }
                executor.gamepadReset()
                val msg = buildArrivalSummary(targetLabel, executed, distToGoal, gliderDeploys, climbSteps, detourSteps, pinPlaced, collectedCount)
                navLog("PHASE=ARRIVED steps=$executed rem=${distToGoal.roundToInt()} pickups=$collectedCount detail=$msg")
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

            session.beginFrame()
            val observedAt = System.currentTimeMillis()
            val b64 = executor.captureScreenBase64Jpeg(1280, 80)
            val jpegBytes = Base64.decode(b64, Base64.DEFAULT)
            val rawFeat = if (jpegBytes.isEmpty()) null else session.classifyFrame(jpegBytes, extractor, prevLy, prevRx)
            if (rawFeat == null || !rawFeat.isOpenWorld) {
                executor.gamepadReset()
                replayLogger.discardPending()
                unifiedNavCore.reset()
                prevLy = 0f
                prevRx = 0f
                delay(350)
                continue
            }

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
                            } else if (step - lastGpsProgressStep >= 18 && !rawFeat.isAirborne && !rawFeat.isGliding && !rawFeat.isDiving) {
                                gpsEscapeCount++
                                // Hold same bypass side for 2 consecutive escapes (prevents ±5m left/right ping-pong!)
                                val escSide = if (((gpsEscapeCount - 1) / 2) % 2 == 0) 1f else -1f
                                replayLogger.discardPending()
                                unifiedNavCore.reset()
                                if (rawFeat.isClimbing) executor.gamepadSetState(buttonsMask = UhidVirtualGamepad.BTN_B)
                                else executor.gamepadSetState(lx = escSide * 0.65f, ly = 0.4f, rx = escSide * 0.65f)
                                delay(if (rawFeat.isClimbing) 160L else 420L)
                                executor.gamepadReset()
                                prevLy = 0f
                                prevRx = 0f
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
            val bearingNorm = (bearingRad / PI).toFloat().coerceIn(-1f, 1f)
            swimSteps = if (rawFeat.isSwimming) swimSteps + 1 else 0
            val windBoost = if (liveWp.hint == WaypointTraversalHint.WIND_CURRENT && estPos.distanceTo(liveWp) < 70f) {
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
                    swimTicks = swimSteps,
                    variant = NavigationPolicyVariant.JEV_V8_FULL
                )
            )
            val jevDec = navCoreDecision.rawPolicyDecision

            val arb = navCoreDecision.arbitratedProposal
            val outLx = arb.lx
            val outLy = arb.ly
            val outRx = arb.rx
            val outRt = arb.rt
            val bearingDeg = navCoreDecision.bearingDeg
            val preDistance = estPos.distanceTo(targetPos)
            val onGround = !rawFeat.isAirborne && !rawFeat.isGliding && !rawFeat.isSwimming &&
                !rawFeat.isDiving && !rawFeat.isClimbing
            val canInteract = onGround && outRt == 0f && arb.buttonsMask == 0 && rawFeat.interactScore >= 0.5f
            val outMask = when {
                canInteract && liveWp.hint == WaypointTraversalHint.ELECTROGRANUM &&
                    estPos.distanceTo(liveWp) < 42f && rawFeat.staminaRatio > 0.35f ->
                    UhidVirtualGamepad.BTN_LB or UhidVirtualGamepad.BTN_X
                canInteract && targetPos.hint == WaypointTraversalHint.PICKUP_RESOURCE && preDistance <= 52f ->
                    UhidVirtualGamepad.BTN_X
                else -> arb.buttonsMask
            }
            val effectiveHoldMs = if (outMask and UhidVirtualGamepad.BTN_RB.inv() != 0 || outRt > 0f) 170L
                else stepHoldMs.coerceIn(120L, 1500L)
            consecutiveClimbSteps = if (rawFeat.isClimbing) consecutiveClimbSteps + 1 else 0
            if (rawFeat.isClimbing) climbSteps++
            if (rawFeat.isAirborne && outMask and UhidVirtualGamepad.BTN_A != 0) gliderDeploys++
            val phaseTag = when {
                rawFeat.isGliding || rawFeat.isAirborne -> "GLIDING"
                rawFeat.isClimbing -> "CLIMBING"
                rawFeat.isSwimming -> "SWIMMING"
                abs(outLx) > 0.3f -> { detourSteps++; "DETOUR" }
                else -> "RUNNING"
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
            val keepMask = outMask and UhidVirtualGamepad.BTN_RB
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

            replayLogger.recordStep(
                stateVec = navCoreDecision.policyInput.toFloatArray(), decision = jevDec,
                outRx = outRx, outLy = outLy, outMask = outMask, outLx = outLx, outRt = outRt,
                estPos = estPos, distToGoal = preDistance, features = navCoreDecision.policyInput,
                terrainGrid = planner.terrainGrid, actionDurationMs = effectiveHoldMs, obsTimestampMs = observedAt,
                sessionId = lease.leaseId, specialistId = "guided_jev",
                overriddenByRules = navCoreDecision.overriddenByRules || outMask != arb.buttonsMask
            )

            // Dead reckoning updates the next estimate only after logging the decision-time position.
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

            // Re-plan around persistent obstacles. Only the next observation can authorize another pulse.
            val climbStuckTrap = consecutiveClimbSteps >= 14 && rawFeat.motionFlow < 0.16f
            if ((onGround || rawFeat.isClimbing) && (rawFeat.stuckScore > 0.55f || climbStuckTrap)) {
                consecutiveStuck++
                if (consecutiveStuck >= 3 || climbStuckTrap) {
                    replayLogger.discardPending()
                    unifiedNavCore.reset()
                    executor.gamepadReset()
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
            executed++

            val rem = estPos.distanceTo(targetPos)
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
                    decision = jevDec.copy(lx = outLx, rx = outRx, ly = outLy),
                    detail = "航点 ${wpIdx + 1}/${waypoints.size} · 剩余 ${rem.roundToInt()} · 航向差 ${bearingDeg.roundToInt()}° · ${jevDec.summary()}"
                )
            )
        }
        if (leaseManager.isValid(lease)) observeEnd(estPos.distanceTo(targetPos) <= ARRIVAL_RADIUS_UNITS)
        } finally {
            replayLogger.close()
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
     * prompt appears (`interactScore >= 0.5`), stops and pulses `BTN_X` once.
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
            val session = requireNotNull(kotlin.coroutines.coroutineContext[InputSession])
            session.beginFrame()
            val b64 = executor.captureScreenBase64Jpeg(1280, 78)
            if (b64.isBlank()) break
            val feat = session.classifyFrame(Base64.decode(b64, Base64.DEFAULT), extractor, 0f, 0f) ?: break
            if (!feat.isOpenWorld) break
            if (feat.interactScore >= 0.5f) {
                executor.gamepadSetState(buttonsMask = UhidVirtualGamepad.BTN_X)
                delay(110)
                executor.gamepadReset()
                picked++
                navLog("PHASE=PICKUP sweepStep=${idx + 1} pickups=$picked detail=检测到 [X] 交互提示并执行一次交互")
                break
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

        internal fun normalizeAnglePi(rad: Double): Double = UnifiedNavigationCore.normalizeAngle(rad)
    }
}
