package com.teyvat.companion.core.shizuku

import com.teyvat.companion.core.agent.ControlLeaseManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Unit regression suite for calibrated movement prediction, delayed-fix Kalman fusion,
 * safety corridor verification, quintic/C² Hermite trajectory generation, left-stick steering,
 * and atomic watchdog cancellation (Cases 01–16, 25, 28, 31 of Section 14).
 */
class GatherMotionControlTest {
    @Test
    fun translucentWelkinRequiresBothLines() {
        assertTrue(matchesWelkinLines("点击领取今日空月祝福奖励", "剩余15天"))
        assertFalse(matchesWelkinLines("点击领取今日空月祝福奖励", ""))
        assertFalse(matchesWelkinLines("点击购买空月祝福", "剩余15天"))
        assertFalse(matchesWelkinLines("领取今日空月祝福奖励", "剩余时间"))
        assertFalse(matchesWelkinLines("点击领取今曰空月祝福奖励", "剩余15天"))
        assertTrue(matchesWelkinLines("点击领取今曰空月祝福奖励", "剩余I5天", true))
        assertFalse(matchesWelkinLines("点击领取今日空月祝福奖励", "剩余天", true))
        assertFalse(matchesWelkinLines("购买领取今日空月祝福奖励", "剩余15天", true))
    }

    @Test
    fun shadowPeakRejectsFlatWeakInvalidAndOffCenterPeaks() {
        assertNull(nccPeakOffset(.7f, .74f, .6f))
        assertNull(nccPeakOffset(.899f, .9f, .899f))
        assertNull(nccPeakOffset(.91f, .9f, .85f))
        assertNull(nccPeakOffset(-1f, .9f, .85f))
        assertNull(nccPeakOffset(.7f, Float.NaN, .6f))
        assertEquals(.25f, nccPeakOffset(.75f, .9f, .85f)!!, 1e-5f)
        assertEquals(-.25f, nccPeakOffset(.85f, .9f, .75f)!!, 1e-5f)
    }

    @Test
    fun shadowResidualUsesPreUpdatePredictionAndLeavesFilterUnchanged() {
        fun measure(peak: NavPoint?): GatherPositionFilter.FusionResult {
            val filter = GatherPositionFilter(GatherMotionPredictor(loadAssetCalibration()))
            val s = filter.reset(NavPoint(100f, 200f), 0.0, 1_000L)
            return filter.fuseMinimapFix(s, NavPoint(104f, 200f), .9f, true, 0.0, 1_100L, 1_200L, peak)
        }
        val baseline = measure(null)
        val result = measure(NavPoint(103f, 200f))
        assertEquals(4f, result.residualUnits, .001f)
        assertEquals(3f, result.peakResidual!!, .001f)
        assertEquals(baseline, result.copy(peakResidual = null))
    }


    private class RecordingGamepad(var acceptWrites: Boolean = true) : ShizukuExecutor {
        data class StickCmd(val lx: Float, val ly: Float, val rx: Float, val buttons: Int)

        override val status: StateFlow<ShizukuStatus> = MutableStateFlow(
            ShizukuStatus(ShizukuAvailability.READY_ADB, 2000, 13, true)
        )
        val commands = mutableListOf<StickCmd>()
        var resetCount = 0
        var lastLx = 0f
        var lastLy = 0f
        var lastRx = 0f

        override fun refreshStatus(): ShizukuStatus = status.value
        override fun requestPermission(): Boolean = true
        override fun openShizukuApp(): Boolean = true
        override suspend fun execShell(command: String, timeoutMs: Long): ShellResult = ShellResult(0)
        override suspend fun readTextFile(path: String, maxBytes: Int): String = ""
        override suspend fun listDir(path: String): List<RemoteFileEntry> = emptyList()
        override suspend fun copyFile(srcPath: String, dstPath: String): Boolean = true

        override suspend fun gamepadSetState(
            lx: Float, ly: Float, rx: Float, ry: Float, lt: Float, rt: Float, dpad: Int, buttonsMask: Int
        ): Boolean {
            if (!acceptWrites) return false
            lastLx = lx
            lastLy = ly
            lastRx = rx
            commands.add(StickCmd(lx, ly, rx, buttonsMask))
            return true
        }

        override suspend fun gamepadReset(): Boolean {
            resetCount++
            lastLx = 0f
            lastLy = 0f
            lastRx = 0f
            return true
        }
    }

    private fun loadAssetCalibration(): GatherMotionCalibration {
        val f = File("src/main/assets/models/motion_calibration_v1.json").takeIf { it.isFile }
            ?: File("app/src/main/assets/models/motion_calibration_v1.json")
        return if (f.isFile) GatherMotionCalibration.fromJson(f.readText()) else GatherMotionCalibration()
    }

    private fun makeVerifiedGroundTarget(
        standX: Float,
        standY: Float,
        nowMonoMs: Long = 1_000L,
        ttlMs: Long = 1_600L,
        clearLen: Float = 12f,
        halfWidth: Float = 2.4f,
        err95: Float = 0.75f,
        yawErr: Float = 0.05f,
        leaseId: String = "lease-1"
    ): GatherSpatialTarget = GatherSpatialTarget(
        trackId = 1,
        materialId = 101,
        materialName = "风车菊",
        nodeId = 11061,
        worldX = standX + 1.55f,
        worldY = standY,
        heightRelation = GatherHeightRelation.SAME_LEVEL,
        attachmentType = GatherAttachmentType.GROUND,
        anchorU = 0.52f,
        anchorV = 0.64f,
        relativeDepth = 0.35f,
        estimatedDistance = hypot(standX, standY) + 1.55f,
        visibility = GatherVisibility.VISIBLE,
        accessibility = GatherAccessibility.DIRECT_WALK,
        confidence = 0.88f,
        positionUncertainty = err95,
        yawErrorRad = yawErr,
        scaleSource = GatherScaleSource.MINIMAP_PARALLAX,
        ambiguousIdentity = false,
        observationTimestampMs = nowMonoMs,
        validUntilTimestampMs = nowMonoMs + ttlMs,
        originX = 0f,
        originY = 0f,
        targetOffsetX = standX + 1.55f,
        targetOffsetY = standY,
        standOffsetX = standX,
        standOffsetY = standY,
        obstacleBoundaryUnits = clearLen + 1f,
        safeCorridorLength = clearLen,
        safeCorridorHalfWidth = halfWidth,
        leaseId = leaseId,
        frameSeq = 1L
    )

    @Test
    fun test01_zeroDistanceProducesNoTrajectoryAndChecksPrompt() {
        val calib = loadAssetCalibration()
        val corridor = GatherSafetyCorridor(calib)
        val motion = GatherMotionState(positionX = 0f, positionY = 0f, positionVariance = 0.25f, updatedAtMonoMs = 1_000L)
        val target = makeVerifiedGroundTarget(standX = 0f, standY = 0f)
        val eval = corridor.evaluate(motion, target, "lease-1", 1_000L)
        assertEquals(GatherSafetyCorridor.DecisionType.AT_STAND_CHECK_PROMPT, eval.decision)
        assertEquals(0f, eval.executableLengthUnits, 1e-4f)
        assertNull(GatherTrajectoryPlanner(calib).planSegment("lease-1", motion, NavPoint(0f, 0f), 0f, 250L, 1_000L))
    }

    @Test
    fun test02_subZeroPointTwoDistanceRefusesMovement() {
        val calib = loadAssetCalibration()
        val planner = GatherTrajectoryPlanner(calib)
        val motion = GatherMotionState(positionX = 0f, positionY = 0f, positionVariance = 0.25f, updatedAtMonoMs = 1_000L)
        assertNull(planner.planSegment("lease-1", motion, NavPoint(0.15f, 0.05f), 0.16f, 260L, 1_000L))
    }

    @Test
    fun test03_largeDistanceClampedToSafeSegmentAndTtl() {
        val calib = loadAssetCalibration()
        val corridor = GatherSafetyCorridor(calib)
        val motion = GatherMotionState(positionX = 0f, positionY = 0f, positionVariance = 0.20f, updatedAtMonoMs = 1_000L)
        val target = makeVerifiedGroundTarget(standX = 18.0f, standY = 0f, clearLen = 15.0f, ttlMs = 950L)
        val eval = corridor.evaluate(motion, target, "lease-1", 1_000L)
        assertEquals(GatherSafetyCorridor.DecisionType.ALLOW_SEGMENT, eval.decision)
        assertTrue("Segment must be clamped well below 18u: ${eval.executableLengthUnits}", eval.executableLengthUnits in 0.45f..6.5f)
        assertTrue(1_000L + eval.plannedDurationMs <= target.validUntilTimestampMs)
    }

    @Test
    fun test04_angleWrapBoundaryTakesShortestArcAcrossPi() {
        val nearPosPi = PI - 0.08
        val nearNegPi = -PI + 0.07
        val diff = GatherMotionState.shortestAngleDiffRad(nearPosPi, nearNegPi)
        assertEquals(0.15, diff, 1e-6)
        val revDiff = GatherMotionState.shortestAngleDiffRad(nearNegPi, nearPosPi)
        assertEquals(-0.15, revDiff, 1e-6)
    }

    @Test
    fun test05_sharpDirectionErrorOrOrthogonalYawStopsToReobserve() {
        val calib = loadAssetCalibration()
        val corridor = GatherSafetyCorridor(calib)
        val motion = GatherMotionState(positionX = 0f, positionY = 0f, cameraYawRad = 0.0, positionVariance = 0.25f)
        // Behind camera > 115 deg
        val behind = makeVerifiedGroundTarget(standX = -6.0f, standY = 1.0f)
        assertEquals(GatherSafetyCorridor.DecisionType.STOP_REOBSERVE, corridor.evaluate(motion, behind, "lease-1", 1_000L).decision)
        // Orthogonal yaw uncertainty >= PI/2
        val uncertainYaw = makeVerifiedGroundTarget(standX = 6.0f, standY = 0f, yawErr = (PI / 2.0 + 0.05).toFloat())
        assertEquals(GatherSafetyCorridor.DecisionType.STOP_REOBSERVE, corridor.evaluate(motion, uncertainYaw, "lease-1", 1_000L).decision)
    }

    @Test
    fun test06_stickDeadzoneCompensationAndSubThresholdZeroing() {
        val calib = loadAssetCalibration()
        assertEquals(0f, calib.steadySpeedUnitsPerSec(0.10f, -0.10f), 1e-4f)
        assertEquals(0f, calib.speedToStickMagnitude(0.05f), 1e-4f)
        val activeMag = calib.speedToStickMagnitude(2.5f)
        assertTrue("Active speed must clear stickDeadzone=${calib.stickDeadzone}: $activeMag", activeMag > calib.stickDeadzone)
    }

    @Test
    fun test07_quinticMinimumJerkEndpointVelocityAndPeakSpeed() {
        val calib = loadAssetCalibration()
        val planner = GatherTrajectoryPlanner(calib)
        val motion = GatherMotionState(positionX = 0f, positionY = 0f, actualSpeed = 0f, cameraYawRad = 0.0)
        val traj = checkNotNull(planner.planSegment("lease-1", motion, NavPoint(3.2f, 0f), 3.2f, 480L, 1_000L, continueAfterSegment = false))
        val sStart = traj.sampleAt(1_000L, 0.0)
        val sMid = traj.sampleAt(1_240L, 0.0)
        val sEnd = traj.sampleAt(1_480L, 0.0)
        assertEquals(0f, sStart.speedUnitsPerSec, 1e-3f)
        assertEquals(0f, sEnd.speedUnitsPerSec, 1e-3f)
        assertEquals(0f, sEnd.lx, 1e-4f)
        assertEquals(0f, sEnd.ly, 1e-4f)
        val expectedPeak = 1.875f * 3.2f / 0.48f
        assertEquals(expectedPeak.coerceAtMost(calib.maxWalkRunSpeed), sMid.speedUnitsPerSec, 0.35f)
    }

    @Test
    fun test08_continuousTrajectoryHandoffPreservesNonZeroVelocity() {
        val calib = loadAssetCalibration()
        val planner = GatherTrajectoryPlanner(calib)
        val moving = GatherMotionState(
            positionX = 1.0f,
            positionY = 0f,
            predictedX = 1.0f,
            predictedY = 0f,
            headingRad = 0.0,
            cameraYawRad = 0.0,
            actualSpeed = 5.0f
        )
        val traj = checkNotNull(
            planner.planSegment(
                leaseId = "lease-1",
                motion = moving,
                goalWorldPos = NavPoint(8.0f, 0f),
                segmentLengthUnits = 3.5f,
                durationMs = 420L,
                nowMonoMs = 2_000L,
                continueAfterSegment = true
            )
        )
        assertTrue("Initial speed should preserve forward momentum: ${traj.initialSpeed}", traj.initialSpeed > 2.0f)
        assertTrue("Terminal speed should stay non-zero when continuing: ${traj.terminalSpeed}", traj.terminalSpeed > 1.5f)
    }

    @Test
    fun test09_minimapSuddenJumpOutlierRejectedWithoutCorruptingPrediction() {
        val predictor = GatherMotionPredictor(loadAssetCalibration())
        val filter = GatherPositionFilter(predictor)
        val s0 = filter.reset(NavPoint(100f, 200f), 0.0, 1_000L, ncc = 0.88f)
        // Impossible 95-unit jump in 200ms
        val jump = filter.fuseMinimapFix(s0, NavPoint(195f, 200f), ncc = 0.78f, headingObserved = true, measuredYawRad = 0.0, captureMonoMs = 1_150L, nowMonoMs = 1_200L)
        assertFalse(jump.accepted)
        assertTrue(jump.outlierRejected)
        assertEquals(100f, jump.state.predictedX, 1e-3f)
        assertTrue(jump.state.positionVariance > s0.positionVariance)
    }

    @Test
    fun test10_shortMinimapLossDeadReckoningAndRetroactiveFixReplay() {
        val calib = loadAssetCalibration()
        val predictor = GatherMotionPredictor(calib)
        val filter = GatherPositionFilter(predictor)
        var state = filter.reset(NavPoint(0f, 0f), 0.0, 1_000L, ncc = 0.85f)
        // Move East (yaw = 0, forward stick ly = -1 => theta = 0 + atan2(0, 1) = 0 => +X East)
        state = predictor.integrateConfirmedInput(state, lx = 0f, ly = -0.80f, rx = 0f, sprint = false, startMonoMs = 1_000L, endMonoMs = 1_250L)
        filter.recordPredictedState(state)
        state = predictor.integrateConfirmedInput(state, lx = 0f, ly = -0.80f, rx = 0f, sprint = false, startMonoMs = 1_250L, endMonoMs = 1_500L)
        filter.recordPredictedState(state)
        assertTrue("Predicted X should advance East: ${state.predictedX}", state.predictedX > 1.5f)

        // Weak NCC frame during short unlock is rejected without overwriting predicted progress
        val weak = filter.fuseMinimapFix(state, NavPoint(0f, 0f), ncc = 0.30f, headingObserved = false, measuredYawRad = 0.0, captureMonoMs = 1_300L, nowMonoMs = 1_500L)
        assertFalse(weak.accepted)

        // Delayed high-NCC fix captured at t=1250ms arrives at t=1500ms -> fuses at t=1250ms AND replays (1250..1500] input!
        val anchorAt1250 = state.predictedX * 0.5f
        val fused = filter.fuseMinimapFix(state, NavPoint(anchorAt1250 + 0.4f, 0f), ncc = 0.86f, headingObserved = true, measuredYawRad = 0.0, captureMonoMs = 1_250L, nowMonoMs = 1_500L)
        assertTrue(fused.accepted)
        assertTrue("Retroactive replay must advance beyond capture-time fix (${anchorAt1250 + 0.4f}): ${fused.state.predictedX}",
            fused.state.predictedX > anchorAt1250 + 0.5f)
    }

    @Test
    fun test11_expiredVisualObservationTriggersReobserveAndBlocksCorridor() {
        val calib = loadAssetCalibration()
        val corridor = GatherSafetyCorridor(calib)
        val motion = GatherMotionState(positionX = 0f, positionY = 0f, positionVariance = 0.25f)
        val target = makeVerifiedGroundTarget(standX = 5.0f, standY = 0f, nowMonoMs = 1_000L, ttlMs = 600L)
        assertFalse(target.canDriveGroundPrediction(1_650L, "lease-1"))
        assertEquals(GatherSafetyCorridor.DecisionType.STOP_REOBSERVE, corridor.evaluate(motion, target, "lease-1", 1_650L).decision)
    }

    @Test
    fun test12_staleCapturedFrameTriggersWatchdogCutoff() = runBlocking {
        val calib = loadAssetCalibration()
        val predictor = GatherMotionPredictor(calib)
        val watchdog = GatherMotionWatchdog(maxSegmentDurationMs = 550L, maxFrameAgeMs = 800L)
        var fakeClock = 2_000L
        val controller = GatherSmoothController(predictor, watchdog, tickIntervalMs = 20L, monoClockMs = { fakeClock })
        val motion = GatherMotionState(positionX = 0f, positionY = 0f, positionVariance = 0.25f)
        val traj = checkNotNull(GatherTrajectoryPlanner(calib).planSegment("lease-1", motion, NavPoint(4f, 0f), 3.0f, 360L, fakeClock))
        val pad = RecordingGamepad()
        // Frame was captured at t=1000ms (age 1000ms > maxFrameAgeMs 800ms) -> immediate cutoff!
        val rep = controller.executeTrajectory(pad, traj, motion, frameObservedMonoMs = 1_000L)
        assertEquals(GatherSmoothController.ExecutionStatus.WATCHDOG_CUTOFF, rep.status)
        assertEquals(0, rep.gamepadWrites)
        assertTrue(pad.resetCount >= 1)
    }

    @Test
    fun test13_midSegmentCancellationImmediatelyStopsAndNeutralizes() = runBlocking {
        val calib = loadAssetCalibration()
        val predictor = GatherMotionPredictor(calib)
        val watchdog = GatherMotionWatchdog()
        val controller = GatherSmoothController(predictor, watchdog, tickIntervalMs = 20L)
        val now = System.nanoTime() / 1_000_000L
        val motion = GatherMotionState(positionX = 0f, positionY = 0f, positionVariance = 0.25f)
        val traj = checkNotNull(GatherTrajectoryPlanner(calib).planSegment("lease-1", motion, NavPoint(5f, 0f), 3.5f, 450L, now))
        val pad = RecordingGamepad()
        val job = launch {
            controller.executeTrajectory(pad, traj, motion, frameObservedMonoMs = now)
        }
        delay(55L)
        watchdog.cancelActiveSegment()
        job.join()
        assertEquals(0f, pad.lastLx, 1e-4f)
        assertEquals(0f, pad.lastLy, 1e-4f)
        assertTrue(pad.resetCount >= 1)
    }

    @Test
    fun test14_leasePreemptionAbortsTrajectoryAndResetsGamepad() = runBlocking {
        val leaseMgr = ControlLeaseManager()
        val lease1 = leaseMgr.acquire("Brain", "gather-1")
        val calib = loadAssetCalibration()
        val predictor = GatherMotionPredictor(calib)
        val watchdog = GatherMotionWatchdog(leaseMgr)
        val controller = GatherSmoothController(predictor, watchdog, tickIntervalMs = 20L)
        val now = System.nanoTime() / 1_000_000L
        val motion = GatherMotionState(positionX = 0f, positionY = 0f, positionVariance = 0.25f)
        val traj = checkNotNull(GatherTrajectoryPlanner(calib).planSegment(lease1.leaseId, motion, NavPoint(5f, 0f), 3.5f, 450L, now))
        val pad = RecordingGamepad()
        // Preempt lease before execution
        leaseMgr.acquire("Combat", "preempt")
        val rep = controller.executeTrajectory(pad, traj, motion, frameObservedMonoMs = now, lease = lease1)
        assertEquals(GatherSmoothController.ExecutionStatus.WATCHDOG_CUTOFF, rep.status)
        assertEquals(0, rep.gamepadWrites)
        assertEquals(0f, pad.lastLy, 1e-4f)
    }

    @Test
    fun test15_foregroundLossOrWriteRejectionAbortsAndResets() = runBlocking {
        val calib = loadAssetCalibration()
        val predictor = GatherMotionPredictor(calib)
        val controller = GatherSmoothController(predictor, GatherMotionWatchdog(), tickIntervalMs = 15L)
        val now = System.nanoTime() / 1_000_000L
        val motion = GatherMotionState(positionX = 0f, positionY = 0f, positionVariance = 0.25f)
        val traj = checkNotNull(GatherTrajectoryPlanner(calib).planSegment("lease-1", motion, NavPoint(4f, 0f), 3.0f, 320L, now))
        val pad = RecordingGamepad(acceptWrites = false)
        val rep = controller.executeTrajectory(pad, traj, motion, frameObservedMonoMs = now)
        assertEquals(GatherSmoothController.ExecutionStatus.WRITE_REJECTED, rep.status)
        assertTrue(pad.resetCount >= 1)
    }

    @Test
    fun test16_earlyPickupPromptInterruptsTrajectoryImmediately() = runBlocking {
        val calib = loadAssetCalibration()
        val predictor = GatherMotionPredictor(calib)
        var calls = 0
        val controller = GatherSmoothController(predictor, GatherMotionWatchdog(), tickIntervalMs = 15L)
        val now = System.nanoTime() / 1_000_000L
        val motion = GatherMotionState(positionX = 0f, positionY = 0f, positionVariance = 0.25f)
        val traj = checkNotNull(GatherTrajectoryPlanner(calib).planSegment("lease-1", motion, NavPoint(5f, 0f), 3.5f, 450L, now))
        val pad = RecordingGamepad()
        val rep = controller.executeTrajectory(pad, traj, motion, frameObservedMonoMs = now, shouldInterrupt = { ++calls >= 2 })
        assertEquals(GatherSmoothController.ExecutionStatus.INTERRUPTED_EARLY, rep.status)
        assertEquals(0f, pad.lastLx, 1e-4f)
        assertEquals(0f, pad.lastLy, 1e-4f)
    }

    @Test
    fun test25_finishAndCancellationAlwaysLeaveGamepadNeutral() = runBlocking {
        val calib = loadAssetCalibration()
        val predictor = GatherMotionPredictor(calib)
        val controller = GatherSmoothController(predictor, GatherMotionWatchdog(), tickIntervalMs = 20L)
        val now = System.nanoTime() / 1_000_000L
        val motion = GatherMotionState(positionX = 0f, positionY = 0f, positionVariance = 0.25f)
        val traj = checkNotNull(GatherTrajectoryPlanner(calib).planSegment("lease-1", motion, NavPoint(5f, 0f), 3.5f, 480L, now))
        val pad = RecordingGamepad()
        var caughtCancel = false
        val job = launch {
            try {
                controller.executeTrajectory(pad, traj, motion, frameObservedMonoMs = now)
            } catch (_: CancellationException) {
                caughtCancel = true
                throw CancellationException("test cancel")
            }
        }
        delay(45L)
        job.cancelAndJoin()
        assertTrue(caughtCancel)
        assertEquals(0f, pad.lastLx, 1e-4f)
        assertEquals(0f, pad.lastLy, 1e-4f)
        assertEquals(0f, pad.lastRx, 1e-4f)
        assertTrue(pad.resetCount >= 1)
    }

    @Test
    fun test28_growingPredictionVarianceExceedsCorridorMarginAndStops() {
        val calib = loadAssetCalibration()
        val predictor = GatherMotionPredictor(calib)
        val corridor = GatherSafetyCorridor(calib)
        var state = GatherMotionState(positionX = 0f, positionY = 0f, positionVariance = 0.30f, updatedAtMonoMs = 1_000L)
        // Integrate multiple blind segments without minimap fixes -> variance grows past corridor half-width!
        for (k in 0 until 8) {
            val t0 = 1_000L + k * 450L
            state = predictor.integrateConfirmedInput(state, lx = 0.5f, ly = -0.8f, rx = 0.4f, sprint = false, startMonoMs = t0, endMonoMs = t0 + 450L)
        }
        val target = makeVerifiedGroundTarget(standX = state.predictedX + 3.0f, standY = state.predictedY, nowMonoMs = 4_600L, halfWidth = 1.9f)
        val eval = corridor.evaluate(state, target, "lease-1", 4_600L)
        assertNotEquals(GatherSafetyCorridor.DecisionType.ALLOW_SEGMENT, eval.decision)
    }

    @Test
    fun test31_leftStickFirstSteeringSuppressesCameraTurnAndCutsOffSpin() {
        val calib = loadAssetCalibration()
        val planner = GatherTrajectoryPlanner(calib)
        val motion = GatherMotionState(positionX = 0f, positionY = 0f, cameraYawRad = 0.0)
        // 30-deg diagonal target lies comfortably inside horizontal FOV -> rx MUST remain 0f!
        val diagTraj = checkNotNull(planner.planSegment("lease-1", motion, NavPoint(4.0f, 2.2f), 3.0f, 350L, 1_000L))
        assertEquals(0f, diagTraj.cameraYawCommand, 1e-4f)
        val mid = diagTraj.sampleAt(1_175L, 0.0)
        assertTrue("Left stick lx must steer right without turning camera: ${mid.lx}", mid.lx > 0.15f)
        assertTrue("Left stick ly must drive forward: ${mid.ly}", mid.ly < -0.25f)

        // Repeated large rear turns at the exact same spot accumulate >= 300 deg and get cut off to rx=0f!
        var lastCmd = 1f
        for (step in 0 until 8) {
            val yaw = step * Math.toRadians(65.0)
            val m = GatherMotionState(positionX = 0f, positionY = 0f, cameraYawRad = yaw)
            val behindGoal = NavPoint(
                (-4.0 * kotlin.math.cos(yaw)).toFloat(),
                (-4.0 * kotlin.math.sin(yaw)).toFloat()
            )
            val tr = checkNotNull(planner.planSegment("lease-1", m, behindGoal, 2.0f, 300L, 2_000L + step * 600L, forceCameraObserve = true))
            lastCmd = abs(tr.cameraYawCommand)
        }
        assertEquals("Spin guard must cut off camera yaw command after >=300 deg in place", 0f, lastCmd, 1e-4f)
    }
}
