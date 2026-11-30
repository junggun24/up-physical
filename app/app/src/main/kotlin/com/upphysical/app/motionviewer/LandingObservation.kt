package com.upphysical.app.motionviewer

import com.upphysical.app.pose.upsideDownEstimate
import com.upphysical.motion.MotionFrame
import com.upphysical.motion.Vec3
import com.upphysical.motion.compatibleTorso
import kotlin.math.*

internal data class MeasuredToe(val ankle: Vec3,val tip: Vec3)

internal class LandingObservation(val us: Long, frame: MotionFrame?, val reassigned: Boolean = false) {
    private val image = frame?.imageLandmarks
    val sourceUs = frame?.timestampUs
    val inverted = frame?.let(::upsideDownEstimate) == true
    val shoe = arrayOfNulls<List<Vec3>>(2)
    val toes = arrayOfNulls<MeasuredToe>(2)
    val borrowed = BooleanArray(2)
    private val visibleToe = arrayOfNulls<Double>(2)
    val height: Double
    val pelvisX: Double
    val pelvisY: Double
    val upright: Boolean
    init {
        val body = image?.let { p ->
            Vec3((p[23].x+p[24].x-p[11].x-p[12].x)*.5,(p[23].y+p[24].y-p[11].y-p[12].y)*.5,0.0)
        } ?: Vec3.ZERO
        pelvisX = image?.let { (it[23].x+it[24].x)*.5 } ?: Double.NaN
        pelvisY = image?.let { (it[23].y+it[24].y)*.5 } ?: Double.NaN
        height = body.length()
        upright = height > .035 && body.y > .45 * height
        if (image != null && frame != null && abs(us - frame.timestampUs) <= 18_000)
            for (side in 0..1) {
                val p = listOf(image[27+side],image[29+side],image[31+side])
                fun visible(i: Int) = p[i].visibility >= .55 && p[i].x in 0.0..1.0 && p[i].y in 0.0..1.0
                if (visible(0) && visible(2)) {
                    toes[side] = MeasuredToe(Vec3(p[0].x,p[0].y,0.0),Vec3(p[2].x,p[2].y,0.0))
                    if (upright) visibleToe[side] = p[2].y
                }
                if (upright && (0..2).all(::visible))
                    shoe[side] = p.map { Vec3(it.x,it.y,0.0) }
            }
    }
    fun low(side: Int) = shoe[side]?.let { max(it[1].y,it[2].y) }
    fun rearSole(side: Int) = low(side) ?: visibleToe[side]

    fun raisedKneeAndFoot(side: Int, supportingSole: Double): Boolean {
        val points = image ?: return false
        fun visible(joint: Int, confidence: Double) = points[joint + side].let {
            it.visibility >= confidence && it.x in 0.0..1.0 && it.y in 0.0..1.0
        }
        return upright && !inverted && visible(25, .60) && visible(27, .20) && visible(31, .28) &&
            points[25 + side].y <= pelvisY + .21 * height &&
            max(points[27 + side].y, points[31 + side].y) <= supportingSole - .52 * height
    }
}

/** Refine the start of a confirmed landing by at most one measured source frame. */
internal fun landingSourceOnset(frameAt: (Long) -> MotionFrame?, current: LandingObservation, side: Int): Long? {
    val contactUs = current.sourceUs ?: return null
    if (current.borrowed[side] || current.shoe[side] == null) return null
    val frame = frameAt(contactUs)?.takeIf { it.timestampUs == contactUs } ?: return null
    if (contactUs == 0L) return contactUs
    val before = frameAt(contactUs - 1) ?: return contactUs
    val dt = contactUs - before.timestampUs
    if (dt !in 1..42_000L || !compatibleTorso(before, frame)) return contactUs
    val prior = LandingObservation(before.timestampUs, before).shoe[side] ?: return contactUs
    val shoe = checkNotNull(current.shoe[side])
    val scale = current.height
    if ((1..2).all { (shoe[it] - prior[it]).length() <= .04 * scale }) return before.timestampUs

    val earlier = frameAt(before.timestampUs - 1) ?: return contactUs
    val dtEarlier = before.timestampUs - earlier.timestampUs
    if (dtEarlier !in 1..42_000L || dtEarlier > 1.5 * dt || !compatibleTorso(earlier, before)) return contactUs
    val approach = LandingObservation(earlier.timestampUs, earlier).shoe[side]?.let { prior[2] - it[2] }
        ?: return contactUs
    val support = shoe[2] - prior[2]
    return if (approach.y >= .16 * scale && abs(support.x) <= .035 * scale &&
        support.y in 0.0..(.13 * scale) && support.y / dt <= .60 * approach.y / dtEarlier) before.timestampUs
        else contactUs
}

internal data class SupportRun(val first: Int,val last: Int,val side: Int,val landed: Boolean,val onsetUs: Long? = null)

internal data class MeasuredShoeContact(val onsetUs: Long, val endUs: Long, val side: Int, val brief: Boolean = false)

/** A lead shoe can plant while the trailing shoe never gives a reliable two-foot flight signal. */
internal fun measuredShoeContacts(frames: List<LandingObservation>): List<MeasuredShoeContact> = buildList {
    for ((index, current) in frames.withIndex()) {
        if (!current.upright || current.us < (lastOrNull()?.endUs ?: 0L)) continue
        val scale = current.height
        val side = (0..1).maxBy { current.low(it) ?: -1.0 }
        val shoe = current.shoe[side] ?: continue
        val floor = checkNotNull(current.low(side))
        val trailing = current.rearSole(1-side) ?: continue
        if (floor - trailing < .12 * scale) continue
        if (current.reassigned) {
            reassignedHeelContact(frames,index,side)?.let { contact ->
                add(contact)
                continue
            }
        }
        if (lastOrNull()?.let { current.us-it.endUs < 120_000L } != true) {
            returningShoeContact(frames,index,side)?.let { contact ->
                add(contact)
                continue
            }
        }
        fun nearbyBody(f: LandingObservation) = f.upright && f.height / scale in .69..1.45 &&
            hypot(f.pelvisX - current.pelvisX, f.pelvisY - current.pelvisY) <= .59 * scale
        val before = frames.subList(max(0,index-16),index).takeLastWhile { current.us - it.us <= 260_000L }
        val descending = before.filter { f -> nearbyBody(f) && f.low(side)?.let { floor - it >= .15 * scale } == true }
        if (descending.size < 2 || current.us - descending.last().us > 135_000L) continue
        val pelvisDrop = descending.maxOf { current.pelvisY - it.pelvisY }
        if (pelvisDrop < .32 * scale) continue

        fun supported(f: LandingObservation): Boolean {
            val next = f.shoe[side] ?: return false
            return nearbyBody(f) && (1..2).all { (next[it] - shoe[it]).length() <= .12 * scale }
        }
        val after = frames.subList(index+1,min(frames.size,index+15)).takeWhile { it.us-current.us <= 280_000L }
        val first = after.firstOrNull() ?: continue
        if (first.us-current.us !in 1..45_000L || !nearbyBody(first)) continue
        val near = after.takeWhile { it.us-current.us <= 145_000L }
        val end = after.lastOrNull(::supported)
        if (current.low(1-side) != null && pelvisDrop >= .35 * scale && supported(first) &&
            near.count(::supported) >= 2 && near.any { it.us-current.us >= 75_000L && supported(it) } &&
            end != null && end.us-current.us >= 130_000L) {
            add(MeasuredShoeContact(current.us,end.us,side))
        } else if (briefContact(before.lastOrNull(),current,first,side,scale)) {
            add(MeasuredShoeContact(current.us,first.us,side,brief=true))
        }
    }
}

/** Confirm a lead support only if the measured shoe returns to its prior floor after a short tracking break. */
private fun returningShoeContact(frames: List<LandingObservation>,index: Int,side: Int): MeasuredShoeContact? {
    val current = frames[index]
    val scale = current.height
    val shoe = current.shoe[side] ?: return null
    val witness = frames.getOrNull(index+1) ?: return null
    val later = witness.shoe[side] ?: return null
    val floor = checkNotNull(current.low(side))
    val trailing = current.rearSole(1-side) ?: return null
    val rearWitness = witness.rearSole(1-side) ?: return null
    val witnessFloor = checkNotNull(witness.low(side))
    if (witness.us-current.us !in 1..42_000L || floor-trailing < .40*scale ||
        witnessFloor-rearWitness < .37*scale) return null
    if ((0..2).any { (shoe[it]-later[it]).length() > .26*scale } &&
        !corroboratesHeelPivot(shoe,later,witness,frames.getOrNull(index+2),side,scale)) return null
    val previous = frames.subList(max(0,index-26),index).takeLastWhile { current.us-it.us <= 420_000L }
    if (previous.takeLast(6).none { it.inverted }) return null
    val floorWitnesses = previous.count { row ->
        val lead = row.shoe[side] ?: return@count false
        val leftFloor = row.low(side) ?: return@count false
        val rest = row.low(1-side) ?: return@count false
        abs(rest-leftFloor) <= .20*scale && abs(leftFloor-floor) <= .29*scale &&
            abs(lead[0].x-shoe[0].x) <= .55*scale &&
            hypot(row.pelvisX-current.pelvisX,row.pelvisY-current.pelvisY) <= .62*scale
    }
    return if (floorWitnesses >= 2) MeasuredShoeContact(current.us,witness.us,side,brief=true) else null
}

private fun corroboratesHeelPivot(lead: List<Vec3>, next: List<Vec3>, witness: LandingObservation,
    later: LandingObservation?, side: Int, scale: Double): Boolean {
    val row = later ?: return false
    val sole = row.shoe[side] ?: return false
    val rear = row.rearSole(1-side) ?: return false
    if (row.us-witness.us !in 1..42_000L || checkNotNull(row.low(side))-rear < .37*scale ||
        (0..2).any { (sole[it]-next[it]).length() > .26*scale }) return false
    return abs(lead[1].y-next[1].y) <= .17*scale &&
        (0..1).all { (lead[it]-next[it]).length() <= .30*scale } &&
        (lead[2]-next[2]).length() <= .40*scale
}

private fun reassignedHeelContact(frames: List<LandingObservation>, index: Int, side: Int): MeasuredShoeContact? {
    val current = frames[index]
    val scale = current.height
    val shoe = current.shoe[side] ?: return null
    val previous = frames.getOrNull(index-1) ?: return null
    if (previous.reassigned || current.us-previous.us !in 1..42_000L) return null
    val prior = previous.shoe[side] ?: return null
    if ((shoe[1]-prior[1]).length() > .12*scale) return null
    val descending = frames.subList(max(0,index-13),index).count { row ->
        current.us-row.us <= 280_000L && row.shoe[side]?.let { shoe[1].y-it[1].y >= .16*scale } == true
    }
    if (descending < 2) return null
    var last = current
    for (i in index+1 until min(frames.size,index+14)) {
        val row = frames[i]
        val next = row.shoe[side] ?: break
        if (row.us-last.us !in 1..42_000L || row.us-current.us > 280_000L ||
            (0..1).any { (next[it]-shoe[it]).length() > .15*scale }) break
        last = row
    }
    if (last.us-current.us < 125_000L) return null
    return MeasuredShoeContact(current.us,last.us,side)
}

private fun briefContact(before: LandingObservation?, current: LandingObservation, after: LandingObservation,
    side: Int, scale: Double): Boolean {
    val prior = before?.shoe?.get(side) ?: return false
    val shoe = current.shoe[side] ?: return false
    val next = after.shoe[side] ?: return false
    val earlier = current.us - before.us
    val later = after.us - current.us
    if (earlier !in 1..42_000L || later > 1.4 * earlier ||
        listOf(current,after).any { f -> (f.low(side) ?: 0.0) - (f.rearSole(1-side) ?: 1.0) < .65 * scale } ||
        (1..2).any { (next[it]-shoe[it]).length() > .16 * scale }) return false
    val approach = shoe[2].y - prior[2].y
    val settled = next[2].y - shoe[2].y
    return approach >= .15 * scale && abs(settled) / later <= .48 * approach / earlier
}

internal fun supportRuns(frames: List<LandingObservation>): List<SupportRun> {
    for (side in 0..1) {
        var last = -1
        for (i in frames.indices) {
            val b = frames[i].shoe[side] ?: continue
            if (last >= 0 && i-last in 2..3 && frames[i].us-frames[last].us<=105_000) {
                val a = frames[last].shoe[side]!!
                if (a.indices.maxOf { (a[it]-b[it]).length() } <= .23*min(frames[last].height,frames[i].height))
                    for (j in last+1 until i) {
                        val t = (frames[j].us - frames[last].us).toDouble()/(frames[i].us - frames[last].us)
                        frames[j].shoe[side] = a.indices.map { a[it]*(1-t) + b[it]*t }
                        frames[j].borrowed[side] = true
                    }
            }
            last = i
        }
    }
    val labels = IntArray(frames.size) { -1 }
    for (i in frames.indices) {
        val f = frames[i]
        val nearby = frames.subList(max(0,i-3),min(frames.size,i+4))
        val body = if (f.upright) f.height else nearby.filter { it.upright }.map { it.height }.takeIf { it.isNotEmpty() }?.quantile(.5) ?: continue
        val wide = frames.subList(max(0,i-13),min(frames.size,i+14))
        val lower = wide.flatMap { listOfNotNull(it.low(0),it.low(1)) }
        if (lower.size < 5) continue
        val floor = lower.quantile(.88)
        val currentLow = maxOf(f.low(0) ?: -1.0,f.low(1) ?: -1.0)
        val scores = DoubleArray(2) { Double.POSITIVE_INFINITY }
        for (side in 0..1) {
            val points = f.shoe[side] ?: continue
            val low = f.low(side)!!
            val gap = (max(floor,currentLow)-low).coerceAtLeast(0.0)/body
            if (gap > .17 || abs(points[1].y-points[2].y) > .25*body) continue
            val context = frames.subList(max(0,i-2),min(frames.size,i+3)).filter { it.shoe[side]!=null && !it.borrowed[side] }
            if (context.size < 3 || context.last().us-context.first().us <60_000) continue
            fun spread(k: Int) = context.map { (it.shoe[side]!![k]-points[k]).length() }.quantile(.5)/body
            val motion = (1..2).filter { points[it].y>=low-.18*body }.minOf { spread(it) }
            if (motion <= .16 && spread(0) <= .21) scores[side] = gap + motion
        }
        val prior = labels.getOrNull(i-1) ?: -1
        labels[i] = if (prior>=0 && scores[prior].isFinite()) prior
            else if (scores[0].isFinite() || scores[1].isFinite()) (if (scores[0]<=scores[1]) 0 else 1) else -1
    }
    val runs = mutableListOf<SupportRun>()
    var i = 0
    while (i < labels.size) {
        val a = i++
        while (i < labels.size && labels[i] == labels[a]) i++
        val side = labels[a]
        if (side < 0 || frames[i-1].us-frames[a].us<100_000) continue
        // A quiet shoe by itself also describes standing still. Require recent evidence
        // that both feet were above this stance before enabling landing IK.
        val floor = (a until min(i,a+5)).mapNotNull { frames[it].low(side) }.quantile(.5)
        val pelvisAtContact = (a until min(i,a+5)).filter { frames[it].upright }.map { frames[it].pelvisY }.let { if (it.isEmpty()) Double.NaN else it.quantile(.5) }
        var consecutive = 0
        var airborne = false
        for (j in max(0,a-15) until a) {
            val f = frames[j]
            val left = f.low(0)
            val right = f.low(1)
            consecutive = if (f.upright && !f.borrowed.any { it } && left!=null && right!=null &&
                max(left,right) < floor-.27*f.height) consecutive+1 else 0
            if (consecutive>=3 && pelvisAtContact > f.pelvisY + .12*f.height) {
                val raised = max(left!!,right!!)
                // Moving towards the camera also lowers both shoes in the image. A
                // jump additionally needs observed takeoff, preceding this elevated run.
                val preceding = (max(0,j-15) until j-consecutive+1).count { k ->
                    val v = frames[k]
                    val l = v.low(0)
                    val r = v.low(1)
                    v.upright && !v.borrowed.any { it } && l!=null && r!=null && max(l,r)>raised+.27*f.height && v.pelvisY>f.pelvisY+.18*f.height
                }
                if (preceding>=2) airborne = true
            }
        }
        runs += SupportRun(a,i-1,side,airborne)
    }
    return runs
}
