package com.teyvat.companion.core.shizuku

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.delay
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

/** Recognition is local and only runs for the selected X row or a pending receipt. */
internal class GatherRuntime(
    val route: GatherRoute, private val pad: ShizukuExecutor, private val log: (String) -> Unit
) : AutoCloseable {
    private val reader = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    private var glintPixels = IntArray(0)
    private val background = ClimbBackground()
    override fun close() = reader.close()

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

    fun finish(result: GatherResult) {
        val n = checkNotNull(route.current)
        route.finish(result)
        log("gather_result=$result id=${n.id} item=${n.material} ${route.summary()}")
    }

    // The toast may expire while GPS is recovering. Read it before localization, without moving.
    suspend fun observeReceipt(b: Bitmap, now: Long): Boolean {
        val item = route.current?.material ?: return false
        if (route.pendingAt < 0) return false
        pad.gamepadReset()
        val elapsed = now - route.pendingAt
        val lines = if (elapsed in 0..4500) obtained(b) else emptyList()
        val count = GatherEvidence.pickedCount(lines, item)
        val evidence = lines.filter { GatherEvidence.normalize(it).contains(item) }.take(3).map { it.take(18) }
        log("gather_receipt item=$item before=${route.beforeCount} now=$count ms=$elapsed lines=$evidence")
        if (count > route.beforeCount) finish(GatherResult.RECEIPT)
        else if (elapsed >= 3100L || elapsed < 0) finish(GatherResult.UNVERIFIED)
        else delay(160L)
        return true
    }

    /** true consumes this frame. After a movement or an X press the next decision needs a fresh fix. */
    suspend fun handle(b: Bitmap, pos: NavPoint, f: GenshinFrameFeatures, heading: Double,
                       now: Long, ncc: Float): Boolean {
        val node = checkNotNull(route.current)
        val distance = pos.distanceTo(node.pos)
        val item = node.material
        if (++route.routeTicks > 260) {
            pad.gamepadReset()
            finish(GatherResult.BLOCKED)
            return true
        }
        val otherPosture = f.isSwimming || f.isDiving || f.isAirborne || f.isGliding
        if (route.routeTicks == 1 || !f.isClimbing || otherPosture) background.reset()
        val changed = if (f.isClimbing && !otherPosture)
            background.changedFraction(b) else 1f
        val recovery = route.climb.step(pos, distance, f.isClimbing, otherPosture, changed, f.staminaRatio)
        if (recovery != GatherClimbRecovery.Action.PASS) {
            route.lastSeen = 0
            pad.gamepadReset()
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
                GatherClimbRecovery.Action.STOP -> finish(GatherResult.BLOCKED)
                GatherClimbRecovery.Action.PASS -> Unit
            }
            return true
        }
        if (distance > 19f || f.isClimbing || otherPosture) {
            route.lastSeen = 0
            return false
        }
        pad.gamepadReset()
        if (++route.searchTicks > 28) {
            finish(if (route.closeFrames > 0) GatherResult.EMPTY else GatherResult.BLOCKED)
            return true
        }
        if (route.searchTicks % 4 == 1) {
            log("gather_probe d=$distance ncc=$ncc heading=${f.headingObserved} risk=${f.lowerDropoffRisk}/${f.v7.cnnWaterAheadRisk}/${f.v8.cnnDropoffRisk} age=${System.nanoTime()/1_000_000L-now}")
        }
        val row = GatherPrompt.selectedRow(b)
        if (row != null && distance <= 13f) {
            // farmer-pad at 960x600: the mint icon extends to x=586, text starts at x=598.
            val left = .5f + .186f*b.height/b.width
            val label = read(b, left, row-.027f, .239f*b.height/b.width, .056f).joinToString("")
            log("gather_prompt=$label want=$item d=${distance.toInt()}")
            if (GatherEvidence.selected(label, item)) {
                if (++route.lastSeen < 2) {
                    route.beforeCount = GatherEvidence.pickedCount(obtained(b), item)
                    delay(100L)
                    return true
                }
                if (System.nanoTime()/1_000_000L - now > 750L) return true
                check(pad.gamepadSetState(buttonsMask = UhidVirtualGamepad.BTN_X))
                route.pendingAt = System.nanoTime()/1_000_000L
                route.presses++
                log("gather_press id=${node.id} item=$item")
                try { delay(100L) } finally { pad.gamepadReset() }
                delay(300L)
                return true
            }
        }
        route.lastSeen = 0
        if (route.needDetour(distance)) {
            log("gather_detour id=${node.id} d=$distance")
            return false
        }
        if (ncc < .44f || !f.headingObserved || f.lowerDropoffRisk >= .30f ||
            f.v7.cnnWaterAheadRisk >= .45f || f.v8.cnnDropoffRisk >= .40f) {
            delay(180L)
            return true
        }
        val goal = route.searchGoal(distance)
        val step = goal.distanceTo(pos)
        val hint = if (row == null && distance <= 12f && route.glintSteps < 4 &&
            f.lowerDropoffRisk < .15f && f.staminaRatio > .25f) {
            if (glintPixels.size != b.width*b.height) glintPixels = IntArray(b.width*b.height)
            b.getPixels(glintPixels,0,b.width,0,0,b.width,b.height)
            GatherGlint.detect(glintPixels,b.width,b.height)
        } else null
        val rel = hint?.angle ?: (atan2((goal.y-pos.y).toDouble(), (goal.x-pos.x).toDouble()) - heading)
        val speed = if (step < 7f) .72f else .92f
        if (System.nanoTime()/1_000_000L - now < 750L) {
            check(pad.gamepadSetState(lx = speed*sin(rel).toFloat(), ly = -speed*cos(rel).toFloat()))
            try {
                if (hint != null) {
                    route.glintSteps++
                    log("gather_glint id=${node.id} x=${hint.x} y=${hint.y} d=$distance")
                    delay(300L)
                } else delay((step*36).toLong().coerceIn(175L,460L))
            } finally { pad.gamepadReset() }
        }
        delay(190L)
        return true
    }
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
