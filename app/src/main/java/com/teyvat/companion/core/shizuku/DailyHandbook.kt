package com.teyvat.companion.core.shizuku

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.teyvat.companion.core.agent.MissionOutcome
import kotlinx.coroutines.delay
import java.util.concurrent.TimeUnit

internal fun matchesWelkinLines(title: String, days: String, moonGraphic: Boolean = false): Boolean {
    if (listOf("购买", "续费", "支付", "充值", "价格", "￥", "¥").any { it in title || it in days }) return false
    val dayText = days.replace('I', '1').replace('l', '1').replace('O', '0')
    if ("领取今日空月祝福奖励" in title && Regex("剩余[0-9]{1,3}天").matches(dayText)) return true
    // A partial OCR result is usable only with the independently detected
    // moon, crest and two text bands. Never apply it to a map or a cutscene.
    if (!moonGraphic || title.length !in 9..15 || dayText.length !in 4..6 ||
        !dayText.any { it in '0'..'9' } || dayText.count { it in "剩余天" } < 2) return false
    val expected = "点击领取今日空月祝福奖励"
    var next = 0
    var matched = 0
    for (c in title) {
        val i = expected.indexOf(c, next)
        if (i < 0) continue
        matched++
        next = i + 1
    }
    return matched >= 9 && ("领取" in title || "点击" in title && "奖励" in title) &&
        ("空月" in title || "祝福" in title)
}

internal class DailyHandbook(
    private val pad: ShizukuExecutor,
    private val classifier: GenshinScreenStateClassifier,
    private val foreground: suspend () -> Boolean,
    private val log: (String) -> Unit,
    private val localizer: MinimapLocalizer?,
    private val anchors: List<TeyvatNavAnchor>,
    private val extractor: GenshinFrameFeatureExtractor
) : AutoCloseable {
    private val known = listOf("邪恶的扩张","兽内不合","为雪不净","霜冰收藏家")
    var commissionName = ""
        private set
    var destination: NavPoint? = null
    var landing: NavPoint? = null
    private val reader = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    override fun close() = reader.close()

    private suspend fun frame(): Bitmap? {
        if (!foreground()) return null
        val bytes = Base64.decode(pad.captureScreenBase64Jpeg(1600, 88), Base64.DEFAULT)
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }

    suspend fun hasWelkinPrompt(moonGraphic: Boolean = false): Boolean {
        val b = frame() ?: return false
        val sameScreen = moonGraphic && classifier.classify(b, true).state == GenshinScreenState.WELKIN_MOON
        // Only read the two centered lines, never the UID or the chat area.
        val crop = try {
            Bitmap.createBitmap(b, b.width * 32 / 100, b.height * 75 / 100,
                b.width * 36 / 100, b.height * 14 / 100)
        } finally { b.recycle() }
        val large = try {
            Bitmap.createScaledBitmap(crop, crop.width * 2, crop.height * 2, true)
        } finally { crop.recycle() }
        val rows = try { labels(large) } finally { large.recycle() }
        fun line(range: IntRange) = rows.filter { it.y in range && it.x in 45..915 }
            .sortedBy { it.x }.joinToString("") { it.name }
        val title = line(92..291)
        val days = line(312..484)
        val verified = matchesWelkinLines(title, days, sameScreen)
        log("welkin_ocr titleHits=${title.count { it in "点击领取今日空月祝福奖励" }} " +
            "dayHits=${days.count { it in "剩余天" }} graphic=$sameScreen verified=$verified")
        return verified
    }

    private suspend fun push(key: Int = 0, x: Float = 0f, y: Float = 0f) {
        check(foreground())
        try {
            check(pad.gamepadSetState(lx=x, ly=y, buttonsMask=key))
            delay(120)
        } finally { pad.gamepadReset() }
        delay(if (key != 0) 1350 else 380)
    }

    private data class Label(val name: String, val x: Int, val y: Int)
    private fun labels(b: Bitmap): List<Label> {
        val task = reader.process(InputImage.fromBitmap(b,0))
        val text = Tasks.await(task, 4500, TimeUnit.MILLISECONDS)
        return text.textBlocks.flatMap { it.lines }.mapNotNull {
            val r = it.boundingBox ?: return@mapNotNull null
            Label(it.text.filterNot(Char::isWhitespace).replace('內','内').replace('獸','兽').replace('淨','净').replace('擊','击').replace('敗','败').replace('敵','敌').replace("兽内不台","兽内不合"), r.centerX()*960/b.width, r.centerY()*600/b.height)
        }
    }

    // Xbox menu: the focused tile expands beyond its usual width and displays a white caret.
    private fun focus(b: Bitmap): Int? {
        fun g(x: Int, y: Int) = (b.getPixel(x*b.width/960, y*b.height/600) shr 8) and 255
        return (208..510).firstOrNull { y ->
            g(122,y)>210 && g(122,y+1)>210 && g(120,y)>175 && g(124,y)>175 &&
                g(110,y)<140 && g(134,y)<140 && g(75,y+7)<145 && g(169,y+7)<145
        }
    }

    // Only a verified handbook page can be dismissed during the switch to gathering.
    suspend fun leaveCommissionPage(): Boolean {
        val b = frame() ?: return false
        val rows = try { labels(b) } finally { b.recycle() }
        val commission = rows.any { it.x in 115..338 && it.y in 168..213 && "委托奖励" in it.name }
        val milestones = rows.any { it.x in 330..810 && it.y in 318..477 && "历练" in it.name }
        val back = rows.any { it.x in 794..895 && it.y in 474..510 &&
            (it.name.endsWith("返回") || it.name.endsWith("离开")) }
        if (!commission || !milestones || !back) return false
        push(UhidVirtualGamepad.BTN_A)
        return true
    }

    suspend fun run(requested: String): Pair<MissionOutcome,String> {
        commissionName = requested.takeIf { it in known }.orEmpty()
        var lastReading: DailyProgress? = null
        var scrolls = 0
        var moves = 0
        var opened = false
        var checked = false
        var entered = false
        var located = false
        var misses = 0
        repeat(22) {
            val b = frame() ?: return MissionOutcome.BLOCKED to "未获取到游戏画面"
            try {
                val snap = classifier.classify(b)
                if (!opened && !entered && moves == 0 && snap.isGamepadReady && !snap.combatEngaged) {
                    opened = true
                    push(UhidVirtualGamepad.BTN_START)
                    return@repeat
                }
                val rows = labels(b)
                if (snap.state == GenshinScreenState.PAIMON_MENU) {
                    val top = focus(b)
                    val col = rows.filter { it.x in 93..151 && it.y in 230..535 }
                    log("daily_menu focus=$top tiles=" + col.joinToString { "${it.name.take(7)}@${it.y}" })
                    if (top == null) return MissionOutcome.BLOCKED to "未识别派蒙菜单选中框"
                    val active = col.singleOrNull { it.y-top in 55..79 }
                    if (active?.name == "冒险之证" || active?.name == "冒险手册") {
                        if (checked) return MissionOutcome.BLOCKED to "冒险之证未打开"
                        checked = true
                        push(UhidVirtualGamepad.BTN_B)
                    } else if (!checked && (active?.name in listOf("商城","千星商城","背包") || (col.any { it.name == "背包" && it.y > top + 82 } && rows.any { it.name == "地图" })) && ++moves <= 3) {
                        push(y=1f)
                    } else return MissionOutcome.BLOCKED to "未核对到冒险之证入口"
                    return@repeat
                }
                val summary = rows.filter { it.x in 115..338 && it.y in 168..242 }.map { it.name }
                val rewards = rows.filter { it.x in 330..810 && it.y in 318..477 }.map { it.name }
                val page = summary.any { "委托奖励" in it } && rewards.any { "历练" in it }
                val reading = DailyProgress.read(summary,rewards) ?: if (page) {
                    log("daily_summary=$summary")
                    lastReading ?: run {
                        val crop = Bitmap.createBitmap(b,b.width*280/960,b.height*173/600,b.width*56/960,b.height*33/600)
                        val enlarged = Bitmap.createScaledBitmap(crop,crop.width*4,crop.height*4,true)
                        crop.recycle()
                        val count = try { labels(enlarged).joinToString("") { it.name } } finally { enlarged.recycle() }
                        DailyProgress.read(listOf("委托奖励", count), rewards)
                    }
                } else null
                val inside = rows.any { it.name.endsWith("定位") && it.x in 700..800 && it.y in 473..509 }
                if (reading != null || (page && inside && commissionName.isNotEmpty())) {
                    lastReading = reading
                    log("daily_progress=${reading?.completed}/4 resin=${reading?.resin}")
                    if (reading?.completed == 4) return MissionOutcome.PARTIAL_SUCCESS to "委托奖励已领 4/4，待核对协会额外奖励"
                    val choices = rows.filter { it.x in 380..555 && it.y in 137..308 }
                    log("daily_rows=" + choices.joinToString { "${it.name.take(10)}@${it.y}" })
                    if (commissionName.isEmpty()) {
                        commissionName = known.find { name -> requested == name }
                            ?: known.firstOrNull { name -> choices.any { it.name.endsWith(name) } }.orEmpty()
                    }
                    val goal = choices.singleOrNull { commissionName.isNotEmpty() && it.name.endsWith(commissionName) }
                    if (!located && commissionName.isNotEmpty()) {
                        if (inside) {
                            entered = true
                            val band = (137..309).filter { y ->
                                val c = b.getPixel(b.width*530/960,b.height*y/600)
                                (c and 255)>242 && (c shr 8 and 255)>245
                            }
                            if (band.size !in 24..69 || band.last()-band.first() > 69)
                                return MissionOutcome.BLOCKED to "选中行不明确"
                            val selected = (band.first()+band.last())/2
                            log("daily_choice=$selected goal=${goal?.y}")
                            if (goal != null && kotlin.math.abs(selected-goal.y)<23) {
                                val completed = (840..858).count { x ->
                                    val color = b.getPixel(x*b.width/960,selected*b.height/600)
                                    (color shr 8 and 255) - (color and 255) > 90
                                } >= 3
                                if (completed) return MissionOutcome.PARTIAL_SUCCESS to "该委托已标为完成"
                                located = true
                                push(UhidVirtualGamepad.BTN_B)
                            } else if (goal == null) {
                                if (++scrolls > 4) return MissionOutcome.BLOCKED to "未找到委托"
                                push(y=if(commissionName == known.last()) 1f else -1f)
                            } else push(y=if(selected<goal.y) 1f else -1f)
                            return@repeat
                        } else if (!entered && rows.any { "离开" in it.name && it.y in 473..509 }) {
                            entered = true
                            push(UhidVirtualGamepad.BTN_B)
                            return@repeat
                        }
                    }
                    return MissionOutcome.BLOCKED to "今日委托 ${reading?.completed ?: "待核对"}/4，未使用树脂"
                }
                if (snap.state == GenshinScreenState.WORLD_MAP && localizer != null) {
                    val target = rows.any { it.y < 55 && it.x > 645 && commissionName.isNotEmpty() && it.name.endsWith(commissionName) }
                    val hunt = rows.any { ("消灭所有魔物" in it.name || "击败所有敌人" in it.name || "击败所有魔物" in it.name) && it.x > 650 }
                    val track = rows.any { it.y > 529 && "追踪" in it.name }
                    val tracked = rows.any { it.y > 529 && ("停止追踪" in it.name || "取消追踪" in it.name) }
                    val regions = anchors.map { it.region.substringBefore('·') }.distinct().filter { region ->
                        region.length>=3 && rows.any { r -> r.x > 640 && r.y in 47..95 && region in r.name }
                    }.ifEmpty {
                        anchors.filter { a -> a.region.contains('·') && rows.any { r ->
                            a.region.substringAfter('·').length>=4 && a.region.substringAfter('·') in r.name } }
                            .map { it.region.substringBefore('·') }.distinct()
                    }
                    val area = anchors.filter { !it.isUnderground && it.kind == "waypoint" &&
                        it.region.substringBefore('·') in regions }
                    if (target || track) log("daily_task=" + rows.filter { it.x>630 && it.y<340 }.joinToString { it.name.take(35) })
                    log("daily_map target=$target hunt=$hunt track=$track anchors=${area.size}")
                    if (target && track && !hunt) {
                        return MissionOutcome.BLOCKED to "未核实清怪目标，未执行战斗"
                    }
                    if (target && hunt && area.isEmpty() && ++misses<=3) {
                        delay(250L)
                        return@repeat
                    }
                    if (!target && track && !located && rows.any { r -> r.x>645 && r.y<55 && known.any { r.name.endsWith(it) } }) {
                        push(UhidVirtualGamepad.BTN_A)
                        return@repeat
                    }
                    if (!target && !located && rows.any { "标记" in it.name && it.y > 535 }) {
                        var purple = 0
                        for (y in -10..10) for(x in -10..10) {
                            val c = b.getPixel((480+x)*b.width/960,(300+y)*b.height/600)
                            val r = c shr 16 and 255
                            val g = c shr 8 and 255
                            if (r-g > 14 && (c and 255)-r > 28) purple++
                        }
                        log("daily_map_center violet=$purple")
                        if (purple > 52 && requested !in known) {
                            located = true
                            push(UhidVirtualGamepad.BTN_B)
                            return@repeat
                        }
                        push(UhidVirtualGamepad.BTN_A)
                        return@repeat
                    }
                    if (target && hunt && track && area.isNotEmpty()) {
                        val seed = NavPoint(area.map { it.x }.average().toFloat(),area.map { it.y }.average().toFloat())
                        if (!tracked) {
                            push(UhidVirtualGamepad.BTN_B)
                            return@repeat
                        }
                        push(UhidVirtualGamepad.BTN_A)
                        return routeFromMap(seed, area)
                    }
                }
                if (located || snap.state == GenshinScreenState.WORLD_MAP) {
                    val p = IntArray(b.width*b.height)
                    b.getPixels(p,0,b.width,0,0,b.width,b.height)
                    val fix = localizer?.let { it.extraTiles?.recover(it,p,b.width,b.height) }
                    log("daily_map=$fix")
                }
                val safe = rows.filter { it.y < 577 && it.name.contains(Regex("冒险|委托|历练|奖励|领取|追踪|见闻|秘境|讨伐|每日|[0-4]/4|切换|地区|指引|传送|邪恶|扩张|定位|消灭|敌人|返回")) }
                log("daily_view=${snap.state} " + safe.joinToString { "${it.name.take(16)}@${it.x},${it.y}" })
                return MissionOutcome.BLOCKED to "未确认委托进度，停止操作"
            } finally { b.recycle() }
        }
        return MissionOutcome.BLOCKED to "超过日常检查上限"
    }

    private suspend fun routeFromMap(seed: NavPoint, area: List<TeyvatNavAnchor>): Pair<MissionOutcome,String> {
        val b = frame() ?: return MissionOutcome.BLOCKED to "未获取委托地图"
        val atlas = requireNotNull(localizer)
        val fix = try {
            val state = classifier.classify(b).state
            val p = IntArray(b.width*b.height)
            b.getPixels(p,0,b.width,0,0,b.width,b.height)
            val found = CommissionMap.locate(b,area) ?: atlas.region(seed).worldMap.locate(p,b.width,b.height,seed,radius=950f)
            log("daily_anchors=" + CommissionMap.markers(b))
            log("daily_map_after state=$state seed=$seed fix=$found")
            found?.takeIf { state == GenshinScreenState.WORLD_MAP && it.score >= .68f }
        } finally { b.recycle() } ?: return MissionOutcome.BLOCKED to "委托地图定位需复核"
        val wp = area.minByOrNull { it.point.distanceTo(fix.center) }
            ?: return MissionOutcome.BLOCKED to "没有可用锚点"
        if (wp.point.distanceTo(fix.center)>300f) return MissionOutcome.BLOCKED to "委托距离锚点过远"
        val result = ScriptedMapTeleporter(pad,extractor,atlas).teleportFromMap(fix.center,wp,log,landmarks=area,
            confirmWaypoint={ screen ->
                val text = labels(screen)
                val header = text.any { it.x > 650 && it.y < 47 && it.name.endsWith("传送锚点") }
                val button = text.any { it.x > 670 && it.y in 515..578 && "传送" in it.name }
                log("daily_drawer header=$header button=$button")
                header && button
            }) { screen ->
            val crop = Bitmap.createBitmap(screen, screen.width*629/960,screen.height*342/600,
                screen.width*101/960,screen.height*35/600)
            val enlarged = Bitmap.createScaledBitmap(crop,crop.width*3,crop.height*3,true)
            crop.recycle()
            val row = try { labels(enlarged).joinToString("") { it.name } } finally { enlarged.recycle() }
            val icon = CommissionMap.markers(screen).any { (x,y) -> x in 612f..622f && y in 354f..365f }
            var bright = 0
            for (y in 355..363) for (x in 584..592) {
                val c = screen.getPixel(x*screen.width/960,y*screen.height/600)
                if ((c shr 16 and 255)>202 && (c shr 8 and 255)>191 && (c and 255)>162) bright++
            }
            log("daily_waypoint row=${row.take(8)} icon=$icon caret=$bright")
            bright >= 9 && (row.contains("传送锚点") || (icon && "传送" in row))
        }
        if (result.success) {
            landing = result.landedPos
            destination = fix.center
        }
        return MissionOutcome.BLOCKED to result.detail
    }
}
