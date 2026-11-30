package com.upphysical.app.tennis

import com.upphysical.motion.MotionFrame
import com.upphysical.motion.MotionFrameSource
import com.upphysical.motion.compatibleTorso
import kotlin.math.*

internal enum class RacketPlaybackMode { Observed, Interpolated, HandCoupled, Estimated }
internal data class RacketPlaybackSample(val observation: RacketObservation, val mode: RacketPlaybackMode)

/** Image-plane heading with a weight for the rendered rig's hand-relative shaft. */
internal data class RacketPresentation(
    val wristIndex: Int,
    val angle: Double? = null,
    val handWeight: Float = 1f,
    val mode: RacketPlaybackMode = RacketPlaybackMode.Estimated,
)

private const val MAX_BRIDGE_US = 900_000L
private const val SHORT_BRIDGE_US = 250_000L
private const val MAX_TAIL_US = 100_000L
private const val MAX_MISSING_HAND_US = 140_000L
private const val DISPLAY_BLEND_US = 350_000L

/** Playback-only estimates. Neither the measurements nor the contact detector read this result. */
internal class RacketPlayback(private val track: RacketTrack, private val source: MotionFrameSource) {
    val width get() = track.width
    val height get() = track.height
    val hasObservations get() = track.count > 0
    private var lastIndex: Int? = null
    private var segments = emptyList<HandSegment>()
    private val displayTrack by lazy {
        try { indexDisplayTrack() }
        catch (_: java.io.IOException) { null }
        catch (_: IllegalArgumentException) { null }
        catch (_: IllegalStateException) { null }
    }
    private val displayAnchors = object : LinkedHashMap<Int, DisplayAnchor?>(64, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, DisplayAnchor?>) = size > 64
    }

    fun at(positionUs: Long): RacketObservation? = sample(positionUs)?.observation

    @Synchronized fun sample(positionUs: Long): RacketPlaybackSample? {
        if (positionUs !in 0..source.durationUs || track.count == 0) return null
        val index = track.indexAtOrBefore(positionUs)
        val left = observation(index)
        if (left?.positionUs == positionUs) return RacketPlaybackSample(left, RacketPlaybackMode.Observed)
        for (segment in segmentsAt(index,left)) {
            val projected = segment.estimate(positionUs, width, height) ?: continue
            return RacketPlaybackSample(projected, segment.mode)
        }
        return null
    }

    /** The rendered prop may remain visible when the evidence layer above abstains. */
    @Synchronized fun presentation(positionUs: Long): RacketPresentation? {
        if (positionUs !in 0..source.durationUs || !hasObservations) return null
        val selection = displayTrack ?: return null
        return try { presentationAt(positionUs,selection) }
        catch (_: java.io.IOException) { RacketPresentation(selection.wrist) }
        catch (_: IllegalArgumentException) { RacketPresentation(selection.wrist) }
        catch (_: IllegalStateException) { RacketPresentation(selection.wrist) }
    }

    private fun presentationAt(positionUs: Long, selection: DisplayTrack): RacketPresentation {
        val index = selection.indexAtOrBefore(positionUs)
        val left = displayAnchor(index,selection)
        if (left?.us == positionUs) return left.presentation()
        val right = displayAnchor(index+1,selection)

        if (left != null && right != null) {
            val t = (positionUs-left.us).toDouble() / (right.us-left.us)
            val leftIndex = checkNotNull(selection.rawIndex(index))
            if (selection.rawIndex(index+1) == leftIndex+1) {
                // A complete verified hand path defines the curve inside the gap. Apply any
                // endpoint repairs at both ends so seeking across the measured PTS is continuous.
                val leftRow = checkNotNull(observation(leftIndex))
                val rightRow = checkNotNull(observation(leftIndex+1))
                val segment = segmentsAt(leftIndex,leftRow).firstOrNull { it.spans(left.us,right.us) }
                val angle = segment?.angleAt(positionUs)
                if (segment != null && angle != null) {
                    val correction = mix(wrap(left.angle-angleOf(leftRow)),wrap(right.angle-angleOf(rightRow)),t)
                    return RacketPresentation(left.wrist,angle+correction,0f,segment.mode)
                }
            }
            val turn = wrap(right.angle-left.angle)
            val available = (1-ease((right.us-left.us).toDouble(),85_000.0,250_000.0)) *
                (1-ease(abs(turn),Math.toRadians(80.0),Math.toRadians(145.0)))
            val edge = max(proximity(positionUs-left.us),proximity(right.us-positionUs))
            val weight = max(available,edge)
            val angle = left.angle + turn * t
            return RacketPresentation(left.wrist,angle,(1-weight).toFloat(),
                if (weight >= .999) RacketPlaybackMode.Interpolated else RacketPlaybackMode.Estimated)
        }

        // Outside the chosen hand's observations, hold the anchor heading and gradually
        // allow the displayed grip basis to influence tilt.
        val anchor = left ?: right ?: return RacketPresentation(selection.wrist)
        val weight = proximity(abs(positionUs-anchor.us))
        return RacketPresentation(anchor.wrist,anchor.angle,(1-weight).toFloat())
    }

    private fun segmentsAt(index: Int, left: RacketObservation?): List<HandSegment> {
        if (lastIndex != index) {
            segments = plan(index, left, observation(index+1))
            lastIndex = index
        }
        return segments
    }

    private fun observation(i: Int) = if (i in 0 until track.count) track.observationAtIndex(i) else null

    /** Build once on the viewer's IO path. Index only the chosen hand in playback and keep
     * the original track available for pixel evidence. A wrist ID alone cannot time a transfer. */
    private fun indexDisplayTrack(): DisplayTrack? {
        val size = track.count
        val sampleCount = min(size,64)
        val sampleIndices = (0 until sampleCount).mapTo(HashSet()) { i ->
            (i.toLong()*(size-1)/max(1,sampleCount-1)).toInt()
        }
        val scores = DoubleArray(2)
        val counts = IntArray(2)
        val times = LongArray(size)
        val wrists = ByteArray(size)
        for (i in 0 until size) {
            val row = track.observationAtIndex(i)
            if (!hasShaft(row)) continue
            val side = row.wristIndex-15
            counts[side]++
            if (i in sampleIndices && row.confidence >= .35f) {
                scores[side] += row.confidence.toDouble().pow(2)
            }
            times[i] = row.positionUs
            wrists[i] = row.wristIndex.toByte()
        }
        if (counts.sum() == 0) return null
        val side = if (scores[0] > scores[1] || scores[0] == scores[1] && counts[0] > counts[1]) 0 else 1
        val wrist = 15+side
        val indices = IntArray(counts[side])
        var next = 0
        for (i in 0 until size) {
            if (wrists[i].toInt() != wrist) continue
            times[next] = times[i]
            indices[next] = i
            next++
        }
        return DisplayTrack(wrist,times,indices)
    }

    private fun angleOf(row: RacketObservation) = atan2(
        ((row.headY-row.gripY)*height).toDouble(),((row.headX-row.gripX)*width).toDouble(),
    )

    private fun hasShaft(row: RacketObservation) = hypot((row.headX-row.gripX)*width,(row.headY-row.gripY)*height) >= 1f

    private fun directAnchor(index: Int, selection: DisplayTrack): DisplayAnchor? {
        val row = selection.rawIndex(index)?.let(::observation) ?: return null
        if (row.wristIndex != selection.wrist || !hasShaft(row)) return null
        return DisplayAnchor(row.positionUs,row.wristIndex,angleOf(row),row.confidence)
    }

    private fun displayAnchor(index: Int, selection: DisplayTrack): DisplayAnchor? {
        if (selection.rawIndex(index) == null) return null
        if (displayAnchors.containsKey(index)) return displayAnchors[index]
        val anchor = stabilizedAnchor(index,selection)
        displayAnchors[index] = anchor
        return anchor
    }

    private fun stabilizedAnchor(index: Int, selection: DisplayTrack): DisplayAnchor? {
        val here = directAnchor(index,selection) ?: return null
        val before = directAnchor(index-1,selection) ?: return here
        val after = directAnchor(index+1,selection) ?: return here
        return correctHeading(here,before,after)
    }

    private fun correctHeading(here: DisplayAnchor, left: DisplayAnchor, right: DisplayAnchor): DisplayAnchor {
        if (here.us-left.us !in 1..95_000L || right.us-here.us !in 1..95_000L ||
            min(left.confidence,right.confidence) < .35f) return here
        val turn = wrap(right.angle-left.angle)
        val t = (here.us-left.us).toDouble() / (right.us-left.us)
        val expected = left.angle + turn*t
        val residual = wrap(here.angle-expected)
        val reversal = min(abs(wrap(here.angle-left.angle)),abs(wrap(right.angle-here.angle)))
        // A coherent quick swing follows the neighbors' arc and has little residual. A single
        // rapid departure followed by a return is a display repair, with smooth strength.
        val agreement = 1-ease(abs(turn),Math.toRadians(20.0),Math.toRadians(55.0))
        val severity = ease(reversal,Math.toRadians(33.0),Math.toRadians(62.0))
        // At the shortest-arc boundary the residual can change sign. Fade the correction
        // away smoothly before that boundary so nearby inputs produce nearby orientations.
        val ambiguity = 1-ease(abs(residual),Math.toRadians(145.0),Math.toRadians(175.0))
        val strength = agreement*severity*ambiguity
        if (strength <= 0.0) return here
        return here.copy(angle=expected+residual*(1-strength),repaired=true)
    }

    private fun plan(index: Int, left: RacketObservation?, right: RacketObservation?): List<HandSegment> {
        var hiddenHand: HandSegment? = null
        if (left != null && right != null) {
            if (left.wristIndex != right.wristIndex) return emptyList()
            val gap = right.positionUs-left.positionUs
            if (gap <= MAX_BRIDGE_US) {
                val path = handPath(source, left.positionUs, right.positionUs, left.wristIndex, width, height)
                if (path != null) {
                    val a = Anchor.from(left, path.first(), width, height)
                    val b = Anchor.from(right, path.last(), width, height)
                    if (a != null && b != null && plausible(a,b,gap) &&
                        (gap <= SHORT_BRIDGE_US || sustained(a,b,path,observation(index-1),observation(index+2)))) {
                        val adjacent = path.size == 2 && source.nextRecordedUs(left.positionUs,right.positionUs) == right.positionUs
                        return listOf(HandSegment(path,a,b,adjacent = adjacent))
                    }
                }
                if (path == null && gap <= 350_000 && min(left.confidence,right.confidence) >= .32f) {
                    val rescued = handPath(source,left.positionUs,right.positionUs,left.wristIndex,width,height,bridgeMissing = true)
                    if (rescued != null) {
                        val a = Anchor.from(left,rescued.first(),width,height)
                        val b = Anchor.from(right,rescued.last(),width,height)
                        // A rapid racket turn inside an image blackout is not supported by the wrist alone.
                        if (a != null && b != null && plausible(a,b,gap) && abs(wrap(b.relative-a.relative)) <= 1.08 &&
                            abs(wrap(b.hand.arm+b.relative-a.hand.arm-a.relative)) <= 1.5 &&
                            b.length/a.length in .60..1.68) hiddenHand = HandSegment(rescued,a,b)
                    }
                }
                // A rejected path can still use its own short, locally supported ends. Each end
                // separately checks every observed body between the anchor and the display time.
            }
        }
        return listOfNotNull(
            left?.let { tail(it, observation(index-1), forward=true, limit=right?.positionUs) },
            right?.let { tail(it, observation(index+2), forward=false, limit=left?.positionUs) },
            hiddenHand,
        )
    }

    private fun support(edge: Anchor, other: RacketObservation?): Anchor? {
        if (other == null || other.wristIndex != edge.row.wristIndex || other.confidence < .35f ||
            abs(edge.row.positionUs-other.positionUs) !in 1..100_000L) return null
        val hand = source.frameAt(other.positionUs)?.takeIf { it.timestampUs == other.positionUs }
            ?.let { handPose(it,other.wristIndex,width,height) } ?: return null
        return Anchor.from(other,hand,width,height)?.takeIf {
            abs(wrap(it.relative-edge.relative)) < .55 && it.length / edge.length in .67..1.5 &&
                compatibleTorso(hand.frame,edge.hand.frame)
        }
    }

    private fun sustained(a: Anchor, b: Anchor, path: List<HandPose>, previous: RacketObservation?, next: RacketObservation?): Boolean {
        val relativeTurn = abs(wrap(b.relative - a.relative))
        if (min(a.row.confidence, b.row.confidence) < .40f || relativeTurn > .75 ||
            a.length / b.length !in .60..1.67 || path.any { it.reliability < .60 } ||
            support(a, previous) == null || support(b, next) == null) return false
        if (b.row.positionUs - a.row.positionUs <= 500_000) return true
        // Even with a continuously visible hand, a long unobserved racket turn cannot be timed.
        // Only admit a quiet carry with little change in forearm orientation or apparent length.
        return relativeTurn <= .48 && a.length / b.length in .76..1.32 &&
            path.maxOf { it.arm } - path.minOf { it.arm } <= .78 &&
            path.zipWithNext().all { (l,r) -> r.frame.timestampUs-l.frame.timestampUs <= 50_000 &&
                hypot(r.x-l.x,r.y-l.y) <= .22 * min(l.torso,r.torso) }
    }

    private fun tail(row: RacketObservation, other: RacketObservation?, forward: Boolean, limit: Long?): HandSegment? {
        if (row.confidence < .4f) return null
        val head = source.frameAt(row.positionUs)?.takeIf { it.timestampUs == row.positionUs }
            ?.let { handPose(it,row.wristIndex,width,height) } ?: return null
        val a = Anchor.from(row,head,width,height) ?: return null
        val witness = support(a,other) ?: return null
        // In a rejected bracket the opposite endpoint may instead have changed orientation.
        // Leave the unsupported middle empty and never carry either hand across a switch.
        val radius = minOf(MAX_TAIL_US, limit?.let { abs(row.positionUs-it)/3 } ?: MAX_TAIL_US)
        val start = if (forward) row.positionUs else maxOf(0,row.positionUs-radius)
        val end = if (forward) minOf(source.durationUs,row.positionUs+radius) else row.positionUs
        val path = handPath(source,start,end,row.wristIndex,width,height) ?: return null
        if (path.size < 2 || path.any { it.reliability < .60 }) return null
        val anchor = if (forward) path.first() else path.last()
        if (anchor.frame.timestampUs != row.positionUs) return null
        val current = Anchor.from(row,anchor,width,height) ?: return null
        val relSpeed = (wrap(a.relative-witness.relative)*1e6/(row.positionUs-witness.row.positionUs)).coerceIn(-3.0,3.0)
        return HandSegment(path,current,null,relativeVelocity=relSpeed)
    }
}

private fun plausible(a: Anchor,b: Anchor,gap: Long): Boolean =
    min(a.row.confidence,b.row.confidence) >= .28f && b.length/a.length in .43..2.34 &&
        abs(wrap(b.relative-a.relative)) <= if (gap <= 100_000) 2.3 else 1.75

private fun wrap(x: Double) = atan2(sin(x),cos(x))
private fun mix(a: Double,b: Double,t: Double) = a+(b-a)*t
private fun ease(value: Double, start: Double, end: Double): Double {
    val t = ((value-start)/(end-start)).coerceIn(0.0,1.0)
    return t*t*(3-2*t)
}
private fun proximity(distance: Long) = 1-ease(distance.toDouble(),0.0,DISPLAY_BLEND_US.toDouble())

private class DisplayTrack(val wrist: Int, private val times: LongArray, private val rawIndices: IntArray) {
    fun indexAtOrBefore(us: Long): Int {
        val i = times.binarySearch(us,toIndex=rawIndices.size)
        return if (i >= 0) i else -i-2
    }

    fun rawIndex(index: Int): Int? = rawIndices.getOrNull(index)
}

private data class DisplayAnchor(val us: Long, val wrist: Int, val angle: Double, val confidence: Float, val repaired: Boolean = false) {
    fun presentation() = RacketPresentation(wrist,angle,0f,
        if (repaired) RacketPlaybackMode.Interpolated else RacketPlaybackMode.Observed)
}

private data class HandPose(val frame: MotionFrame, val x: Double, val y: Double, val arm: Double,
    val armLength: Double, val torso: Double, val reliability: Double)

private fun handPose(frame: MotionFrame, wrist: Int, width: Int, height: Int): HandPose? {
    val points = frame.imageLandmarks ?: return null
    val elbow = points[wrist-2]
    val hand = points[wrist]
    val reliability = min(hand.visibility,elbow.visibility)
    if (reliability < .50 || hand.x !in 0.0..1.0 || hand.y !in 0.0..1.0) return null
    val dx = (hand.x-elbow.x)*width
    val dy = (hand.y-elbow.y)*height
    val length = hypot(dx,dy)
    val shoulder = points[wrist-4]
    val hip = points[wrist+8]
    val torso = hypot((shoulder.x-hip.x)*width,(shoulder.y-hip.y)*height)
    if (min(shoulder.visibility,hip.visibility)<.45 || torso<8 || length < max(4.0,.09*torso)) return null
    val fingers = listOf(points[wrist+2],points[wrist+4])
    val wristX = hand.x*width
    val wristY = hand.y*height
    var x=wristX
    var y=wristY
    if (fingers.all { it.visibility>=.65 && it.x in 0.0..1.0 && it.y in 0.0..1.0 }) {
        val fingerX=(fingers[0].x+fingers[1].x)*width*.5
        val fingerY=(fingers[0].y+fingers[1].y)*height*.5
        if (hypot(fingerX-wristX,fingerY-wristY) <= .70*length) {
            x=(wristX+fingerX)*.5
            y=(wristY+fingerY)*.5
        }
    }
    return HandPose(frame,x,y,atan2(dy,dx),length,torso,reliability)
}

private fun handPath(source:MotionFrameSource,start:Long,end:Long,wrist:Int,width:Int,height:Int,
    bridgeMissing:Boolean=false):List<HandPose>? {
    if (end<=start || end-start>MAX_BRIDGE_US) return null
    val result=ArrayList<HandPose>()
    var time=start-1
    var missingFrame: MotionFrame? = null
    var reads = 0
    fun hasTorsoEvidence(f: MotionFrame): Boolean = f.landmarks != null &&
        (!bridgeMissing || listOf(11,12,23,24).any { (f.imageLandmarks?.get(it)?.visibility ?: 0.0) >= .5 })
    while (true) {
        val next=source.nextRecordedUs(time,end) ?: break
        if (next<=time || ++reads > 58) return null
        time=next
        val raw=source.frameAt(time)?.takeIf { it.timestampUs==time } ?: if (bridgeMissing) MotionFrame(time,null) else return null
        val current=handPose(raw,wrist,width,height)
        if (current==null) {
            if (result.isEmpty() || missingFrame != null && !bridgeMissing) return null
            if (hasTorsoEvidence(raw) && !compatibleTorso(result.last().frame,raw)) return null
            if (time-result.last().frame.timestampUs >= MAX_MISSING_HAND_US) return null
            missingFrame = raw
            continue
        }
        val prev=result.lastOrNull()
        if (prev==null) { result.add(current); continue }
        val step=time-prev.frame.timestampUs
        if (step > (if (bridgeMissing) MAX_MISSING_HAND_US else 72_000L) || !compatibleTorso(prev.frame,raw) ||
            current.armLength/prev.armLength !in .43..2.34 ||
            hypot(current.x-prev.x,current.y-prev.y) > max(current.torso,prev.torso)*.82) return null
        val turn=wrap(current.arm-prev.arm)
        if (abs(turn)>1.65) return null
        val joined=current.copy(arm=prev.arm+turn)
        if (missingFrame!=null && hasTorsoEvidence(missingFrame) && !compatibleTorso(missingFrame,raw)) return null
        if (bridgeMissing && (missingFrame != null || step > 72_000)) {
            val inside = hiddenHandKnots(source,prev,joined,wrist,width,height) ?: return null
            result.addAll(inside)
        } else if (missingFrame!=null && (step>55_000 || min(prev.reliability,current.reliability)<.7)) {
            return null
        }
        missingFrame=null
        result.add(joined)
    }
    if (missingFrame!=null || result.size<2) return null
    return result
}

/** Estimate only between two actual observed arms; supporting poses on BOTH sides describe the
 * direction in which the hand entered and left the blackout. Never use another predicted arm. */
private fun hiddenHandKnots(source: MotionFrameSource, l: HandPose, r: HandPose, wrist: Int,
    width: Int, height: Int): List<HandPose>? {
    val begin = l.frame.timestampUs
    val end = r.frame.timestampUs
    val span = end-begin
    val torso = min(l.torso,r.torso)
    val travel = hypot(r.x-l.x,r.y-l.y)
    if (span !in 1..MAX_MISSING_HAND_US || min(l.reliability,r.reliability) < .60 ||
        travel > torso*.68 || r.armLength/l.armLength !in .62..1.62 || abs(r.arm-l.arm) > 1.28) return null
    // A visible opponent's wrist is not a substitute for the player's wrist after a cut or crossing.
    val other = if (wrist == 16) 15 else 16
    val ol = l.frame.imageLandmarks!![other]
    val or = r.frame.imageLandmarks!![other]
    if (min(ol.visibility,or.visibility) >= .65 && travel > torso*.16 &&
        hypot(ol.x*width-r.x,ol.y*height-r.y)+torso*.13 < travel &&
        hypot(or.x*width-l.x,or.y*height-l.y)+torso*.13 < travel) return null

    fun neighbour(edge: Long, previous: Boolean): HandPose? {
        val low = if (previous) (edge-64_000).coerceAtLeast(0)-1 else edge
        val high = if (previous) edge-1 else minOf(source.durationUs,edge+64_000)
        var time = low
        var hit: Long? = null
        var reads = 0
        while (reads++ < 5) {
            val t = source.nextRecordedUs(time,high) ?: break
            if (t<=time) return null
            time=t
            hit=t
            if (!previous) break
        }
        val us = hit ?: return null
        return source.frameAt(us)?.takeIf { it.timestampUs==us }?.let { handPose(it,wrist,width,height) }
    }
    val before = neighbour(begin,true) ?: return null
    val after = neighbour(end,false) ?: return null
    if (min(before.reliability,after.reliability) < .55 ||
        !compatibleTorso(before.frame,l.frame) || !compatibleTorso(r.frame,after.frame)) return null
    val dt0 = (begin-before.frame.timestampUs).toDouble()
    val dt1 = (after.frame.timestampUs-end).toDouble()
    val x0 = (l.x-before.x)*span/dt0
    val y0 = (l.y-before.y)*span/dt0
    val x1 = (after.x-r.x)*span/dt1
    val y1 = (after.y-r.y)*span/dt1
    val spin0 = wrap(l.arm-before.arm)*span/dt0
    val spin1 = wrap(after.arm-r.arm)*span/dt1
    if (max(hypot(x0,y0),hypot(x1,y1)) > torso*1.1 || max(abs(spin0),abs(spin1)) > 1.9) return null
    val uncertainty = min(torso*.12, 3+travel*.40)
    fun interpolate(a:Double,b:Double,v0:Double,v1:Double,t:Double,bound:Double):Double {
        val secant = b-a
        val correction = t*(1-t)*((1-t)*(v0-secant)-t*(v1-secant))
        return mix(a,b,t) + .65*correction.coerceIn(-bound,bound)
    }
    return listOf(1,2).map { third ->
        val t = third/3.0
        HandPose(MotionFrame(begin+span*third/3,null),
            interpolate(l.x,r.x,x0,x1,t,uncertainty), interpolate(l.y,r.y,y0,y1,t,uncertainty),
            interpolate(l.arm,r.arm,spin0,spin1,t,.25), mix(l.armLength,r.armLength,t),
            mix(l.torso,r.torso,t), min(l.reliability,r.reliability))
    }
}

private data class Anchor(val row:RacketObservation,val hand:HandPose,val length:Double,val relative:Double,
    val offsetX:Double,val offsetY:Double) {
    companion object {
        fun from(row:RacketObservation,p:HandPose,w:Int,h:Int):Anchor? {
            if (row.positionUs!=p.frame.timestampUs) return null
            val gx=row.gripX*w; val gy=row.gripY*h
            val dx=row.headX*w-gx; val dy=row.headY*h-gy
            val length=hypot(dx,dy).toDouble()
            val offX=gx-p.x; val offY=gy-p.y
            if (length<3 || hypot(offX,offY)>max(5.0,length*.4)) return null
            return Anchor(row,p,length,wrap(atan2(dy.toDouble(),dx.toDouble())-p.arm),offX,offY)
        }
    }
}

private class HandSegment(private val path:List<HandPose>,private val a:Anchor,private val b:Anchor?,
    adjacent:Boolean=false,private val relativeVelocity:Double=0.0) {
    val mode = if (adjacent) RacketPlaybackMode.Interpolated else RacketPlaybackMode.HandCoupled

    fun spans(start: Long, end: Long) = path.first().frame.timestampUs == start && path.last().frame.timestampUs == end

    private inline fun <T> atPath(us: Long, evaluate: (HandPose,HandPose,Double,Double,Double) -> T): T? {
        if (us !in path.first().frame.timestampUs..path.last().frame.timestampUs) return null
        val i=path.binarySearchBy(us) { it.frame.timestampUs }
        val l=if(i>=0) path[i] else path[-i-2]
        val r=if(i>=0) l else path[-i-1]
        val f=if(i>=0) 0.0 else (us-l.frame.timestampUs).toDouble()/(r.frame.timestampUs-l.frame.timestampUs)
        val t=b?.let { (us-a.row.positionUs).toDouble()/(it.row.positionUs-a.row.positionUs) } ?: 0.0
        val seconds=(us-a.row.positionUs)/1e6
        val rel=if (b!=null) a.relative + wrap(b.relative-a.relative)*t
            else a.relative + relativeVelocity*seconds*exp(-abs(seconds)/.065)
        return evaluate(l,r,f,t,mix(l.arm,r.arm,f)+rel)
    }

    fun angleAt(us: Long) = atPath(us) { _, _, _, _, angle -> angle }

    fun estimate(us:Long,width:Int,height:Int):RacketObservation? = atPath(us) { l,r,f,t,angle ->
        val torso=mix(l.torso,r.torso,f)
        val length=if(b!=null) exp(mix(ln(a.length),ln(b.length),t)) else a.length
        val scale=(torso/mix(a.hand.torso,b?.hand?.torso ?: a.hand.torso,t)).coerceIn(.85,1.16)
        val gx=mix(l.x,r.x,f)+mix(a.offsetX,b?.offsetX ?: a.offsetX,t)
        val gy=mix(l.y,r.y,f)+mix(a.offsetY,b?.offsetY ?: a.offsetY,t)
        val hx=gx+length*scale*cos(angle)
        val hy=gy+length*scale*sin(angle)
        val observation=RacketObservation(us,a.row.wristIndex,(gx/width).toFloat(),(gy/height).toFloat(),
            (hx/width).toFloat(),(hy/height).toFloat(),min(a.row.confidence,b?.row?.confidence ?: a.row.confidence),true)
        observation.takeIf { it.valid(us) }
    }
}
