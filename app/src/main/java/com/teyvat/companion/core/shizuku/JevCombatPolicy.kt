package com.teyvat.companion.core.shizuku

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.util.Locale
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.tanh

/**
 * Environmental hazard & posture context fed to [JevCombatSpecialist] during combat so melee combos
 * never lunge off coastal boulders into deep water or cliffs.
 */
data class CombatTerrainContext(
    val waterAheadRisk: Float = 0f,
    val dropoffRisk: Float = 0f,
    val isSwimming: Boolean = false,
    val blockedAhead: Float = 0f,
    val staminaRatio: Float = 1f,
    val verifiedGround: Boolean = false
)

/**
 * Compact 20-dimensional combat state vector (strictly decoupled from 64D navigation replay).
 * Missing/unobserved signals carry explicit validity masks; never fabricates skill readiness.
 */
data class CombatObservation(
    val activeHp: Float,
    val hpDelta: Float,
    val slot0Hp: Float,
    val slot1Hp: Float,
    val slot2Hp: Float,
    val slot0Swappable: Float,
    val slot1Swappable: Float,
    val slot2Swappable: Float,
    val partyAliveNorm: Float,
    val combatEngaged: Float,
    val combatScore: Float,
    val enemyDirection: Float,
    val enemyIndicator: Float,
    val skillEReady: Float,
    val burstQReady: Float,
    val waterAheadRisk: Float,
    val dropoffRisk: Float,
    val isSwimming: Float,
    val staminaRatio: Float,
    val combatTickNorm: Float
) {
    fun toFloatArray(): FloatArray = floatArrayOf(
        activeHp.coerceIn(0f, 1f),
        hpDelta.coerceIn(-1f, 1f),
        slot0Hp.coerceIn(0f, 1f),
        slot1Hp.coerceIn(0f, 1f),
        slot2Hp.coerceIn(0f, 1f),
        slot0Swappable.coerceIn(0f, 1f),
        slot1Swappable.coerceIn(0f, 1f),
        slot2Swappable.coerceIn(0f, 1f),
        partyAliveNorm.coerceIn(0f, 1f),
        combatEngaged.coerceIn(0f, 1f),
        combatScore.coerceIn(0f, 1f),
        enemyDirection.coerceIn(-1f, 1f),
        enemyIndicator.coerceIn(0f, 1f),
        skillEReady.coerceIn(0f, 1f),
        burstQReady.coerceIn(0f, 1f),
        waterAheadRisk.coerceIn(0f, 1f),
        dropoffRisk.coerceIn(0f, 1f),
        isSwimming.coerceIn(0f, 1f),
        staminaRatio.coerceIn(0f, 1f),
        combatTickNorm.coerceIn(0f, 1f)
    )

    companion object {
        const val DIM = 20

        fun fromSnapshot(
            snap: ScreenStateSnapshot,
            terrain: CombatTerrainContext,
            prevHp: Float,
            combatTick: Int
        ): CombatObservation {
            val hps = snap.partySlotHpRatios
            val keys = snap.partySlotKeys
            fun hpAt(i: Int) = if (i < hps.size) hps[i] else 0f
            fun swapAt(i: Int) = if (!snap.partyDimmed && !snap.breakFreePrompt &&
                i < hps.size && hps[i] > 0.04f && i < keys.size && keys[i] != 0) 1f else 0f
            return CombatObservation(
                activeHp = snap.activeHpRatio,
                hpDelta = if (prevHp >= 0f) (snap.activeHpRatio - prevHp) else 0f,
                slot0Hp = hpAt(0),
                slot1Hp = hpAt(1),
                slot2Hp = hpAt(2),
                slot0Swappable = swapAt(0),
                slot1Swappable = swapAt(1),
                slot2Swappable = swapAt(2),
                partyAliveNorm = snap.partyAliveCount / 4f,
                combatEngaged = if (snap.combatEngaged) 1f else 0f,
                combatScore = snap.combatScore,
                enemyDirection = snap.enemyDirectionHint,
                enemyIndicator = if (snap.enemyIndicatorVisible) 1f else 0f,
                skillEReady = if (snap.skillEReady) 1f else 0f,
                burstQReady = if (snap.burstQReady) 1f else 0f,
                waterAheadRisk = terrain.waterAheadRisk,
                dropoffRisk = terrain.dropoffRisk,
                isSwimming = if (terrain.isSwimming) 1f else 0f,
                staminaRatio = terrain.staminaRatio,
                combatTickNorm = (combatTick / 40f).coerceIn(0f, 1f)
            )
        }
    }
}

/**
 * Pure-Kotlin inference engine for trained Combat Policy candidates (`mlp` or `gru` JSON exported
 * by `ml/train_combat_policy.py`). Measure on the target device in SHADOW before enabling ACTIVE.
 */
class JevCombatPolicyNet private constructor(
    val arch: String,
    val inputDim: Int,
    val hiddenDim: Int,
    val numActions: Int,
    private val mean: FloatArray,
    private val std: FloatArray,
    // MLP weights: fc1(hidden x input), fc2(hidden x hidden)
    private val fc1W: Array<FloatArray>?,
    private val fc1B: FloatArray?,
    private val fc2W: Array<FloatArray>?,
    private val fc2B: FloatArray?,
    // GRU weights: inProj(hidden x input), wIh(3*hidden x hidden), bIh, wHh(3*hidden x hidden), bHh
    private val inW: Array<FloatArray>?,
    private val inB: FloatArray?,
    private val gruWih: Array<FloatArray>?,
    private val gruBih: FloatArray?,
    private val gruWhh: Array<FloatArray>?,
    private val gruBhh: FloatArray?,
    // Shared output heads: actionHead(numActions x hidden), stickHead(3 x hidden)
    private val actW: Array<FloatArray>,
    private val actB: FloatArray,
    private val stickW: Array<FloatArray>,
    private val stickB: FloatArray
) {
    data class Prediction(
        val actionIndex: Int,
        val action: CombatActionType,
        val actionProbs: FloatArray,
        val lx: Float,
        val ly: Float,
        val rx: Float
    )

    private var hState = FloatArray(hiddenDim)

    fun reset() {
        hState.fill(0f)
    }

    fun predict(obs: FloatArray): Prediction {
        require(obs.size == inputDim) { "Expected $inputDim combat features, got ${obs.size}" }
        val x = FloatArray(inputDim) { i ->
            val s = std[i].takeIf { it > 1e-6f } ?: 1f
            ((obs[i] - mean[i]) / s).coerceIn(-8f, 8f)
        }
        val h: FloatArray = if (arch == "gru") {
            val emb = silu(linear(x, inW!!, inB!!))
            val gi = linear(emb, gruWih!!, gruBih!!)
            val gh = linear(hState, gruWhh!!, gruBhh!!)
            val next = FloatArray(hiddenDim)
            for (i in 0 until hiddenDim) {
                val r = sigmoid(gi[i] + gh[i])
                val z = sigmoid(gi[hiddenDim + i] + gh[hiddenDim + i])
                val n = tanh((gi[2 * hiddenDim + i] + r * gh[2 * hiddenDim + i]).toDouble()).toFloat()
                next[i] = (1f - z) * n + z * hState[i]
            }
            hState = next
            next
        } else {
            val h1 = silu(linear(x, fc1W!!, fc1B!!))
            silu(linear(h1, fc2W!!, fc2B!!))
        }
        val logits = linear(h, actW, actB)
        val probs = softmax(logits)
        var bestIdx = 0
        for (i in 1 until probs.size) if (probs[i] > probs[bestIdx]) bestIdx = i
        val stickRaw = linear(h, stickW, stickB)
        return Prediction(
            actionIndex = bestIdx,
            action = ACTION_ORDER.getOrElse(bestIdx) { CombatActionType.ATTACK_COMBO },
            actionProbs = probs,
            lx = tanh(stickRaw[0].toDouble()).toFloat(),
            ly = tanh(stickRaw[1].toDouble()).toFloat(),
            rx = tanh(stickRaw[2].toDouble()).toFloat()
        )
    }

    private fun linear(x: FloatArray, w: Array<FloatArray>, b: FloatArray): FloatArray {
        val out = FloatArray(b.size)
        for (i in b.indices) {
            var acc = b[i]
            val row = w[i]
            for (j in x.indices) acc += row[j] * x[j]
            out[i] = acc
        }
        return out
    }

    private fun silu(v: FloatArray): FloatArray = FloatArray(v.size) { i ->
        v[i] * sigmoid(v[i])
    }

    private fun sigmoid(v: Float): Float = (1.0 / (1.0 + exp(-v.toDouble()))).toFloat()

    private fun softmax(logits: FloatArray): FloatArray {
        var maxV = Float.NEGATIVE_INFINITY
        for (v in logits) maxV = max(maxV, v)
        val out = FloatArray(logits.size)
        var sum = 0.0
        for (i in logits.indices) {
            val e = exp((logits[i] - maxV).toDouble())
            out[i] = e.toFloat()
            sum += e
        }
        val inv = if (sum > 0.0) (1.0 / sum).toFloat() else (1f / logits.size)
        for (i in out.indices) out[i] *= inv
        return out
    }

    companion object {
        val ACTION_ORDER: List<CombatActionType> = listOf(
            CombatActionType.ATTACK_COMBO,
            CombatActionType.CAST_SKILL_E,
            CombatActionType.CAST_BURST_Q,
            CombatActionType.DODGE_IFRAME,
            CombatActionType.SHIELD_OR_HEAL_SKILL,
            CombatActionType.EMERGENCY_SWAP,
            CombatActionType.ROTATE_TEAMMATE,
            CombatActionType.FACE_TARGET,
            CombatActionType.HOLD_SKILL_E,
            CombatActionType.WAIT_OBSERVE,
            CombatActionType.APPROACH_TARGET
        )

        fun actionToIndex(action: CombatActionType): Int =
            ACTION_ORDER.indexOf(action).also { require(it >= 0) }

        fun fromJson(jsonText: String): JevCombatPolicyNet {
            val root = Json.parseToJsonElement(jsonText).jsonObject
            val arch = root["arch"]!!.jsonPrimitive.content
            val inputDim = root["input_dim"]!!.jsonPrimitive.int
            val hiddenDim = root["hidden_dim"]!!.jsonPrimitive.int
            val numActions = root["num_actions"]!!.jsonPrimitive.int
            val mean = vec(root["mean"]!!.jsonArray)
            val std = vec(root["std"]!!.jsonArray)
            val weights = root["weights"]!!.jsonObject
            require(arch == "gru" || arch == "mlp")
            val v2 = inputDim == JevCombatSpecialist.FEATURE_DIM
            require(root["schema"]?.jsonPrimitive?.content == if (v2) "jev_combat_policy_v2" else "jev_combat_policy_v1")
            require(v2 || inputDim == CombatObservation.DIM)
            require(numActions == if (v2) ACTION_ORDER.size else 7)
            require(root["action_names"]!!.jsonArray.map { it.jsonPrimitive.content } == ACTION_ORDER.take(numActions).map { it.name })
            require(hiddenDim in 1..256 && mean.size == inputDim && std.size == inputDim && std.all { it > 0f })
            fun layer(w: String, b: String, rows: Int, cols: Int) {
                val matrix = weights[w]!!.jsonArray
                require(matrix.size == rows && matrix.all { it.jsonArray.size == cols } && weights[b]!!.jsonArray.size == rows)
            }
            if (arch == "gru") {
                layer("in_w", "in_b", hiddenDim, inputDim)
                layer("gru_w_ih", "gru_b_ih", 3 * hiddenDim, hiddenDim)
                layer("gru_w_hh", "gru_b_hh", 3 * hiddenDim, hiddenDim)
            } else {
                layer("fc1_w", "fc1_b", hiddenDim, inputDim)
                layer("fc2_w", "fc2_b", hiddenDim, hiddenDim)
            }
            layer("act_w", "act_b", numActions, hiddenDim)
            layer("stick_w", "stick_b", 3, hiddenDim)
            return if (arch == "gru") {
                JevCombatPolicyNet(
                    arch = arch, inputDim = inputDim, hiddenDim = hiddenDim, numActions = numActions,
                    mean = mean, std = std,
                    fc1W = null, fc1B = null, fc2W = null, fc2B = null,
                    inW = mat(weights["in_w"]!!.jsonArray), inB = vec(weights["in_b"]!!.jsonArray),
                    gruWih = mat(weights["gru_w_ih"]!!.jsonArray), gruBih = vec(weights["gru_b_ih"]!!.jsonArray),
                    gruWhh = mat(weights["gru_w_hh"]!!.jsonArray), gruBhh = vec(weights["gru_b_hh"]!!.jsonArray),
                    actW = mat(weights["act_w"]!!.jsonArray), actB = vec(weights["act_b"]!!.jsonArray),
                    stickW = mat(weights["stick_w"]!!.jsonArray), stickB = vec(weights["stick_b"]!!.jsonArray)
                )
            } else {
                JevCombatPolicyNet(
                    arch = "mlp", inputDim = inputDim, hiddenDim = hiddenDim, numActions = numActions,
                    mean = mean, std = std,
                    fc1W = mat(weights["fc1_w"]!!.jsonArray), fc1B = vec(weights["fc1_b"]!!.jsonArray),
                    fc2W = mat(weights["fc2_w"]!!.jsonArray), fc2B = vec(weights["fc2_b"]!!.jsonArray),
                    inW = null, inB = null, gruWih = null, gruBih = null, gruWhh = null, gruBhh = null,
                    actW = mat(weights["act_w"]!!.jsonArray), actB = vec(weights["act_b"]!!.jsonArray),
                    stickW = mat(weights["stick_w"]!!.jsonArray), stickB = vec(weights["stick_b"]!!.jsonArray)
                )
            }
        }

        private fun vec(arr: JsonArray): FloatArray = FloatArray(arr.size) { arr[it].jsonPrimitive.float.also { x -> require(x.isFinite()) } }
        private fun mat(arr: JsonArray): Array<FloatArray> = Array(arr.size) { vec(arr[it].jsonArray) }
    }
}

/**
 * Independent JSONL recorder. CombatRuntime writes beside the workflow replay.
 * Properly aligns `(s_t, a_t, r_t, s_{t+1})` across consecutive combat ticks without ever mixing
 * across sessions or leaking into the 64D navigation replay stream.
 */
class JevCombatReplayLogger(
    private val path: String = DEFAULT_PATH
) {
    private data class Pending(
        val sessionId: String,
        val camp: String,
        val monoMs: Long,
        val obs: FloatArray,
        val actionIdx: Int,
        val actionName: String,
        val lx: Float,
        val ly: Float,
        val rx: Float,
        val dpad: Int,
        val buttonsMask: Int,
        val rt: Float,
        val executed: Boolean,
        val overridden: Boolean,
        val hp: Float,
        val swimming: Boolean,
        val encounter: Int, val holdMs: Long, val prediction: Int, val source: String, val key: Int
    )

    private var writer: BufferedWriter? = null
    private var pending: Pending? = null
    val isOpen: Boolean get() = writer != null
    var loggedSteps: Int = 0
        private set

    fun open() {
        runCatching {
            val f = File(path)
            f.parentFile?.mkdirs()
            writer = BufferedWriter(FileWriter(f, true))
        }
    }

    fun recordStep(
        sessionId: String,
        camp: String,
        monoMs: Long,
        obs: CombatObservation,
        decision: CombatDecision,
        executed: Boolean = true,
        overridden: Boolean = false,
        features: FloatArray = obs.toFloatArray(),
        encounter: Int = 0, prediction: Int = -1, source: String = "rules", key: Int = 0
    ) {
        val vec = features
        require(vec.size == CombatObservation.DIM || vec.size == JevCombatSpecialist.FEATURE_DIM)
        pending?.let { prev ->
            if (prev.sessionId == sessionId && prev.encounter == encounter && (monoMs - prev.monoMs) in 1L..5_000L) {
                emit(prev, obs, terminated = false, nextKey = key)
            }
        }
        pending = Pending(
            sessionId = sessionId,
            camp = camp,
            monoMs = monoMs,
            obs = vec,
            actionIdx = JevCombatPolicyNet.actionToIndex(decision.action),
            actionName = decision.action.name,
            lx = decision.lx,
            ly = decision.ly,
            rx = decision.rx,
            dpad = decision.dpad,
            buttonsMask = decision.buttonsMask,
            rt = decision.rt,
            executed = executed,
            overridden = overridden,
            hp = obs.activeHp,
            swimming = obs.isSwimming > 0.5f, encounter = encounter, holdMs = decision.holdMs,
            prediction = prediction, source = source, key = key
        )
    }

    fun finishEncounter(obs: CombatObservation, cleared: Boolean, key: Int = 0) {
        val prev = pending ?: return
        pending = null
        emit(prev, obs, terminated = true, clearedBonus = if (cleared) 2.0f else 0f, nextKey = key)
    }

    fun discardPending() {
        pending = null
    }

    fun close() {
        pending = null
        runCatching {
            writer?.flush()
            writer?.close()
        }
        writer = null
    }

    private fun emit(prev: Pending, next: CombatObservation, terminated: Boolean, clearedBonus: Float = 0f, nextKey: Int) {
        val w = writer ?: return
        val hpDelta = if (prev.obs.size == CombatObservation.DIM || prev.key != 0 && prev.key == nextKey) next.activeHp - prev.hp else 0f
        var reward = clearedBonus + hpDelta * 2.5f
        if (!prev.swimming && next.isSwimming > 0.5f) reward -= 1.5f
        if (next.activeHp <= 0.02f) reward -= 3.0f
        val sb = StringBuilder(512)
        val schema = if (prev.obs.size == CombatObservation.DIM) "combat_v1" else "combat_v2"
        sb.append("{\"schema\":\"").append(schema).append("\",\"session\":\"").append(escape(prev.sessionId))
            .append("\",\"camp\":\"").append(escape(prev.camp))
            .append("\",\"mono_ms\":").append(prev.monoMs)
            .append(",\"encounter\":").append(prev.encounter)
            .append(",\"hold_ms\":").append(prev.holdMs)
            .append(",\"prediction\":").append(prev.prediction)
            .append(",\"source\":\"").append(escape(prev.source)).append("\"")
            .append(",\"obs\":[")
        for (i in prev.obs.indices) {
            if (i > 0) sb.append(',')
            sb.append(String.format(Locale.US, "%.4f", prev.obs[i]))
        }
        sb.append("],\"action_idx\":").append(prev.actionIdx)
            .append(",\"action\":\"").append(prev.actionName)
            .append("\",\"lx\":").append(String.format(Locale.US, "%.3f", prev.lx))
            .append(",\"ly\":").append(String.format(Locale.US, "%.3f", prev.ly))
            .append(",\"rx\":").append(String.format(Locale.US, "%.3f", prev.rx))
            .append(",\"dpad\":").append(prev.dpad)
            .append(",\"mask\":").append(prev.buttonsMask)
            .append(",\"rt\":").append(String.format(Locale.US, "%.2f", prev.rt))
            .append(",\"executed\":").append(prev.executed)
            .append(",\"overridden\":").append(prev.overridden)
            .append(",\"reward\":").append(String.format(Locale.US, "%.4f", reward))
            .append(",\"next_hp\":").append(String.format(Locale.US, "%.4f", next.activeHp))
            .append(",\"next_engaged\":").append(next.combatEngaged > 0.5f)
            .append(",\"next_indicator\":").append(next.enemyIndicator > 0.5f)
            .append(",\"next_swimming\":").append(next.isSwimming > 0.5f)
            .append(",\"terminated\":").append(terminated)
            .append('}')
        runCatching {
            w.write(sb.toString())
            w.newLine()
            w.flush()
            loggedSteps++
        }
    }

    private fun escape(s: String): String = s.replace("\\", "\\\\").replace("\"", "\\\"")

    companion object {
        const val DEFAULT_PATH = "/data/local/tmp/jev_combat_replay.jsonl"
    }
}
