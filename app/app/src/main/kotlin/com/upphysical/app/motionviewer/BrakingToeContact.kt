package com.upphysical.app.motionviewer

import kotlin.math.abs

/** A toe can stop travelling along the floor while its heel and the pelvis are still lowering. */
internal fun brakingToeContact(rows: List<LandingObservation>, index: Int): MeasuredShoeContact? {
    val current = rows[index]
    if (!current.upright) return null
    val height = current.height
    val before = rows.subList(maxOf(index-12,0),index).takeLastWhile { current.us-it.us <= 180_000L }
    val after = rows.subList(index+1,minOf(rows.size,index+9)).takeWhile { it.us-current.us <= 125_000L }
    if (before.size < 3 || after.size < 2) return null
    val approachUs = current.us-before.first().us
    val supportUs = after.last().us-current.us
    if (approachUs < 110_000L || supportUs < 75_000L) return null
    val context = before + current + after
    if (context.any { !it.upright || it.height/height !in .72..1.38 } ||
        context.zipWithNext().any { (a,b) -> b.us-a.us !in 1..45_000L }) return null
    val apex = before.minBy { it.pelvisY }
    val pelvisDrop = after.maxOf { it.pelvisY }-apex.pelvisY
    if (pelvisDrop !in .09*height.. .50*height ||
        abs(after.last().pelvisX-before.first().pelvisX) > .55*height) return null
    val lifted = rows.subList(maxOf(index-30,0),index).count { row ->
        apex.us-row.us >= 40_000L && current.us-row.us <= 450_000L &&
            row.upright && row.height/height in .72..1.38 && row.pelvisY-apex.pelvisY > .045*height
    }
    if (lifted < 2) return null

    val lead = (0..1).firstOrNull { side ->
        val toe = current.shoe[side]?.get(2) ?: return@firstOrNull false
        val inbound = before.mapNotNull { it.shoe[side]?.get(2) }
        val settled = after.mapNotNull { it.shoe[side]?.get(2) }
        if (inbound.size != before.size || settled.size != after.size) return@firstOrNull false

        val arrivalTravel = toe.x-inbound.first().x
        if (abs(arrivalTravel) < .065*height ||
            (inbound + toe).zipWithNext().any { (a,b) -> (b.x-a.x)*arrivalTravel < -.013*height*abs(arrivalTravel) }) {
            return@firstOrNull false
        }
        val lateralDrift = settled.maxOf { abs(it.x-toe.x) }
        if (lateralDrift > .12*height || lateralDrift/supportUs > .30*abs(arrivalTravel)/approachUs) return@firstOrNull false

        val plantedHeight = settled.map { it.y }.quantile(.5)
        plantedHeight-inbound.minOf { it.y } >= .065*height &&
            abs(plantedHeight-toe.y) <= .19*height &&
            settled.maxOf { it.y }-settled.minOf { it.y } <= .14*height
    } ?: return null
    continuedOneFootDescent(current,after,rows.getOrNull(index+after.size+1),lead)?.let { return it }
    val onset = refineToeOnset(current,after,lead) ?: return null
    return MeasuredShoeContact(onset,after.last().us,lead,brief=true)
}

/** Extend the witness window when the lateral lead is still descending after a brief hesitation. */
private fun continuedOneFootDescent(current: LandingObservation,after: List<LandingObservation>,
    witness: LandingObservation?,side: Int): MeasuredShoeContact? {
    if (after.size!=3 || witness==null || !witness.upright) return null
    val (hesitation,descent,contact) = after
    val scale = current.height
    if (witness.us-contact.us !in 1..45_000 || witness.height/scale !in .78..1.28) return null
    val first = current.toes[side] ?: return null
    val a = hesitation.toes[side] ?: return null
    val b = descent.toes[side] ?: return null
    val c = contact.toes[side] ?: return null
    val last = witness.toes[side] ?: return null
    if (abs(a.tip.y-first.tip.y)>.035*scale || (c.tip.y-first.tip.y)<.05*scale ||
        abs(last.tip.y-c.tip.y)>.02*scale ||
        listOf(a,b,c,last).any { abs(it.tip.x-first.tip.x)>.065*scale }) return null
    val down = listOf(a,b,c).zipWithNext().all { (earlier,later) ->
        later.tip.y-earlier.tip.y>=.025*scale && later.ankle.y-earlier.ankle.y>=.025*scale
    }
    if (!down) return null
    val other = current.toes[1-side] ?: return null
    if ((after+listOf(witness)).any { row ->
            row.toes[1-side]?.let { abs(it.tip.y-other.tip.y)>.045*scale }!=false
        }) return null
    return MeasuredShoeContact(contact.us,witness.us,side,brief=true)
}

/** Lateral braking is insufficient if both ankles and toes are still descending toward the floor. */
private fun refineToeOnset(current: LandingObservation, after: List<LandingObservation>, side: Int): Long? {
    val height = current.height
    val continuesFalling = (listOf(current)+after.take(2)).zipWithNext().all { (before,next) ->
        val drop = .04*height*(next.us-before.us)/40_000.0
        (0..1).all feet@{ foot ->
            val a = before.toes[foot] ?: return@feet false
            val b = next.toes[foot] ?: return@feet false
            b.tip.y-a.tip.y >= drop && b.ankle.y-a.ankle.y >= drop
        }
    }
    if (!continuesFalling) return current.us
    val level = after.mapNotNull { it.toes[side]?.tip?.y }.takeIf { it.size>=2 }?.quantile(.5) ?: return null
    return after.dropLast(1).firstOrNull { row ->
        row.toes[side]?.let { level-it.tip.y <= .06*height } == true
    }?.us
}
