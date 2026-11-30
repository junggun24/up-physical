package com.upphysical.app.tennis

import kotlin.math.*

internal data class RimBounds(val left: Double, val top: Double, val right: Double, val bottom: Double)
internal data class RimGrip(val hand: Int, val x: Double, val y: Double)
internal data class RimFit(val hand: Int, val x: Double, val y: Double, val score: Double)
private data class Oval(val hand: Int, val x: Double, val y: Double, val a: Double, val b: Double, val score: Double)
private val cosines = DoubleArray(32) { cos(2*PI*it/32) }
private val sines = DoubleArray(32) { sin(2*PI*it/32) }

/** Directional local ridges. Either light or dark rims qualify. A step edge has no opposite-side contrast. */
private fun rimEdges(gray: IntArray, w: Int, h: Int, diagonal: Double): Array<IntArray> {
    val dirs = listOf(1 to 0, 1 to 1, 0 to 1, -1 to 1)
    return Array(4) { d ->
        val (dx,dy) = dirs[d]
        val dist = max(2, (diagonal*.025/hypot(dx.toDouble(),dy.toDouble())).roundToInt()).coerceAtMost(6)
        val strength = IntArray(w*h)
        for (s in intArrayOf(dist, dist+2)) {
            val edge = s+1
            val offset = (dy*w+dx)*s
            for (y in edge until h-edge) for (x in edge until w-edge) {
                val i=y*w+x
                val a=gray[i]-gray[i-offset]
                val b=gray[i]-gray[i+offset]
                strength[i]=maxOf(strength[i],min(a,b),min(-a,-b)).coerceAtMost(55)
            }
        }
        val nearby = IntArray(w*h)
        for (y in 1 until h-1) for (x in 1 until w-1) {
            val i=y*w+x
            for (dy2 in -1..1) for (dx2 in -1..1) nearby[i]=max(nearby[i],strength[i+dy2*w+dx2])
        }
        nearby
    }
}

/** Fit a projected rim inside the model box independently for both hands. No source-specific colors,
 * time windows, or measured labels enter this search. Opposite arc sectors must agree. */
internal fun fitRacketRim(gray: IntArray, width: Int, height: Int, bounds: RimBounds, hands: List<RimGrip>): RimFit? {
    require(gray.size == width*height)
    val bw=bounds.right-bounds.left
    val bh=bounds.bottom-bounds.top
    val diagonal=hypot(bw,bh)
    if (min(bw,bh)<6 || hands.isEmpty() || diagonal<15) return null
    val edges=rimEdges(gray,width,height,diagonal)
    val sectors=DoubleArray(8)
    val all=ArrayList<Oval>()
    fun evaluate(g: RimGrip, x: Double, y: Double, a: Double, b: Double) {
        val distance=hypot(x-g.x,y-g.y)
        if (distance !in diagonal*.36..diagonal*1.4 || a !in max(4.0,diagonal*.15)..diagonal*.50 || b<2) return
        val vx=(x-g.x)/distance
        val vy=(y-g.y)/distance
        val rx=hypot(a*vx,b*vy)
        val ry=hypot(a*vy,b*vx)
        val pad=diagonal*.07
        if (x-rx<bounds.left-pad || x+rx>bounds.right+pad || y-ry<bounds.top-pad || y+ry>bounds.bottom+pad) return
        val farX=if(vx>=0) bounds.right else bounds.left
        val farY=if(vy>=0) bounds.bottom else bounds.top
        if (distance+a < ((farX-g.x)*vx+(farY-g.y)*vy)*.76) return
        val x0=min(x-rx,g.x); val x1=max(x+rx,g.x)
        val y0=min(y-ry,g.y); val y1=max(y+ry,g.y)
        val area=max(0.0,min(bounds.right,x1)-max(bounds.left,x0))*max(0.0,min(bounds.bottom,y1)-max(bounds.top,y0))
        val coverage=area/(bw*bh)
        val iou=area/(bw*bh+(x1-x0)*(y1-y0)-area)
        if (coverage<.6 || iou<.4) return
        sectors.fill(0.0)
        for (j in cosines.indices) {
            val c=cosines[j]; val s=sines[j]
            val px=(x+vx*a*c-vy*b*s).roundToInt().coerceIn(0,width-1)
            val py=(y+vy*a*c+vx*b*s).roundToInt().coerceIn(0,height-1)
            val nx=vx*b*c-vy*a*s; val ny=vy*b*c+vx*a*s
            val direction=when {
                abs(ny)<abs(nx)*.4142 -> 0
                abs(nx)<abs(ny)*.4142 -> 2
                nx*ny>=0 -> 1
                else -> 3
            }
            sectors[j/4]+=edges[direction][py*width+px]/220.0
        }
        var pair=0.0
        for(i in 0..3) pair+=min(sectors[i],sectors[i+4])
        val mean=sectors.average()
        sectors.sort()
        val score=(.45*mean+.35*pair/4+.20*sectors[2])*(.25+.75*sqrt(iou))*(.6+.4*coverage)
        if (score>.20) all.add(Oval(g.hand,x,y,a,b,score))
    }
    for(g in hands) for (ix in 0 until 8) for(iy in 0 until 8) {
        val x=bounds.left+bw*(.10+.8*ix/7)
        val y=bounds.top+bh*(.10+.8*iy/7)
        val distance=hypot(x-g.x,y-g.y)
        for(a in lengths) for(b in widths) evaluate(g,x,y,distance*a,distance*a*b)
    }
    val strongest=all.sortedByDescending { it.score }.take(6)
    for (seed in strongest) {
        val hand=hands.first { it.hand==seed.hand }
        for (dx in -1..1) for(dy in -1..1) for(da in -1..1) for(db in -1..1)
            evaluate(hand,seed.x+dx*.04*bw,seed.y+dy*.04*bh,seed.a*(1+.1*da),seed.b*(1+.1*db))
    }
    val best=all.maxByOrNull { it.score } ?: return null
    if (best.score<.48) return null
    val different=all.filter { it.hand!=best.hand || hypot(it.x-best.x,it.y-best.y)>max(diagonal*.14,best.a*.52) }
        .maxOfOrNull { it.score } ?: 0.0
    if (best.score-different<.065) return null
    return RimFit(best.hand,best.x,best.y,best.score)
}

private val lengths=doubleArrayOf(.23,.32,.41,.50)
private val widths=doubleArrayOf(.22,.45,.70,.95)
