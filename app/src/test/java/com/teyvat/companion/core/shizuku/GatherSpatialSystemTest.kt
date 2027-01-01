package com.teyvat.companion.core.shizuku

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.math.abs

/**
 * Unit regression suite for 3D spatial target estimation, event-driven perception scheduling,
 * persistent spatial memory isolation/downgrade, ambiguity & statue-climb guards, graceful
 * model fallback, and Colab PyTorch <-> Kotlin FP32/FP16/INT8 numerical parity
 * (Cases 17–24, 26, 27, 29, 30, 32 of Section 14).
 */
class GatherSpatialSystemTest {
    @Test
    fun groundStandRequiresKnownGroundMaterialEvenAfterReceipt() {
        assertTrue(VisualTargetTracker.isGroundStandMaterial("甜甜花"))
        for (material in listOf("慕风蘑菇", "鸟蛋", "苹果", "未知材料")) {
            assertFalse(VisualTargetTracker.isGroundStandMaterial(material))
        }
    }


    private fun tempFile(prefix: String, suffix: String): File =
        Files.createTempFile(prefix, suffix).toFile().also { it.deleteOnExit() }

    private fun baseObs(
        frameSeq: Long = 1L,
        monoMs: Long = 2_000L,
        pos: NavPoint = NavPoint(500f, 390f),
        ncc: Float = 0.86f,
        yawRad: Double = 0.0,
        posture: PlayerPosture = PlayerPosture.GROUNDED,
        dropoff: Float = 0.02f,
        water: Float = 0.02f,
        neighbors: Int = 1
    ) = GatherSpatialObservation(
        leaseId = "lease-test",
        frameSeq = frameSeq,
        observedAtMonoMs = monoMs,
        wallTimeMs = 1_700_000_000_000L,
        playerPos = pos,
        minimapNcc = ncc,
        headingObserved = true,
        playerHeadingRad = yawRad,
        cameraYawRad = yawRad,
        cameraPitchEst = 0.25f,
        posture = posture,
        hpRatio = 1f,
        staminaRatio = 0.95f,
        motionFlow = 0.4f,
        clearCenter = 0.82f,
        upperWallRatio = 0.12f,
        lowerDropoffRisk = dropoff,
        waterAheadRisk = water,
        cnnDropoffRisk = dropoff,
        cnnGroundWalkable = 0.85f,
        promptRowY = null,
        promptLabel = "",
        promptMatchesTarget = false,
        activeTarget = null,
        nearbySameMaterialCount = neighbors
    )

    private fun verifiedTarget(
        nodeId: Int? = 11061,
        standDx: Float = 5.0f,
        standDy: Float = 0.0f,
        origin: NavPoint = NavPoint(500f, 390f),
        monoMs: Long = 2_000L,
        ttlMs: Long = 1_400L,
        vis: GatherVisibility = GatherVisibility.VISIBLE,
        ambiguous: Boolean = false
    ) = GatherSpatialTarget(
        trackId = 1,
        materialId = 1,
        materialName = "风车菊",
        nodeId = nodeId,
        worldX = origin.x + standDx + 1.55f,
        worldY = origin.y + standDy,
        heightRelation = GatherHeightRelation.SAME_LEVEL,
        attachmentType = GatherAttachmentType.GROUND,
        anchorU = 0.50f,
        anchorV = 0.64f,
        relativeDepth = 0.35f,
        estimatedDistance = standDx + 1.55f,
        visibility = vis,
        accessibility = GatherAccessibility.DIRECT_WALK,
        confidence = 0.86f,
        positionUncertainty = 0.80f,
        yawErrorRad = 0.06f,
        scaleSource = GatherScaleSource.MINIMAP_PARALLAX,
        ambiguousIdentity = ambiguous,
        observationTimestampMs = monoMs,
        validUntilTimestampMs = monoMs + ttlMs,
        originX = origin.x,
        originY = origin.y,
        targetOffsetX = standDx + 1.55f,
        targetOffsetY = standDy,
        standOffsetX = standDx,
        standOffsetY = standDy,
        obstacleBoundaryUnits = 10f,
        safeCorridorLength = 9f,
        safeCorridorHalfWidth = 2.2f,
        leaseId = "lease-test",
        frameSeq = 1L
    )

    @Test
    fun shadowCanProposeOnlyFreshSchedulerApprovedGroundSegments() {
        val yes = GatherPerceptionScheduler.Decision(
            GatherPerceptionScheduler.State.PREDICT, false,
            GatherPerceptionScheduler.ReobserveReason.NONE, true, null)
        val shadow = GatherControlMode.SPATIAL_SHADOW
        val target = verifiedTarget()
        assertTrue(yes.permitsPlan(shadow, baseObs(), target, 2150L))
        assertFalse(yes.permitsPlan(GatherControlMode.LEGACY, baseObs(), target, 2150L))
        for (mode in GatherControlMode.entries) {
            for (unsafe in listOf(baseObs(neighbors = 2), baseObs(dropoff = .6f),
                baseObs(posture = PlayerPosture.CLIMBING), baseObs(water = .5f),
                baseObs().copy(headingObserved = false), baseObs().copy(promptMatchesTarget = true))) {
                assertFalse(yes.permitsPlan(mode, unsafe, target, 2150L))
            }
            assertFalse(yes.copy(allowSmoothPrediction = false).permitsPlan(mode, baseObs(), target, 2150L))
            assertFalse(yes.permitsPlan(mode, baseObs(), target, 2750L))
            assertFalse(yes.permitsPlan(mode, baseObs(), target.copy(validUntilTimestampMs = 2100), 2150L))
        }
    }

    @Test
    fun test17_arrivedAtStandWithoutPromptForcesReobserveNotBlindPush() {
        val scheduler = GatherPerceptionScheduler()
        val origin = NavPoint(500f, 390f)
        val tgt = verifiedTarget(standDx = 4.0f, standDy = 0.0f, origin = origin, monoMs = 2_000L)
        scheduler.acceptObservation(1L, 2_000L, 0.0)
        scheduler.recordConfirmedTarget(11061, 1, 0.0, 4.0f)

        // Frame 2: mid-corridor (dist = 2.6u > 1.85u) -> SKIPS 3D perception (`PREDICT`/`FINE_ALIGN`)!
        val midPos = NavPoint(501.4f, 390f)
        val midMotion = GatherMotionState(positionX = midPos.x, positionY = midPos.y, predictedX = midPos.x, predictedY = midPos.y, positionVariance = 0.25f)
        val dMid = scheduler.decide(baseObs(2L, 2_300L, midPos), tgt, midMotion, 11061, 4.1f, false, false, false, false, false, false, false)
        assertFalse("Valid corridor must skip 3D model inference", dMid.runVisualPerception)
        assertTrue(dMid.allowSmoothPrediction)

        // Frame 3: arrived inside stand radius (dist = 0.9u <= 1.85u) with NO pickup prompt -> MUST re-observe!
        val atStand = NavPoint(503.1f, 390f)
        val standMotion = GatherMotionState(positionX = atStand.x, positionY = atStand.y, predictedX = atStand.x, predictedY = atStand.y, positionVariance = 0.25f)
        val dArrived = scheduler.decide(baseObs(3L, 2_600L, atStand), tgt, standMotion, 11061, 2.4f, false, false, false, false, false, false, false)
        assertTrue("Arrival at stand without prompt must force visual re-observation", dArrived.runVisualPerception)
        assertFalse("Blind push must be disabled when prompt is missing at stand", dArrived.allowSmoothPrediction)
        assertEquals(GatherPerceptionScheduler.ReobserveReason.STAND_REACHED_NO_PROMPT, dArrived.reason)
    }

    @Test
    fun test18_occludedOrNotVisibleTargetRefusesCoordinatePrediction() {
        val scheduler = GatherPerceptionScheduler()
        val origin = NavPoint(500f, 390f)
        val occluded = verifiedTarget(origin = origin, vis = GatherVisibility.NOT_VISIBLE)
        scheduler.acceptObservation(1L, 2_000L, 0.0)
        scheduler.recordConfirmedTarget(11061, 1, 0.0, 5.0f)
        val motion = GatherMotionState(positionX = origin.x, positionY = origin.y, positionVariance = 0.25f)
        val dec = scheduler.decide(baseObs(2L, 2_200L, origin), occluded, motion, 11061, 6.5f, false, false, false, false, false, false, false)
        assertTrue(dec.runVisualPerception)
        assertFalse(dec.allowSmoothPrediction)
        assertEquals(GatherPerceptionScheduler.ReobserveReason.TARGET_UNCONFIRMED_OR_LOST, dec.reason)
    }

    @Test
    fun test19_overlappingSameMaterialAmbiguityNullsNodeIdAndBlocksPredictionAndMemory() {
        // Mingyun Village overlapping cluster (< 6u apart)
        val nodes = GatherNode.parse("8860,鸟蛋,120.0,340.0\n8812,鸟蛋,123.2,340.5\n9416,薄荷,200.0,340.0")
        val route = GatherRoute(nodes, "*", tempFile("ledger", ".csv"), 0)
        assertEquals(2, route.sameMaterialNeighborsCount(nodes[0]))
        assertEquals(1, route.sameMaterialNeighborsCount(nodes[2]))

        // Ambiguous target cannot drive prediction
        val ambTarget = verifiedTarget(nodeId = null, ambiguous = true)
        assertFalse(ambTarget.canDriveGroundPrediction(2_100L, "lease-test"))

        // Replay logger preserves nodeId = null on ambiguous cluster
        val replayFile = tempFile("spatial_replay", ".jsonl")
        GatherSpatialReplayLogger(replayFile, saveMaskedThumbnails = false).use { logger ->
            assertTrue(
                logger.record(
                    session = "mingyun-test",
                    obs = baseObs(1L, 2_000L, NavPoint(118f, 340f), neighbors = 2),
                    target = verifiedTarget(nodeId = 8860, ambiguous = false),
                    action = GatherSpatialReplayLogger.ActionOutcomeRecord(0f, 0f, 0f, 0L, null, false, false, null)
                )
            )
            // Duplicate (session, track, frame) is dropped
            assertFalse(
                logger.record(
                    session = "mingyun-test",
                    obs = baseObs(1L, 2_000L, NavPoint(118f, 340f), neighbors = 2),
                    target = verifiedTarget(nodeId = 8860, ambiguous = false),
                    action = GatherSpatialReplayLogger.ActionOutcomeRecord(0f, 0f, 0f, 0L, null, false, false, null)
                )
            )
        }
        val logged = Json.parseToJsonElement(replayFile.readLines().single()).jsonObject
        assertEquals("Ambiguous overlapping nodes must serialize nodeId as null", JsonNull, logged["nodeId"])
        assertEquals(JsonNull, logged["standXY"])
        assertEquals(JsonNull, logged["targetXY"])
        assertFalse(logged.containsKey("proposedStandXY"))

        // Spatial memory refuses to write ambiguous node stand
        val mem = GatherSpatialMemory(tempFile("sp_mem", ".jsonl"))
        assertFalse(
            mem.recordVerifiedPickup(
                node = nodes[0],
                standWorldPos = NavPoint(119f, 340f),
                approachBearingRad = 0.0,
                attachmentType = GatherAttachmentType.GROUND,
                heightRelation = GatherHeightRelation.SAME_LEVEL,
                ambiguousIdentity = true
            )
        )
        assertEquals(0, mem.size())
    }

    @Test
    fun test20_climbingStatueOnGroundFloraNeverLabelsTargetAbove() {
        // Regression for Windrise Windwheel Aster #17944: character climbed Statue of The Seven base
        val estimator = GatherDepthEstimator()
        val windwheel = GatherNode(17944, "风车菊", NavPoint(514f, 386f))
        val est = estimator.estimate(
            trackId = 7,
            node = windwheel,
            playerPos = NavPoint(510f, 385f),
            cameraYawRad = 0.2,
            posture = PlayerPosture.CLIMBING,
            minimapNcc = 0.84f,
            anchorU = null,
            anchorV = null,
            modelRelDepth01 = null,
            modelHeight = GatherHeightRelation.UNKNOWN,
            modelHeightConf = 0.35f,
            modelAttachment = GatherAttachmentType.UNKNOWN,
            modelAttachmentConf = 0.35f,
            promptMatchesTarget = false,
            upperWallRatio = 0.72f,
            waterRisk = 0f,
            ambiguousCluster = false,
            nowMonoMs = 5_000L
        )
        assertTrue("Statue climb must flag intermediateObstacleClimbed", est.intermediateObstacleClimbed)
        assertNotEquals("Player climbing posture alone MUST NEVER classify target as ABOVE",
            GatherHeightRelation.ABOVE, est.heightRelation)
        assertEquals(GatherHeightRelation.UNKNOWN, est.heightRelation)

        val standPlan = GatherInteractionPosition().compute(
            node = windwheel,
            playerOriginPos = NavPoint(510f, 385f),
            depthEst = est,
            memoryRecord = null,
            memoryVersionOk = false,
            obstacles = LocalObstacleMemory(),
            traversability = null,
            clearCenter = 0.2f,
            ambiguousIdentity = false
        )
        assertEquals(GatherAccessibility.BLOCKED, standPlan.accessibility)
        assertNull(standPlan.standOffsetFromOriginX)
    }

    @Test
    fun test21_pureCameraRotationAndUnscaledDepthNeverFabricateWorldCoordinates() {
        val estimator = GatherDepthEstimator()
        val mint = GatherNode(9416, "薄荷", NavPoint(210f, 300f))
        // Frame 1: single monocular observation -> UNSCALED_RELATIVE, null metric offset
        val e1 = estimator.estimate(
            trackId = 1, node = mint, playerPos = NavPoint(200f, 300f), cameraYawRad = 0.0,
            posture = PlayerPosture.GROUNDED, minimapNcc = 0.85f, anchorU = 0.55f, anchorV = 0.62f,
            modelRelDepth01 = 0.42f, modelHeight = GatherHeightRelation.SAME_LEVEL, modelHeightConf = 0.80f,
            modelAttachment = GatherAttachmentType.GROUND, modelAttachmentConf = 0.82f,
            promptMatchesTarget = false, upperWallRatio = 0.15f, waterRisk = 0f,
            ambiguousCluster = false, nowMonoMs = 1_000L
        )
        assertEquals(GatherScaleSource.UNSCALED_RELATIVE, e1.scaleSource)
        assertNull(e1.targetOffsetFromPlayerX)

        // Frame 2: pure camera rotation in place (player moved only 0.1u, yaw rotated 0.5 rad) -> STILL unscaled!
        val e2 = estimator.estimate(
            trackId = 1, node = mint, playerPos = NavPoint(200.1f, 300.0f), cameraYawRad = 0.50,
            posture = PlayerPosture.GROUNDED, minimapNcc = 0.85f, anchorU = 0.30f, anchorV = 0.62f,
            modelRelDepth01 = 0.41f, modelHeight = GatherHeightRelation.SAME_LEVEL, modelHeightConf = 0.80f,
            modelAttachment = GatherAttachmentType.GROUND, modelAttachmentConf = 0.82f,
            promptMatchesTarget = false, upperWallRatio = 0.15f, waterRisk = 0f,
            ambiguousCluster = false, nowMonoMs = 1_400L
        )
        assertEquals(GatherScaleSource.UNSCALED_RELATIVE, e2.scaleSource)
        assertNull(e2.targetOffsetFromPlayerX)

        // Frame 3: verified lateral translation of 3.0u producing true geometric parallax -> metric triangulation succeeds!
        val e3 = estimator.estimate(
            trackId = 1, node = mint, playerPos = NavPoint(200.0f, 303.0f), cameraYawRad = 0.0,
            posture = PlayerPosture.GROUNDED, minimapNcc = 0.88f, anchorU = 0.34f, anchorV = 0.63f,
            modelRelDepth01 = 0.38f, modelHeight = GatherHeightRelation.SAME_LEVEL, modelHeightConf = 0.82f,
            modelAttachment = GatherAttachmentType.GROUND, modelAttachmentConf = 0.84f,
            promptMatchesTarget = false, upperWallRatio = 0.15f, waterRisk = 0f,
            ambiguousCluster = false, nowMonoMs = 1_900L
        )
        assertTrue("Verified multi-frame translation parallax should yield metric scale: ${e3.scaleSource}",
            e3.scaleSource.isMetricReliable)
        assertNotNull(e3.targetOffsetFromPlayerX)
    }

    @Test fun triangulationRejectsBehindCameraStaleAndAmbiguousRays() {
        val estimator = GatherDepthEstimator()
        val mint = GatherNode(9416, "薄荷", NavPoint(8f, 0f))
        fun ray(x: Float, y: Float, yaw: Double, time: Long, ambiguous: Boolean = false) =
            estimator.estimate(1, mint, NavPoint(x,y), yaw, PlayerPosture.GROUNDED, .9f,
                .5f, .6f, null, GatherHeightRelation.SAME_LEVEL, .9f,
                GatherAttachmentType.GROUND, .9f, false, .1f, 0f, ambiguous, time)
        ray(0f, 0f, 0.0, 0)
        assertNull(ray(-4f, 4f, -Math.PI/2, 500).metricDistanceUnits)
        estimator.reset()
        ray(0f, 0f, 0.0, 0)
        ray(8f, 4f, -Math.PI/2, 3000)
        assertNull(ray(8f, 4f, -Math.PI/2, 5000).metricDistanceUnits)
        ray(0f, 0f, 0.0, 5100, ambiguous = true)
        assertNull(ray(8f, 4f, -Math.PI/2, 5500).metricDistanceUnits)
        estimator.reset()
        // All rays point at (8,0). The oldest pair has weak parallax.
        ray(0f, 1.2f, -kotlin.math.atan2(1.2,8.0), 0)
        ray(8f, 4f, -Math.PI/2, 500)
        val best = ray(0f, 0f, 0.0, 1000)
        assertEquals(8f, requireNotNull(best.metricDistanceUnits), .01f)
        assertTrue(best.error95Units < 1.1f)
    }

    @Test
    fun test22_cliffDropoffAndWaterRiskImmediatelyRejectMovement() {
        val corridor = GatherSafetyCorridor()
        val origin = NavPoint(500f, 390f)
        val motion = GatherMotionState(positionX = origin.x, positionY = origin.y, positionVariance = 0.25f)
        val tgt = verifiedTarget(origin = origin)
        val cliffEval = corridor.evaluate(motion, tgt, "lease-test", 2_100L, dropoffRisk = 0.34f, waterRisk = 0f)
        assertEquals(GatherSafetyCorridor.DecisionType.REJECT_UNSAFE, cliffEval.decision)
        val waterEval = corridor.evaluate(motion, tgt, "lease-test", 2_100L, dropoffRisk = 0f, waterRisk = 0.46f)
        assertEquals(GatherSafetyCorridor.DecisionType.REJECT_UNSAFE, waterEval.decision)
    }

    @Test
    fun test23_staleSpatialMemoryDowngradesToCandidateAfterTwoFailures() {
        val memFile = tempFile("sp_mem_downgrade", ".jsonl")
        val mem = GatherSpatialMemory(memFile, mapVersion = "v1", calibrationVersion = "cal1")
        val node = GatherNode(11061, "风车菊", NavPoint(-548f, 182f))
        assertTrue(
            mem.recordVerifiedPickup(
                node = node,
                standWorldPos = NavPoint(-549.5f, 182f),
                approachBearingRad = 0.0,
                attachmentType = GatherAttachmentType.GROUND,
                heightRelation = GatherHeightRelation.SAME_LEVEL,
                ambiguousIdentity = false
            )
        )
        val rec0 = checkNotNull(mem.lookupNode(11061))
        assertFalse(rec0.isCandidateOnly("v1", "cal1"))
        // Version mismatch also downgrades immediately
        assertTrue(rec0.isCandidateOnly("v2_new_map", "cal1"))

        // Two consecutive verification failures downgrade to candidate-only
        mem.recordFailedApproach(node, failedApproachBearingRad = 0.0)
        assertFalse(checkNotNull(mem.lookupNode(11061)).isCandidateOnly("v1", "cal1"))
        mem.recordFailedApproach(node, failedApproachBearingRad = 0.1)
        assertTrue("Two consecutive failures must downgrade remembered stand to candidate",
            checkNotNull(mem.lookupNode(11061)).isCandidateOnly("v1", "cal1"))
    }

    @Test
    fun test24_teleportClearsShortTermSpatialCacheAndResetsScheduler() {
        val mem = GatherSpatialMemory(tempFile("sp_tp", ".jsonl"))
        val tgt = verifiedTarget(monoMs = 2_000L)
        mem.cacheShortTermTrack(tgt)
        assertNotNull(mem.getShortTermTrack(1, 2_100L, "lease-test"))

        val scheduler = GatherPerceptionScheduler()
        scheduler.acceptObservation(5L, 2_100L, 0.0)
        scheduler.recordConfirmedTarget(11061, 1, 0.0, 4.5f)
        assertEquals(GatherPerceptionScheduler.State.PREDICT, scheduler.currentState)

        mem.clearShortTermCache()
        scheduler.notifyTeleported()
        assertNull(mem.getShortTermTrack(1, 2_150L, "lease-test"))
        assertEquals(GatherPerceptionScheduler.State.EXPLORE, scheduler.currentState)

        val motion = GatherMotionState(positionX = 100f, positionY = 200f, positionVariance = 0.25f)
        val nextDec = scheduler.decide(baseObs(6L, 2_500L, NavPoint(100f, 200f)), tgt, motion, 11061, 6.0f, false, false, false, false, false, false, false)
        assertTrue(nextDec.runVisualPerception)
        assertEquals(GatherPerceptionScheduler.ReobserveReason.POST_TELEPORT_RESET, nextDec.reason)
    }

    @Test
    fun test26_failedApproachBearingSwitchesToLateralSkirtDirection() {
        val mem = GatherSpatialMemory(tempFile("sp_skirt", ".jsonl"))
        val node = GatherNode(9398, "甜甜花", NavPoint(10f, 0f))
        // Record direct Eastward approach (0.0 rad) as blocked/failed
        mem.recordFailedApproach(node, failedApproachBearingRad = 0.0)
        val rec = mem.lookupNode(9398)

        val depthEst = GatherDepthEstimator.SpatialEstimate(
            worldBearingRad = 0.0,
            relativeDepth01 = 0.35f,
            metricDistanceUnits = 10f,
            targetOffsetFromPlayerX = 10f,
            targetOffsetFromPlayerY = 0f,
            scaleSource = GatherScaleSource.MINIMAP_PARALLAX,
            heightRelation = GatherHeightRelation.SAME_LEVEL,
            attachmentType = GatherAttachmentType.GROUND,
            intermediateObstacleClimbed = false,
            error95Units = 0.9f
        )
        val plan = GatherInteractionPosition().compute(
            node = node,
            playerOriginPos = NavPoint(0f, 0f),
            depthEst = depthEst,
            memoryRecord = rec,
            memoryVersionOk = false,
            obstacles = LocalObstacleMemory(),
            traversability = null,
            clearCenter = 0.75f,
            ambiguousIdentity = false
        )
        val chosen = checkNotNull(plan.approachBearingRad)
        assertTrue("Approach bearing must rotate away from failed 0.0 rad angle: $chosen", abs(chosen) > Math.toRadians(25.0))
        assertNotNull("Side skirting should generate an intermediate local waypoint", plan.localWaypointOffsetX)
    }

    @Test
    fun test27_lateOutOfOrderVisualObservationRejectedByScheduler() {
        val scheduler = GatherPerceptionScheduler()
        assertTrue(scheduler.acceptObservation(frameSeq = 10L, observedMonoMs = 5_000L, yawRad = 0.1))
        assertFalse("Older frameSeq must be rejected", scheduler.acceptObservation(frameSeq = 9L, observedMonoMs = 5_100L, yawRad = 0.2))
        assertFalse("Duplicate frameSeq must be rejected", scheduler.acceptObservation(frameSeq = 10L, observedMonoMs = 5_000L, yawRad = 0.2))
        assertFalse("Older timestamp must be rejected", scheduler.acceptObservation(frameSeq = 11L, observedMonoMs = 4_950L, yawRad = 0.2))
        assertTrue(scheduler.acceptObservation(frameSeq = 11L, observedMonoMs = 5_200L, yawRad = 0.25))
    }

    @Test
    fun test29_missingOrCorruptSpatialModelFallsBackGracefully() {
        assertNull(GatherSpatialPerception.loadFromJsonOrNull(""))
        assertNull(GatherSpatialPerception.loadFromJsonOrNull("{not valid json"))
        assertNull(GatherSpatialPerception.loadFromJsonOrNull("""{"version":"wrong_version","ctxW":48,"ctxH":28,"roiSize":24,"kinematicDim":8}"""))
        assertNull(GatherSpatialPerception.loadFromJsonOrNull("""{"version":"jev_spatial_gather_v1","ctxW":99,"ctxH":28,"roiSize":24,"kinematicDim":8}"""))
    }

    @Test
    fun test30_verifiedReceiptSeparatesSpatialMemoryFromAccountRespawnLedger() {
        val baseDir = Files.createTempDirectory("gather_scope_test").toFile().also { it.deleteOnExit() }
        val scopeA = GatherAccountScope(baseDir, "acct_alpha")
        val scopeB = GatherAccountScope(baseDir, "acct_beta")

        // Account respawn ledgers are isolated per account, whereas world spatial memory is shared & separate!
        assertNotEquals(scopeA.ledgerFile.absolutePath, scopeB.ledgerFile.absolutePath)
        assertEquals(scopeA.spatialMemoryFile.absolutePath, scopeB.spatialMemoryFile.absolutePath)
        assertNotEquals(scopeA.ledgerFile.absolutePath, scopeA.spatialMemoryFile.absolutePath)

        val nodes = GatherNode.parse("9416,薄荷,150.0,260.0")
        val mem = GatherSpatialMemory(scopeA.spatialMemoryFile)
        val routeA = GatherRoute(nodes, "薄荷", scopeA.ledgerFile, 1, now = 10_000L)
        assertNotNull(routeA.next(NavPoint(145f, 260f), nowMs = 10_000L))
        mem.recordVerifiedPickup(nodes[0], NavPoint(148.5f, 260f), 0.0, GatherAttachmentType.GROUND, GatherHeightRelation.SAME_LEVEL, false)
        routeA.finish(GatherResult.RECEIPT, now = 10_000L)

        // Account A filters node #9416 on respawn cooldown, while Account B STILL visits #9416 and reuses the spatial memory!
        assertThrows(IllegalArgumentException::class.java) {
            // Re-init at t=11_000ms: pending for Account A has #9416 filtered by 48h cooldown -> routeA2 has 0 available stops after init filter
            val routeA2 = GatherRoute(nodes, "薄荷", scopeA.ledgerFile, 1, now = 11_000L)
            require(routeA2.next(NavPoint(145f, 260f), nowMs = 11_000L) != null)
        }
        val routeB = GatherRoute(nodes, "薄荷", scopeB.ledgerFile, 1, now = 11_000L)
        assertEquals(9416, routeB.next(NavPoint(145f, 260f), nowMs = 11_000L)?.id)
        val reloadedMem = GatherSpatialMemory(scopeB.spatialMemoryFile)
        assertNotNull("Account B reuses verified stand geometry without inheriting Account A respawn lock",
            reloadedMem.lookupNode(9416))
    }

    @Test
    fun test32_colabExportedSpatialModelMatchesPythonReferenceParity() {
        val searchRoots = listOf(File("build/spatial-models"), File("../build/spatial-models"))
        val fullDirs = searchRoots
            .filter { it.isDirectory }
            .flatMap { root ->
                root.walkTopDown().filter { it.isDirectory && it.name == "spatial_v1_full_42" }.toList()
            }
        val explicit = System.getenv("JEV_SPATIAL_PARITY_DIR")?.let { File(it) }
        val dirs = explicit?.let { listOf(it) } ?: fullDirs.filter { File(it, "spatial_gather_parity.json").isFile }
        org.junit.Assume.assumeTrue("No Colab parity fixture installed", dirs.isNotEmpty())
        for (modelDir in dirs) checkParity(modelDir)
    }

    private fun checkParity(modelDir: File) {

        val parity = Json.parseToJsonElement(File(modelDir, "spatial_gather_parity.json").readText()).jsonObject
        fun toFloatArray(key: String): FloatArray {
            val arr = parity[key]!!.jsonArray
            return FloatArray(arr.size) { arr[it].jsonPrimitive.doubleOrNull!!.toFloat() }
        }
        val ctx = toFloatArray("ctx_chw")
        val roi = toFloatArray("roi_chw")
        val kin = toFloatArray("kinematic8")
        val exp = parity["expected_fp32"]!!.jsonObject

        // 1. FP32 exact numerical parity (< 1e-4 vs Colab PyTorch reference!)
        val fp32Net = checkNotNull(GatherSpatialPerception.loadFromJsonOrNull(File(modelDir, "jev_spatial_gather_v1.json").readText()))
        val p32 = fp32Net.forwardRaw(ctx, roi, kin)
        assertEquals(exp["present_prob"]!!.jsonPrimitive.doubleOrNull!!.toFloat(), p32.presentProb, 1e-4f)
        assertEquals(exp["anchor_uv"]!!.jsonArray[0].jsonPrimitive.doubleOrNull!!.toFloat(), p32.anchorU, 1e-4f)
        assertEquals(exp["anchor_uv"]!!.jsonArray[1].jsonPrimitive.doubleOrNull!!.toFloat(), p32.anchorV, 1e-4f)
        assertEquals(exp["rel_depth"]!!.jsonPrimitive.doubleOrNull!!.toFloat(), p32.relDepth, 1e-4f)
        assertEquals(exp["approach_trend"]!!.jsonPrimitive.doubleOrNull!!.toFloat(), p32.approachTrend, 1e-4f)
        assertEquals(exp["confidence"]!!.jsonPrimitive.doubleOrNull!!.toFloat(), p32.confidence, 1e-4f)
        for (i in 0 until 4) {
            assertEquals(exp["height_probs"]!!.jsonArray[i].jsonPrimitive.doubleOrNull!!.toFloat(), p32.heightProbs[i], 1e-4f)
            assertEquals(
                exp["stand_xy_corridor"]!!.jsonArray[i].jsonPrimitive.doubleOrNull!!.toFloat(),
                floatArrayOf(p32.standDx, p32.standDy, p32.clearLength, p32.halfWidth)[i],
                1e-4f
            )
        }
        for (i in 0 until 7) {
            assertEquals(exp["surface_probs"]!!.jsonArray[i].jsonPrimitive.doubleOrNull!!.toFloat(), p32.surfaceProbs[i], 1e-4f)
        }

        // 2. FP16 and INT8 quantized models load cleanly and stay within tight quantization bounds
        val fp16Net = checkNotNull(GatherSpatialPerception.loadFromJsonOrNull(File(modelDir, "jev_spatial_gather_v1_fp16.json").readText()))
        val p16 = fp16Net.forwardRaw(ctx, roi, kin)
        assertEquals(p32.presentProb, p16.presentProb, 5e-3f)

        val int8Net = checkNotNull(GatherSpatialPerception.loadFromJsonOrNull(File(modelDir, "jev_spatial_gather_v1_int8.json").readText()))
        val p8 = int8Net.forwardRaw(ctx, roi, kin)
        assertEquals(p32.presentProb, p8.presentProb, 3e-2f)
        assertEquals(p32.anchorU, p8.anchorU, 3e-2f)
        assertEquals(p32.anchorV, p8.anchorV, 3e-2f)
    }
}
