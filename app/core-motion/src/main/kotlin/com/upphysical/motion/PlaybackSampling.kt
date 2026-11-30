package com.upphysical.motion

import kotlin.math.sqrt

internal fun List<MotionFrame>.floorFrameIndex(us: Long): Int {
    val index = binarySearchBy(us) { it.timestampUs }
    return if (index >= 0) index else -index - 2
}

internal fun sampleFrames(us: Long, maxGapUs: Long, playback: Boolean, at: (Int) -> MotionFrame?,
    skeleton: PlaybackSkeleton? = null, filterPoints: Boolean = true): MotionFrame? {
    val left = at(0) ?: return null
    if (!playback && us == left.timestampUs) return left
    if (playback && left.landmarks == null) return null
    val next = at(1)
    if (!playback) return left.takeIf { next != null && next.timestampUs - left.timestampUs <= maxGapUs }

    val right = next?.takeIf { it.landmarks != null && it.timestampUs - left.timestampUs <= maxGapUs }
    if (us != left.timestampUs && right == null) return null
    val previous = at(-1)?.takeIf { it.landmarks != null && left.timestampUs - it.timestampUs <= maxGapUs }
    val fraction = if (right == null) 0.0 else (us - left.timestampUs).toDouble() / (right.timestampUs - left.timestampUs)
    val following = if (right != null && fraction > 0) at(2)?.takeIf {
        it.landmarks != null && it.timestampUs - right.timestampUs <= maxGapUs
    } else null
    val a = if (filterPoints) filtered(previous, left, right) else left.landmarks!!
    val b = if (right != null && fraction > 0) (if (filterPoints) filtered(left, right, following) else right.landmarks!!) else null
    val points = if (b == null) a.toMutableList() else a.indices.map { i -> a[i].mix(b[i], fraction) }.toMutableList()
    keepLimbLengths(points, previous?.landmarks, left.landmarks!!, right?.landmarks, following?.landmarks, fraction,
        skeleton, a, b)

    val image = when {
        fraction == 0.0 -> left.imageLandmarks
        left.imageLandmarks != null && right?.imageLandmarks != null ->
            left.imageLandmarks.indices.map { i -> left.imageLandmarks[i].mix(right.imageLandmarks[i], fraction) }
        else -> null
    }
    return MotionFrame(us, points, image)
}

private fun MotionLandmark.mix(other: MotionLandmark, t: Double) = MotionLandmark(
    x + (other.x - x) * t, y + (other.y - y) * t, z + (other.z - z) * t,
    minOf(visibility, other.visibility),
)

private fun distance(a: MotionLandmark, b: MotionLandmark): Double {
    val dx = a.x - b.x
    val dy = a.y - b.y
    val dz = a.z - b.z
    return sqrt(dx * dx + dy * dy + dz * dz)
}

/** A symmetric, PTS-weighted predictor leaves constant velocity alone. Its influence fades rapidly
 * for actual changes of direction larger than a few centimetres in the world-coordinate estimate. */
internal fun filtered(previous: MotionFrame?, center: MotionFrame, next: MotionFrame?): List<MotionLandmark> {
    val raw = checkNotNull(center.landmarks)
    if (previous == null || next == null) return raw
    val before = checkNotNull(previous.landmarks)
    val after = checkNotNull(next.landmarks)
    val t = (center.timestampUs - previous.timestampUs).toDouble() / (next.timestampUs - previous.timestampUs)
    return raw.mapIndexed { i, measured ->
        if (minOf(measured.visibility, before[i].visibility, after[i].visibility) < RENDER_CONFIDENCE) measured else {
            val predicted = before[i].mix(after[i], t)
            val deviation = distance(predicted, measured) / .025
            val squared = deviation * deviation
            val trust = .5 / (1.0 + squared * squared)
            measured.mix(predicted, trust).copy(visibility = measured.visibility)
        }
    }
}

private const val RENDER_CONFIDENCE = .6
private val limbs = arrayOf(
    intArrayOf(11, 13, 15, 17, 19, 21), intArrayOf(12, 14, 16, 18, 20, 22),
    intArrayOf(23, 25, 27, 29, 31), intArrayOf(24, 26, 28, 30, 32),
)

/** Use each person's observed nearby world-space lengths. This keeps a rotating/interpolated
 * forearm from shrinking and preserves measured hand/foot offsets from its endpoint. */
private fun keepLimbLengths(points: MutableList<MotionLandmark>, previous: List<MotionLandmark>?,
    left: List<MotionLandmark>, right: List<MotionLandmark>?, following: List<MotionLandmark>?, t: Double,
    skeleton: PlaybackSkeleton?, startPose: List<MotionLandmark>, endPose: List<MotionLandmark>?) {
    fun length(sample: List<MotionLandmark>?, parent: Int, child: Int): Double? {
        if (sample == null || minOf(sample[parent].visibility, sample[child].visibility) < RENDER_CONFIDENCE) return null
        // If observations themselves are degenerate, retain the displayed observation.
        return distance(sample[parent], sample[child]).takeIf { it in .04..1.1 }
    }
    fun reference(previous: Double?, center: Double, next: Double?): Double {
        if (previous == null || next == null) return center
        return center.coerceIn(minOf(previous, next), maxOf(previous, next))
    }
    for (chain in limbs) {
        for (link in 0..1) {
            val parent = chain[link]
            val child = chain[link + 1]
            val root = points[parent]
            val end = points[child]
            if (minOf(root.visibility, end.visibility) < RENDER_CONFIDENCE) continue
            val current = distance(root, end)
            if (current < 1e-6 || !current.isFinite()) continue
            val leftLength = length(left, parent, child) ?: continue
            val rightLength = length(right, parent, child)
            val startLength = reference(length(previous, parent, child), leftLength, rightLength)
            val endLength = if (rightLength == null) startLength else reference(leftLength, rightLength, length(following, parent, child))
            val fittedLength = skeleton?.length(child)
            val targetLength = fittedLength ?: (startLength + (endLength - startLength) * t)
            val direction = if (fittedLength != null && endPose != null)
                swingDirection(startPose, endPose, parent, child, t) else null
            val target = (direction ?: Vec3(end.x - root.x, end.y - root.y, end.z - root.z) * (1 / current)) * targetLength
            val dx = root.x + target.x - end.x
            val dy = root.y + target.y - end.y
            val dz = root.z + target.z - end.z
            for (index in link + 1 until chain.size) {
                val id = chain[index]
                val original = points[id]
                points[id] = original.copy(x = original.x + dx, y = original.y + dy, z = original.z + dz)
            }
        }
    }
}

/** Whole-pose and individual-joint estimates have separate provenance. The coordinates in
 * recoveredJoints are display estimates; their recorded visibility is intentionally retained. */
data class DisplayPoseSample(val frame: MotionFrame, val inferred: Boolean, val recoveredJoints: Set<Int> = emptySet(),
    val depthCorrectedJoints: Set<Int> = emptySet(), val rigBlendBoundsUs: LongRange? = null)

private const val MAX_BRIDGE_US = 250_000L
// Bound the search in samples as well as time, including a dense 240fps recording.
private const val MAX_BRIDGE_STEPS = (MAX_POSE_ANALYSIS_FPS * MAX_BRIDGE_US / 1_000_000).toInt() + 1
private val torsoLandmarks = intArrayOf(11, 12, 23, 24)

internal fun displaySample(us: Long, maxGapUs: Long, skeleton: PlaybackSkeleton? = null, rawAt: (Int) -> MotionFrame?): DisplayPoseSample? {
    val observations = mutableMapOf<Int,MotionFrame?>()
    val raw: (Int) -> MotionFrame? = { index ->
        if (index in observations) observations[index] else rawAt(index)?.let {
            if (it.croppedPoseInversion()) it.copy(landmarks = null, imageLandmarks = null) else it
        }.also { observations[index] = it }
    }
    val sided = mutableMapOf<Int,MotionFrame>()
    val at: (Int) -> MotionFrame? = { index ->
        raw(index)?.let { frame -> sided.getOrPut(index) {
            val upright = reconcileUprightBodyLabels(frame, index, raw)
            if (upright === frame) reconcileDistantBodyLabels(frame, index, raw) else upright
        } }
    }
    val anchor = at(0) ?: return null
    val interruptedHere = distantInterruptedBracket(0,at)
    val hole = if (interruptedHere != null) null else distantWristHoleEdge(0,at) ?:
        if (us > anchor.timestampUs) distantWristHoleEdge(1,at) else null
    val interrupted = interruptedHere ?: hole ?:
        if (us > anchor.timestampUs && at(1)?.landmarks == null) distantInterruptedBracket(1,at) else null
    if (interrupted != null && us > interrupted.first.timestampUs && us < interrupted.second.timestampUs) {
        return bridgePose(us,interrupted.first,interrupted.second,skeleton,DISTANT_GAP_LIMIT_US,ease=hole!=null)
    }
    val reentry = distantProfileReentryBracket(0,at) ?:
        if (us>anchor.timestampUs) distantProfileReentryBracket(1,at) else null
    if (reentry != null && us>reentry.first.timestampUs && us<reentry.second.timestampUs) {
        return bridgePose(us,reentry.first,reentry.second,skeleton)
    }
    val profile = profileDepthBracket(0,at) ?: if (us>anchor.timestampUs) profileDepthBracket(1,at) else null
    if (profile != null && us>profile.first.timestampUs && us<profile.second.timestampUs) {
        return bridgePose(us,profile.first,profile.second,skeleton)
    }
    if (anchor.landmarks != null) {
        (distantTorsoBracket(0, at) ?: plantedTorsoBracket(0, at))?.let { (left, right) ->
            if (us < right.timestampUs) return bridgePose(us, left, right, skeleton)
        }
        croppedArmBracket(0, at)?.let { (left, right) ->
            if (us < right.timestampUs) return bridgePose(us, left, right, skeleton)
        }
        if (us > anchor.timestampUs) {
            (distantTorsoBracket(1, at) ?: plantedTorsoBracket(1, at) ?: croppedArmBracket(1, at))?.let { (left, right) ->
                if (us > left.timestampUs && us < right.timestampUs) return bridgePose(us, left, right, skeleton)
            }
        }
        transientReversal(us, 0, at, skeleton)?.let { return it }
        if (us != anchor.timestampUs) transientReversal(us, 1, at, skeleton)?.let { return it }
    } else {
        transientReversal(us, -1, at, skeleton)?.let { return it }
        transientReversal(us, 1, at, skeleton)?.let { return it }
    }
    val armLabels = if (anchor.landmarks != null) ArmLabelWindow(at) else null
    val legRepaired = mutableSetOf<Int>()
    val labelCache = mutableMapOf<Int,MotionFrame?>()
    val labeledFrames: (Int) -> MotionFrame? = { index ->
        labelCache.getOrPut(index) {
            val frame = armLabels?.frame(index) ?: at(index)
            frame?.let { measurement ->
                reconcileMeasuredLegLabels(measurement,index,at).also { if (it !== measurement) legRepaired.add(index) }
            }
        }
    }
    val depthWindow = if (skeleton != null && anchor.landmarks != null) ArmDepthWindow(labeledFrames) else null
    val armDepthFrames = depthWindow?.let { it::frame } ?: labeledFrames
    val legDepth = if (skeleton != null && anchor.landmarks != null) LegDepthWindow(labeledFrames) else null
    val depthFrames: (Int) -> MotionFrame? = if (legDepth == null) armDepthFrames else { index ->
        legDepth.applyTo(index, armDepthFrames(index))
    }
    val screenWindow = if (skeleton != null) ScreenSpaceWindow(depthFrames) else null
    val playbackFrames = screenWindow?.let { it::frame } ?: depthFrames
    sampleFrames(us, maxGapUs, true, playbackFrames, skeleton, filterPoints = screenWindow == null)?.let { rendered ->
        val baseline = if (screenWindow == null) null else sampleFrames(us, maxGapUs, true, depthFrames, skeleton)
        val frame = when {
            baseline == null -> rendered
            !screenWindow!!.enhancedBetween(anchor.timestampUs != us) -> baseline
            else -> screenWindow.capAgainst(rendered, baseline)
        }
        val recovered = suppressUncorroboratedWrists(recoverBriefJointDropouts(frame,at,skeleton),at)
        val sample = restoreReacquiredForearms(us,recoverAdjacentHead(fadeTerminalArms(recovered,at),at),at)
        val interpolated = anchor.timestampUs != us
        return sample.copy(
            recoveredJoints = sample.recoveredJoints + armLabels?.repairedBetween(interpolated).orEmpty() +
                if (0 in legRepaired || interpolated && 1 in legRepaired) (25..32).toSet() else emptySet(),
            depthCorrectedJoints = depthWindow?.correctedBetween(interpolated).orEmpty() + legDepth?.correctedBetween(interpolated).orEmpty(),
        )
    }

    fun endpoint(firstOffset: Int, step: Int): MotionFrame? {
        for (i in 0..MAX_BRIDGE_STEPS) {
            val offset = firstOffset + step * i
            val frame = at(offset) ?: return null
            if (kotlin.math.abs(frame.timestampUs - us) > MAX_BRIDGE_US) return null
            if (frame.landmarks != null) return repairProfileFaceAttachment(frame, offset, at)?.first ?: frame
        }
        return null
    }
    val left = endpoint(0, -1) ?: return null
    val right = endpoint(1, 1) ?: return null
    val span = right.timestampUs - left.timestampUs
    if (span !in 1..MAX_BRIDGE_US) return null
    if (compatibleTorso(left,right)) return bridgePose(us,left,right,skeleton)
    if (!corroboratesMovingProfileGap(left,right,at)) return null
    return bridgePose(us,left,right,skeleton)?.copy(rigBlendBoundsUs = left.timestampUs..right.timestampUs)
}

private fun bridgePose(us: Long, left: MotionFrame, right: MotionFrame, skeleton: PlaybackSkeleton?,
    limitUs: Long = MAX_BRIDGE_US, ease: Boolean = false): DisplayPoseSample? {
    val interpolationUs = if (!ease) us else {
        val span = right.timestampUs-left.timestampUs
        val fraction = (us-left.timestampUs).toDouble()/span
        left.timestampUs+(span*fraction*fraction*(3-2*fraction)).toLong()
    }
    val frame = sampleFrames(interpolationUs, limitUs, true, { offset ->
        when (offset) {
            0 -> left
            1 -> right
            else -> null
        }
    }, skeleton) ?: return null
    return DisplayPoseSample(frame.copy(timestampUs=us), inferred = true)
}

/** Repair only one interior observation whose left and right labels appear exchanged. A
 * turn must reverse all three separated pairs in both coordinate systems and swap them
 * back at the same screen location within a normal frame interval to trigger this repair. */
private fun transientBilateralSwap(us: Long, center: MotionFrame, left: MotionFrame, right: MotionFrame,
    skeleton: PlaybackSkeleton?): DisplayPoseSample? {
    if (us <= left.timestampUs || us >= right.timestampUs ||
        center.timestampUs - left.timestampUs !in 1..40_000L || right.timestampUs - center.timestampUs !in 1..40_000L) return null

    fun swapped(a: MotionFrame, b: MotionFrame): Boolean {
        val imageA = a.imageLandmarks ?: return false
        val imageB = b.imageLandmarks ?: return false
        val worldA = a.landmarks ?: return false
        val worldB = b.landmarks ?: return false
        fun xy(point: MotionLandmark) = Vec3(point.x, point.y, 0.0)
        fun nearExchange(x: List<MotionLandmark>, y: List<MotionLandmark>, id: Int, span: Double): Boolean {
            if (minOf(x[id].visibility, x[id + 1].visibility, y[id].visibility, y[id + 1].visibility) < .65) return false
            val leftX = xy(x[id]); val rightX = xy(x[id + 1])
            val leftY = xy(y[id]); val rightY = xy(y[id + 1])
            val dx = leftX - rightX; val dy = leftY - rightY
            val lx = dx.length(); val ly = dy.length()
            if (minOf(lx, ly) < span || dx.dot(dy) > -.8 * lx * ly) return false
            val direct = (leftX - leftY).length() + (rightX - rightY).length()
            val reversed = (leftX - rightY).length() + (rightX - leftY).length()
            return reversed < .8 * direct
        }
        return nearExchange(imageA, imageB, 11, .02) && nearExchange(imageA, imageB, 15, .04) &&
            nearExchange(imageA, imageB, 23, .006) && nearExchange(worldA, worldB, 11, .08) &&
            nearExchange(worldA, worldB, 15, .15) && nearExchange(worldA, worldB, 23, .04)
    }
    if (!swapped(center, left) || !swapped(center, right) || !compatibleTorso(left, right)) return null
    return bridgePose(us, left, right, skeleton)
}

/** A pose detector can briefly swap the upper and lower body even at high reported confidence.
 * Repair at most two interior frames and only when BOTH image and world torso axes turn away and
 * back within 90 ms. This is independent of the direction of gravity or the athlete's sport. */
private fun transientReversal(us: Long, index: Int, at: (Int) -> MotionFrame?, skeleton: PlaybackSkeleton?): DisplayPoseSample? {
    val center = at(index) ?: return null
    if (center.landmarks == null || center.imageLandmarks == null) return null
    fun reversed(a: MotionFrame, b: MotionFrame): Boolean {
        fun axis(points: List<MotionLandmark>?, planar: Boolean, minimumSpan: Double): Vec3? {
            if (points == null || torsoLandmarks.any { points[it].visibility < RENDER_CONFIDENCE }) return null
            val dx = (points[11].x + points[12].x - points[23].x - points[24].x) * .5
            val dy = (points[11].y + points[12].y - points[23].y - points[24].y) * .5
            val dz = if (planar) 0.0 else (points[11].z + points[12].z - points[23].z - points[24].z) * .5
            val v = Vec3(dx, dy, dz)
            // Foreshortened image axes near zero have no reliable direction.
            return v.takeIf { it.length() >= minimumSpan }?.normalized()
        }
        val imageA = a.imageLandmarks ?: return false
        val imageB = b.imageLandmarks ?: return false
        val a2 = axis(imageA, true, .035) ?: return false
        val b2 = axis(imageB, true, .035) ?: return false
        val screenDot = a2.dot(b2)
        if (screenDot > -.65) return false
        val a3 = axis(a.landmarks, false, .18) ?: return false
        val b3 = axis(b.landmarks, false, .18) ?: return false
        if (a3.dot(b3) <= -.65) return true

        // Forward lean can keep both estimated depth axes pointing at the camera even
        // when the tracker exchanges hips and shoulders. Require a local exchange at the
        // same screen position and a strong reversal in both independently stored XY axes.
        if (screenDot > -.90) return false
        val planeA = axis(a.landmarks, true, .18) ?: return false
        val planeB = axis(b.landmarks, true, .18) ?: return false
        if (planeA.dot(planeB) > -.90) return false
        fun center(points: List<MotionLandmark>, joint: Int) = Vec3(
            (points[joint].x + points[joint + 1].x) * .5,
            (points[joint].y + points[joint + 1].y) * .5, 0.0)
        val shoulderA = center(imageA, 11)
        val shoulderB = center(imageB, 11)
        val hipA = center(imageA, 23)
        val hipB = center(imageB, 23)
        val direct = (shoulderA - shoulderB).length() + (hipA - hipB).length()
        val exchanged = (shoulderA - hipB).length() + (hipA - shoulderB).length()
        return exchanged < .5 * direct
    }
    val prior = at(index - 1) ?: return null
    val next = at(index + 1) ?: return null
    if (prior.landmarks == null || next.landmarks == null) {
        val bracket = reversalAcrossMissingRows(center, index, at, ::reversed) ?: return null
        val (left, right) = bracket
        return if (us > left.timestampUs && us < right.timestampUs) bridgePose(us, left, right, skeleton) else null
    }
    val priorOpposite = reversed(center, prior)
    val nextOpposite = reversed(center, next)
    if (!priorOpposite && !nextOpposite) return transientBilateralSwap(us, center, prior, next, skeleton)
    val left = if (priorOpposite) prior else at(index - 2) ?: return null
    val right = if (nextOpposite) next else at(index + 2) ?: return null
    val span = right.timestampUs - left.timestampUs
    if (span !in 1..105_000 || us <= left.timestampUs || us >= right.timestampUs) return null
    if (span > 90_000) {
        // At 30 fps, two consecutive bad rows span three 33.3 ms intervals from
        // the previous good row to the next. Require all three native steps in that range.
        if (priorOpposite == nextOpposite) return null
        val firstBad = if (priorOpposite) center else prior
        val secondBad = if (priorOpposite) next else center
        if (listOf(left, firstBad, secondBad, right).zipWithNext().any { (a, b) ->
                b.timestampUs - a.timestampUs !in 1..35_000L
            }) return null
    }
    if (!compatibleTorso(left, right)) {
        // The first pose after one bad frame can have a noisy shoulder depth. One
        // adjacent observation must independently match BOTH immediate endpoints.
        // Keep the immediate timestamps for interpolation so playback rejoins smoothly.
        if (!priorOpposite || !nextOpposite) return null
        fun corroborates(witness: MotionFrame?): Boolean = witness != null &&
            maxOf(right.timestampUs, witness.timestampUs) - minOf(left.timestampUs, witness.timestampUs) <= 90_000 &&
            reversed(center, witness) && compatibleTorso(left, witness) && compatibleTorso(right, witness)
        if (!corroborates(at(index + 2)) && !corroborates(at(index - 2)) &&
            !plantedReversalBracket(center,left,right)) return null
    }
    // For a two-frame repair both suspect frames must independently reverse against both ends.
    if (!priorOpposite && (!reversed(center,left) || !reversed(prior,left) || !reversed(prior,right))) return null
    if (!nextOpposite && (!reversed(center,right) || !reversed(next,left) || !reversed(next,right))) return null
    return bridgePose(us, left, right, skeleton)
}

/** A rapid shoulder turn can fail the ordinary torso match even though the same hip and shoe are still tracked. */
private fun plantedReversalBracket(center: MotionFrame, left: MotionFrame, right: MotionFrame): Boolean {
    if (center.timestampUs-left.timestampUs !in 1..42_000L || right.timestampUs-center.timestampUs !in 1..42_000L) return false
    val a = left.imageLandmarks ?: return false
    val b = right.imageLandmarks ?: return false
    val c = center.imageLandmarks ?: return false
    val aw = left.landmarks ?: return false
    val bw = right.landmarks ?: return false
    fun xy(p: MotionLandmark) = Vec3(p.x,p.y,.0)
    fun xyz(p: MotionLandmark) = Vec3(p.x,p.y,p.z)
    fun pair(p: List<MotionLandmark>, i: Int) = (xy(p[i])+xy(p[i+1]))*.5
    val hipA = pair(a,23)
    val hipB = pair(b,23)
    val hipC = pair(c,23)
    val upperA = pair(a,11)-hipA
    val upperB = pair(b,11)-hipB
    val upperC = pair(c,11)-hipC
    val scale = (upperA.length()+upperB.length())*.5
    if (scale < .055 || minOf(-upperA.y,-upperB.y) < .48*scale || upperC.y < .52*scale ||
        upperA.dot(upperB) < .65*upperA.length()*upperB.length() || upperC.length()/scale !in .58..1.8) return false
    if (!center.visibleInSource(0) || c[0].y < pair(c,11).y+.16*scale) return false
    if ((23..24).any { i -> !left.visibleInSource(i) || !right.visibleInSource(i) ||
            (xy(a[i])-xy(b[i])).length() > .018+.34*scale || (xyz(aw[i])-xyz(bw[i])).length() > .18 }) return false
    val t = (center.timestampUs-left.timestampUs).toDouble()/(right.timestampUs-left.timestampUs)
    val expected = (hipA+upperA*.5)*(1-t)+(hipB+upperB*.5)*t
    if ((hipC+upperC*.5-expected).length() > .018+.46*scale) return false

    fun shoes(frame: MotionFrame, image: List<MotionLandmark>, hip: Vec3) = (0..1).mapNotNull { side ->
        val ankle = 27+side
        val heel = 29+side
        val toe = 31+side
        if (!listOf(ankle,heel,toe).all(frame::visibleInSource)) return@mapNotNull null
        val sole = listOf(image[heel],image[toe]).maxBy { it.y }
        if (sole.y-hip.y < .75*scale) null else xy(image[ankle]) to xy(sole)
    }
    val next = shoes(right,b,hipB)
    return shoes(left,a,hipA).any { (ankle,sole) -> next.any { (otherAnkle,otherSole) ->
        (ankle-otherAnkle).length() <= .27*scale && (sole-otherSole).length() <= .24*scale
    } }
}

/** A couple of explicit misses can surround the same short false reversal. The confident
 * bracket must agree, and every suspect observation must reverse against both endpoints. */
private fun reversalAcrossMissingRows(center: MotionFrame, index: Int, at: (Int) -> MotionFrame?,
    reversed: (MotionFrame, MotionFrame) -> Boolean): Pair<MotionFrame, MotionFrame>? {
    val suspect = mutableListOf(center)
    var misses = 0
    fun boundary(direction: Int): MotionFrame? {
        var previous = center
        for (step in 1..4) {
            val next = at(index + step * direction) ?: return null
            if ((next.timestampUs - previous.timestampUs) * direction !in 1..42_000L) return null
            if (next.landmarks == null) {
                if (++misses > 2) return null
            } else {
                if (reversed(center, next)) return next
                if (suspect.size == 2) return null
                suspect += next
            }
            previous = next
        }
        return null
    }
    val left = boundary(-1) ?: return null
    val right = boundary(1) ?: return null
    val span = right.timestampUs - left.timestampUs
    if (misses == 0 || span !in 1..175_000L || !compatibleTorso(left, right)) return null

    fun trunk(frame: MotionFrame): Pair<Vec3, Double>? {
        val image = frame.imageLandmarks ?: return null
        if (torsoLandmarks.any { !frame.visibleInSource(it) }) return null
        fun midpoint(a: Int, b: Int) = Vec3((image[a].x + image[b].x) * .5, (image[a].y + image[b].y) * .5, 0.0)
        val shoulders = midpoint(11, 12)
        val hips = midpoint(23, 24)
        return (shoulders + hips) * .5 to (shoulders - hips).length()
    }
    val (a, sizeA) = trunk(left) ?: return null
    val (b, sizeB) = trunk(right) ?: return null
    val expectedSize = (sizeA + sizeB) * .5
    for (bad in suspect) {
        if (!reversed(bad, left) || !reversed(bad, right)) return null
        val (position, size) = trunk(bad) ?: return null
        val t = (bad.timestampUs - left.timestampUs).toDouble() / span
        if (size / expectedSize !in .55..1.65 || (position - (a * (1 - t) + b * t)).length() > .018 + .4 * expectedSize)
            return null
    }
    return left to right
}

/** Hip-relative coordinates alone cannot disambiguate a cut to someone else. Check screen-space
 * travel and scale as well as the shape and motion of the same confident torso landmarks. Older
 * assets without image landmarks can still render normally but offer no evidence for bridging. */
fun compatibleTorso(a: MotionFrame, b: MotionFrame): Boolean {
    val imageA = a.imageLandmarks ?: return false
    val imageB = b.imageLandmarks ?: return false
    val worldA = a.landmarks ?: return false
    val worldB = b.landmarks ?: return false
    val common = torsoLandmarks.filter { id ->
        minOf(imageA[id].visibility, imageB[id].visibility, worldA[id].visibility, worldB[id].visibility) >= RENDER_CONFIDENCE
    }
    if (common.size < 3) return false

    fun span(points: List<MotionLandmark>): Double = kotlin.math.hypot(
        common.maxOf { points[it].x } - common.minOf { points[it].x },
        common.maxOf { points[it].y } - common.minOf { points[it].y },
    )
    val sizeA = span(imageA)
    val sizeB = span(imageB)
    if (minOf(sizeA, sizeB) < .025 || sizeB / sizeA !in .7..1.43) return false
    val travel = .025 + .5 * minOf(sizeA, sizeB)
    return common.all { id ->
        kotlin.math.hypot(imageA[id].x - imageB[id].x, imageA[id].y - imageB[id].y) <= travel &&
            distance(worldA[id], worldB[id]) <= .28
    }
}


private const val MAX_JOINT_GAP_US = 200_000L
private const val MAX_JOINT_STEPS = 12
private val avatarJoints = listOf(0, 7, 8) + (11..32)

/** Gather the nearest confident endpoints for all weak joints in one pass per direction. A
 * missing person or incompatible torso terminates that side even if a later wrist looks plausible. */
private fun recoverBriefJointDropouts(center: MotionFrame, at: (Int) -> MotionFrame?, skeleton: PlaybackSkeleton?): DisplayPoseSample {
    val original = DisplayPoseSample(center, inferred = false)
    val world = center.landmarks ?: return original
    val image = center.imageLandmarks ?: return original
    val weak = avatarJoints.filter { world[it].visibility < RENDER_CONFIDENCE }
    if (weak.isEmpty()) return original

    fun endpoints(first: Int, step: Int): Array<MotionFrame?> {
        val found = arrayOfNulls<MotionFrame>(world.size)
        var remaining = weak.size
        for (i in 0..MAX_JOINT_STEPS) {
            val frame = at(first + step * i) ?: break
            if (kotlin.math.abs(frame.timestampUs - center.timestampUs) > MAX_JOINT_GAP_US) break
            if (!compatibleTorso(center, frame)) break
            val points = checkNotNull(frame.landmarks)
            val screen = checkNotNull(frame.imageLandmarks)
            for (joint in weak) {
                if (found[joint] == null && minOf(points[joint].visibility, screen[joint].visibility) >= RENDER_CONFIDENCE) {
                    found[joint] = frame
                    remaining--
                }
            }
            if (remaining == 0) break
        }
        return found
    }

    val before = endpoints(0, -1)
    if (weak.none { before[it] != null }) return original
    val after = endpoints(1, 1)
    val recovered = mutableSetOf<Int>()
    val positions = world.toMutableList()
    val screen = image.toMutableList()
    for (joint in weak) {
        val left = before[joint] ?: continue
        val right = after[joint] ?: continue
        val duration = right.timestampUs - left.timestampUs
        if (duration !in 1..MAX_JOINT_GAP_US || !compatibleTorso(left, right)) continue
        val t = (center.timestampUs - left.timestampUs).toDouble() / duration
        val start = checkNotNull(left.landmarks)
        val end = checkNotNull(right.landmarks)
        val parent = parentJoint(joint)
        val point = if (parent != null && (positions[parent].visibility >= RENDER_CONFIDENCE || parent in recovered) &&
            minOf(start[parent].visibility, end[parent].visibility) >= RENDER_CONFIDENCE) {
            interpolateAttachedJoint(start, end, parent, joint, positions[parent], t, skeleton?.length(joint)) ?: continue
        } else start[joint].mix(end[joint], t)
        positions[joint] = point.copy(visibility = world[joint].visibility)
        screen[joint] = left.imageLandmarks!![joint].mix(right.imageLandmarks!![joint], t).copy(visibility = image[joint].visibility)
        recovered += joint
    }
    if (recovered.isEmpty()) return original
    return DisplayPoseSample(center.copy(landmarks = positions, imageLandmarks = screen), inferred = false, recoveredJoints = recovered)
}

/** A new observation following an explicit miss has no two-sided joint bracket. A reliable
 * adjacent head can supply its position in the current shoulder frame for up to 50 ms. Preserve
 * the measured ear when one is visible; head facing remains unresolved in the viewer. */
private fun recoverAdjacentHead(sample: DisplayPoseSample, at: (Int) -> MotionFrame?): DisplayPoseSample {
    val frame = sample.frame
    val points = frame.landmarks ?: return sample
    val weak = (7..8).filter { points[it].visibility < RENDER_CONFIDENCE && it !in sample.recoveredJoints }
    if (weak.isEmpty()) return sample

    fun shoulderUp(p: List<MotionLandmark>) =
        (p[11].graphicsPosition() + p[12].graphicsPosition() - p[23].graphicsPosition() - p[24].graphicsPosition()).normalized()
    fun basis(p: List<MotionLandmark>): List<Vec3>? {
        val lateral = (p[11].graphicsPosition() - p[12].graphicsPosition()).normalized() ?: return null
        val up = shoulderUp(p) ?: return null
        val forward = lateral.cross(up).normalized() ?: return null
        return listOf(lateral, forward.cross(lateral), forward)
    }
    val current = basis(points) ?: return sample
    val anchor = (7..8).firstOrNull { it !in weak }
    fun center(p: List<MotionLandmark>) = if (anchor == null) (p[11].graphicsPosition() + p[12].graphicsPosition()) * .5
        else p[anchor].graphicsPosition()
    val now = center(points)
    // Only adjacent observations qualify. Do not search through an invisible person or a jump cut.
    val neighbors = listOfNotNull(at(-1), at(0), at(1)).filter {
        it.timestampUs != frame.timestampUs && kotlin.math.abs(it.timestampUs - frame.timestampUs) <= 50_000
    }.sortedBy { kotlin.math.abs(it.timestampUs - frame.timestampUs) }
    for (neighbor in neighbors) {
        val prior = neighbor.landmarks ?: continue
        val image = neighbor.imageLandmarks ?: continue
        if (!compatibleTorso(frame, neighbor) || (7..8).any { id -> minOf(prior[id].visibility,image[id].visibility) < RENDER_CONFIDENCE } ||
            distance(prior[7],prior[8]) !in .065.. .25) continue
        val reference = basis(prior) ?: continue
        val origin = center(prior)
        val offsets = weak.map { prior[it].graphicsPosition() - origin }
        if (offsets.any { it.length() !in .04.. .36 }) continue
        val updated = points.toMutableList()
        for ((i,id) in weak.withIndex()) {
            val offset = offsets[i]
            val point = now + current[0] * offset.dot(reference[0]) + current[1] * offset.dot(reference[1]) +
                current[2] * offset.dot(reference[2])
            updated[id] = points[id].copy(x=point.x, y=-point.y, z=-point.z)
        }
        return sample.copy(frame = frame.copy(landmarks=updated), recoveredJoints = sample.recoveredJoints + weak)
    }
    return sample
}

private fun parentJoint(joint: Int): Int? = when (joint) {
    13, 14, 15, 16, 25, 26, 27, 28 -> joint - 2
    17, 19, 21 -> 15
    18, 20, 22 -> 16
    29, 31 -> 27
    30, 32 -> 28
    else -> null
}

/** Keep a recovered child attached to the currently displayed parent using the measured bone
 * directions and lengths at each endpoint. A collapsed direction has no usable orientation. */
private fun interpolateAttachedJoint(start: List<MotionLandmark>, end: List<MotionLandmark>, parent: Int, joint: Int,
    anchor: MotionLandmark, t: Double, fittedLength: Double?): MotionLandmark? {
    val target = start[joint].mix(end[joint], t)
    if (fittedLength != null) {
        val axis = swingDirection(start, end, parent, joint, t) ?: return null
        return target.copy(x = anchor.x + axis.x * fittedLength, y = anchor.y + axis.y * fittedLength,
            z = anchor.z + axis.z * fittedLength)
    }
    val base = start[parent].mix(end[parent], t)
    val direction = distance(base, target)
    val length = distance(start[parent], start[joint]) * (1 - t) + distance(end[parent], end[joint]) * t
    if (length !in .015..1.1) return target
    if (direction < length * .2) return null
    val scale = length / direction
    return target.copy(x = anchor.x + (target.x - base.x) * scale, y = anchor.y + (target.y - base.y) * scale,
        z = anchor.z + (target.z - base.z) * scale)
}
