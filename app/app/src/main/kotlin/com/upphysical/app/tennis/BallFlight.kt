package com.upphysical.app.tennis

import kotlin.math.*

internal data class MovingSpot(val x: Double, val y: Double, val area: Int, val width: Int, val height: Int)
internal data class FlightFrame(val us: Long, val spots: List<MovingSpot>, val racket: EquipmentBox?)
@kotlinx.serialization.Serializable
internal data class FlightPoint(val x: Float, val y: Float)

/** Local fallback for a small, bright tennis ball on a near-stationary camera. Never classify isolated pixels as balls. */
internal fun movingBallImpact(frames: List<TennisSceneFrame>): TennisImpact? {
    if (frames.size !in 7..13 || frames.count { it.equipment.racket != null } < 2) return null
    val w = frames.first().image.width
    val h = frames.first().image.height
    if (w > 1024 || h > 1024 || frames.any { it.image.width != w || it.image.height != h }) return null
    val pixels = IntArray(w*h)
    // Low byte = luminance; bit 8 = compatible with a light yellow-green ball.
    val planes = frames.map { frame ->
        frame.image.getPixels(pixels,0,w,0,0,w,h)
        ShortArray(pixels.size) { i ->
            val c = pixels[i]
            val r = (c ushr 16) and 255
            val g = (c ushr 8) and 255
            val b = c and 255
            val luma = (r+2*g+b)/4
            (if (luma>150 && r>145 && g>=r-8 && g>b+14 && r>b+5) luma+256 else luma).toShort()
        }
    }
    return flightFromPlanes(planes, frames.map { it.positionUs }, frames.map { it.equipment.racket }, w, h)
}

internal fun flightFromPlanes(
    planes: List<ShortArray>, times: List<Long>, rackets: List<EquipmentBox?>, w: Int, h: Int,
): TennisImpact? {
    require(planes.size == times.size && times.size == rackets.size)
    if (planes.size !in 7..13) return null
    val mask = BooleanArray(w*h)
    val queue = IntArray(w*h)
    val trajectory = planes.indices.map { t ->
        // At the edges borrow more frames from the available side. Discarding two
        // exposures at each end makes a one-frame shift of the playback slider lose the hit.
        val start = (t - 2).coerceIn(0, planes.size - 5)
        val neighbors = (start until start + 5).filter { it != t }
        val earlier = planes[neighbors[0]]
        val previous = planes[neighbors[1]]
        val next = planes[neighbors[2]]
        val later = planes[neighbors[3]]
        val adjacent = planes[if (t == 0) 1 else t - 1]
        val current = planes[t]
        var cameraChange = 0
        for (i in mask.indices) {
            val value = current[i].toInt()
            val lo1 = earlier[i].toInt() and 255
            val lo2 = previous[i].toInt() and 255
            val hi1 = next[i].toInt() and 255
            val hi2 = later[i].toInt() and 255
            val sum = lo1 + lo2 + hi1 + hi2
            val middle = sum - min(min(lo1, lo2), min(hi1, hi2)) - max(max(lo1, lo2), max(hi1, hi2))
            if (abs((value and 255) - (adjacent[i].toInt() and 255)) > 24) cameraChange++
            mask[i] = value >= 256 && 2*(value and 255)-middle >= 10
        }
        if (cameraChange > mask.size/8) return null
        val spots = components(mask,queue,w)
        if (spots.size > 90) return null
        FlightFrame(times[t], spots, rackets[t])
    }
    return flightImpact(trajectory,w,h)
}

private fun components(mask: BooleanArray, queue: IntArray, w: Int): List<MovingSpot> = buildList {
    val h = mask.size/w
    for (start in mask.indices) {
        if (!mask[start]) continue
        queue[0]=start
        mask[start]=false
        var size=1
        var cursor=0
        var minX=w
        var minY=h
        var maxX=0
        var maxY=0
        var sumX=0L
        var sumY=0L
        while (cursor<size) {
            val pixel=queue[cursor++]
            val x=pixel%w
            val y=pixel/w
            minX=min(minX,x)
            maxX=max(maxX,x)
            minY=min(minY,y)
            maxY=max(maxY,y)
            sumX+=x
            sumY+=y
            for (ny in max(0,y-1)..min(h-1,y+1)) for (nx in max(0,x-1)..min(w-1,x+1)) {
                val j=ny*w+nx
                if (mask[j]) { mask[j]=false; queue[size++]=j }
            }
        }
        val width=maxX-minX+1
        val height=maxY-minY+1
        if (size in 12..360 && width in 3..38 && height in 3..25 &&
            width.toDouble()/height in .6..4.0 && size>=width*height*.45)
            add(MovingSpot(sumX.toDouble()/size,sumY.toDouble()/size,size,width,height))
    }
}

private data class FlightLeg(val points: List<MovingSpot>, val vx: Double, val vy: Double)
private fun flightLegs(frames: List<FlightFrame>, maxStep: Double): List<FlightLeg> = buildList {
    val dt = (frames[1].us-frames[0].us).toDouble()
    for (a in frames[0].spots) for (b in frames[1].spots) {
        if (b.area.toDouble()/a.area !in .58..1.75) continue
        var vx=(b.x-a.x)/dt
        var vy=(b.y-a.y)/dt
        if (hypot(vx,vy)*dt !in 2.5..maxStep) continue
        val points=mutableListOf(a,b)
        for (i in 2 until frames.size) {
            val last=points.last()
            val elapsed=(frames[i].us-frames[i-1].us).toDouble()
            val x=last.x+vx*elapsed
            val y=last.y+vy*elapsed
            val radius=max(1.8,hypot(vx,vy)*elapsed*.1)
            val matches=frames[i].spots.filter {
                it.area.toDouble()/a.area in .58..1.75 && hypot(it.x-x,it.y-y)<=radius
            }
            val next=matches.singleOrNull() ?: break
            vx=(next.x-last.x)/elapsed
            vy=(next.y-last.y)/elapsed
            points.add(next)
        }
        if (points.size==frames.size) add(FlightLeg(points,vx,vy))
    }
}

internal fun flightImpact(frames: List<FlightFrame>, width: Int, height: Int): TennisImpact? {
    if (frames.size<7 || frames.zipWithNext().any { (a,b) -> b.us-a.us !in 1..42_000 }) return null
    var found: TennisImpact?=null
    val maxStep=max(width,height)*.14
    for (start in 0..frames.size-7) {
        val window=frames.subList(start,start+7)
        val before=window[3]
        val after=window[4]
        val rackets=listOfNotNull(before.racket,after.racket)
        // Two observed racket boxes bracket the estimated event, accounting for travel/blur between exposures.
        if (rackets.size!=2) continue
        val dt=(after.us-before.us).toDouble()
        val arrivals=flightLegs(window.take(4),maxStep)
        val departures=flightLegs(window.drop(4),maxStep)
        for (incoming in arrivals) for (outgoing in departures) {
            val a=incoming.points.last()
            val b=outgoing.points.first()
            if (a.area.toDouble()/b.area !in .6..1.6) continue
            val vx=(outgoing.points[1].x-b.x)/(window[5].us-after.us)
            val vy=(outgoing.points[1].y-b.y)/(window[5].us-after.us)
            val speedIn=hypot(incoming.vx,incoming.vy)
            val speedOut=hypot(vx,vy)
            if (speedOut<1.7*speedIn || incoming.vx*vx+incoming.vy*vy>.8*speedIn*speedOut) continue
            val dx=incoming.vx-vx
            val dy=incoming.vy-vy
            val sx=a.x-b.x+vx*dt
            val sy=a.y-b.y+vy*dt
            val at=-(sx*dx+sy*dy)/(dx*dx+dy*dy)
            if (at !in 0.0..dt || hypot(sx+at*dx,sy+at*dy)>max(3.0,sqrt(a.area.toDouble())*.55)) continue
            val x=a.x+at*incoming.vx
            val y=a.y+at*incoming.vy
            if (!rackets.all { r ->
                val distance=hypot(x-x.coerceIn(r.left*width.toDouble(),r.right*width.toDouble()),
                    y-y.coerceIn(r.top*height.toDouble(),r.bottom*height.toDouble()))
                distance <= .5*hypot((r.right-r.left)*width.toDouble(),(r.bottom-r.top)*height.toDouble())
            }) continue
            if (found!=null) return null
            val points=incoming.points+outgoing.points
            found=TennisImpact(before.us,after.us,(x/width).toFloat(),(y/height).toFloat(),
                window.indices.associate { i -> window[i].us to FlightPoint((points[i].x/width).toFloat(),(points[i].y/height).toFloat()) })
        }
    }
    return found
}
