package com.upphysical.app.motionviewer

import com.upphysical.motion.Vec3
import kotlin.math.abs

internal data class GroundSupport(
    val startUs: Long, val endUs: Long, val startsClip: Boolean, val endsClip: Boolean, val singleSide: Int?,
    val limitPelvisTransition: Boolean,
    val shortOpeningPlant: Boolean = false,
) {
    fun weightAt(us: Long, verticalOffset: Double = 0.0, minimumFadeUs: Double = 120_000.0): Double {
        if (us !in startUs..endUs) return 0.0
        // A short fade is sufficient for a small clearance. A large change needs a
        // longer transition to avoid visibly pulling the pelvis toward the plane.
        val naturalFadeUs = maxOf(minimumFadeUs, abs(verticalOffset) * 1_000_000 / .75)
        val fadeUs = if (shortOpeningPlant) minOf(naturalFadeUs, (endUs - startUs).toDouble()) else naturalFadeUs
        val enter = if (startsClip) 1.0 else rotationEase((us - startUs).toDouble(), 0.0, fadeUs)
        val exit = if (endsClip) 1.0 else rotationEase((endUs - us).toDouble(), 0.0, fadeUs)
        return minOf(enter, exit)
    }

    fun constrainPelvisOffset(us: Long, offset: Double): Double {
        if (!limitPelvisTransition) return offset
        fun availableTravel(elapsedUs: Long): Double {
            val seconds = elapsedUs.coerceAtLeast(0) * 1e-6
            val ramp = .040
            val start = minOf(seconds, ramp)
            return .65 * (seconds - start + start * start / (2 * ramp))
        }
        // The stance can change depth while both toes stay planted. Bound the added
        // translation by elapsed source time, independent of the current sole estimate.
        val entered = if (startsClip) Double.POSITIVE_INFINITY else availableTravel(us - startUs)
        val remaining = if (endsClip) Double.POSITIVE_INFINITY else availableTravel(endUs - us)
        val limit = minOf(entered, remaining)
        return offset.coerceIn(-limit, limit)
    }
}

private data class RaisedSurfaceEvidence(val confirmedLowerY: Double?, val lowerObservations: List<Double>)

private data class ObservedGroundRun(
    val support: GroundSupport, val stance: LandingObservation, val raised: RaisedSurfaceEvidence,
)

/** Use consecutive measured frames. A single shoe needs additional evidence that the other leg is held up. */
internal fun groundSupport(recorded: List<LandingObservation>, durationUs: Long): List<GroundSupport> {
    if (recorded.isEmpty()) return emptyList()
    val clipStartsHere = recorded.first().us <= 65_000
    val clipEndsHere = durationUs - recorded.last().us <= 80_000
    val frames = if (clipEndsHere) recorded.dropLastWhile { it.height == 0.0 && durationUs - it.us <= 80_000 } else recorded
    if (frames.isEmpty()) return emptyList()
    val shoeRadiusUs = 125_000
    val floorRadiusUs = 450_000
    val maxGapUs = 65_000L
    val maxSingleDroppedFrameUs = 85_000L
    val noSupport = -1
    val bothShoes = 2
    var nearStart = 0
    var nearEnd = 0
    var floorStart = 0
    var floorEnd = 0
    val supported = frames.map { frame ->
        // Near a true clip edge, obtain the observation span from the side that has frames.
        val nearFrom = if (clipEndsHere) minOf(frame.us - shoeRadiusUs, frames.last().us - 145_000)
            else frame.us - shoeRadiusUs
        val nearThrough = if (clipStartsHere) maxOf(frame.us + shoeRadiusUs, frames.first().us + 145_000)
            else frame.us + shoeRadiusUs
        while (frames[nearStart].us < nearFrom) nearStart++
        while (nearEnd < frames.size && frames[nearEnd].us <= nearThrough) nearEnd++
        while (frames[floorStart].us < frame.us - floorRadiusUs) floorStart++
        while (floorEnd < frames.size && frames[floorEnd].us <= frame.us + floorRadiusUs) floorEnd++
        val near = frames.subList(nearStart, nearEnd)
        val recent = frames.subList(floorStart, floorEnd)
        val scale = frame.height
        if (frame.inverted || near.size < 3 || near.last().us - near.first().us < 108_000) return@map noSupport
        val frameGaps = near.zipWithNext { a, b -> b.us - a.us }
        val longGaps = frameGaps.filter { it > maxGapUs }
        if (longGaps.isNotEmpty()) {
            // A single missing presentation timestamp can be bracketed by measured
            // shoes, provided the gap is at most two steps of the nearby cadence.
            val ordinaryGaps = frameGaps.filter { it <= maxGapUs }.map(Long::toDouble)
            val gap = longGaps.singleOrNull() ?: return@map noSupport
            if (ordinaryGaps.size < 2 || gap > maxSingleDroppedFrameUs ||
                gap > 2 * ordinaryGaps.quantile(.5) + 1) return@map noSupport
        }
        fun stationary(side: Int): Boolean {
            val current = frame.shoe[side] ?: return false
            val levels = recent.mapNotNull { it.low(side) }
            return checkNotNull(frame.low(side)) >= levels.quantile(.80) - .15 * scale &&
                near.all { witness ->
                    val shoe = witness.shoe[side]
                    !witness.inverted && shoe != null &&
                        (1..2).all { (shoe[it] - current[it]).length() <= .13 * scale }
                }
        }
        val steady = (0..1).filter(::stationary)
        val left = frame.low(0)
        val right = frame.low(1)
        if (steady.size == 2 && left != null && right != null && abs(left - right) <= .25 * scale) {
            // Both toes can be nearly still at 30 fps while their joint downward drift
            // across several frames still shows that the athlete is finishing a jump.
            val centerY = near.map { (checkNotNull(it.low(0)) + checkNotNull(it.low(1))) * .5 }
            if (centerY.max() - centerY.min() <= .065 * scale) return@map bothShoes
        }
        steady.singleOrNull { side ->
            val heights = near.map { checkNotNull(it.low(side)) }
            heights.max() - heights.min() <= .07 * scale &&
                near.count { it.raisedKneeAndFoot(1 - side, checkNotNull(it.low(side))) } * 2 > near.size
        } ?: noSupport
    }
    fun toeReleaseIndex(first: Int, last: Int): Int {
        val planted = frames[last]
        val earlier = (first until last).lastOrNull { planted.us - frames[it].us >= 120_000 } ?: return last
        val scale = planted.height
        if (frames[earlier].pelvisY - planted.pelvisY < .10 * scale) return last
        // Symmetric look-ahead can end a hold early when the heels begin to roll.
        // Continue only while both measured toes still corroborate the same plant.
        var release = last
        for (i in last + 1 until frames.size) {
            val frame = frames[i]
            if (supported[i] != noSupport || frame.us - planted.us > 120_000 ||
                frame.us - frames[release].us !in 1..maxGapUs || !frame.upright || frame.inverted ||
                frame.height / scale !in .83..1.17 || abs(frame.pelvisX - planted.pelvisX) > .32 * scale ||
                frame.pelvisY > planted.pelvisY + .035 * scale) break
            if (!(0..1).all { side ->
                val toe = frame.toes[side]?.tip ?: return@all false
                val anchor = checkNotNull(planted.toes[side]).tip
                (toe - anchor).length() <= .065 * scale && toe.y >= anchor.y - .05 * scale
            }) break
            release = i
        }
        return release
    }
    val runs = buildList {
        var start = -1
        for ((i, support) in supported.withIndex()) {
            if (support == noSupport) continue
            if (start == -1) start = i
            if (supported.getOrElse(i + 1) { noSupport } == support &&
                frames[i + 1].us - frames[i].us <= maxSingleDroppedFrameUs) continue
            val first = frames[start].us
            val last = frames[i].us
            val side = support.takeUnless { it == bothShoes }
            val minimumHoldUs = if (side == null) 190_000 else 450_000
            if (last - first >= minimumHoldUs) {
                val atStart = start == 0 && clipStartsHere
                val stance = frames[start + (i - start) / 2]
                val bendingWithPlantedFeet = if (side == null && last - first >= 320_000) {
                    val pelvisY = frames.subList(start, i + 1).map { it.pelvisY }
                    pelvisY.quantile(.9) - pelvisY.quantile(.1) >= .16 * stance.height
                } else false
                val release = if (bendingWithPlantedFeet) toeReleaseIndex(start, i) else i
                val atEnd = release == frames.lastIndex && clipEndsHere
                val supportRun = GroundSupport(if (atStart) 0 else first, if (atEnd) durationUs else frames[release].us,
                    atStart, atEnd, side, bendingWithPlantedFeet)
                add(ObservedGroundRun(supportRun, stance, raisedSurfaceEvidence(frames, start, i, stance, side)))
            }
            start = -1
        }
    }
    val raisedReferences = runs.filter { it.support.singleSide == null && it.raised.confirmedLowerY != null }
    val confirmed = runs.filterNot { run ->
        run.raised.confirmedLowerY != null || (run.support.singleSide == null &&
            raisedReferences.any { reference -> sameRaisedSurface(run, reference) })
    }.map { it.support }
    if (!clipStartsHere || runs.firstOrNull()?.support?.startsClip == true) return confirmed
    val opening = openingPushOffSupport(frames, confirmed.firstOrNull()?.startUs ?: durationUs)
    return if (opening == null) confirmed else listOf(opening) + confirmed
}

/** A clip can begin in a short push-off rather than a stationary stance. Look for
 * both measured shoes holding position while the pelvis rises relative to them. */
private fun openingPushOffSupport(frames: List<LandingObservation>, beforeUs: Long): GroundSupport? {
    val first = frames.first()
    if (!first.upright || first.inverted) return null
    val left = first.shoe[0] ?: return null
    val right = first.shoe[1] ?: return null
    val scale = first.height
    val floorLeft = checkNotNull(first.low(0))
    val floorRight = checkNotNull(first.low(1))
    if (abs(floorLeft - floorRight) > .17 * scale) return null
    val startLevel = (floorLeft + floorRight) * .5
    val startExtension = startLevel - first.pelvisY
    var extension = 0.0
    var last = 0
    for (i in 1..frames.lastIndex) {
        val frame = frames[i]
        if (frame.us >= beforeUs || frame.us - first.us > 210_000 ||
            frame.us - frames[last].us !in 1..65_000L ||
            !frame.upright || frame.inverted || frame.height / scale !in .75..1.25) break
        val leftWitness = frame.shoe[0] ?: break
        val rightWitness = frame.shoe[1] ?: break
        val level = (checkNotNull(frame.low(0)) + checkNotNull(frame.low(1))) * .5
        if (abs(level - startLevel) > .097 * scale ||
            (1..2).any { (leftWitness[it] - left[it]).length() > .16 * scale ||
                (rightWitness[it] - right[it]).length() > .16 * scale }) break
        extension = maxOf(extension, level - frame.pelvisY - startExtension)
        last = i
    }
    if (last < 2 || frames[last].us - first.us < 64_000 || extension < .085 * scale) return null
    val lower = raisedSurfaceEvidence(frames, 0, last, first, null).lowerObservations
    if (lower.size >= 2) return null
    return GroundSupport(0, frames[last].us, startsClip = true, endsClip = false, singleSide = null,
        limitPelvisTransition = false, shortOpeningPlant = true)
}

/** A repeated plant can use a nearby confirmed ledge when one descent is occluded. */
private fun sameRaisedSurface(run: ObservedGroundRun, reference: ObservedGroundRun): Boolean {
    val current = run.stance
    val known = reference.stance
    val scale = minOf(current.height, known.height)
    val below = checkNotNull(reference.raised.confirmedLowerY)
    // A directly observed descent may lose the shoes before reaching the base.
    // The observed level bounds the descent; a later shoe even lower still supports it.
    return abs(current.us - known.us) <= 7_000_000 && current.height / known.height in .80..1.25 &&
        run.raised.lowerObservations.any { it >= below - .35 * scale } &&
        (0..1).all { side ->
            val toe = checkNotNull(current.toes[side]).tip
            val knownToe = checkNotNull(known.toes[side]).tip
            (toe - knownToe).length() <= .35 * scale
        }
}

/** A nearby lower shoe level on both sides of a hold makes base-floor alignment ambiguous. */
private fun raisedSurfaceEvidence(
    frames: List<LandingObservation>, first: Int, last: Int, stance: LandingObservation, side: Int?,
): RaisedSurfaceEvidence {
    val scale = stance.height
    val supporting = side?.let(::listOf) ?: listOf(0, 1)
    val level = supporting.maxOf { checkNotNull(stance.low(it)) }
    val centerX = supporting.map { checkNotNull(stance.shoe[it])[2].x }.average()
    fun lowerLevels(rows: List<LandingObservation>): List<Double> =
        rows.mapNotNull { frame ->
            if (!frame.upright || frame.inverted || frame.height / scale !in .70..1.50 ||
                frame.pelvisY - stance.pelvisY < .11 * scale) return@mapNotNull null
            frame.toes.filterNotNull().map { it.tip }
                .filter { abs(it.x - centerX) <= 1.9 * scale }
                .maxOfOrNull { it.y }?.takeIf { it - level >= .40 * scale }
        }
    val approach = frames.subList(0, first).takeLastWhile { frames[first].us - it.us <= 2_400_000 }
    val departure = frames.subList(last + 1, frames.size).takeWhile { it.us - frames[last].us <= 2_400_000 }
    val seenBefore = lowerLevels(approach)
    val seenAfter = lowerLevels(departure)
    val before = seenBefore.takeIf { it.size >= 2 }?.quantile(.5)
    val after = seenAfter.takeIf { it.size >= 2 }?.quantile(.5)
    if (before != null && after != null && abs(before - after) <= .35 * scale)
        return RaisedSurfaceEvidence((before + after) * .5, emptyList())
    if (side != null) return RaisedSurfaceEvidence(null, emptyList())

    // The box can hide the toes before the pelvis finishes descending. Require both measured
    // toes below the ledge in consecutive frames and the torso following within that descent.
    fun descentLevels(rows: List<LandingObservation>): List<Double> {
        fun bothToesBelow(frame: LandingObservation): Double? {
            if (!frame.upright || frame.inverted || frame.height / scale !in .70..1.50) return null
            val left = frame.toes[0]?.tip ?: return null
            val right = frame.toes[1]?.tip ?: return null
            if (maxOf(abs(left.x - centerX), abs(right.x - centerX)) > 1.9 * scale) return null
            if (minOf(left.y, right.y) - level < .30 * scale) return null
            return (left.y + right.y) * .5
        }
        return rows.mapIndexedNotNull { i, a ->
            val b = rows.getOrNull(i + 1) ?: return@mapIndexedNotNull null
            if (b.us - a.us !in 1..65_000 || a.pelvisY > stance.pelvisY + .12 * scale) return@mapIndexedNotNull null
            val lower = bothToesBelow(a) ?: return@mapIndexedNotNull null
            val next = bothToesBelow(b) ?: return@mapIndexedNotNull null
            if (next < lower - .02 * scale) return@mapIndexedNotNull null
            val follows = rows.subList(i + 2, rows.size).asSequence().takeWhile { it.us - a.us <= 190_000 }.any {
                it.upright && !it.inverted && it.height / scale in .70..1.50 &&
                    abs(it.pelvisX - a.pelvisX) <= .45 * scale &&
                    it.pelvisY >= maxOf(a.pelvisY + .30 * scale, stance.pelvisY + .18 * scale)
            }
            ((lower + next) * .5).takeIf { follows }
        }
    }
    val belowBefore = descentLevels(approach)
    val belowAfter = descentLevels(departure)
    val lower = belowBefore.firstNotNullOfOrNull { a ->
        belowAfter.firstOrNull { b -> abs(a - b) <= .35 * scale }?.let { b -> (a + b) * .5 }
    }
    return RaisedSurfaceEvidence(lower, seenBefore + seenAfter + belowBefore + belowAfter)
}

/** Close the vertical gap at the actual skinned sole. Keep shoe heading and pitch, bone
 * lengths and the existing bend direction. Uses only the virtual floor's vertical axis. */
internal fun LandingRig.alignToFloor(result: AthleteRetarget.Result, support: GroundSupport, positionUs: Long): AthleteRetarget.Result {
    val sides = listOf("Left", "Right")
    val chains = sides.map { LandingChain.from(result.transforms, it) ?: return result }
    val lowest = chains.mapIndexed { side, chain -> soles[side].minOf { chain.foot.point(it).y } }
    val floor = FloorGrid.Y + .002
    // Settling the higher outsole via the root lets the other knee bend to reach the floor,
    // including when the higher leg was already close to its full length.
    val singleSide = support.singleSide
    val desiredOffset = (floor - (singleSide?.let(lowest::get) ?: lowest.max())).coerceIn(-.46, .18)
    // Only lowering the pelvis can pull the swing shoe through the plane. A raised shoe
    // with uncertain depth should not interrupt raising the root above the floor.
    val separation = if (singleSide != null && desiredOffset < 0.0)
        rotationEase(lowest[1 - singleSide] - lowest[singleSide], .06, .14) else 1.0
    val footWeight = support.weightAt(positionUs, desiredOffset) * separation
    if (footWeight == 0.0) return result
    // Let the support leg close the temporary gap while the pelvis eases in or out.
    // The swing leg keeps its local transforms and follows the slower pelvis.
    val rootWeight = if (singleSide == null) footWeight
        else support.weightAt(positionUs, desiredOffset, minimumFadeUs = 240_000.0) * separation
    // For a short opening plant, solve most of a large discrepancy with the legs.
    // Moving the entire pelvis by the full gap over a few frames produces a visible jump.
    val rootTarget = if (support.shortOpeningPlant) desiredOffset.coerceIn(-.080, 0.0) else desiredOffset
    val offset = support.constrainPelvisOffset(positionUs, rootTarget * rootWeight)
    val transforms = result.transforms.toMutableMap()
    transforms["Hips"] = transforms.getValue("Hips").copyOf().also { it[13] += offset.toFloat() }
    for ((i, chain) in chains.withIndex()) {
        if (singleSide != null && i != singleSide) continue
        val side = sides[i]
        val rise = ((floor - lowest[i]) * footWeight - offset).coerceIn(-.15, .15)
        if (abs(rise) <= .001) continue
        val thighVector = rest.getValue(side + "Shin")
        val shinVector = rest.getValue(side + "Foot")
        val ankle = chain.foot.position + Vec3(0.0, rise, 0.0)
        val aimed = aimLeg(
            thighVector, shinVector, ankle - chain.thigh.position,
            chain.pole.takeIf { it.length() > .01 } ?: chain.foot.rotation.z,
            chain.thigh.rotation, chain.shin.rotation,
        ) ?: continue
        val (thigh, shin) = aimed
        fun replaceRotation(part: String, rotation: Basis) {
            val name = side + part
            transforms[name] = rotation.matrix(RigTransform.read(transforms.getValue(name)).position)
        }
        replaceRotation("Thigh", thigh.relativeTo(chain.hip.rotation))
        replaceRotation("Shin", shin.relativeTo(thigh))
        replaceRotation("Foot", chain.foot.rotation.relativeTo(shin))
    }
    return result.copy(transforms = transforms)
}
