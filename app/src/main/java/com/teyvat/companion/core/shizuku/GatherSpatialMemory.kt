package com.teyvat.companion.core.shizuku

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Persistent 3D spatial environment memory (`GatherSpatialMemory`), strictly separated from
 * account respawn cooldowns (`gather_ledger.csv`).
 *
 * - Long-term records (`gather_spatial_memory_v1.jsonl`, bounded LRU `maxEntries = 2048`) store
 *   verified attachment surface, height relation, multi-angle verified stand offsets relative to
 *   catalog node `(nodeX, nodeY)`, failed approach bearings, hit/fail counts, `error95`,
 *   `mapVersion`, and `calibrationVersion`.
 * - Short-term session cache holds active frame-level tracks and MUST be cleared on teleport,
 *   combat interruption, or task switch (`clearShortTermCache()`).
 * - Never assumes a remembered material is currently spawned, and refuses to write node memory
 *   when neighboring same-material points make node identity ambiguous.
 */
internal class GatherSpatialMemory(
    private val file: File? = null,
    val mapVersion: String = DEFAULT_MAP_VERSION,
    val calibrationVersion: String = GatherMotionCalibration.DEFAULT_VERSION,
    private val maxEntries: Int = 2048
) {
    data class VerifiedStandSample(
        /** Stand offset `(standX - nodeX, standY - nodeY)` in map East/South units. */
        val offsetFromNodeX: Float,
        val offsetFromNodeY: Float,
        val approachBearingRad: Double,
        val verifiedAtWallMs: Long
    )

    data class SpatialNodeRecord(
        val mapVersion: String,
        val calibrationVersion: String,
        val mapId: Int,
        val layerId: Int,
        val nodeId: Int,
        val materialName: String,
        val attachmentType: GatherAttachmentType,
        val heightRelation: GatherHeightRelation,
        val standSamples: List<VerifiedStandSample>,
        val failedApproachBearingsRad: List<Double>,
        val detourBearingsRad: List<Double>,
        val hitCount: Int,
        val failCount: Int,
        val consecutiveFailures: Int,
        val error95Units: Float,
        val confidence: Float,
        val lastVerifiedWallMs: Long
    ) {
        /** Downgraded to candidate observation hint only (cannot bypass live 3D visual confirmation). */
        fun isCandidateOnly(expectedMapVersion: String, expectedCalibVersion: String): Boolean =
            mapVersion != expectedMapVersion ||
                calibrationVersion != expectedCalibVersion ||
                consecutiveFailures >= 2 ||
                confidence < 0.45f ||
                standSamples.isEmpty()

        /** Picks the verified stand sample best aligned with approaching from `playerPos` toward `nodePos`, avoiding failed angles. */
        fun bestStandWorldPos(playerPos: NavPoint, nodePos: NavPoint): Pair<NavPoint, Double>? {
            if (standSamples.isEmpty()) return null
            val incoming = kotlin.math.atan2(
                (nodePos.y - playerPos.y).toDouble(),
                (nodePos.x - playerPos.x).toDouble()
            )
            val best = standSamples
                .filter { sample ->
                    failedApproachBearingsRad.none { bad ->
                        abs(GatherMotionState.shortestAngleDiffRad(sample.approachBearingRad, bad)) < Math.toRadians(28.0)
                    }
                }
                .minByOrNull { sample ->
                    val worldStandX = nodePos.x + sample.offsetFromNodeX
                    val worldStandY = nodePos.y + sample.offsetFromNodeY
                    hypot(worldStandX - playerPos.x, worldStandY - playerPos.y) +
                        1.5f * abs(GatherMotionState.shortestAngleDiffRad(incoming, sample.approachBearingRad)).toFloat()
                } ?: standSamples.last()
            return NavPoint(
                x = nodePos.x + best.offsetFromNodeX,
                y = nodePos.y + best.offsetFromNodeY,
                mapId = mapId,
                layer = layerId
            ) to best.approachBearingRad
        }
    }

    private data class NodeKey(val mapId: Int, val layerId: Int, val nodeId: Int)

    private val records = LinkedHashMap<NodeKey, SpatialNodeRecord>()
    private val shortTermTracks = LinkedHashMap<Int, GatherSpatialTarget>()

    init {
        load()
    }

    @Synchronized
    fun clearShortTermCache() {
        shortTermTracks.clear()
    }

    @Synchronized
    fun cacheShortTermTrack(target: GatherSpatialTarget) {
        if (shortTermTracks.size >= 32 && !shortTermTracks.containsKey(target.trackId)) {
            val oldest = shortTermTracks.keys.firstOrNull()
            if (oldest != null) shortTermTracks.remove(oldest)
        }
        shortTermTracks[target.trackId] = target
    }

    @Synchronized
    fun getShortTermTrack(trackId: Int, nowMonoMs: Long, leaseId: String): GatherSpatialTarget? {
        val t = shortTermTracks[trackId] ?: return null
        if ((leaseId.isNotEmpty() && t.leaseId.isNotEmpty() && t.leaseId != leaseId) || !t.isFresh(nowMonoMs)) {
            shortTermTracks.remove(trackId)
            return null
        }
        return t
    }

    @Synchronized
    fun lookupNode(nodeId: Int, mapId: Int = 2, layerId: Int = 0): SpatialNodeRecord? =
        records[NodeKey(mapId, layerId, nodeId)]

    @Synchronized
    fun size(): Int = records.size

    /**
     * Records a verified pickup stand position when an unambiguous node achieves `RECEIPT`.
     * Refuses to write if `ambiguousIdentity` is true or `standPos` is > 14u from catalog node.
     */
    @Synchronized
    fun recordVerifiedPickup(
        node: GatherNode,
        standWorldPos: NavPoint,
        approachBearingRad: Double,
        attachmentType: GatherAttachmentType,
        heightRelation: GatherHeightRelation,
        ambiguousIdentity: Boolean,
        observedErrorUnits: Float = 1.1f,
        nowWallMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (ambiguousIdentity) return false
        val dx = standWorldPos.x - node.pos.x
        val dy = standWorldPos.y - node.pos.y
        if (!dx.isFinite() || !dy.isFinite() || hypot(dx, dy) > 14f) return false

        val key = NodeKey(node.pos.mapId, node.pos.layer, node.id)
        val prev = records.remove(key)
        val newSample = VerifiedStandSample(dx, dy, approachBearingRad, nowWallMs)
        val mergedSamples = buildList {
            if (prev != null && prev.mapVersion == mapVersion) {
                for (s in prev.standSamples) {
                    if (abs(GatherMotionState.shortestAngleDiffRad(s.approachBearingRad, approachBearingRad)) > Math.toRadians(25.0)) {
                        add(s)
                    }
                }
            }
            add(newSample)
        }.takeLast(MAX_STAND_SAMPLES_PER_NODE)

        val hits = (prev?.hitCount ?: 0) + 1
        val fails = prev?.failCount ?: 0
        val err95 = if (prev == null) observedErrorUnits.coerceIn(0.45f, 3.0f)
            else (0.65f * prev.error95Units + 0.35f * observedErrorUnits).coerceIn(0.45f, 3.0f)
        val conf = ((hits + 1f) / (hits + fails + 2f)).coerceIn(0.45f, 0.96f)

        val updated = SpatialNodeRecord(
            mapVersion = mapVersion,
            calibrationVersion = calibrationVersion,
            mapId = node.pos.mapId,
            layerId = node.pos.layer,
            nodeId = node.id,
            materialName = node.material,
            attachmentType = if (attachmentType != GatherAttachmentType.UNKNOWN) attachmentType
                else prev?.attachmentType ?: GatherAttachmentType.GROUND,
            heightRelation = if (heightRelation != GatherHeightRelation.UNKNOWN) heightRelation
                else prev?.heightRelation ?: GatherHeightRelation.SAME_LEVEL,
            standSamples = mergedSamples,
            failedApproachBearingsRad = prev?.failedApproachBearingsRad.orEmpty(),
            detourBearingsRad = prev?.detourBearingsRad.orEmpty(),
            hitCount = hits,
            failCount = fails,
            consecutiveFailures = 0,
            error95Units = err95,
            confidence = conf,
            lastVerifiedWallMs = nowWallMs
        )
        putBounded(key, updated)
        save()
        return true
    }

    /**
     * Records a failed/blocked approach angle so subsequent runs pick an alternate direction
     * and downgrade stale stand positions after >= 2 consecutive verification failures.
     */
    @Synchronized
    fun recordFailedApproach(
        node: GatherNode,
        failedApproachBearingRad: Double,
        viableDetourBearingRad: Double? = null,
        inferredAttachment: GatherAttachmentType = GatherAttachmentType.UNKNOWN,
        inferredHeight: GatherHeightRelation = GatherHeightRelation.UNKNOWN,
        ambiguousIdentity: Boolean = false,
        nowWallMs: Long = System.currentTimeMillis()
    ) {
        if (ambiguousIdentity) return
        val key = NodeKey(node.pos.mapId, node.pos.layer, node.id)
        val prev = records.remove(key)
        val failedList = buildList {
            prev?.failedApproachBearingsRad?.forEach { old ->
                if (abs(GatherMotionState.shortestAngleDiffRad(old, failedApproachBearingRad)) > Math.toRadians(22.0)) {
                    add(old)
                }
            }
            add(failedApproachBearingRad)
        }.takeLast(MAX_FAILED_ANGLES)

        val detours = buildList {
            prev?.detourBearingsRad?.let { addAll(it) }
            if (viableDetourBearingRad != null) add(viableDetourBearingRad)
        }.takeLast(4)

        val hits = prev?.hitCount ?: 0
        val fails = (prev?.failCount ?: 0) + 1
        val consec = (prev?.consecutiveFailures ?: 0) + 1
        val decayedConf = if (prev != null) {
            (prev.confidence * if (consec >= 2) 0.55f else 0.80f).coerceIn(0.15f, 0.90f)
        } else 0.30f

        val updated = SpatialNodeRecord(
            mapVersion = mapVersion,
            calibrationVersion = calibrationVersion,
            mapId = node.pos.mapId,
            layerId = node.pos.layer,
            nodeId = node.id,
            materialName = node.material,
            attachmentType = if (inferredAttachment != GatherAttachmentType.UNKNOWN) inferredAttachment
                else prev?.attachmentType ?: GatherAttachmentType.UNKNOWN,
            heightRelation = if (inferredHeight != GatherHeightRelation.UNKNOWN) inferredHeight
                else prev?.heightRelation ?: GatherHeightRelation.UNKNOWN,
            standSamples = prev?.standSamples.orEmpty(),
            failedApproachBearingsRad = failedList,
            detourBearingsRad = detours,
            hitCount = hits,
            failCount = fails,
            consecutiveFailures = consec,
            error95Units = ((prev?.error95Units ?: 1.8f) + 0.35f).coerceAtMost(4.5f),
            confidence = decayedConf,
            lastVerifiedWallMs = prev?.lastVerifiedWallMs ?: nowWallMs
        )
        putBounded(key, updated)
        save()
    }

    private fun putBounded(key: NodeKey, rec: SpatialNodeRecord) {
        while (records.size >= maxEntries) {
            val eldest = records.keys.firstOrNull() ?: break
            records.remove(eldest)
        }
        records[key] = rec
    }

    private fun load() {
        val f = file ?: return
        if (!f.isFile) return
        runCatching {
            f.forEachLine { line ->
                if (line.isBlank() || line.startsWith("#")) return@forEachLine
                val o = Json.parseToJsonElement(line).jsonObject
                val mapId = o["mapId"]?.jsonPrimitive?.intOrNull ?: 2
                val layerId = o["layerId"]?.jsonPrimitive?.intOrNull ?: 0
                val nodeId = o["nodeId"]?.jsonPrimitive?.intOrNull ?: return@forEachLine
                val standsArr = o["stands"]?.jsonArray
                val stands = buildList {
                    standsArr?.forEach { el ->
                        val s = el.jsonObject
                        add(
                            VerifiedStandSample(
                                offsetFromNodeX = (s["dx"]?.jsonPrimitive?.doubleOrNull ?: 0.0).toFloat(),
                                offsetFromNodeY = (s["dy"]?.jsonPrimitive?.doubleOrNull ?: 0.0).toFloat(),
                                approachBearingRad = s["bearing"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                                verifiedAtWallMs = s["ts"]?.jsonPrimitive?.longOrNull ?: 0L
                            )
                        )
                    }
                }
                val fails = o["failedAngles"]?.jsonArray?.mapNotNull { it.jsonPrimitive.doubleOrNull }.orEmpty()
                val dets = o["detours"]?.jsonArray?.mapNotNull { it.jsonPrimitive.doubleOrNull }.orEmpty()
                val srfName = o["surface"]?.jsonPrimitive?.contentOrNull ?: "UNKNOWN"
                val hgtName = o["height"]?.jsonPrimitive?.contentOrNull ?: "UNKNOWN"
                val rec = SpatialNodeRecord(
                    mapVersion = o["mapVersion"]?.jsonPrimitive?.contentOrNull ?: DEFAULT_MAP_VERSION,
                    calibrationVersion = o["calibVersion"]?.jsonPrimitive?.contentOrNull ?: GatherMotionCalibration.DEFAULT_VERSION,
                    mapId = mapId,
                    layerId = layerId,
                    nodeId = nodeId,
                    materialName = o["material"]?.jsonPrimitive?.contentOrNull ?: "",
                    attachmentType = runCatching { GatherAttachmentType.valueOf(srfName) }
                        .getOrDefault(GatherAttachmentType.UNKNOWN),
                    heightRelation = runCatching { GatherHeightRelation.valueOf(hgtName) }
                        .getOrDefault(GatherHeightRelation.UNKNOWN),
                    standSamples = stands,
                    failedApproachBearingsRad = fails,
                    detourBearingsRad = dets,
                    hitCount = o["hits"]?.jsonPrimitive?.intOrNull ?: 0,
                    failCount = o["fails"]?.jsonPrimitive?.intOrNull ?: 0,
                    consecutiveFailures = o["consecFails"]?.jsonPrimitive?.intOrNull ?: 0,
                    error95Units = (o["error95"]?.jsonPrimitive?.doubleOrNull ?: 1.5).toFloat(),
                    confidence = (o["confidence"]?.jsonPrimitive?.doubleOrNull ?: 0.5).toFloat(),
                    lastVerifiedWallMs = o["updatedMs"]?.jsonPrimitive?.longOrNull ?: 0L
                )
                putBounded(NodeKey(mapId, layerId, nodeId), rec)
            }
        }
    }

    private fun save() {
        val f = file ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val text = buildString {
                for (r in records.values) {
                    val obj = buildJsonObject {
                        put("mapVersion", r.mapVersion)
                        put("calibVersion", r.calibrationVersion)
                        put("mapId", r.mapId)
                        put("layerId", r.layerId)
                        put("nodeId", r.nodeId)
                        put("material", r.materialName)
                        put("surface", r.attachmentType.name)
                        put("height", r.heightRelation.name)
                        put("stands", buildJsonArray {
                            for (s in r.standSamples) {
                                add(buildJsonObject {
                                    put("dx", round3(s.offsetFromNodeX))
                                    put("dy", round3(s.offsetFromNodeY))
                                    put("bearing", round3(s.approachBearingRad.toFloat()))
                                    put("ts", s.verifiedAtWallMs)
                                })
                            }
                        })
                        put("failedAngles", buildJsonArray {
                            r.failedApproachBearingsRad.forEach { add(JsonPrimitive(round3(it.toFloat()))) }
                        })
                        put("detours", buildJsonArray {
                            r.detourBearingsRad.forEach { add(JsonPrimitive(round3(it.toFloat()))) }
                        })
                        put("hits", r.hitCount)
                        put("fails", r.failCount)
                        put("consecFails", r.consecutiveFailures)
                        put("error95", round3(r.error95Units))
                        put("confidence", round3(r.confidence))
                        put("updatedMs", r.lastVerifiedWallMs)
                    }
                    append(obj.toString()).append('\n')
                }
            }
            f.writeText(text)
        }
    }

    companion object {
        const val DEFAULT_MAP_VERSION = "bd70cde160dbd523926208d9fa8961a1"
        const val MAX_STAND_SAMPLES_PER_NODE = 4
        const val MAX_FAILED_ANGLES = 6

        private fun round3(v: Float): Double =
            if (!v.isFinite()) 0.0 else String.format(Locale.US, "%.3f", v).toDouble()
    }
}
