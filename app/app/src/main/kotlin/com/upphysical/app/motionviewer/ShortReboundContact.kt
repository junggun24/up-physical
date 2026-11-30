package com.upphysical.app.motionviewer

import com.upphysical.motion.Vec3
import kotlin.math.abs

/** Confirm a short rebound against a recently observed floor. At contact, shoes can cross in
 * projection and the detector can return the same physical shoe under the other label. */
internal fun shortReboundContact(rows: List<LandingObservation>, index: Int): MeasuredShoeContact? {
    val current = rows[index]
    val prior = rows[index-1]
    val witness = rows[index+1]
    if (current.us-prior.us !in 1..45_000L || witness.us-current.us !in 1..45_000L) return null
    if (!prior.upright || !witness.upright || current.inverted) return null
    val scale = (prior.height+witness.height)*.5
    if (prior.height/witness.height !in .78..1.28) return null
    val sole = current.lowestShoe() ?: return null
    val prev = prior.lowestShoe() ?: return null
    if (sole.y-prev.y < .055*scale) return null

    val past = rows.subList(maxOf(0,index-45),index).takeLastWhile { current.us-it.us <= 650_000L }
    val floorWitness = past.asReversed().windowed(3).firstNotNullOfOrNull { run ->
        if (current.us-run.first().us < 260_000L || run.zipWithNext().any { (a,b) -> a.us-b.us !in 1..45_000L }) {
            return@firstNotNullOfOrNull null
        }
        val soles = run.mapNotNull { row ->
            val left = row.low(0) ?: return@mapNotNull null
            val right = row.low(1) ?: return@mapNotNull null
            if (abs(left-right) > .12*scale || abs(row.pelvisX-prior.pelvisX) > .26*scale) null
            else maxOf(left,right)
        }
        if (soles.size != 3 || soles.max()-soles.min() > .08*scale) null else soles.sorted()[1]
    } ?: return null
    if (abs(sole.y-floorWitness) > .09*scale || floorWitness-prev.y < .12*scale) return null

    val flight = past.takeLastWhile { current.us-it.us <= 190_000L }.filter { row ->
        row.lowestShoe()?.let { floorWitness-it.y >= .12*scale } == true &&
            abs(row.pelvisX-prior.pelvisX) <= .26*scale
    }
    if (flight.size < 2 || flight.maxOf { floorWitness-checkNotNull(it.lowestShoe()).y } < .19*scale ||
        witness.pelvisY-flight.minOf { it.pelvisY } < .055*scale) return null
    if (witness.lowestShoe() == null) return null
    val side = witness.shoe.indices.firstOrNull { candidate ->
        val point = witness.solePoint(candidate) ?: return@firstOrNull false
        abs(point.y-floorWitness) <= .15*scale && (point-sole).length() <= .13*scale
    } ?: return null
    return MeasuredShoeContact(current.us,witness.us,side,brief=true)
}

private fun LandingObservation.solePoint(side: Int): Vec3? = shoe[side]?.let { maxOfSole(it) }

private fun maxOfSole(shoe: List<Vec3>) = if (shoe[1].y > shoe[2].y) shoe[1] else shoe[2]

private fun LandingObservation.lowestShoe(): Vec3? {
    val left = solePoint(0) ?: return null
    val right = solePoint(1) ?: return null
    return if (left.y > right.y) left else right
}

/** Recognize the smaller rebound after observed support when only the near shoe stays visible. */
internal fun reboundAfterMeasuredSupport(rows: List<LandingObservation>,
    contacts: List<MeasuredShoeContact>): List<MeasuredShoeContact> = contacts.mapNotNull { contact ->
    val end = rows.binarySearchBy(contact.endUs) { it.us }
    if (end<2 || contact.endUs-contact.onsetUs !in 100_000..205_000) return@mapNotNull null
    val side = contact.side
    val support = rows.subList(end-2,end+1)
    val center = support[1]
    val scale = center.height
    if (scale !in .12.. .26) return@mapNotNull null
    val soles = support.mapNotNull { it.low(side) }
    val shoe = center.shoe[side] ?: return@mapNotNull null
    if (soles.size!=3 || soles.max()-soles.min()>.038*scale || abs(shoe[2].x-shoe[1].x)<.14*scale) return@mapNotNull null
    val level = soles.sorted()[1]
    val priorToe = shoe[2].x
    val candidates = (end+3 until minOf(end+10,rows.size-2)).asSequence().filter { index ->
        val us = rows[index].us
        us-contact.onsetUs in 230_000..450_000 && contacts.none { abs(it.onsetUs-us)<=110_000 }
    }
    candidates.mapNotNull candidate@{ index ->
        val window = rows.subList(index-3,index+3)
        if (window.any { !it.upright || it.height/scale !in .85..1.20 || it.shoe[side]==null } ||
            window.zipWithNext().any { (a,b) -> b.us-a.us !in 30_000..45_000 } ||
            window.none { it.shoe[1-side]==null }) return@candidate null
        val current = window[3]
        val toe = current.shoe[side]!![2]
        if (abs(toe.x-priorToe)>.15*scale || window.any { row ->
                row.shoe[1-side]?.let { other -> abs(other[2].x-row.shoe[side]!![2].x)>.10*scale } == true
            }) return@candidate null
        val y = current.low(side)!!
        val approach = window.take(3)
        val after = window.takeLast(2)
        if (abs(y-level)>.027*scale || level-approach.minOf { it.low(side)!! }<.042*scale ||
            y-approach.last().low(side)!!<.025*scale || abs(after.first().low(side)!!-y)>.028*scale ||
            abs(after.last().low(side)!!-y)>.060*scale ||
            current.pelvisY-approach.minOf { it.pelvisY }<.045*scale ||
            after.first().pelvisY-current.pelvisY<.028*scale) return@candidate null
        MeasuredShoeContact(current.us,after.last().us,side,brief=true)
    }.firstOrNull()
}
