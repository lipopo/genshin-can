package com.teyvat.companion.core.shizuku

import android.graphics.Bitmap
import com.teyvat.companion.core.agent.AgentActionProposal
import kotlin.math.*

/** Track the purple commission diamond in camera space, independent of terrain color. */
internal class CommissionGuide {
    private var buffer = IntArray(0)
    private var best = Float.MAX_VALUE
    private var missed = 0
    private var origin: NavPoint? = null
    private var stick = 0f
    private var turns = 0
    val stalled get() = missed >= 12 || turns >= 6

    fun steer(b: Bitmap, pos: NavPoint, goal: NavPoint, f: GenshinFrameFeatures, snap: ScreenStateSnapshot): AgentActionProposal? {
        val distance = pos.distanceTo(goal)
        // Ice reflects the sky and triggers the blue drop-off detector on this crossing.
        val ice = goal.distanceTo(NavPoint(-8323f,-5441f)) < 25f &&
            pos.x in -8500f..-8280f && pos.y in -5590f..-5405f
        if (!snap.isGamepadReady || snap.combatEngaged || f.isSwimming || f.isDiving || f.isClimbing ||
            f.isGliding || (!ice && (f.isAirborne || f.lowerDropoffRisk > .5f || f.v8.cnnDropoffRisk > .65f)) ||
            distance !in 11f..300f || !f.isOpenWorld) {
            origin = null
            return null
        }
        if (buffer.size != b.width*b.height) buffer = IntArray(b.width*b.height)
        b.getPixels(buffer,0,b.width,0,0,b.width,b.height)
        val x = markerX(buffer,b.width,b.height)
        val dx = ((x ?: 480)-480f)/480f
        val prev = origin
        if (x == null && prev == null && !ice) return null
        if (distance < best-3f) {
            best = distance
            missed = 0
        } else missed++
        val edge = abs(dx) > .59f
        val angle = when {
            edge -> 0f
            x != null -> atan(dx*.97f)
            prev != null && pos.distanceTo(prev) >= 6f -> correctedAngle(prev,pos,goal,stick)
            else -> stick
        }
        if (edge) {
            turns++
            origin = null
        } else {
            turns = 0
            if (prev == null || x != null || pos.distanceTo(prev) >= 6f) origin = pos
        }
        stick = angle
        return AgentActionProposal("commission",0,"委托追踪",lx=if(edge) 0f else sin(angle),
            ly=if(edge) 0f else -cos(angle),rx=if(edge) sign(dx)*.65f else 0f,
            holdMs=if(edge) 320L else if(distance<28f) 450L else 1000L,
            reason="marker=$x remaining=$distance")
    }

    companion object {
        fun correctedAngle(prev: NavPoint, pos: NavPoint, goal: NavPoint, stick: Float): Float {
            val a = stick + atan2(goal.y-pos.y,goal.x-pos.x) - atan2(pos.y-prev.y,pos.x-prev.x)
            return atan2(sin(a),cos(a))
        }

        fun markerX(p:IntArray,w:Int,h:Int): Int? {
            if (w!=960 || h!=600 || p.size!=w*h) return null
            fun purple(c:Int):Boolean {
                val r=c shr 16 and 255
                val g=c shr 8 and 255
                val z=c and 255
                return r-g>10 && z-r>24 && z-g>52
            }
            var top=0
            var found:Int?=null
            for(y in 88..440 step 2) for(x in 164..796 step 2) {
                if (x < 260 && y in 111..195) continue
                val i=y*w+x
                if (!purple(p[i])) continue
                var score=0
                var dark=0
                var light=0
                for(v in -8..8 step 2) for(u in -8..8 step 2) {
                    val c=p[i+v*w+u]
                    if (!purple(c)) continue
                    score++
                    if ((c shr 8 and 255)<118) dark++
                    if ((c shr 8 and 255)>150) light++
                }
                if (score<26 || dark<8 || light<4 || score<=top) continue
                var outside=0
                for(v in -14..14 step 2) {
                    if(purple(p[i+v*w-14])) outside++
                    if(purple(p[i+v*w+14])) outside++
                    if(purple(p[i+v-14*w])) outside++
                    if(purple(p[i+v+14*w])) outside++
                }
                if(outside<=10) { top=score;found=x }
            }
            return found
        }
    }
}
