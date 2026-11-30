package com.upphysical.app.motionviewer

import kotlin.math.abs

/** Require local upright observations and an independently decelerating foot during a short fold. */
internal fun foldedToeContact(rows: List<LandingObservation>, index: Int): MeasuredShoeContact? {
    val current = rows[index]
    if (current.upright || current.inverted || current.height !in .008.. .035) return null
    val previous = rows[index-1]
    val later = rows.getOrNull(index+2) ?: return null
    val next = rows[index+1]
    val incoming = current.us-previous.us
    val outgoing = later.us-current.us
    if (incoming !in 1..24_000L || next.us-current.us !in 1..24_000L || later.us-next.us !in 1..24_000L) return null
    val firstUpright = rows.subList(maxOf(0,index-12),index).lastOrNull { it.upright } ?: return null
    val lastUpright = rows.subList(index+1,minOf(rows.size,index+25)).firstOrNull { it.upright } ?: return null
    if (current.us-firstUpright.us > 130_000L || lastUpright.us-current.us > 340_000L ||
        lastUpright.height/firstUpright.height !in .72..1.52 ||
        abs(firstUpright.pelvisX-lastUpright.pelvisX) > .42*firstUpright.height) return null
    val scale = (firstUpright.height+lastUpright.height)*.5

    val side = (0..1).firstOrNull { side ->
        val a = previous.toes[side] ?: return@firstOrNull false
        val b = current.toes[side] ?: return@firstOrNull false
        val c = next.toes[side] ?: return@firstOrNull false
        val d = later.toes[side] ?: return@firstOrNull false
        val drop = b.tip.y-a.tip.y
        val travel = maxOf(abs(c.tip.y-b.tip.y),abs(d.tip.y-b.tip.y))
        drop >= .14*scale && b.ankle.y-a.ankle.y >= .14*scale &&
            b.tip.y-current.pelvisY in 1.20*scale..2.25*scale &&
            travel/outgoing <= .58*drop/incoming &&
            maxOf(abs(c.tip.x-b.tip.x),abs(d.tip.x-b.tip.x)) <= .22*scale &&
            maxOf(abs(c.ankle.y-b.ankle.y),abs(d.ankle.y-b.ankle.y)) <= .18*scale
    } ?: return null
    return MeasuredShoeContact(current.us,later.us,side,brief=true)
}

/** A fast, shallow rebound has a small projected foot arc and can lose one heel. */
internal fun shallowToeRebound(rows: List<LandingObservation>, index: Int): MeasuredShoeContact? {
    val current = rows[index]
    val previous = rows[index-1]
    val next = rows[index+1]
    val settled = rows.getOrNull(index+2) ?: return null
    val height = current.height
    if (listOf(previous,current,next,settled).any { !it.upright || it.height/height !in .78..1.28 } ||
        listOf(previous,current,next,settled).zipWithNext().any { (a,b) -> b.us-a.us !in 1..45_000L }) return null
    val here = current.averageToeY() ?: return null
    val prior = previous.averageToeY() ?: return null
    if (here-prior < .025*height) return null
    val lookback = rows.subList(maxOf(0,index-26),index).takeLastWhile { current.us-it.us<=480_000L }
    val takeoff = lookback.takeWhile { current.us-it.us>=175_000L }.takeLast(3)
    val floor = takeoff.mapNotNull { it.averageToeY() }
    if (floor.size!=3 || floor.max()-floor.min() > .044*height) return null
    val level = floor.average()
    if (abs(here-level) > .034*height || level-prior < .04*height) return null
    val flight = lookback.takeLastWhile { current.us-it.us<=150_000L }
        .filter { it.averageToeY()?.let { y -> level-y>=.065*height } == true }
    if (flight.size<2) return null
    val apex = flight.minOf { it.pelvisY }
    if (takeoff.maxOf { it.pelvisY }-apex < .12*height ||
        current.pelvisY-apex < .045*height || settled.pelvisY-apex < .14*height) return null
    if (listOf(next,settled).any { row ->
            val y = row.averageToeY() ?: return@any true
            abs(y-level)>.078*height || (0..1).any { side ->
                abs(checkNotNull(row.toes[side]).tip.x-checkNotNull(current.toes[side]).tip.x)>.17*height
            }
        }) return null
    val side = if (checkNotNull(current.toes[0]).tip.y >= checkNotNull(current.toes[1]).tip.y) 0 else 1
    return MeasuredShoeContact(current.us,settled.us,side,brief=true)
}

private fun LandingObservation.averageToeY(): Double? {
    val left = toes[0] ?: return null
    val right = toes[1] ?: return null
    return (left.tip.y+right.tip.y)*.5
}

/** Recover the first observed support after one rejected two-foot row during a shallow rebound. */
internal fun shallowToeReturnAfterDropout(rows: List<LandingObservation>,index: Int): MeasuredShoeContact? {
    val current = rows[index]
    val before = rows.getOrNull(index-2) ?: return null
    val missing = rows[index-1]
    val after = rows.getOrNull(index+1) ?: return null
    val settled = rows.getOrNull(index+2) ?: return null
    val scale = current.height
    if (scale !in .075.. .29 || missing.toes.any { it!=null }) return null
    val nearby = listOf(before,missing,current,after,settled)
    if (nearby.any { !it.upright || it.height/scale !in .78..1.28 } ||
        nearby.zipWithNext().any { (a,b) -> b.us-a.us !in 1..45_000L }) return null
    val past = rows.subList(maxOf(0,index-18),index-1)
    val floorRows = past.filter { current.us-it.us in 175_000..340_000 && it.averageToeY()!=null }.takeLast(3)
    val floor = floorRows.mapNotNull { it.averageToeY() }
    if (floor.size!=3 || floor.max()-floor.min()>.046*scale ||
        floorRows.zipWithNext().any { (a,b) -> b.us-a.us !in 1..45_000L }) return null
    val level = floor.average()
    val priorY = before.averageToeY() ?: return null
    val currentY = current.averageToeY() ?: return null
    val afterY = after.averageToeY() ?: return null
    val settledY = settled.averageToeY() ?: return null
    if (level-priorY < .05*scale || abs(level-currentY)>.075*scale ||
        afterY-currentY < .060*scale || maxOf(abs(afterY-level),abs(settledY-level))>.065*scale ||
        abs(afterY-settledY)>.035*scale) return null
    val flight = past.filter { row -> current.us-row.us in 70_000..165_000 &&
        row.averageToeY()?.let { level-it>.047*scale }==true }
    if (flight.size<2) return null
    val apex = flight.minOf { it.pelvisY }
    if (floorRows.maxOf { it.pelvisY }-apex<.14*scale ||
        current.pelvisY-apex<.055*scale || settled.pelvisY-apex<.12*scale ||
        abs(current.pelvisX-floorRows.last().pelvisX)>.15*scale) return null
    if ((0..1).any { side ->
            val toe = checkNotNull(current.toes[side]).tip
            listOf(before,after,settled).any { abs(checkNotNull(it.toes[side]).tip.x-toe.x)>.10*scale }
        }) return null
    val side = if (checkNotNull(current.toes[0]).tip.y >= checkNotNull(current.toes[1]).tip.y) 0 else 1
    return MeasuredShoeContact(current.us,settled.us,side,brief=true)
}
