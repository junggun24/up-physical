package com.upphysical.app.motionviewer

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Locate a projected descent and braking shoe directly on the measured timeline.
 * A raised platform or a quick rebound need not produce a long, asymmetrical stance. */
internal fun nativeFootContacts(rows: List<LandingObservation>): List<MeasuredShoeContact> {
    val candidates = mutableListOf<Pair<MeasuredShoeContact,Double>>()
    for (side in 0..1) {
        for (peak in 4 until rows.size-2) {
            val current = rows[peak]
            val shoe = current.shoe[side] ?: continue
            val contactPoint = if (shoe[1].y>=shoe[2].y) 1 else 2
            val sole = shoe[contactPoint]
            val height = current.height
            val previous = rows[peak-1]
            val previousSole = previous.low(side) ?: continue
            val elapsed = current.us-previous.us
            if (elapsed !in 1..45_000L || sole.y-previousSole < .018*height*(elapsed/40_000.0)) continue
            val following = rows.subList(peak+1, min(rows.size,peak+6)).takeWhile { it.us-current.us<=95_000L }
            if (following.size<2 || following.zipWithNext().any { (a,b) -> b.us-a.us>45_000L } ||
                following.first().us-current.us>45_000L || following.any { next ->
                    val nextShoe = next.shoe[side] ?: return@any true
                    // The ankle can keep moving around a toe or heel that has already planted.
                    max(nextShoe[1].y,nextShoe[2].y)>sole.y+.022*height ||
                        abs(nextShoe[contactPoint].x-sole.x)>.23*height
                }) continue
            val before = (max(0,peak-18) until peak-1).filter { i ->
                current.us-rows[i].us in 55_000..280_000 && rows[i].low(side)!=null
            }
            if (before.size<3) continue
            val valley = before.minBy { rows[it].low(side)!! }
            val airborneSole = rows[valley].low(side)!!
            val drop = sole.y-airborneSole
            if (drop < .11*height) continue
            val arrival = rows.subList(valley,peak+1)
            if (arrival.any { it.low(side)==null || it.height/height !in .62..1.60 } ||
                arrival.zipWithNext().any { (a,b) -> b.us-a.us !in 1..45_000L }) continue
            val dip = following.maxOf { it.pelvisY }-arrival.minOf { it.pelvisY }
            // A preparatory crouch lowers the pelvis more than the already planted shoe.
            if (dip < .035*height || dip > 1.25*drop) continue
            val threshold = airborneSole+.70*drop
            val entry = arrival.indexOfFirst { it.low(side)!!>=threshold }
            if (entry<=0 || arrival.drop(entry).any { it.low(side)!! < threshold-.015*height }) continue
            // A projected height crossing can precede support while the foot is still falling.
            val onset = if (drop > .25*height) {
                if (contactPoint==1) toeBeforeHeel(arrival,entry,side,height) ?: arrival[entry].us else arrival[entry].us
            } else arrival.drop(entry).zipWithNext().firstOrNull { (a,b) ->
                val elapsedUs = b.us-a.us
                abs(checkNotNull(b.low(side))-checkNotNull(a.low(side))) <= .03*height*elapsedUs/40_000.0
            }?.first?.us ?: current.us
            candidates += MeasuredShoeContact(onset,following.last().us,side,brief=true) to drop/height
        }
    }
    for (index in 3 until rows.size-2) {
        bilateralShoeBraking(rows.subList(index-3,index+3))?.let { candidates += it }
    }
    val contacts = mutableListOf<MeasuredShoeContact>()
    for ((contact,_) in candidates.sortedWith(compareBy({ it.first.onsetUs },{ -it.second }))) {
        if (contacts.lastOrNull()?.let { contact.onsetUs-it.onsetUs<180_000L } != true) contacts += contact
    }
    for (index in 3 until rows.lastIndex) {
        if (contacts.any { abs(rows[index].us-it.onsetUs) < 180_000L }) continue
        (foldedToeContact(rows,index) ?: shortReboundContact(rows,index) ?: shallowToeRebound(rows,index)
            ?: shallowToeReturnAfterDropout(rows,index))
            ?.let { contacts += it }
    }
    for (index in 3 until rows.lastIndex) {
        if (contacts.any { abs(rows[index].us-it.onsetUs) < 180_000L }) continue
        brakingToeContact(rows,index)?.let { contacts += it }
    }
    return contacts.sortedBy(MeasuredShoeContact::onsetUs)
}

/** On a one-sided sloped contact, a planted toe can brake before the lower heel finishes descending. */
private fun toeBeforeHeel(arrival: List<LandingObservation>,entry: Int,side: Int,height: Double): Long? {
    for (index in maxOf(1,entry-3) until entry) {
        val row = arrival[index]
        val before = arrival[index-1]
        val next = arrival.getOrNull(index+1) ?: continue
        val settled = arrival.getOrNull(index+2) ?: continue
        if (next.shoe[1-side]!=null || settled.shoe[1-side]!=null) continue
        val a = before.shoe[side] ?: continue
        val b = row.shoe[side] ?: continue
        val c = next.shoe[side] ?: continue
        val d = settled.shoe[side] ?: continue
        val approach = (row.us-before.us)/40_000.0
        val support = (next.us-row.us)/40_000.0
        if (b[1].y-b[2].y < .07*height || b[2].y-a[2].y < .075*height*approach ||
            abs(c[2].y-b[2].y) > .026*height*support || abs(c[2].x-b[2].x) > .07*height*support ||
            c[1].y-b[1].y < .025*height*support || c[0].y-b[0].y < .025*height*support ||
            (d[2]-b[2]).length() > .11*height) continue
        return row.us
    }
    return null
}

/** The feet can plant during a lateral jump with little projected vertical sole motion. */
private fun bilateralShoeBraking(window: List<LandingObservation>): Pair<MeasuredShoeContact,Double>? {
    val (airborne,_,prior,current,witness) = window
    val settled = window.last()
    val height = current.height
    if (!current.upright || window.any { !it.upright || it.height/height !in .72..1.39 ||
            it.shoe.any { shoe -> shoe == null } } ||
        window.zipWithNext().any { (a,b) -> b.us-a.us !in 1..45_000L }) return null
    if (abs(current.low(0)!!-current.low(1)!!) > .12*height ||
        current.pelvisY-airborne.pelvisY < .17*height ||
        settled.pelvisY < current.pelvisY-.04*height ||
        abs(settled.pelvisX-airborne.pelvisX) > .25*height) return null

    fun ankleX(row: LandingObservation, side: Int) = checkNotNull(row.shoe[side])[0].x
    val leftToRight = if (ankleX(current,0)>ankleX(current,1)) 1.0 else -1.0
    for (side in 0..1) {
        val direction = if (side==0) leftToRight else -leftToRight
        val at = ankleX(current,side)
        val approach = direction*(at-ankleX(prior,side))
        val travel = direction*(at-ankleX(airborne,side))
        if (approach < .065*height || travel < .28*height) return null
        val drift = max(abs(ankleX(witness,side)-at),abs(ankleX(settled,side)-at))
        if (drift > .16*height || drift/(settled.us-current.us) > .5*approach/(current.us-prior.us)) return null
    }
    val lead = if (current.low(0)!! >= current.low(1)!!) 0 else 1
    return MeasuredShoeContact(current.us,settled.us,lead,brief=true) to
        ((current.pelvisY-airborne.pelvisY)/height)
}
