package com.teyvat.companion.core.shizuku

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.teyvat.companion.core.agent.ControlLease
import com.teyvat.companion.core.agent.ControlLeaseManager
import kotlinx.coroutines.delay
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.*

/** Limb animations continue even when a beam blocks the climber. Compare the scenery on both sides. */
internal class ClimbBackground {
    private var previous = IntArray(2*14*20)
    private var samples = IntArray(previous.size)
    private var previousSum = 0
    private var ready = false

    fun reset() { ready = false }

    fun changedFraction(b: Bitmap): Float {
        var i = 0
        var sum = 0
        for (row in 0 until 20) for (col in 0 until 14) {
            val y = (28 + row*2)*b.height/100
            val x = (22 + col)*b.width/100
            for (side in 0..1) {
                val c = b.getPixel(if (side == 0) x else b.width-1-x, y)
                val luma = ((c shr 16 and 255) + 2*(c shr 8 and 255) + (c and 255))/4
                sum += luma
                samples[i++] = luma
            }
        }
        // A rain transition can dim the whole scene while the camera is stationary.
        val gain = ((sum+1f)/(previousSum+1f)).coerceIn(.65f, 1.5f)
        val changed = if (ready) samples.indices.count { abs(previous[it]*gain-samples[it]) > 12f } else i
        val old = previous
        previous = samples
        samples = old
        previousSum = sum
        ready = true
        return changed.toFloat()/i
    }
}

/**
 * Autonomous near-field gather controller integrating:
 * - Selected `[X]` row ML Kit Chinese OCR & obtained-item toast receipt verification;
 * - Event-driven 3D spatial perception ([GatherSpatialPerception], [GatherDepthEstimator], [GatherInteractionPosition]);
 * - Persistent world spatial memory ([GatherSpatialMemory], isolated from account respawn ledger);
 * - Calibrated dead-reckoning & delayed-fix Kalman fusion ([GatherPositionFilter]);
 * - Minimum-jerk quintic / C² Hermite smooth trajectory execution ([GatherSmoothController]) with
 *   progressive rollout modes (`LEGACY`, `SPATIAL_SHADOW`, `SPATIAL_ASSIST`, `SPATIAL_FULL`).
 */
internal class GatherRuntime(
    val route: GatherRoute,
    private val pad: ShizukuExecutor,
    private val log: (String) -> Unit,
    val controlMode: GatherControlMode = GatherControlMode.LEGACY,
    val spatialDebug: Boolean = false,
    private val lease: ControlLease? = null,
    private val leaseManager: ControlLeaseManager? = null,
    private val sessionKey: String = lease?.leaseId ?: "gather",
    private val calibration: GatherMotionCalibration = GatherMotionCalibration(),
    private val spatialModel: GatherSpatialPerception? = null,
    private val spatialMemory: GatherSpatialMemory? = null,
    private val spatialReplayLogger: GatherSpatialReplayLogger? = null,
    val profiler: GatherSpatialProfiler = GatherSpatialProfiler(),
    private val traversabilityProvider: () -> VisualTraversabilityPrediction? = { null },
    private val onSpatialDebug: (String) -> Unit = {}
) : AutoCloseable {
    private val reader = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    private var incidental: GatherNode? = null
    private var incidentalFrame = -1
    private var crestFrames = 0
    private var glintPixels = IntArray(0)
    private val background = ClimbBackground()

    // Spatial & smooth-motion pipeline components
    private val predictor = GatherMotionPredictor(calibration)
    private val positionFilter = GatherPositionFilter(predictor)
    private val corridorVerifier = GatherSafetyCorridor(calibration)
    internal val scheduler = GatherPerceptionScheduler(corridorVerifier)
    private val trajectoryPlanner = GatherTrajectoryPlanner(calibration)
    private val watchdog = GatherMotionWatchdog(leaseManager)
    private val smoothController = GatherSmoothController(predictor, watchdog)
    private val depthEstimator = GatherDepthEstimator()
    private val interactionPlanner = GatherInteractionPosition()

    private var motionState: GatherMotionState? = null
    private var cachedSpatialTarget: GatherSpatialTarget? = null
    private var trackedNodeId: Int = -1
    private var trackSeq: Int = 0
    private var frameSeq: Long = 0L
    private var lastPlayerPos: NavPoint? = null
    private var lastCommandedPos: NavPoint? = null
    private var lastCommandedMove: Boolean = false
    private var lastStandCandidatePos: NavPoint? = null
    private var lastApproachYawRad: Double = 0.0
    private var pendingReplayObs: GatherSpatialObservation? = null
    private var pendingReplayTarget: GatherSpatialTarget? = null

    override fun close() {
        watchdog.cancelActiveSegment()
        spatialReplayLogger?.close()
        reader.close()
    }

    suspend fun onCombatPreempted() {
        watchdog.safeNeutralize(pad)
        scheduler.notifyCombatPreempted()
        motionState = null
        pendingReplayObs = null
        pendingReplayTarget = null
        spatialMemory?.clearShortTermCache()
        cachedSpatialTarget = null
        lastCommandedMove = false
    }

    suspend fun onTeleportReset(landedPos: NavPoint, nowMonoMs: Long) {
        watchdog.safeNeutralize(pad)
        motionState = positionFilter.reset(landedPos, 0.0, nowMonoMs)
        scheduler.notifyTeleported()
        spatialMemory?.clearShortTermCache()
        spatialModel?.resetTemporalBuffer()
        depthEstimator.reset()
        trajectoryPlanner.resetSteeringState()
        cachedSpatialTarget = null
        lastCommandedMove = false
    }

    fun cancelActiveMotion() {
        watchdog.cancelActiveSegment()
    }

    private fun read(b: Bitmap, x: Float, y: Float, w: Float, h: Float): List<String> {
        val piece = Bitmap.createBitmap(b, (b.width*x).toInt(), (b.height*y).toInt(),
            (b.width*w).toInt(), (b.height*h).toInt())
        val large = Bitmap.createScaledBitmap(piece, piece.width*2, piece.height*2, true)
        piece.recycle()
        val task = reader.process(InputImage.fromBitmap(large, 0))
        return try {
            val text = Tasks.await(task, 2400, TimeUnit.MILLISECONDS)
            text.textBlocks.flatMap { it.lines }.map { it.text }
        } finally {
            if (task.isComplete) large.recycle() else task.addOnCompleteListener { large.recycle() }
        }
    }

    private fun obtained(b: Bitmap): List<String> {
        // Crop just after the icon (x=92 on the 960x600 HUD). The icon can OCR as a Han character.
        val left = .158f*b.height/b.width
        return read(b, left, .31f, .33f*b.height/b.width, .44f)
    }

    fun finish(result: GatherResult, receiptDelta: Int = 0) {
        watchdog.cancelActiveSegment()
        val n = checkNotNull(route.current)
        val nowMono = System.nanoTime() / 1_000_000L
        val ambiguous = route.sameMaterialNeighborsCount(n) > 1

        if (result == GatherResult.RECEIPT) {
            val verifiedStand = lastStandCandidatePos
            if (verifiedStand != null && receiptDelta > 0 && !ambiguous &&
                VisualTargetTracker.isGroundStandMaterial(n.material)) spatialMemory?.recordVerifiedPickup(
                node = n,
                standWorldPos = verifiedStand,
                approachBearingRad = lastApproachYawRad,
                attachmentType = GatherAttachmentType.GROUND,
                heightRelation = GatherHeightRelation.SAME_LEVEL,
                ambiguousIdentity = ambiguous
            )
            val obs = pendingReplayObs
            val tgt = pendingReplayTarget
            if (obs != null && tgt != null && obs.promptMatchesTarget &&
                tgt.materialName == n.material && tgt.trackId == trackSeq && receiptDelta > 0) {
                spatialReplayLogger?.record(
                    session = sessionKey,
                    obs = obs.copy(frameSeq = ++frameSeq),
                    target = tgt,
                    action = GatherSpatialReplayLogger.ActionOutcomeRecord(
                        lx = 0f,
                        ly = 0f,
                        rx = 0f,
                        durationMs = 0L,
                        postPos = verifiedStand,
                        promptAppeared = true,
                        pressedInteract = true,
                        receiptDelta = receiptDelta,
                        completedGather = true,
                        schedulerState = GatherPerceptionScheduler.State.VERIFY.name,
                        controlMode = controlMode
                    ),
                    frameBitmap = null
                )
            }
        } else if (result == GatherResult.BLOCKED || result == GatherResult.EMPTY) {
            if (spatialMemory?.lookupNode(n.id, n.pos.mapId, n.pos.layer) != null) {
                spatialMemory.recordFailedApproach(
                    node = n,
                    failedApproachBearingRad = lastApproachYawRad,
                    inferredAttachment = cachedSpatialTarget?.attachmentType ?: GatherAttachmentType.UNKNOWN,
                    inferredHeight = cachedSpatialTarget?.heightRelation ?: GatherHeightRelation.UNKNOWN,
                    ambiguousIdentity = ambiguous
                )
            }
        }

        profiler.onNodeFinished(result, nowMono)
        cachedSpatialTarget = null
        pendingReplayObs = null
        pendingReplayTarget = null
        lastCommandedMove = false
        route.finish(result)
        log("gather_result=$result id=${n.id} item=${n.material} ${route.summary()}")
    }

    // The toast may expire while GPS is recovering. Read it before localization, without moving.
    suspend fun observeReceipt(b: Bitmap, now: Long): Boolean {
        val item = route.current?.material ?: return false
        if (route.pendingAt < 0) return false
        watchdog.safeNeutralize(pad)
        val elapsed = now - route.pendingAt
        val lines = if (elapsed in 0..4500) obtained(b) else emptyList()
        val count = GatherEvidence.pickedCount(lines, item)
        val evidence = lines.filter { GatherEvidence.normalize(it).contains(item) }.take(3).map { it.take(18) }
        log("gather_receipt item=$item before=${route.beforeCount} now=$count ms=$elapsed lines=$evidence")
        // If a previous same-material toast expired right after pressing X (e.g. 1 -> 0 -> 1),
        // track the lower baseline so the freshly arrived toast still counts as a genuine receipt.
        if (count < route.beforeCount) {
            route.beforeCount = count
        }
        if (count > route.beforeCount) finish(GatherResult.RECEIPT, count - route.beforeCount)
        else if (elapsed >= 3100L || elapsed < 0) finish(GatherResult.UNVERIFIED)
        else delay(160L)
        return true
    }

    /** true consumes this frame. After a movement or an X press the next decision needs a fresh fix. */
    suspend fun handle(
        b: Bitmap,
        pos: NavPoint,
        f: GenshinFrameFeatures,
        heading: Double,
        now: Long,
        ncc: Float,
        shadowPeak: NavPoint? = null
    ): Boolean {
        val tickStartNs = System.nanoTime()
        try {
            return handleInternal(b, pos, f, heading, now, ncc, shadowPeak)
        } finally {
            profiler.recordStageUs("GatherTick", (System.nanoTime() - tickStartNs) / 1000L)
        }
    }

    private suspend fun handleInternal(
        b: Bitmap,
        pos: NavPoint,
        f: GenshinFrameFeatures,
        heading: Double,
        now: Long,
        ncc: Float,
        shadowPeak: NavPoint?
    ): Boolean {
        val node = checkNotNull(route.current)
        if (trackedNodeId != node.id) {
            trackedNodeId = node.id
            trackSeq++
            motionState = null
            pendingReplayObs = null
            pendingReplayTarget = null
            cachedSpatialTarget = null
            depthEstimator.reset()
            trajectoryPlanner.resetSteeringState()
            lastCommandedMove = false
            lastStandCandidatePos = null
            profiler.onNodeStarted(now)
        }
        lastPlayerPos?.let { prev -> profiler.onDisplacement(prev.distanceTo(pos)) }
        lastPlayerPos = pos

        val distance = pos.distanceTo(node.pos)
        val item = node.material
        if (++route.routeTicks > 260) {
            watchdog.safeNeutralize(pad)
            finish(GatherResult.BLOCKED)
            return true
        }
        if (route.routeTicks == 1) incidental = null
        val otherPosture = f.isSwimming || f.isDiving || f.isAirborne || f.isGliding
        if (f.isClimbing && !otherPosture && crestFrames == 0 && !VisualTargetTracker.isWallCapableMaterial(item)) {
            profiler.onWrongClimb()
        }
        // Do not carry a long uphill pulse across a narrow cliff edge.
        if (f.isClimbing && !otherPosture) crestFrames = 2
        if (crestFrames > 0 && !otherPosture && !f.isClimbing) {
            watchdog.safeNeutralize(pad)
            route.lastSeen = 0
            if (f.lowerDropoffRisk >= .30f || f.v8.cnnDropoffRisk >= .40f) {
                profiler.onDrop()
                log("gather_crest unsafe id=${node.id} d=$distance")
                route.obstacles.recordObstacle(pos,node.pos,"CREST_DROPOFF",wasClimbing=true)
                finish(GatherResult.BLOCKED)
                crestFrames = 0
                return true
            }
            crestFrames--
            delay(300L)
            return true
        }
        if (route.routeTicks == 1 || !f.isClimbing || otherPosture) background.reset()
        val changed = if (f.isClimbing && !otherPosture)
            background.changedFraction(b) else 1f
        val recovery = route.climb.step(pos, distance, f.isClimbing, otherPosture, changed, f.staminaRatio)
        if (recovery != GatherClimbRecovery.Action.PASS) {
            route.lastSeen = 0
            watchdog.safeNeutralize(pad)
            log("gather_climb=$recovery id=${node.id} d=$distance bg=$changed flow=${f.motionFlow} stamina=${f.staminaRatio}")
            when (recovery) {
                GatherClimbRecovery.Action.DESCEND -> {
                    if (System.nanoTime()/1_000_000L - now < 750L && ncc >= .44f) {
                        check(pad.gamepadSetState(ly = 1f))
                        try { delay(550L) } finally { pad.gamepadReset() }
                    }
                    delay(220L)
                }
                GatherClimbRecovery.Action.WAIT -> delay(230L)
                GatherClimbRecovery.Action.SKIP -> {
                    route.rememberRetreat(pos)
                    finish(GatherResult.BLOCKED)
                }
                GatherClimbRecovery.Action.STOP -> {
                    route.rememberRetreat(pos)
                    finish(GatherResult.BLOCKED)
                }
                GatherClimbRecovery.Action.PASS -> Unit
            }
            return true
        }
        // Safe wall-climbing pickup: wall-attached materials (e.g., 慕风蘑菇) can only be picked while climbing.
        // Short names require two matching frames. All climbing pickups need stamina >= 22% and range <= 13u.
        if (f.isClimbing && !otherPosture && distance <= 13f && f.staminaRatio >= .22f) {
            val climbRow = GatherPrompt.selectedRow(b)
            if (climbRow != null) {
                val left = .5f + .186f*b.height/b.width
                val label = read(b, left, climbRow-.027f, .239f*b.height/b.width, .056f).joinToString("")
                log("gather_prompt=$label want=$item d=${distance.toInt()} climb=true")
                if (GatherEvidence.selected(label, item)) {
                    watchdog.safeNeutralize(pad)
                    profiler.onTargetConfirmedVisible()
                    lastStandCandidatePos = null // climbing is not a ground stand
                    lastApproachYawRad = heading
                    route.tracker.updatePhase(distance, true, true, false, 1f - f.clearCenter, f.v7.cnnWaterAheadRisk, now)
                    val requiredReads = if (item.length >= 3) 1 else 2
                    if (++route.lastSeen < requiredReads) {
                        route.beforeCount = GatherEvidence.pickedCount(obtained(b), item)
                        delay(100L)
                        return true
                    }
                    if (requiredReads == 1) route.beforeCount = GatherEvidence.pickedCount(obtained(b), item)
                    if (System.nanoTime()/1_000_000L - now > 750L) return true
                    check(pad.gamepadSetState(buttonsMask = UhidVirtualGamepad.BTN_X))
                    route.pendingAt = System.nanoTime()/1_000_000L
                    route.presses++
                    log("gather_press id=${node.id} item=$item climb=true")
                    try { delay(100L) } finally { pad.gamepadReset() }
                    delay(300L)
                    return true
                }
            }
            route.lastSeen = 0
            return false
        }
        val row = if (!f.isClimbing && !otherPosture && ncc >= .44f) GatherPrompt.selectedRow(b) else null
        var label = ""
        if (row != null) {
            val left = .5f + .186f*b.height/b.width
            label = read(b, left, row-.027f, .239f*b.height/b.width, .056f).joinToString("")
            if (label.isBlank()) {
                // Short rows can get lost against foliage. Retry with more vertical padding.
                label = read(b, left, row-.036f, .182f*b.height/b.width, .072f).joinToString("")
            }
            if (label.isNotBlank()) log("gather_prompt=$label want=$item d=${distance.toInt()} y=$row")
            val extra = if (ncc >= .60f) route.nearbyPickup(label,pos) else null
            if (extra != null) {
                watchdog.safeNeutralize(pad)
                route.lastSeen = 0
                val repeated = incidental == extra && incidentalFrame + 1 == route.routeTicks
                incidental = extra
                incidentalFrame = route.routeTicks
                if (!repeated) {
                    route.beforeCount = GatherEvidence.pickedCount(obtained(b),extra.material)
                    delay(100L)
                    return true
                }
                if (System.nanoTime()/1_000_000L-now > 750L) return true
                check(pad.gamepadSetState(buttonsMask = UhidVirtualGamepad.BTN_X))
                try {
                    route.redirectPickup(extra)
                    trackedNodeId = extra.id
                    trackSeq++
                    cachedSpatialTarget = null
                    pendingReplayObs = null
                    pendingReplayTarget = null
                    lastStandCandidatePos = pos.takeIf { ncc >= .75f && f.headingObserved }
                    lastApproachYawRad = heading
                    route.pendingAt = System.nanoTime()/1_000_000L
                    route.presses++
                    log("gather_press id=${extra.id} item=${extra.material} enroute=${node.id}")
                    delay(100L)
                } finally { pad.gamepadReset() }
                delay(300L)
                return true
            }
        }
        incidental = null
        if (!f.isClimbing && !otherPosture && route.settleSamplingFlank(pos, ncc)) {
            log("gather_flank_settled id=${node.id} d=$distance ncc=$ncc")
        }
        if (distance > 19f || f.isClimbing || otherPosture) {
            if (controlMode == GatherControlMode.SPATIAL_SHADOW && (f.isClimbing || otherPosture)) {
                log("gather_shadow_guard reason=POSTURE posture=${PlayerPosture.fromFeatures(f)}")
            }
            motionState = null
            cachedSpatialTarget = null
            watchdog.cancelActiveSegment()
            route.lastSeen = 0
            lastCommandedMove = false
            route.tracker.updatePhase(distance, f.isClimbing, false, false, 1f - f.clearCenter, f.v7.cnnWaterAheadRisk, now)
            return false
        }
        // Check detour BEFORE consuming near-search ticks so obstacle detours don't starve close search,
        // but cap flanking attempts at 2 per node so we never orbit endlessly at 11..16u!
        val selectedTarget = row != null && distance <= 13f && GatherEvidence.selected(label,item)
        if (!selectedTarget && route.flankAttempts < 2 && route.needDetour(distance)) {
            watchdog.cancelActiveSegment()
            profiler.onStall()
            if (route.flankGoal == null) {
                val wallNow = System.currentTimeMillis()
                route.obstacles.recordObstacle(pos, node.pos, "DETOUR_STALL", wasClimbing = false, nowMs = wallNow)
                route.flankGoal = route.obstacles.alternateApproachPoint(pos, node.pos, ++route.flankAttempts, wallNow)
            }
            log("gather_detour id=${node.id} d=$distance flank=${route.flankGoal?.let { "(${it.x.toInt()},${it.y.toInt()})" } ?: "none"}")
            return false
        }
        watchdog.safeNeutralize(pad)
        if (++route.searchTicks > 28 && !selectedTarget) {
            finish(route.searchOutcome())
            return true
        }
        if (route.searchTicks % 4 == 1) {
            val st = route.tracker.currentState
            log("gather_probe d=$distance ncc=$ncc heading=${f.headingObserved} phase=${st?.phase ?: "NEAR"} att=${st?.attachmentType ?: "UNKNOWN"} risk=${f.lowerDropoffRisk}/${f.v7.cnnWaterAheadRisk}/${f.v8.cnnDropoffRisk} age=${System.nanoTime()/1_000_000L-now}")
        }
        if (selectedTarget) {
            profiler.onTargetConfirmedVisible()
            lastStandCandidatePos = pos.takeIf { ncc >= .75f && f.headingObserved }
            lastApproachYawRad = heading
            route.tracker.updatePhase(distance, false, true, false, 1f - f.clearCenter, f.v7.cnnWaterAheadRisk, now)
            if (controlMode != GatherControlMode.LEGACY) {
                recordPromptReadySnapshot(b, node, pos, f, heading, now, ncc, row, label)
            }
            val requiredReads = if (item.length >= 3) 1 else 2
            if (++route.lastSeen < requiredReads) {
                route.beforeCount = GatherEvidence.pickedCount(obtained(b), item)
                delay(100L)
                return true
            }
            if (requiredReads == 1) route.beforeCount = GatherEvidence.pickedCount(obtained(b), item)
            if (System.nanoTime()/1_000_000L - now > 750L) return true
            check(pad.gamepadSetState(buttonsMask = UhidVirtualGamepad.BTN_X))
            route.pendingAt = System.nanoTime()/1_000_000L
            route.presses++
            log("gather_press id=${node.id} item=$item")
            try { delay(100L) } finally { pad.gamepadReset() }
            delay(300L)
            return true
        }
        // Overshoot recovery: if we JUST read a matching target prompt on the previous frame
        // (lastSeen == 1) and deceleration momentum carried us half a step past it (row == null),
        // gently backstep once instead of walking away from a confirmed material!
        val hadRecentMatch = route.lastSeen > 0
        route.lastSeen = 0
        if (hadRecentMatch && row == null && route.backstepsUsed < 2 && f.lowerDropoffRisk < .20f &&
            f.v7.cnnWaterAheadRisk < .35f && System.nanoTime()/1_000_000L - now < 750L) {
            route.backstepsUsed++
            log("gather_backstep id=${node.id} item=$item d=$distance attempt=${route.backstepsUsed}")
            check(pad.gamepadSetState(ly = .60f))
            try { delay(175L) } finally { pad.gamepadReset() }
            delay(170L)
            return true
        }
        if (ncc < .44f || !f.headingObserved || f.lowerDropoffRisk >= .30f ||
            f.v7.cnnWaterAheadRisk >= .45f || f.v8.cnnDropoffRisk >= .40f) {
            if (controlMode == GatherControlMode.SPATIAL_SHADOW)
                log("gather_shadow_guard reason=UNSAFE_OR_UNLOCALIZED ncc=$ncc heading=${f.headingObserved}")
            delay(180L)
            return true
        }
        // One-shot downward pitch correction when entering near-range search staring up at the sky.
        if (!route.pitchedDown && route.searchTicks <= 2 && f.v8.cnnGroundWalkable < .45f &&
            f.upperWallRatio < .25f && System.nanoTime()/1_000_000L - now < 750L) {
            route.pitchedDown = true
            check(pad.gamepadSetState(ry = .45f))
            try { delay(180L) } finally { pad.gamepadReset() }
            delay(120L)
            return true
        }
        // Clear flanking waypoint AND stale detour budget once reached so we walk straight in!
        route.flankGoal?.let { fg ->
            if (pos.distanceTo(fg) <= 6.0f) route.clearReachedFlank()
        }

        // Spatial & Smooth Coordinate Control Branch (SPATIAL_SHADOW / SPATIAL_ASSIST / SPATIAL_FULL)
        if (controlMode != GatherControlMode.LEGACY) {
            val handledBySpatial = runSpatialNearFieldStep(b, node, pos, distance, f, heading, now, ncc, row, label, shadowPeak)
            if (handledBySpatial) return true
        }

        return executeLegacyNearFieldStep(b, node, pos, distance, f, heading, now)
    }

    private suspend fun executeLegacyNearFieldStep(
        b: Bitmap,
        node: GatherNode,
        pos: NavPoint,
        distance: Float,
        f: GenshinFrameFeatures,
        heading: Double,
        now: Long
    ): Boolean {
        val glintHint = if (distance <= 14f && f.lowerDropoffRisk < .18f && f.staminaRatio > .25f) {
            if (glintPixels.size != b.width*b.height) glintPixels = IntArray(b.width*b.height)
            b.getPixels(glintPixels,0,b.width,0,0,b.width,b.height)
            GatherGlint.detect(glintPixels,b.width,b.height)
        } else null
        // Fallback to stabilized 3D spatial neural net visual anchor when bright daylight hides white glints!
        val neuralHint = if (glintHint == null && distance <= 14f && f.lowerDropoffRisk < .18f) {
            val sp = cachedSpatialTarget
            if (sp != null && sp.nodeId == node.id &&
                sp.anchorU != null && sp.anchorV != null &&
                sp.anchorV in 0.42f..0.86f && sp.confidence >= 0.50f &&
                now - sp.observationTimestampMs in 0L..1600L
            ) {
                GatherGlint.Hint(sp.anchorU, sp.anchorV)
            } else null
        } else null
        val rawHint = glintHint ?: neuralHint
        val servo = route.tracker.observeGlint(rawHint, distance, 1f - f.clearCenter, now)
        route.tracker.updatePhase(distance, false, false, false, 1f - f.clearCenter, f.v7.cnnWaterAheadRisk, now)
        if (servo != null && System.nanoTime()/1_000_000L - now < 750L) {
            if (abs(servo.rx) > 0.05f) profiler.onCameraTurn()
            check(pad.gamepadSetState(lx = servo.lx, ly = servo.ly, rx = servo.rx))
            val started = System.nanoTime() / 1_000_000L
            try {
                route.glintSteps++
                val src = if (glintHint != null) "glint" else "nn"
                log("gather_glint id=${node.id} src=$src phase=${servo.phase} ${servo.detail} d=$distance")
                delay(servo.holdMs)
            } finally { pad.gamepadReset() }
            observeProbe(servo.lx, servo.ly, servo.rx, started)
            delay(150L)
            return true
        }
        val goal = route.flankGoal ?: route.searchGoal(distance)
        val step = goal.distanceTo(pos)
        var rel = atan2((goal.y-pos.y).toDouble(), (goal.x-pos.x).toDouble()) - heading
        while (rel > PI) rel -= 2.0 * PI
        while (rel < -PI) rel += 2.0 * PI
        val cautious = f.lowerDropoffRisk >= .10f || f.v8.cnnDropoffRisk >= .20f
        // Anti-overshoot proportional speed & step duration: inside 3.5u take gentle ~1.0-1.4u micro-steps
        // so we stop cleanly inside Genshin's ~2.2u [X] prompt bubble instead of blasting right over it!
        val speed = when {
            cautious -> .42f
            step <= 3.5f -> .44f
            step <= 7.5f -> .62f
            else -> .82f
        }
        val holdMs = when {
            cautious -> 135L
            step <= 3.5f -> (step * 42f).toLong().coerceIn(115L, 195L)
            step <= 7.5f -> (step * 34f).toLong().coerceIn(160L, 260L)
            else -> (step * 34f).toLong().coerceIn(210L, 380L)
        }
        // Smoothly pivot camera toward the target when off-axis so the 3D spatial NN & glint see the item!
        val rx = if (distance <= 14f && abs(rel) > Math.toRadians(26.0)) {
            (rel * 0.40).toFloat().coerceIn(-0.42f, 0.42f)
        } else 0f
        if (System.nanoTime()/1_000_000L - now < 750L) {
            val lx = speed*sin(rel).toFloat()
            val ly = -speed*cos(rel).toFloat()
            if (abs(rx) > 0.05f) profiler.onCameraTurn()
            check(pad.gamepadSetState(lx = lx, ly = ly, rx = rx))
            val started = System.nanoTime() / 1_000_000L
            try {
                delay(holdMs)
            } finally { pad.gamepadReset() }
            observeProbe(lx, ly, rx, started)
        }
        delay(150L)
        return true
    }

    // Keep the observer in sync with real legacy/fallback pulses, never a shadow proposal.
    private fun observeProbe(lx: Float, ly: Float, rx: Float, started: Long) {
        val prev = motionState ?: return
        val end = System.nanoTime() / 1_000_000L
        val next = predictor.integrateConfirmedInput(prev, lx, ly, rx, startMonoMs = started, endMonoMs = end)
        motionState = next
        positionFilter.recordPredictedState(next)
        if (controlMode == GatherControlMode.SPATIAL_SHADOW) {
            log("gather_shadow_input track=$trackSeq frame=$frameSeq lx=$lx ly=$ly rx=$rx ms=${end-started}")
        }
    }

    private suspend fun runSpatialNearFieldStep(
        b: Bitmap,
        node: GatherNode,
        pos: NavPoint,
        distance: Float,
        f: GenshinFrameFeatures,
        heading: Double,
        now: Long,
        ncc: Float,
        promptRow: Float?,
        promptLabel: String,
        shadowPeak: NavPoint?
    ): Boolean {
        val nowExecMono = System.nanoTime() / 1_000_000L
        val priorMotion = motionState?.takeIf { now - it.updatedAtMonoMs in 0L..2000L }?.let {
            // Account for braking between a reset and the next captured minimap fix.
            if (it.actualSpeed <= .01f) it else predictor.integrateConfirmedInput(
                it, 0f, 0f, startMonoMs = it.updatedAtMonoMs, endMonoMs = minOf(now, it.updatedAtMonoMs + 350L)
            ).also(positionFilter::recordPredictedState)
        }
        val fusion = if (priorMotion == null) {
            val init = positionFilter.reset(pos, heading, now, ncc)
            GatherPositionFilter.FusionResult(init, accepted = true, outlierRejected = false, residualUnits = 0f, kalmanGain = 1f, reason = "init")
        } else {
            positionFilter.fuseMinimapFix(
                current = priorMotion,
                measuredPos = pos,
                ncc = ncc,
                headingObserved = f.headingObserved,
                measuredYawRad = heading,
                captureMonoMs = now,
                nowMonoMs = nowExecMono,
                shadowPeak = shadowPeak
            )
        }
        motionState = fusion.state

        val recentStalled = lastCommandedMove && lastCommandedPos != null &&
            pos.distanceTo(lastCommandedPos!!) < 0.30f && ncc >= 0.65f
        if (recentStalled) profiler.onStall()

        val neighborsCount = route.sameMaterialNeighborsCount(node)
        val isAmbiguous = neighborsCount > 1
        val seq = ++frameSeq
        if (controlMode == GatherControlMode.SPATIAL_SHADOW && fusion.peakResidual != null) {
            log("gather_peak frame=$seq track=$trackSeq grid=${fusion.residualUnits} peak=${fusion.peakResidual} " +
                "accepted=${fusion.accepted} ncc=$ncc")
        }
        val baseObs = buildObservation(seq, now, fusion.state.predictedNavPoint(pos.mapId, pos.layer), ncc, heading, f, promptRow, promptLabel, false, neighborsCount, cachedSpatialTarget, 0L, false)

        val decision = scheduler.decide(
            obs = baseObs,
            cachedTarget = cachedSpatialTarget,
            motionState = fusion.state,
            candidateNodeId = node.id,
            planarCatalogDist = distance,
            matchingPromptSelected = false,
            pendingReceipt = route.pendingAt >= 0,
            inRecoveryOrDetour = route.flankGoal != null,
            fusionResidualHigh = fusion.accepted && fusion.residualUnits > 3.6f,
            minimapJumpRejected = fusion.outlierRejected,
            recentStepStalled = recentStalled,
            budgetExhausted = false
        )

        var inferMs = 0L
        var ranModel = false
        if (decision.runVisualPerception) {
            if (scheduler.acceptObservation(seq, now, heading)) {
                val (updatedTarget, modelUs) = perceiveSpatialTarget(
                    b = b,
                    node = node,
                    playerPos = fusion.state.predictedNavPoint(pos.mapId, pos.layer),
                     planarCatalogDist = distance,
                    f = f,
                    heading = heading,
                    nowMonoMs = now,
                    ncc = ncc,
                    isAmbiguous = isAmbiguous,
                    frameSeq = seq
                )
                cachedSpatialTarget = updatedTarget
                if (updatedTarget.visibility == GatherVisibility.VISIBLE) {
                    profiler.onTargetConfirmedVisible()
                }
                if (modelUs > 0L) {
                    profiler.onSpatialInference(modelUs)
                    inferMs = modelUs / 1000L
                    ranModel = true
                } else {
                    log("gather_spatial_fallback frame=$seq reason=no_model_output")
                }
                val standDist = updatedTarget.distanceToStand(fusion.state.predictedNavPoint(pos.mapId, pos.layer))
                if (updatedTarget.canDriveGroundPrediction(now, sessionKey)) {
                    scheduler.recordConfirmedTarget(updatedTarget.nodeId, updatedTarget.trackId, heading, standDist)
                }
            }
        } else if (decision.allowSmoothPrediction) {
            profiler.onPredictionSkippedVision()
        }

        val activeTarget = cachedSpatialTarget ?: return false
        // Store measured position separately from the fused pose used for control.
        val obs = baseObs.copy(playerPos = pos, activeTarget = activeTarget, modelInferMs = inferMs, usedSpatialModel = ranModel)
        pendingReplayObs = obs
        pendingReplayTarget = activeTarget

        // Inference and OCR consume TTL. Recheck at dispatch, not at capture time.
        val dispatchMs = System.nanoTime() / 1_000_000L
        val corridor = corridorVerifier.evaluate(
            motion = fusion.state,
            target = activeTarget,
            leaseId = sessionKey,
            nowMonoMs = dispatchMs,
            dropoffRisk = maxOf(f.lowerDropoffRisk, f.v8.cnnDropoffRisk * 0.75f),
            waterRisk = f.v7.cnnWaterAheadRisk
        )

        val standGoal = activeTarget.activeControlGoalWorldPos()
        val plannedTraj = if (corridor.decision == GatherSafetyCorridor.DecisionType.ALLOW_SEGMENT && standGoal != null) {
            if (activeTarget.nodeId == node.id && activeTarget.trackId == trackSeq &&
                decision.permitsPlan(controlMode, obs, activeTarget, dispatchMs)) {
                trajectoryPlanner.planSegment(
                    leaseId = sessionKey,
                    motion = fusion.state,
                    goalWorldPos = standGoal,
                    segmentLengthUnits = corridor.executableLengthUnits,
                    durationMs = corridor.plannedDurationMs,
                    nowMonoMs = System.nanoTime() / 1_000_000L,
                    continueAfterSegment = activeTarget.distanceToStand(pos) > 4.2f
                )
            } else null
        } else null

        if (spatialDebug) {
            val ttlRem = (activeTarget.validUntilTimestampMs - now).coerceAtLeast(0L)
            val standDistStr = standGoal?.let { String.format(Locale.US, "%.1fu", pos.distanceTo(it)) } ?: "--"
            val dbg = String.format(
                Locale.US,
                "[%s] %s/%s srf=%s h=%s dSt=%s ttl=%dms skip=%.0f%% inf=%dms",
                controlMode.name.removePrefix("SPATIAL_"),
                scheduler.currentState.name,
                decision.reason.name,
                activeTarget.attachmentType.name,
                activeTarget.heightRelation.name,
                standDistStr,
                ttlRem,
                profiler.visionSkipRatio() * 100f,
                inferMs
            )
            onSpatialDebug(dbg)
        }
        if (route.searchTicks % 3 == 1 || !decision.runVisualPerception) {
            log("gather_spatial mode=${controlMode.name} state=${scheduler.currentState} reason=${decision.reason} vis=${activeTarget.visibility} srf=${activeTarget.attachmentType} h=${activeTarget.heightRelation} scale=${activeTarget.scaleSource} corr=${corridor.decision}(L=${String.format(Locale.US, "%.2f", corridor.executableLengthUnits)}) skip=${String.format(Locale.US, "%.0f%%", profiler.visionSkipRatio() * 100f)}")
        }

        // Shadow mode: record candidate observation & trajectory without touching gamepad!
        if (controlMode == GatherControlMode.SPATIAL_SHADOW) {
            val sample = plannedTraj?.sampleAt(plannedTraj.startMonoMs + plannedTraj.durationMs / 2, heading)
            log("gather_shadow frame=$seq id=${activeTarget.nodeId} reason=${decision.reason} " +
                "corr=${corridor.decision} dt=${plannedTraj?.durationMs ?: 0} model=$ranModel " +
                "residual=${fusion.residualUnits} accepted=${fusion.accepted} age=${dispatchMs-now}")
            spatialReplayLogger?.record(
                session = sessionKey,
                obs = obs,
                target = activeTarget,
                action = GatherSpatialReplayLogger.ActionOutcomeRecord(
                    lx = sample?.lx ?: 0f,
                    ly = sample?.ly ?: 0f,
                    rx = sample?.rx ?: 0f,
                    durationMs = plannedTraj?.durationMs ?: 0L,
                    postPos = null,
                    promptAppeared = false,
                    pressedInteract = false,
                    receiptDelta = null,
                    schedulerState = scheduler.currentState.name,
                    controlMode = controlMode
                ),
                frameBitmap = b
            )
            return false
        }

        // Active Smooth Coordinate Execution (SPATIAL_ASSIST / SPATIAL_FULL)
        if (plannedTraj != null && System.nanoTime() / 1_000_000L - now < 750L) {
            lastCommandedPos = pos
            lastApproachYawRad = atan2(
                (plannedTraj.endY - plannedTraj.startY).toDouble(),
                (plannedTraj.endX - plannedTraj.startX).toDouble()
            )
            val liveSession = kotlin.coroutines.coroutineContext[InputSession]
            liveSession?.smoothTrajectoryBurst = true
            val execReport = try {
                smoothController.executeTrajectory(
                    pad = pad,
                    trajectory = plannedTraj,
                    initialState = fusion.state,
                    frameObservedMonoMs = now,
                    lease = lease,
                    blockedRatio = (1f - f.clearCenter).coerceIn(0f, 1f)
                )
            } finally {
                liveSession?.smoothTrajectoryBurst = false
            }
            motionState = execReport.finalMotionState
            positionFilter.recordPredictedState(execReport.finalMotionState)
            if (execReport.cameraTurnIssued) profiler.onCameraTurn()
            lastCommandedMove = execReport.gamepadWrites > 0

            spatialReplayLogger?.record(
                session = sessionKey,
                obs = obs,
                target = activeTarget,
                action = GatherSpatialReplayLogger.ActionOutcomeRecord(
                    lx = execReport.lastSentLx,
                    ly = execReport.lastSentLy,
                    rx = execReport.lastSentRx,
                    durationMs = execReport.elapsedMs,
                    postPos = execReport.finalMotionState.predictedNavPoint(pos.mapId, pos.layer),
                    promptAppeared = false,
                    pressedInteract = false,
                    receiptDelta = null,
                    schedulerState = scheduler.currentState.name,
                    controlMode = controlMode
                ),
                frameBitmap = b
            )
            delay(110L)
            return true
        }

        // Arrived at stand without prompt: expire target cache so next frame re-observes instead of blind-pushing!
        if (decision.reason == GatherPerceptionScheduler.ReobserveReason.STAND_REACHED_NO_PROMPT ||
            corridor.decision == GatherSafetyCorridor.DecisionType.AT_STAND_CHECK_PROMPT
        ) {
            cachedSpatialTarget = activeTarget.copy(validUntilTimestampMs = now - 1L)
            lastCommandedMove = false
        }

        spatialReplayLogger?.record(
            session = sessionKey,
            obs = obs,
            target = activeTarget,
            action = GatherSpatialReplayLogger.ActionOutcomeRecord(
                lx = 0f,
                ly = 0f,
                rx = 0f,
                durationMs = 0L,
                postPos = pos,
                promptAppeared = false,
                pressedInteract = false,
                receiptDelta = null,
                schedulerState = scheduler.currentState.name,
                controlMode = controlMode
            ),
            frameBitmap = b
        )
        if (decision.reason == GatherPerceptionScheduler.ReobserveReason.STAND_REACHED_NO_PROMPT ||
            corridor.decision == GatherSafetyCorridor.DecisionType.AT_STAND_CHECK_PROMPT) {
            watchdog.safeNeutralize(pad)
            delay(110)
            return true
        }
        // Fall back safely to short bounded legacy probe/glint step when 3D corridor is unconfirmed
        return false
    }

    private fun perceiveSpatialTarget(
        b: Bitmap,
        node: GatherNode,
        playerPos: NavPoint,
        planarCatalogDist: Float,
        f: GenshinFrameFeatures,
        heading: Double,
        nowMonoMs: Long,
        ncc: Float,
        isAmbiguous: Boolean,
        frameSeq: Long
    ): Pair<GatherSpatialTarget, Long> {
        val rawHint = if (planarCatalogDist <= 14f && f.lowerDropoffRisk < .18f && f.staminaRatio > .25f) {
            if (glintPixels.size != b.width * b.height) glintPixels = IntArray(b.width * b.height)
            b.getPixels(glintPixels, 0, b.width, 0, 0, b.width, b.height)
            GatherGlint.detect(glintPixels, b.width, b.height)
        } else null
        // Only the legacy fallback consumes its glint tracker. Updating it here would
        // advance locks twice per frame and change the real policy during shadow runs.

        val posture = PlayerPosture.fromFeatures(f)
        val catDx = node.pos.x - playerPos.x
        val catDy = node.pos.y - playerPos.y
        val modelPred = spatialModel?.inferFrame(
            sessionKey = sessionKey,
            trackId = trackSeq,
            frame = b,
            observedMonoMs = nowMonoMs,
            catalogDx = catDx,
            catalogDy = catDy,
            cameraYawRad = heading,
            minimapNcc = ncc,
            materialName = node.material,
            posture = posture,
            roiHintU = rawHint?.x ?: cachedSpatialTarget?.anchorU,
            roiHintV = rawHint?.y ?: cachedSpatialTarget?.anchorV
        )
        val inferUs = (modelPred?.latencyNs ?: 0L) / 1000L

        val anchorU: Float?
        val anchorV: Float?
        val vis: GatherVisibility
        if (rawHint != null) {
            anchorU = rawHint.x
            anchorV = rawHint.y
            vis = if (isAmbiguous) GatherVisibility.AMBIGUOUS else GatherVisibility.VISIBLE
        } else if (modelPred != null && modelPred.presentProb >= 0.62f && modelPred.confidence >= 0.50f) {
            anchorU = modelPred.anchorU
            anchorV = modelPred.anchorV
            vis = if (isAmbiguous) GatherVisibility.AMBIGUOUS else GatherVisibility.VISIBLE
        } else {
            anchorU = null
            anchorV = null
            vis = GatherVisibility.NOT_VISIBLE
        }

        val hConf = modelPred?.heightProbs?.maxOrNull() ?: 0f
        val sConf = modelPred?.surfaceProbs?.maxOrNull() ?: 0f
        val rawDepthEst = depthEstimator.estimate(
            trackId = trackSeq,
            node = node,
            playerPos = playerPos,
            cameraYawRad = heading,
            posture = posture,
            minimapNcc = ncc,
            anchorU = anchorU,
            anchorV = anchorV,
            modelRelDepth01 = modelPred?.relDepth,
            modelHeight = modelPred?.heightRelation ?: GatherHeightRelation.UNKNOWN,
            modelHeightConf = hConf,
            modelAttachment = modelPred?.attachmentType ?: GatherAttachmentType.UNKNOWN,
            modelAttachmentConf = sConf,
            promptMatchesTarget = false,
            upperWallRatio = f.upperWallRatio,
            waterRisk = f.v7.cnnWaterAheadRisk,
            ambiguousCluster = isAmbiguous,
            nowMonoMs = nowMonoMs
        )

        // When a ground flora target is visually confirmed on the ground plane and aligns in
        // bearing with a high-NCC unambiguous catalog coordinate, fuse the minimap catalog baseline
        // so first-approach segments can immediately decelerate smoothly into the 1.55u stand zone.
        val depthEst = if (!rawDepthEst.scaleSource.isMetricReliable &&
            !isAmbiguous && VisualTargetTracker.isGroundStandMaterial(node.material) && posture == PlayerPosture.GROUNDED &&
            anchorU != null && anchorV != null && anchorV in 0.46f..0.88f &&
            rawDepthEst.heightRelation == GatherHeightRelation.SAME_LEVEL &&
            rawDepthEst.attachmentType == GatherAttachmentType.GROUND &&
            ncc >= 0.72f && planarCatalogDist in 1.8f..17.5f &&
            abs(GatherMotionState.shortestAngleDiffRad(rawDepthEst.worldBearingRad, atan2(catDy.toDouble(), catDx.toDouble()))) <= Math.toRadians(28.0)
        ) {
            rawDepthEst.copy(
                metricDistanceUnits = planarCatalogDist,
                targetOffsetFromPlayerX = catDx,
                targetOffsetFromPlayerY = catDy,
                scaleSource = GatherScaleSource.MINIMAP_PARALLAX,
                error95Units = 1.35f
            )
        } else {
            rawDepthEst
        }

        val memRecord = if (!isAmbiguous) spatialMemory?.lookupNode(node.id, node.pos.mapId, node.pos.layer) else null
        val memOk = memRecord != null && !memRecord.isCandidateOnly(
            spatialMemory?.mapVersion ?: GatherSpatialMemory.DEFAULT_MAP_VERSION,
            calibration.version
        )
        // R1 has zero supervised training rows for this head. Confidence in the
        // other heads cannot authorize stand or corridor predictions.

        val standPlan = interactionPlanner.compute(
            node = node,
            playerOriginPos = playerPos,
            depthEst = depthEst,
            memoryRecord = memRecord,
            memoryVersionOk = memOk,
            obstacles = route.obstacles,
            traversability = traversabilityProvider(),
            clearCenter = f.clearCenter,
            ambiguousIdentity = isAmbiguous,
            modelStandOffsetXY = null,
            modelCorridorLen = null,
            modelHalfWidth = null
        )

        val conf = when {
            standPlan.scaleSource == GatherScaleSource.PRIOR_MEMORY -> (memRecord?.confidence ?: 0.75f)
            rawHint != null && modelPred != null -> maxOf(0.76f, modelPred.confidence)
            rawHint != null -> 0.74f
            modelPred != null && anchorU != null -> modelPred.confidence
            else -> 0.30f
        }
        val ttlMs = if (standPlan.scaleSource.isMetricReliable && standPlan.accessibility == GatherAccessibility.DIRECT_WALK) {
            1_450L
        } else {
            550L
        }

        val target = GatherSpatialTarget(
            trackId = trackSeq,
            materialId = node.material.hashCode(),
            materialName = node.material,
            nodeId = if (isAmbiguous) null else node.id,
            mapId = node.pos.mapId,
            layerId = node.pos.layer,
            worldX = node.pos.x,
            worldY = node.pos.y,
            heightRelation = depthEst.heightRelation,
            attachmentType = depthEst.attachmentType,
            screenX = anchorU,
            screenY = anchorV,
            anchorU = anchorU,
            anchorV = anchorV,
            relativeDepth = depthEst.relativeDepth01,
            estimatedDistance = depthEst.metricDistanceUnits ?: planarCatalogDist,
            targetBearingRad = depthEst.worldBearingRad,
            visibility = if (standPlan.scaleSource == GatherScaleSource.PRIOR_MEMORY && anchorU == null) {
                GatherVisibility.MEMORY_ONLY
            } else vis,
            occlusionRatio = if (anchorU != null) 0f else 1f,
            accessibility = standPlan.accessibility,
            confidence = conf,
            positionUncertainty = standPlan.error95Units,
            yawErrorRad = if (f.headingObserved) 0.08f else 0.35f,
            scaleSource = standPlan.scaleSource,
            ambiguousIdentity = isAmbiguous,
            observationTimestampMs = nowMonoMs,
            validUntilTimestampMs = nowMonoMs + ttlMs,
            originX = playerPos.x,
            originY = playerPos.y,
            targetOffsetX = depthEst.targetOffsetFromPlayerX,
            targetOffsetY = depthEst.targetOffsetFromPlayerY,
            standOffsetX = standPlan.standOffsetFromOriginX,
            standOffsetY = standPlan.standOffsetFromOriginY,
            localWaypointOffsetX = standPlan.localWaypointOffsetX,
            localWaypointOffsetY = standPlan.localWaypointOffsetY,
            recommendedApproachDirectionRad = standPlan.approachBearingRad,
            obstacleBoundaryUnits = standPlan.obstacleBoundaryUnits,
            safeCorridorLength = standPlan.corridorLengthUnits,
            safeCorridorHalfWidth = standPlan.corridorHalfWidthUnits,
            interactionProbability = if (planarCatalogDist <= 3.5f) 0.80f else 0.35f,
            failedApproaches = route.flankAttempts,
            leaseId = sessionKey,
            frameSeq = frameSeq
        )
        spatialMemory?.cacheShortTermTrack(target)
        return target to inferUs
    }

    private fun recordPromptReadySnapshot(
        b: Bitmap,
        node: GatherNode,
        pos: NavPoint,
        f: GenshinFrameFeatures,
        heading: Double,
        nowMonoMs: Long,
        ncc: Float,
        promptRow: Float?,
        promptLabel: String
    ) {
        val neighborsCount = route.sameMaterialNeighborsCount(node)
        val isAmbiguous = neighborsCount > 1
        val seq = ++frameSeq
        val ground = !isAmbiguous && VisualTargetTracker.isGroundStandMaterial(node.material) &&
            PlayerPosture.fromFeatures(f) == PlayerPosture.GROUNDED && ncc >= .75f && f.headingObserved
        val tgt = GatherSpatialTarget(
            trackId = trackSeq,
            materialId = node.material.hashCode(),
            materialName = node.material,
            nodeId = if (isAmbiguous) null else node.id,
            mapId = node.pos.mapId,
            layerId = node.pos.layer,
            worldX = node.pos.x,
            worldY = node.pos.y,
            heightRelation = if (ground) GatherHeightRelation.SAME_LEVEL else GatherHeightRelation.UNKNOWN,
            attachmentType = if (ground) GatherAttachmentType.GROUND else GatherAttachmentType.UNKNOWN,
            estimatedDistance = pos.distanceTo(node.pos),
            targetBearingRad = heading,
            visibility = if (isAmbiguous) GatherVisibility.AMBIGUOUS else GatherVisibility.VISIBLE,
            accessibility = if (ground) GatherAccessibility.DIRECT_WALK else GatherAccessibility.UNKNOWN,
            confidence = 0.94f,
            positionUncertainty = if (isAmbiguous) Float.MAX_VALUE else 0.85f,
            yawErrorRad = 0.05f,
            scaleSource = if (ground) GatherScaleSource.MINIMAP_PARALLAX else GatherScaleSource.UNSCALED_RELATIVE,
            ambiguousIdentity = isAmbiguous,
            observationTimestampMs = nowMonoMs,
            validUntilTimestampMs = nowMonoMs + 900L,
            originX = pos.x,
            originY = pos.y,
            targetOffsetX = if (ground) node.pos.x - pos.x else null,
            targetOffsetY = if (ground) node.pos.y - pos.y else null,
            standOffsetX = if (ground) 0f else null,
            standOffsetY = if (ground) 0f else null,
            interactionProbability = 0.98f,
            leaseId = sessionKey,
            frameSeq = seq
        )
        val obs = buildObservation(seq, nowMonoMs, pos, ncc, heading, f, promptRow, promptLabel, true, neighborsCount, tgt, 0L, false)
        pendingReplayObs = obs
        pendingReplayTarget = tgt
        spatialReplayLogger?.record(
            session = sessionKey,
            obs = obs,
            target = tgt,
            action = GatherSpatialReplayLogger.ActionOutcomeRecord(
                lx = 0f,
                ly = 0f,
                rx = 0f,
                durationMs = 0L,
                postPos = pos,
                promptAppeared = true,
                pressedInteract = false, // before OCR baseline, age check and actual X press
                receiptDelta = null,
                schedulerState = GatherPerceptionScheduler.State.INTERACT.name,
                controlMode = controlMode
            ),
            frameBitmap = b
        )
    }

    private fun buildObservation(
        seq: Long,
        nowMonoMs: Long,
        playerPos: NavPoint,
        ncc: Float,
        heading: Double,
        f: GenshinFrameFeatures,
        promptRow: Float?,
        promptLabel: String,
        promptMatches: Boolean,
        neighborsCount: Int,
        target: GatherSpatialTarget?,
        inferMs: Long,
        usedModel: Boolean
    ): GatherSpatialObservation = GatherSpatialObservation(
        leaseId = sessionKey,
        frameSeq = seq,
        observedAtMonoMs = nowMonoMs,
        wallTimeMs = System.currentTimeMillis(),
        playerPos = playerPos,
        minimapNcc = ncc,
        headingObserved = f.headingObserved,
        playerHeadingRad = heading,
        cameraYawRad = heading,
        cameraPitchEst = f.v8.cnnGroundWalkable - f.upperWallRatio,
        posture = PlayerPosture.fromFeatures(f),
        hpRatio = 1f,
        staminaRatio = f.staminaRatio,
        motionFlow = f.motionFlow,
        clearCenter = f.clearCenter,
        upperWallRatio = f.upperWallRatio,
        lowerDropoffRisk = f.lowerDropoffRisk,
        waterAheadRisk = f.v7.cnnWaterAheadRisk,
        cnnDropoffRisk = f.v8.cnnDropoffRisk,
        cnnGroundWalkable = f.v8.cnnGroundWalkable,
        promptRowY = promptRow,
        promptLabel = promptLabel,
        promptMatchesTarget = promptMatches,
        activeTarget = target,
        nearbySameMaterialCount = neighborsCount,
        modelInferMs = inferMs,
        usedSpatialModel = usedModel
    )
}

internal object GatherPrompt {
    // On Xbox, the blue X is immediately left of the selected row. Stacked items shift it vertically.
    fun selectedRow(b: Bitmap): Float? {
        val h = b.height
        if (h < 200 || b.width < h) return null
        val cx = b.width/2 + (h*.084f).roundToInt()
        val r = max(4, (h*.015f).roundToInt())
        var bestY: Int? = null
        var bestScore = 0L
        for (cy in (h*.35f).toInt()..(h*.65f).toInt() step max(1,r/3)) {
            var blue = 0
            var dark = 0
            for (v in -r..r step 2) for (u in -r..r step 2) {
                val c = b.getPixel(cx+u, cy+v)
                val red = c shr 16 and 255
                val g = c shr 8 and 255
                val z = c and 255
                if (z > 118 && z - red > 58 && z - g > 17 && g > 55) blue++
                if (maxOf(red,g,z)<110) dark++
            }
            if (blue < r*r*.045f || dark <= r*r*.35f) continue
            // The white triangular cursor distinguishes a selected item from blue scenery.
            var cursor = 0
            for (dy in -r/2..r/2) for (dx in r*16/9..r*22/9) {
                val c = b.getPixel(cx+dx, cy+dy)
                if (minOf(c shr 16 and 255, c shr 8 and 255, c and 255) > 175) cursor++
            }
            val score = dark.toLong()*blue*cursor
            if (cursor >= r*r*.06f && score > bestScore) {
                bestY = cy
                bestScore = score
            }
        }
        return bestY?.toFloat()?.div(h)
    }
}
