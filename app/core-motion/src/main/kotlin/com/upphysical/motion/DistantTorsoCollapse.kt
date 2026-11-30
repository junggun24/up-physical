package com.upphysical.motion

import kotlin.math.abs

/** Find a short 3D torso error with an independent, continuous screen-space anchor. */
internal fun profileDepthBracket(index: Int,at: (Int) -> MotionFrame?): Pair<MotionFrame,MotionFrame>? {
    val current = at(index) ?: return null
    for (missing in index-1..index+1) {
        val hole = at(missing) ?: continue
        if (hole.landmarks!=null) continue
        val rows = (missing-2..missing+2).mapNotNull(at)
        if (rows.size!=5 || !shortNativeSteps(rows)) continue
        val (first, before, _, after, last) = rows
        val left = TorsoObservation.from(first) ?: continue
        val right = TorsoObservation.from(last) ?: continue
        val a = TorsoObservation.from(before) ?: continue
        val b = TorsoObservation.from(after) ?: continue
        val scale = profileScale(left,right) ?: continue
        if (scale !in .055.. .115 || (left.worldAxis-right.worldAxis).length()>.095) continue
        val errors = listOf(a,b).map { row ->
            val t = profileFraction(left.frame,row.frame,right.frame)
            row.worldAxis-(left.worldAxis*(1-t)+right.worldAxis*t)
        }
        if (errors.any { it.length()<.15 || abs(it.z)<.075 } || errors[0].z*errors[1].z>=0) continue
        val measured = listOf(first,before,after,last)
        val supportedArm = (0..1).any { side ->
            val arm = listOf(13+side,15+side)
            measured.all { sample -> arm.all(sample::visibleInSource) } &&
                listOf(a,b).any { !it.frame.visibleInSource(15+1-side) } &&
                listOf(a,b).all { row -> followsProfileProjection(first,row.frame,last,listOf(0)+arm,scale,.16) }
        }
        if (supportedArm) return first to last
    }

    val center = TorsoObservation.from(current) ?: return null
    if ((15..16).any(current::visibleInSource)) return null
    val left = at(index-1)?.let(TorsoObservation::from) ?: return null
    val right = at(index+1)?.let(TorsoObservation::from) ?: return null
    if (!shortNativeSteps(listOf(left.frame,current,right.frame))) return null
    val scale = profileScale(left,right) ?: return null
    if (scale !in .10.. .22 || (left.worldAxis-right.worldAxis).length() > .14) return null
    val t = profileFraction(left.frame,current,right.frame)
    val estimatedDepth = left.worldAxis.z*(1-t)+right.worldAxis.z*t
    val estimatedAxis = left.imageAxis*(1-t)+right.imageAxis*t
    if (abs(center.worldAxis.z-estimatedDepth) < .145 ||
        minOf(abs(center.worldAxis.z-left.worldAxis.z),abs(center.worldAxis.z-right.worldAxis.z)) < .11 ||
        (center.imageAxis-estimatedAxis).length() > .28*scale) return null
    val steadyElbow = (13..14).any { joint ->
        followsProfileProjection(left.frame,current,right.frame,listOf(joint),scale,.12)
    }
    return if (steadyElbow) left.frame to right.frame else null
}

private fun shortNativeSteps(rows: List<MotionFrame>) =
    rows.zipWithNext().all { (a,b) -> b.timestampUs-a.timestampUs in 1..24_000L }

private fun profileScale(left: TorsoObservation,right: TorsoObservation): Double? {
    val a = left.imageAxis.length()
    val b = right.imageAxis.length()
    if (a < .035 || b/a !in .78..1.28 || left.imageAxis.dot(right.imageAxis) < .9*a*b ||
        !compatibleTorso(left.frame,right.frame)) return null
    return (a+b)*.5
}

private fun profileFraction(left: MotionFrame,center: MotionFrame,right: MotionFrame) =
    (center.timestampUs-left.timestampUs).toDouble()/(right.timestampUs-left.timestampUs)

private fun followsProfileProjection(left: MotionFrame,center: MotionFrame,right: MotionFrame,
    joints: List<Int>,scale: Double,tolerance: Double): Boolean {
    val t = profileFraction(left,center,right)
    return joints.all { joint ->
        if (!left.visibleInSource(joint) || !center.visibleInSource(joint) || !right.visibleInSource(joint)) return@all false
        val first = screenPoint(left,joint)
        val last = screenPoint(right,joint)
        (first-last).length() <= .32*scale &&
            (screenPoint(center,joint)-(first*(1-t)+last*t)).length() <= tolerance*scale
    }
}

/** Find a short run of collapsed torso estimates between two observed poses of a distant person. */
internal fun distantTorsoBracket(index: Int, at: (Int) -> MotionFrame?): Pair<MotionFrame,MotionFrame>? {
    val center = at(index) ?: return null
    val projected = torsoAxis(center.imageLandmarks, planar = true) ?: return null
    if (projected.length() > .075) return null

    val nearby = mutableMapOf(index to TorsoObservation.from(center,projected))
    fun observation(offset: Int): TorsoObservation? {
        val key = index + offset
        if (key !in nearby) nearby[key] = at(key)?.let(TorsoObservation::from)
        return nearby[key]
    }
    // At 24 fps three corrupt observations have four native steps between witnesses.
    for (span in 2..4) {
        for (back in 1 until span) {
            val left = observation(-back) ?: continue
            val right = observation(span-back) ?: continue
            val height = (left.imageAxis.length()+right.imageAxis.length())*.5
            val collapsedHeight = height * when (span) {
                2 -> .82
                3 -> .89
                else -> .72
            }
            if (height !in .045.. .106 || projected.length() > collapsedHeight ||
                right.imageAxis.length()/left.imageAxis.length() !in .78..1.28 ||
                left.imageAxis.dot(right.imageAxis) < .85*left.imageAxis.length()*right.imageAxis.length() ||
                !compatibleTorso(left.frame,right.frame)) continue
            val witnessTimes = (-back..span-back).mapNotNull(::observation)
            if (witnessTimes.size != span+1 ||
                witnessTimes.zipWithNext().any { (a,b) -> b.frame.timestampUs-a.frame.timestampUs !in 1..44_000L }) continue
            val duration = right.frame.timestampUs-left.frame.timestampUs
            val interior = witnessTimes.subList(1,witnessTimes.lastIndex)
            val uneven = span == 3 && interior.any { it.imageAxis.length() > .72*height }
            if (uneven && (interior.none { it.imageAxis.length() < .68*height } ||
                    !stableDistantEndpoints(left.frame,right.frame,height))) continue
            val allCollapsed = interior.all { suspect ->
                val t = (suspect.frame.timestampUs-left.frame.timestampUs).toDouble()/duration
                val expected = left.worldAxis*(1-t)+right.worldAxis*t
                val displacement = (suspect.worldAxis-expected).length()
                val mild = span == 2 && suspect.imageAxis.length() > .75*height
                suspect.imageAxis.length() <= collapsedHeight && if (uneven) {
                    displacement >= .16 && continuousScreenWrists(left.frame,suspect.frame,right.frame,t,height)
                } else if (mild) {
                    displacement >= .23 && continuousScreenWrists(left.frame,suspect.frame,right.frame,t,height)
                } else displacement >= .16
            }
            if (allCollapsed) return left.frame to right.frame
        }
    }
    return null
}

internal const val DISTANT_GAP_LIMIT_US = 300_000L

/** Stable hands and a planted shoe can contradict a momentary collapse of the projected torso. */
internal fun plantedTorsoBracket(index: Int,at: (Int) -> MotionFrame?): Pair<MotionFrame,MotionFrame>? {
    val current = at(index)?.let(TorsoObservation::from) ?: return null
    if (current.imageAxis.length() !in .08.. .14) return null
    for (start in index-2 until index) {
        val window = (start..start+3).mapNotNull(at)
        if (window.size!=4 || window.zipWithNext().any { (a,b) -> b.timestampUs-a.timestampUs !in 1..42_000 }) continue
        val first = TorsoObservation.from(window.first()) ?: continue
        val last = TorsoObservation.from(window.last()) ?: continue
        val scale = profileScale(first,last) ?: continue
        if (scale !in .16.. .25 || -first.imageAxis.y<.85*scale || -last.imageAxis.y<.85*scale) continue
        val middle = window.subList(1,3).mapNotNull(TorsoObservation::from)
        if (middle.size!=2 || middle.any { it.imageAxis.length()>.74*scale }) continue
        val errors = middle.map { row ->
            val t = profileFraction(first.frame,row.frame,last.frame)
            (row.worldAxis-(first.worldAxis*(1-t)+last.worldAxis*t)).length()
        }
        if (errors.min()<.085 || errors.max()<.135) continue
        fun stable(joint: Int): Boolean {
            if (!first.frame.visibleInSource(joint) || !last.frame.visibleInSource(joint) ||
                middle.none { it.frame.visibleInSource(joint) }) return false
            val a = screenPoint(first.frame,joint)
            val b = screenPoint(last.frame,joint)
            return (a-b).length()<.18*scale && middle.all { row ->
                val landmark = checkNotNull(row.frame.imageLandmarks)[joint]
                val t = profileFraction(first.frame,row.frame,last.frame)
                landmark.visibility>=.50 && landmark.x in 0.0..1.0 && landmark.y in 0.0..1.0 &&
                    (screenPoint(row.frame,joint)-(a*(1-t)+b*t)).length()<.12*scale
            }
        }
        val stationaryHand = (15..16).any(::stable)
        val stationaryShoe = (27..28).any(::stable)
        if (stationaryHand && stationaryShoe) return first.frame to last.frame
    }
    return null
}

/** Keep the transition continuous when a single missing row splits the start of a distant collapse. */
internal fun distantWristHoleEdge(index: Int,at: (Int) -> MotionFrame?): Pair<MotionFrame,MotionFrame>? {
    val frame = at(index) ?: return null
    val collapsedSlot = if (frame.landmarks == null) index-1 else index
    if (at(collapsedSlot+1)?.let { it.landmarks == null } != true) return null
    val first = at(collapsedSlot-1)?.let(TorsoObservation::from) ?: return null
    val collapsed = at(collapsedSlot)?.let(TorsoObservation::from) ?: return null
    val resumed = at(collapsedSlot+2)?.let(TorsoObservation::from) ?: return null
    val later = at(collapsedSlot+4)?.let(TorsoObservation::from) ?: return null
    val height = first.imageAxis.length()
    if (height !in .052.. .106 || collapsed.imageAxis.length() > .76*height ||
        resumed.imageAxis.length() > .76*height || later.imageAxis.length()/height !in .87..1.16 ||
        !compatibleTorso(first.frame,later.frame)) return null
    if ((first.worldAxis-collapsed.worldAxis).length() < .22 ||
        (first.worldAxis-resumed.worldAxis).length() < .22) return null
    val rows = (collapsedSlot-1..collapsedSlot+2).mapNotNull(at)
    if (rows.size!=4 || rows.zipWithNext().any { (a,b) -> b.timestampUs-a.timestampUs !in 1..44_000L }) return null
    val t = (collapsed.frame.timestampUs-first.frame.timestampUs).toDouble()/
        (resumed.frame.timestampUs-first.frame.timestampUs)
    if (!continuousScreenWrists(first.frame,collapsed.frame,resumed.frame,t,height,.14)) return null
    if ((27..28).none { joint ->
            first.frame.visibleInSource(joint) && resumed.frame.visibleInSource(joint) &&
                (screenPoint(first.frame,joint)-screenPoint(resumed.frame,joint)).length() <= .20*height
        }) return null
    return first.frame to resumed.frame
}

/** At reacquisition, correct only a forearm whose length collapses in 3D while its 2D span persists. */
internal fun restoreReacquiredForearms(us: Long,sample: DisplayPoseSample,
    at: (Int) -> MotionFrame?): DisplayPoseSample {
    if (at(-1)?.let { it.landmarks == null } != true || distantWristHoleEdge(-2,at) == null) return sample
    val current = at(0) ?: return sample
    val witness = at(1) ?: return sample
    val dt = witness.timestampUs-current.timestampUs
    if (dt !in 1..44_000L) return sample
    val points = sample.frame.landmarks?.toMutableList() ?: return sample
    val measured = current.landmarks ?: return sample
    val settled = witness.landmarks ?: return sample
    val remaining = (witness.timestampUs-us).toDouble()/dt
    val recovered = mutableSetOf<Int>()
    for (wrist in 15..16) {
        val elbow = wrist-2
        if (!listOf(elbow,wrist).all { current.visibleInSource(it) && witness.visibleInSource(it) }) continue
        fun position(point: MotionLandmark) = Vec3(point.x,point.y,point.z)
        val a = position(measured[wrist])-position(measured[elbow])
        val b = position(settled[wrist])-position(settled[elbow])
        val screenA = (screenPoint(current,wrist)-screenPoint(current,elbow)).length()
        val screenB = (screenPoint(witness,wrist)-screenPoint(witness,elbow)).length()
        if (screenB < .006 || screenA/screenB !in .72..1.20) continue
        val relativeLength = a.length()/(b.length()*screenA/screenB)
        if (relativeLength > .68 || !relativeLength.isFinite()) continue
        val weight = ((.95-relativeLength)*2.5).coerceIn(.50,1.0)*remaining
        val shift = (b-a)*weight
        for (joint in wrist..wrist+6 step 2) {
            val point = points[joint]
            points[joint] = point.copy(x = point.x+shift.x, y = point.y+shift.y, z = point.z+shift.z)
            recovered += joint
        }
    }
    if (recovered.isEmpty()) return sample
    return sample.copy(frame = sample.frame.copy(landmarks = points),
        recoveredJoints = sample.recoveredJoints+recovered)
}

/** Bracket missing and collapsed observations using the same observed small athlete on both sides. */
internal fun distantInterruptedBracket(index: Int, at: (Int) -> MotionFrame?): Pair<MotionFrame,MotionFrame>? {
    val center = at(index) ?: return null
    if (center.landmarks != null) {
        val axis = torsoAxis(center.imageLandmarks,planar = true) ?: return null
        if (axis.length() > .071 || (15..16).none(center::visibleInSource)) return null
    }

    for (span in 3..7) {
        for (back in 1 until span) {
            val first = at(index-back)?.let(TorsoObservation::from) ?: continue
            val last = at(index+span-back)?.let(TorsoObservation::from) ?: continue
            val duration = last.frame.timestampUs-first.frame.timestampUs
            val height = (first.imageAxis.length()+last.imageAxis.length())*.5
            if (duration !in 1..DISTANT_GAP_LIMIT_US || height !in .052.. .106 ||
                first.imageAxis.dot(last.imageAxis) < .90*first.imageAxis.length()*last.imageAxis.length() ||
                !compatibleTorso(first.frame,last.frame)) continue

            val rows = (index-back..index+span-back).mapNotNull(at)
            if (rows.size != span+1 ||
                rows.zipWithNext().any { (a,b) -> b.timestampUs-a.timestampUs !in 1..44_000L }) continue
            val interior = rows.subList(1,rows.lastIndex)
            val measured = interior.filter { it.landmarks != null }
            val missing = interior.size-measured.size
            val isolated = measured.size==1 && missing>=2
            val collapsedRun = measured.size>=3 && missing==1 &&
                (interior.first().landmarks==null || interior.last().landmarks==null)
            if (!isolated && !collapsedRun) continue
            if (!stableDistantEndpoints(first.frame,last.frame,height)) continue

            val matches = measured.all { row ->
                val suspect = TorsoObservation.from(row) ?: return@all false
                val t = (row.timestampUs-first.frame.timestampUs).toDouble()/duration
                val expected = first.worldAxis*(1-t)+last.worldAxis*t
                if ((suspect.worldAxis-expected).length() < .23) return@all false
                if (isolated) {
                    suspect.imageAxis.length() <= .65*height && (27..28).any { joint ->
                        val projected = screenPoint(first.frame,joint)*(1-t)+screenPoint(last.frame,joint)*t
                        row.visibleInSource(joint) && (screenPoint(row,joint)-projected).length() > .65*height
                    }
                } else {
                    suspect.imageAxis.length() <= .93*height &&
                        continuousScreenWrists(first.frame,row,last.frame,t,height,.18)
                }
            }
            if (matches) return first.frame to last.frame
        }
    }
    return null
}

private fun screenPoint(row: MotionFrame, joint: Int) =
    checkNotNull(row.imageLandmarks)[joint].let { Vec3(it.x,it.y,0.0) }

private fun stableDistantEndpoints(first: MotionFrame,last: MotionFrame,height: Double) =
    listOf(15,16,27,28).all { joint ->
        first.visibleInSource(joint) && last.visibleInSource(joint) &&
            (screenPoint(first,joint)-screenPoint(last,joint)).length() <= .28*height
    }

/** Require evidence independent of the suspect 3D body estimate for a milder collapse. */
private fun continuousScreenWrists(left: MotionFrame, center: MotionFrame, right: MotionFrame,
    t: Double, height: Double, tolerance: Double = .11): Boolean {
    return (15..16).all { joint ->
        if (!left.visibleInSource(joint) || !center.visibleInSource(joint) || !right.visibleInSource(joint)) return@all false
        val a = screenPoint(left,joint)
        val b = screenPoint(right,joint)
        val expected = a*(1-t)+b*t
        (a-b).length() <= .25*height && (screenPoint(center,joint)-expected).length() <= tolerance*height
    }
}

private data class TorsoObservation(val frame: MotionFrame,val imageAxis: Vec3,val worldAxis: Vec3) {
    companion object {
        fun from(frame: MotionFrame, imageAxis: Vec3? = torsoAxis(frame.imageLandmarks,planar = true)): TorsoObservation? {
            val worldAxis = torsoAxis(frame.landmarks,planar = false) ?: return null
            return TorsoObservation(frame,imageAxis ?: return null,worldAxis)
        }
    }
}

private fun torsoAxis(points: List<MotionLandmark>?,planar: Boolean): Vec3? {
    val p = points ?: return null
    if (listOf(11,12,23,24).any { p[it].visibility < .6 }) return null
    fun point(i: Int) = Vec3(p[i].x,p[i].y,if (planar) 0.0 else p[i].z)
    return (point(11)+point(12)-point(23)-point(24))*.5
}
