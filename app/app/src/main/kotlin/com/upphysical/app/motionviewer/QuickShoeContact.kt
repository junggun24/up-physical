package com.upphysical.app.motionviewer

import kotlin.math.abs

/** Supports quick landings whose evidence is spread between the shoes and pelvis. */
internal fun quickShoeContacts(rows: List<LandingObservation>): List<MeasuredShoeContact> = buildList {
    for (index in 4 until rows.size-3) {
        val current = rows[index]
        if (lastOrNull()?.let { current.us-it.onsetUs < 220_000 } == true) continue
        val window = rows.subList(index-4,index+4)
        if (!continuousShoes(window,current.height)) continue
        (compactBounce(window,rows,index) ?: splitStepPlant(rows.getOrNull(index-5),window) ?:
            pairedToePlateau(window) ?: supportBesideWrongShoe(window))?.let(::add)
    }
}

private fun continuousShoes(window: List<LandingObservation>, scale: Double): Boolean = scale > .06 &&
    window.all { it.upright && it.height/scale in .82..1.22 && it.shoe.all { shoe -> shoe!=null } } &&
    window.zipWithNext().all { (a,b) -> b.us-a.us in 25_000..45_000 }

private fun compactBounce(window: List<LandingObservation>, rows: List<LandingObservation>,
    index: Int): MeasuredShoeContact? {
    val current = window[4]
    val scale = current.height
    val before = window.take(4)
    val after = window.drop(5)
    val side = if (current.low(0)!! > current.low(1)!!) 0 else 1
    if (window.any { row ->
            val left = row.shoe[0]!!
            val right = row.shoe[1]!!
            abs(left[2].x-right[2].x)>.30*scale || abs(left[2].y-right[2].y)>.17*scale ||
                abs(left[2].x-left[1].x)<.25*scale || abs(right[2].x-right[1].x)<.25*scale ||
                (left[2].x-left[1].x)*(right[2].x-right[1].x)<=0
        }) return null
    val sole = current.low(side)!!
    val approach = sole-before[2].low(side)!!
    val following = after.maxOf { it.low(side)!! }-sole
    if (approach < .026*scale || following > .047*scale ||
        current.pelvisY-before.minOf { it.pelvisY } < .039*scale ||
        after.last().pelvisY-current.pelvisY < .04*scale ||
        (0..1).any { foot -> current.low(foot)!!-before[2].low(foot)!! < .026*scale }) return null

    if (approach < .068*scale) {
        val past = rows.subList(maxOf(0,index-15),index-4)
        val lowestApproach = before.minOf { it.low(side)!! }
        val floorObserved = past.zipWithNext().any { (a,b) ->
            val first = a.low(side) ?: return@any false
            val last = b.low(side) ?: return@any false
            abs(first-last)<.018*scale && abs(sole-first)<.033*scale &&
                abs(current.pelvisX-a.pelvisX)<.32*scale && first-lowestApproach>=.035*scale
        }
        if (!floorObserved) return null
    }
    return MeasuredShoeContact(current.us,after[1].us,side,brief=true)
}

private fun splitStepPlant(earlier: LandingObservation?, window: List<LandingObservation>): MeasuredShoeContact? {
    val previous = window[3]
    val current = window[4]
    val witness = window[5]
    val last = window[6]
    val scale = current.height
    if (window[2].pelvisY-previous.pelvisY < .023*scale || current.pelvisY-previous.pelvisY < .025*scale ||
        abs(last.pelvisY-current.pelvisY)>.032*scale ||
        (window.subList(2,7)).any { abs(it.pelvisX-current.pelvisX)>.065*scale }) return null
    if (earlier==null || !continuousShoes(listOf(earlier,window.first()),scale)) return null
    fun ankle(row: LandingObservation, side: Int) = row.shoe[side]!![0].x
    fun width(row: LandingObservation) = abs(ankle(row,0)-ankle(row,1))
    val gathered = minOf(width(window[0]),width(window[1]))
    if (width(earlier)-gathered < .06*scale || gathered>.57*scale ||
        width(last)-width(previous)<.36*scale) return null
    val side = (0..1).singleOrNull { foot ->
        val incoming = ankle(previous,foot)-ankle(window[2],foot)
        val outward = ankle(previous,1-foot)-ankle(previous,foot)
        val braking = ankle(current,foot)-ankle(previous,foot)
        abs(incoming)>.040*scale && incoming*outward>0 && abs(braking)<.024*scale &&
            abs(ankle(last,foot)-ankle(current,foot))<.09*scale &&
            abs(ankle(last,1-foot)-ankle(current,1-foot))>.19*scale &&
            abs(witness.low(foot)!!-current.low(foot)!!)<.07*scale
    } ?: return null
    return MeasuredShoeContact(current.us,witness.us,side,brief=true)
}

/** From the front, the toes settle before the following drop at the pelvis has ended. */
private fun pairedToePlateau(window: List<LandingObservation>): MeasuredShoeContact? {
    val approach = window[2]
    val current = window[4]
    val after = window.drop(5)
    val scale = current.height
    if (scale !in .12.. .32 || after.last().pelvisY-current.pelvisY < .10*scale) return null
    val frontalShoe = current.shoe.any { measured ->
        val shoe = checkNotNull(measured)
        abs(shoe[2].x-shoe[1].x) < .16*scale
    }
    if (!frontalShoe || (0..1).any { side ->
            val sole = current.low(side)!!
            val toeX = current.shoe[side]!![2].x
            sole-approach.low(side)!! < .05*scale ||
                after.any { abs(it.low(side)!!-sole) > .066*scale || abs(it.shoe[side]!![2].x-toeX)>.075*scale }
        }) return null
    val side = if (current.low(0)!! > current.low(1)!!) 0 else 1
    return MeasuredShoeContact(current.us,after[1].us,side,brief=true)
}

/** A single borrowed shoe can hide a compact landing that the other shoe still witnesses. */
private fun supportBesideWrongShoe(window: List<LandingObservation>): MeasuredShoeContact? {
    val before = window[3]
    val current = window[4]
    val after = window[5]
    val scale = (before.height+after.height)*.5
    fun ankle(row: LandingObservation,side: Int) = row.shoe[side]!![0].x
    if (current.pelvisY-before.pelvisY < .065*scale || after.pelvisY-current.pelvisY < .065*scale ||
        abs(after.pelvisX-before.pelvisX)>.20*scale) return null
    val side = (0..1).singleOrNull { foot ->
        val other = 1-foot
        val currentSole = current.low(foot)!!
        val expectedAnkle = (ankle(before,other)+ankle(after,other))*.5
        abs(ankle(after,other)-ankle(before,other)) < .25*scale &&
            abs(ankle(current,other)-expectedAnkle)>1.7*scale &&
            listOf(before,after).all { abs(ankle(it,foot)-ankle(it,other))<.33*scale } &&
            currentSole-window[2].low(foot)!!>.075*scale &&
            abs(after.low(foot)!!-currentSole)<.035*scale &&
            abs(ankle(after,foot)-ankle(current,foot))<.12*scale
    } ?: return null
    return MeasuredShoeContact(current.us,after.us,side,brief=true)
}

/** A following camera can move both shoes down while the planted legs are already absorbing the landing. */
internal fun earlierPlatformPlant(rows: List<LandingObservation>, contact: MeasuredShoeContact): MeasuredShoeContact {
    if (contact.brief) return contact
    val onset = rows.binarySearchBy(contact.onsetUs) { it.us }
    if (onset<9) return contact
    for (index in onset-5..onset-3) {
        val current = rows[index]
        val scale = current.height
        val window = rows.subList(index-4,index+4)
        if (!continuousShoes(window,scale) || abs(current.low(0)!!-current.low(1)!!)>.12*scale) continue
        val before = window.first()
        val last = window.last()
        if (current.pelvisY-before.pelvisY<.26*scale || last.pelvisY-current.pelvisY<.25*scale) continue
        val braked = (0..1).all { side ->
            val toe = current.shoe[side]!![2]
            val incoming = toe.x-before.shoe[side]!![2].x
            val settled = window.drop(5)
            val length = legExtension(current,side)
            abs(incoming)>.16*scale && settled.all { abs(it.shoe[side]!![2].x-toe.x)<.10*scale } &&
                current.low(side)!!-before.low(side)!!>.24*scale &&
                length in .68..1.12 && length-legExtension(last,side)>.13 &&
                abs(legExtension(window[3],side)-length)<.07
        }
        if (braked) return MeasuredShoeContact(current.us,window[6].us,contact.side,brief=true)
    }
    return contact
}

internal fun cameraFollowsTakeoff(rows: List<LandingObservation>, contact: MeasuredShoeContact): Boolean {
    val index = rows.binarySearchBy(contact.onsetUs) { it.us }
    if (index<4 || index+3>=rows.size) return false
    val current = rows[index]
    val window = rows.subList(index-4,index+4)
    if (!continuousShoes(window,current.height)) return false
    val last = window.last()
    return last.height/window.first().height>1.22 && last.pelvisY-current.pelvisY<-.10*current.height &&
        window.take(5).all { row -> (0..1).all { legExtension(row,it)>1.48 } }
}

/** Two compact shoes can keep falling after the first toe crosses the projected height threshold. */
internal fun settleDescendingShoes(rows: List<LandingObservation>, contact: MeasuredShoeContact): MeasuredShoeContact {
    val onset = rows.binarySearchBy(contact.onsetUs) { it.us }
    val end = rows.binarySearchBy(contact.endUs) { it.us }
    if (onset<0 || end-onset !in 3..5) return contact
    val approach = rows.subList(onset,end+1)
    val first = approach.first()
    val last = approach.last()
    val scale = first.height
    if (scale !in .14.. .24 || !continuousShoes(approach,scale) || last.pelvisY-first.pelvisY<.075*scale) return contact
    val left = first.shoe[0]!!
    val right = first.shoe[1]!!
    val soleSeparation = abs(first.low(0)!!-first.low(1)!!)
    if (abs(left[0].x-right[0].x)>.43*scale || soleSeparation !in .035*scale.. .15*scale ||
        minOf(abs(left[2].x-left[1].x),abs(right[2].x-right[1].x))>.21*scale) return contact
    if ((0..1).any { side ->
            last.low(side)!!-first.low(side)!! < .047*scale ||
                abs(last.shoe[side]!![2].x-first.shoe[side]!![2].x)>.22*scale
        }) return contact
    val restingSole = last.low(contact.side)!!
    val settled = approach.subList(1,approach.lastIndex).firstOrNull { row ->
        row.low(contact.side)!! >= restingSole-.025*scale
    } ?: return contact
    return contact.copy(onsetUs=settled.us)
}

private fun legExtension(row: LandingObservation, side: Int) =
    (row.shoe[side]!![0].y-row.pelvisY)/row.height
