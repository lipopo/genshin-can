package com.teyvat.companion.core.shizuku

import android.graphics.Bitmap
import kotlin.math.*

/** The normal atlas can be obscured by snow. Register the blue/white waypoint glyphs instead. */
internal object CommissionMap {
    fun locate(b: Bitmap, anchors: List<TeyvatNavAnchor>, prior: NavPoint? = null): MapFix? {
        val dots = markers(b)
        val fit = fit(dots,anchors,prior) ?: return null
        return fit.copy(pxPerUnit=fit.pxPerUnit*b.width/960f)
    }

    fun markers(b: Bitmap): List<Pair<Float,Float>> {
        val w=b.width
        val h=b.height
        if (abs(w.toFloat()/h-1.6f)>.03f) return emptyList()
        val p=IntArray(w*h)
        b.getPixels(p,0,w,0,0,w,h)
        fun color(x:Int,y:Int) = p[(y*h/600)*w+x*w/960]
        fun white(c:Int) = (c shr 16 and 255)>186 && (c shr 8 and 255)>194 && (c and 255)>190
        fun blue(c:Int):Boolean {
            val r=c shr 16 and 255
            val g=c shr 8 and 255
            val z=c and 255
            return r<113 && z>149 && g>98 && z-r>89 && g-r>44
        }
        val dots=mutableListOf<Pair<Float,Float>>()
        for(y in 48..519) for(x in 85..882) {
            if (!blue(color(x,y)) || !blue(color(x,y-2)) || !white(color(x,y+6))) continue
            if (!white(color(x-3,y+5)) || !white(color(x+3,y+5)) ||
                !white(color(x,y+9)) || !blue(color(x-1,y)) || !blue(color(x+1,y))) continue
            if ((color(x,y-8) shr 8 and 255)>145 || white(color(x,y+15))) continue
            if (dots.none { abs(it.first-x)<14 && abs(it.second-y)<15 }) dots.add(x+1f to y+2f)
        }
        return dots.take(40)
    }

    fun fit(dots: List<Pair<Float,Float>>, anchors: List<TeyvatNavAnchor>, prior:NavPoint?):MapFix? {
        if (dots.size<4) return null
        val candidates=anchors.filter { !it.isUnderground && it.kind=="waypoint" }
        if (candidates.size !in 4..90) return null
        var best=0f
        var answer:MapFix?=null
        for (i in 26..80) {
            val k=i*.01f
            for ((x,y) in dots) for (a in candidates) {
                val cx=a.x-(x-480)/k
                val cy=a.y-(y-300)/k
                if (prior!=null && hypot(cx-prior.x,cy-prior.y)>210) continue
                var sumX=0f
                var sumY=0f
                var err=0f
                var n=0
                for ((u,v) in dots) {
                    val px=cx+(u-480)/k
                    val py=cy+(v-300)/k
                    val anchor=candidates.minByOrNull { (it.x-px)*(it.x-px)+(it.y-py)*(it.y-py) } ?: continue
                    val e=hypot(anchor.x-px,anchor.y-py)*k
                    if(e>6) continue
                    n++
                    sumX+=anchor.x-px
                    sumY+=anchor.y-py
                    err+=e
                }
                val score=n-err/12f
                if (n>=4 && score>best) {
                    best=score
                    answer=MapFix(NavPoint(cx+sumX/n,cy+sumY/n),k,1f-err/n/20f)
                }
            }
        }
        return answer
    }
}
