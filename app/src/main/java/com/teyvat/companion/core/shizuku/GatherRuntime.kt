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
    private var incidental: GatherNode? = null
    private var incidentalFrame = -1
    private var crestFrames = 0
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
        // If a previous same-material toast expired right after pressing X (e.g. 1 -> 0 -> 1),
        // track the lower baseline so the freshly arrived toast still counts as a genuine receipt.
        if (count < route.beforeCount) {
            route.beforeCount = count
        }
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
        if (route.routeTicks == 1) incidental = null
        val otherPosture = f.isSwimming || f.isDiving || f.isAirborne || f.isGliding
        // Do not carry a long uphill pulse across a narrow cliff edge.
        if (f.isClimbing && !otherPosture) crestFrames = 2
        if (crestFrames > 0 && !otherPosture && !f.isClimbing) {
            pad.gamepadReset()
            route.lastSeen = 0
            if (f.lowerDropoffRisk >= .30f || f.v8.cnnDropoffRisk >= .40f) {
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
                    pad.gamepadReset()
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
                pad.gamepadReset()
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
        if (distance > 19f || f.isClimbing || otherPosture) {
            route.lastSeen = 0
            route.tracker.updatePhase(distance, f.isClimbing, false, false, 1f - f.clearCenter, f.v7.cnnWaterAheadRisk, now)
            return false
        }
        // Check detour BEFORE consuming near-search ticks so obstacle detours don't starve close search.
        val selectedTarget = row != null && distance <= 13f && GatherEvidence.selected(label,item)
        if (!selectedTarget && route.needDetour(distance)) {
            if (route.flankGoal == null) {
                val wallNow = System.currentTimeMillis()
                route.obstacles.recordObstacle(pos, node.pos, "DETOUR_STALL", wasClimbing = false, nowMs = wallNow)
                route.flankGoal = route.obstacles.alternateApproachPoint(pos, node.pos, ++route.flankAttempts, wallNow)
            }
            log("gather_detour id=${node.id} d=$distance flank=${route.flankGoal?.let { "(${it.x.toInt()},${it.y.toInt()})" } ?: "none"}")
            return false
        }
        pad.gamepadReset()
        if (++route.searchTicks > 28 && !selectedTarget) {
            finish(route.searchOutcome())
            return true
        }
        if (route.searchTicks % 4 == 1) {
            val st = route.tracker.currentState
            log("gather_probe d=$distance ncc=$ncc heading=${f.headingObserved} phase=${st?.phase ?: "NEAR"} att=${st?.attachmentType ?: "UNKNOWN"} risk=${f.lowerDropoffRisk}/${f.v7.cnnWaterAheadRisk}/${f.v8.cnnDropoffRisk} age=${System.nanoTime()/1_000_000L-now}")
        }
        if (selectedTarget) {
            route.tracker.updatePhase(distance, false, true, false, 1f - f.clearCenter, f.v7.cnnWaterAheadRisk, now)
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
        // Clear flanking waypoint once reached so we pivot cleanly onto the alternate side of the target.
        route.flankGoal?.let { fg ->
            if (pos.distanceTo(fg) <= 5.5f) route.flankGoal = null
        }
        val rawHint = if (row == null && distance <= 14f &&
            f.lowerDropoffRisk < .18f && f.staminaRatio > .25f) {
            if (glintPixels.size != b.width*b.height) glintPixels = IntArray(b.width*b.height)
            b.getPixels(glintPixels,0,b.width,0,0,b.width,b.height)
            GatherGlint.detect(glintPixels,b.width,b.height)
        } else null
        val servo = route.tracker.observeGlint(rawHint, distance, 1f - f.clearCenter, now)
        route.tracker.updatePhase(distance, false, false, false, 1f - f.clearCenter, f.v7.cnnWaterAheadRisk, now)
        if (servo != null && System.nanoTime()/1_000_000L - now < 750L) {
            check(pad.gamepadSetState(lx = servo.lx, ly = servo.ly, rx = servo.rx))
            try {
                route.glintSteps++
                log("gather_glint id=${node.id} phase=${servo.phase} ${servo.detail} d=$distance")
                delay(servo.holdMs)
            } finally { pad.gamepadReset() }
            delay(170L)
            return true
        }
        val goal = route.flankGoal ?: route.searchGoal(distance)
        val step = goal.distanceTo(pos)
        val rel = atan2((goal.y-pos.y).toDouble(), (goal.x-pos.x).toDouble()) - heading
        val cautious = f.lowerDropoffRisk >= .10f || f.v8.cnnDropoffRisk >= .20f
        val speed = if (cautious) .50f else if (step < 7f) .72f else .92f
        if (System.nanoTime()/1_000_000L - now < 750L) {
            check(pad.gamepadSetState(lx = speed*sin(rel).toFloat(), ly = -speed*cos(rel).toFloat()))
            try {
                delay(if (cautious) 150L else (step*36).toLong().coerceIn(175L,460L))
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
