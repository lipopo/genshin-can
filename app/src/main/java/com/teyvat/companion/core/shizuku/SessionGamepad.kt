package com.teyvat.companion.core.shizuku

import android.graphics.BitmapFactory
import android.util.Base64
import com.teyvat.companion.core.agent.ActionGate
import com.teyvat.companion.core.agent.ActionGateContext
import com.teyvat.companion.core.agent.AgentActionProposal
import com.teyvat.companion.core.agent.AgentControlHub
import com.teyvat.companion.core.agent.ControlLease
import com.teyvat.companion.core.agent.ControlLeaseManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/** Each run carries its own token, including inside delayed recovery routines. */
internal class InputSession(val lease: ControlLease, val pkg: String) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<InputSession>
    var observedMs = 0L
    var snapshot: ScreenStateSnapshot? = null
    var navigation = false
    var awaitingSwapFrame = false
    var smoothTrajectoryBurst = false
    var lastForegroundVerifiedMs = -10_000L
    var lastForegroundOk = false
    val classifier = GenshinScreenStateClassifier()

    fun beginFrame() {
        navigation = true
        observedMs = System.nanoTime() / 1_000_000L
        snapshot = null
    }

    suspend fun observeUi(executor: ShizukuExecutor) {
        observedMs = System.nanoTime() / 1_000_000L
        snapshot = null
        val jpeg = Base64.decode(executor.captureScreenBase64Jpeg(1280, 80), Base64.DEFAULT)
        val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return
        try {
            snapshot = classifier.classify(bitmap, isGenshinForeground = true)
        } finally {
            bitmap.recycle()
        }
    }

    fun classifyFrame(jpeg: ByteArray, extractor: GenshinFrameFeatureExtractor, ly: Float, rx: Float): GenshinFrameFeatures? {
        val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return null
        return try {
            val snap = classifier.classify(bitmap, isGenshinForeground = true)
            snapshot = snap
            if (!snap.isGamepadReady || snap.confidence < 0.45f) null
            else extractor.extract(bitmap, targetBearingNorm = 0f, prevLy = ly, prevRx = rx)
        } finally {
            bitmap.recycle()
        }
    }
}

/** All autonomous gamepad owners share one serialized output stream. */
internal class SessionGamepad(
    private val delegate: ShizukuExecutor,
    private val manager: ControlLeaseManager,
    private val bound: InputSession? = null
) : ShizukuExecutor by delegate {
    private companion object { val writes = Mutex() }
    private val gate = ActionGate(manager, AgentControlHub.eventBus)
    private suspend fun session() = bound ?: coroutineContext[InputSession]

    override suspend fun gamepadReset(): Boolean = writes.withLock {
        val token = session()?.lease
        if (token == null && manager.currentLease() == null || manager.isValid(token)) delegate.gamepadReset() else false
    }

    suspend fun finish(lease: ControlLease) = withContext(NonCancellable) {
        writes.withLock {
            if (manager.isValid(lease)) {
                try {
                    runCatching { delegate.gamepadReset() }
                } finally {
                    manager.release(lease)
                }
            }
        }
    }

    override suspend fun gamepadSetState(
        lx: Float, ly: Float, rx: Float, ry: Float, lt: Float, rt: Float, dpad: Int, buttonsMask: Int
    ): Boolean = writes.withLock {
        val run = session() ?: error("缺少控制会话")
        fun checkOwner() {
            if (!manager.isValid(run.lease)) throw CancellationException("控制权已切换")
        }
        checkOwner()
        val before = run.snapshot?.state
        if (!run.navigation) run.observeUi(delegate)
        if (before == GenshinScreenState.REVIVE_FOOD || run.snapshot?.state == GenshinScreenState.REVIVE_FOOD) {
            if (before != run.snapshot?.state || lt != 0f || ry != 0f) {
                if (manager.isValid(run.lease)) delegate.gamepadReset()
                error("复苏弹窗状态变化或输入无效，等待重新观察")
            }
        }
        val now = System.nanoTime() / 1_000_000L
        val foreground = if (run.navigation && run.smoothTrajectoryBurst && run.lastForegroundOk &&
            now - run.lastForegroundVerifiedMs in 0L..180L
        ) {
            true
        } else {
            val activity = delegate.execShell(
                "dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity'", 1500L
            )
            val fg = activity.isSuccess && activity.stdout.split(' ', '\n', '\t').any { it.startsWith(run.pkg + "/") }
            run.lastForegroundVerifiedMs = now
            run.lastForegroundOk = fg
            fg
        }
        val connected = delegate.gamepadIsConnected()
        coroutineContext.ensureActive()
        checkOwner()
        val proposal = AgentActionProposal("live", 0, "gamepad", lx, ly, rx, rt, dpad, buttonsMask)
        val snap = run.snapshot
        val ctx = ActionGateContext(
            lease = run.lease, isAppForeground = foreground,
            screenState = snap?.state ?: GenshinScreenState.UNKNOWN,
            screenConfidence = snap?.confidence ?: 0f,
            controlMode = snap?.controlMode ?: GenshinControlMode.XBOX_GAMEPAD,
            gamepadConnected = connected, observationTimestampMs = run.observedMs,
            nowMs = now, allowUiActionsOnNonPlayable = !run.navigation
        )
        val result = gate.evaluate(proposal, proposal, ctx)
        if (!result.allowed || !connected || !lt.isFinite() || !ry.isFinite()) {
            if (manager.isValid(run.lease)) delegate.gamepadReset()
            error(result.rejectionReason ?: "手柄不可用或输入无效")
        }
        val a = result.executedAction
        checkOwner()
        check(delegate.gamepadSetState(a.lx, a.ly, a.rx, ry.coerceIn(-1f, 1f),
            lt.coerceIn(0f, 1f), a.rt, a.dpad, a.buttonsMask)) { "手柄写入失败" }
        if (run.navigation && a.dpad != UhidVirtualGamepad.DPAD_CENTER) run.awaitingSwapFrame = true
        true
    }
}
