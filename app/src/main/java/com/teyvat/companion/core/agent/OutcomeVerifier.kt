package com.teyvat.companion.core.agent

import com.teyvat.companion.core.shizuku.NavPoint

/**
 * Verifiable receipt produced by the environment (inventory delta, pickup toast, dialogue ack, etc.).
 */
data class InteractionReceipt(
    val receiptId: String,
    val itemName: String,
    val deltaCount: Int,
    val nodeId: String?,
    val timestampMs: Long
)

data class TargetVerificationResult(
    val stage: TargetAcquisitionStage,
    val verifiedDeltaAdded: Int,
    val totalVerifiedCount: Int,
    val duplicateIgnored: Boolean = false,
    val emptyNodeDetected: Boolean = false,
    val wrongTargetRejected: Boolean = false,
    val waitingForDelayedReceipt: Boolean = false,
    val evidenceNote: String = ""
)

/**
 * Evidence-Based Outcome & Target Verifier (P0-3 & P0-5 Fix).
 *
 * Enforces the strict 7-stage target acquisition state machine:
 * `REACH_REGION -> SEARCH_TARGET -> IDENTIFY_TARGET -> APPROACH_TARGET -> INTERACT -> VERIFY_RESULT -> COMPLETE`
 *
 * Guarantees:
 * - Arriving within `18u` / `28u` of a region ONLY transitions to `SEARCH_TARGET` (NEVER `COMPLETE`!).
 * - Distinguishes adjacent same-type resources by concrete `nodeId` & position.
 * - Rejects non-target distractors (`label != expectedItemName`).
 * - Detects already-harvested empty nodes (`depleted == true` or no prompt on arrival).
 * - Deduplicates repeated receipts (`seenReceiptIds` + `harvestedNodeIds`) so duplicate receipts NEVER double-count.
 * - Waits up to [receiptTimeoutMs] for delayed receipts before marking interaction failed.
 */
class OutcomeVerifier(
    val targetItemName: String,
    val requiredDelta: Int,
    private val regionRadiusUnits: Float = 20f,
    private val interactRadiusUnits: Float = 4.5f,
    private val receiptTimeoutMs: Long = 2_200L
) {
    private val seenReceiptIds = mutableSetOf<String>()
    private val harvestedNodeIds = mutableSetOf<String>()
    private val depletedNodeIds = mutableSetOf<String>()

    var verifiedCount: Int = 0
        private set
    var stage: TargetAcquisitionStage = TargetAcquisitionStage.REACH_REGION
        private set
    var lockedTargetNode: VisibleWorldObject? = null
        private set
    var pendingInteractTimestampMs: Long = 0L
        private set
    var pendingInteractNodeId: String? = null
        private set
    var baselineInventoryCount: Int? = null
        private set

    val evidenceLog = mutableListOf<String>()

    fun reset(initialInventoryCount: Int? = null) {
        seenReceiptIds.clear()
        harvestedNodeIds.clear()
        depletedNodeIds.clear()
        verifiedCount = 0
        stage = TargetAcquisitionStage.REACH_REGION
        lockedTargetNode = null
        pendingInteractTimestampMs = 0L
        pendingInteractNodeId = null
        baselineInventoryCount = initialInventoryCount
        evidenceLog.clear()
    }

    fun isMissionVerifiedComplete(): Boolean = verifiedCount >= requiredDelta && requiredDelta > 0

    fun knownDepletedNodes(): Set<String> = depletedNodeIds.toSet()

    fun knownHarvestedNodes(): Set<String> = harvestedNodeIds.toSet()

    /**
     * Evaluates the current world observation & any newly arrived receipts to advance the
     * 7-stage verification pipeline strictly on verifiable evidence.
     */
    fun evaluateStep(
        playerPos: NavPoint,
        regionTargetPos: NavPoint,
        visibleObjects: List<VisibleWorldObject>,
        receipts: List<InteractionReceipt>,
        inventoryCountNow: Int?,
        nowMs: Long
    ): TargetVerificationResult {
        if (baselineInventoryCount == null && inventoryCountNow != null) {
            baselineInventoryCount = inventoryCountNow
        }

        var deltaAdded = 0
        var duplicateIgnored = false
        var wrongTargetRejected = false
        var emptyNodeDetected = false
        var waitingDelayed = false
        val notes = mutableListOf<String>()

        // 1. Process incoming receipts with strict deduplication & item identity check!
        val invDeltaNow = if (baselineInventoryCount != null && inventoryCountNow != null) {
            (inventoryCountNow - baselineInventoryCount!!).coerceAtLeast(0)
        } else null

        for (rc in receipts) {
            if (rc.receiptId in seenReceiptIds) {
                duplicateIgnored = true
                notes.add("忽略重复回执(${rc.receiptId})")
                continue
            }
            if (rc.itemName != targetItemName) {
                wrongTargetRejected = true
                seenReceiptIds.add(rc.receiptId)
                notes.add("拒绝非目标物品回执(${rc.itemName} != $targetItemName)")
                continue
            }
            if (rc.nodeId != null && rc.nodeId in harvestedNodeIds) {
                duplicateIgnored = true
                seenReceiptIds.add(rc.receiptId)
                notes.add("忽略同一节点重复计数(${rc.nodeId})")
                continue
            }
            if (rc.deltaCount > 0) {
                seenReceiptIds.add(rc.receiptId)
                if (rc.nodeId != null) harvestedNodeIds.add(rc.nodeId)
                // Prevent double-counting if inventory delta already credited this exact harvest!
                val targetAfter = if (invDeltaNow != null) maxOf(verifiedCount, invDeltaNow) else (verifiedCount + rc.deltaCount)
                val effectiveAdd = if (invDeltaNow != null) (targetAfter - verifiedCount).coerceAtLeast(0) else rc.deltaCount
                verifiedCount = if (invDeltaNow != null) targetAfter else (verifiedCount + rc.deltaCount)
                deltaAdded += effectiveAdd
                pendingInteractTimestampMs = 0L
                pendingInteractNodeId = null
                lockedTargetNode = null
                val ev = "核验成功：${rc.itemName} +${rc.deltaCount} (节点=${rc.nodeId ?: "?"} 回执=${rc.receiptId}, 累计 $verifiedCount/$requiredDelta)"
                evidenceLog.add(ev)
                notes.add(ev)
            }
        }

        // Cross-check with inventory delta ONLY when NOT waiting on a pending receipt and no receipt arrived
        if (deltaAdded == 0 && pendingInteractTimestampMs == 0L && invDeltaNow != null && invDeltaNow > verifiedCount) {
            val add = invDeltaNow - verifiedCount
            verifiedCount = invDeltaNow
            deltaAdded += add
            pendingInteractNodeId?.let { harvestedNodeIds.add(it) }
            pendingInteractTimestampMs = 0L
            pendingInteractNodeId = null
            lockedTargetNode = null
            val ev = "背包增量核验：$targetItemName +$add (累计 $verifiedCount/$requiredDelta)"
            evidenceLog.add(ev)
            notes.add(ev)
        }

        // Check mission completion strictly from verifiedCount!
        if (isMissionVerifiedComplete()) {
            stage = TargetAcquisitionStage.COMPLETE
            return TargetVerificationResult(
                stage = stage,
                verifiedDeltaAdded = deltaAdded,
                totalVerifiedCount = verifiedCount,
                duplicateIgnored = duplicateIgnored,
                emptyNodeDetected = emptyNodeDetected,
                wrongTargetRejected = wrongTargetRejected,
                evidenceNote = notes.joinToString("；").ifBlank { "已完成全部 $verifiedCount/$requiredDelta 份 $targetItemName 验证" }
            )
        }

        // 2. If waiting on a pending interaction receipt, enforce bounded wait timeout!
        if (pendingInteractTimestampMs > 0L) {
            val elapsed = (nowMs - pendingInteractTimestampMs).coerceAtLeast(0L)
            if (elapsed <= receiptTimeoutMs) {
                stage = TargetAcquisitionStage.VERIFY_RESULT
                waitingDelayed = true
                return TargetVerificationResult(
                    stage = stage,
                    verifiedDeltaAdded = deltaAdded,
                    totalVerifiedCount = verifiedCount,
                    duplicateIgnored = duplicateIgnored,
                    waitingForDelayedReceipt = true,
                    evidenceNote = "等待交互回执中 (${elapsed}ms / ${receiptTimeoutMs}ms)"
                )
            } else {
                // Receipt timed out -> node was empty or interaction failed; mark depleted/retry!
                pendingInteractNodeId?.let { depletedNodeIds.add(it) }
                emptyNodeDetected = true
                notes.add("交互回执超时(${elapsed}ms)，判定节点(${pendingInteractNodeId})为空或交互失败")
                pendingInteractTimestampMs = 0L
                pendingInteractNodeId = null
                lockedTargetNode = null
                stage = TargetAcquisitionStage.SEARCH_TARGET
            }
        }

        // 3. Record any visibly depleted nodes so we never loop back to empty spots
        for (obj in visibleObjects) {
            if (obj.depleted && obj.id !in depletedNodeIds) {
                depletedNodeIds.add(obj.id)
                emptyNodeDetected = true
                notes.add("识别到已采集空点(${obj.id})")
            }
        }

        // 4. Advance REACH_REGION -> SEARCH_TARGET -> IDENTIFY_TARGET -> APPROACH_TARGET -> INTERACT
        val distToRegion = playerPos.distanceTo(regionTargetPos)
        val validCandidates = visibleObjects.filter { obj ->
            obj.category == "RESOURCE" &&
                obj.label == targetItemName &&
                !obj.depleted &&
                obj.id !in harvestedNodeIds &&
                obj.id !in depletedNodeIds
        }

        // Flag distractors if nearby
        if (validCandidates.isEmpty() && visibleObjects.any { it.category != "RESOURCE" || it.label != targetItemName }) {
            wrongTargetRejected = true
        }

        val inRegionOrCloseCandidate = distToRegion <= regionRadiusUnits ||
            validCandidates.any { playerPos.distanceTo(it.position) <= regionRadiusUnits }

        when {
            inRegionOrCloseCandidate && validCandidates.isNotEmpty() -> {
                val chosen = validCandidates.minByOrNull { playerPos.distanceTo(it.position) }!!
                lockedTargetNode = chosen
                val distToNode = playerPos.distanceTo(chosen.position)
                stage = if (distToNode <= interactRadiusUnits && chosen.interactable) {
                    TargetAcquisitionStage.INTERACT
                } else {
                    TargetAcquisitionStage.APPROACH_TARGET
                }
                notes.add("锁定目标节点 ${chosen.id}(${chosen.label}, 距 ${String.format(java.util.Locale.US, "%.1f", distToNode)}u)")
            }
            distToRegion <= regionRadiusUnits -> {
                lockedTargetNode = null
                stage = TargetAcquisitionStage.SEARCH_TARGET
                notes.add("已抵达目标区域(${String.format(java.util.Locale.US, "%.1f", distToRegion)}u)，展开局部搜索")
            }
            else -> {
                lockedTargetNode = null
                stage = TargetAcquisitionStage.REACH_REGION
            }
        }

        return TargetVerificationResult(
            stage = stage,
            verifiedDeltaAdded = deltaAdded,
            totalVerifiedCount = verifiedCount,
            duplicateIgnored = duplicateIgnored,
            emptyNodeDetected = emptyNodeDetected,
            wrongTargetRejected = wrongTargetRejected,
            waitingForDelayedReceipt = waitingDelayed,
            evidenceNote = notes.joinToString("；")
        )
    }

    fun markInteractDispatched(nodeId: String, nowMs: Long) {
        pendingInteractNodeId = nodeId
        pendingInteractTimestampMs = nowMs
        stage = TargetAcquisitionStage.VERIFY_RESULT
    }

    /**
     * Evaluates final mission outcome strictly on evidence (never falsely returning SUCCESS!).
     */
    fun resolveFinalOutcome(
        timedOut: Boolean,
        cancelled: Boolean,
        blocked: Boolean,
        needsHuman: Boolean
    ): MissionOutcome = when {
        isMissionVerifiedComplete() -> MissionOutcome.SUCCESS
        cancelled -> MissionOutcome.CANCELLED
        needsHuman -> MissionOutcome.NEED_HUMAN
        verifiedCount > 0 && (timedOut || blocked) -> MissionOutcome.PARTIAL_SUCCESS
        timedOut -> MissionOutcome.TIMEOUT
        blocked -> MissionOutcome.BLOCKED
        else -> MissionOutcome.FAILED
    }
}
