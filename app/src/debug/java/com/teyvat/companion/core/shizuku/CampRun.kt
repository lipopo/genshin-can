package com.teyvat.companion.core.shizuku

import java.io.File

/** Isolated debug entry point. Never changes the movement-only OverlandRun CLI. */
object CampRun {
    data class Route(val x: Float, val y: Float, val viaStatue: Boolean)

    @JvmStatic fun main(args: Array<String>) {
        require(args.size == 5) { "CampRun <steps> <sessionDir> <x> <y> <windrise|resume>" }
        val steps = args[0].toInt().also { require(it in 1..500) }
        val dir = File(args[1]).canonicalFile
        require(dir.parent == "/data/local/tmp" && dir.name.matches(Regex("jev_camp_[0-9]+")) && dir.isDirectory)
        val x = args[2].toFloat()
        val y = args[3].toFloat()
        require(x in 680f..910f && y in 300f..640f && args[4] in setOf("windrise", "resume"))
        OverlandRun.runField(dir, steps, WaypointMode.OFF, false, Route(x, y, args[4] == "windrise"))
    }
}
