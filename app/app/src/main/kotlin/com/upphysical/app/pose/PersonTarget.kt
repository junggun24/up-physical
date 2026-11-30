package com.upphysical.app.pose

import com.upphysical.motion.MotionLandmark
import android.graphics.Bitmap
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarkerResult
import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sqrt

const val MAX_TRACKED_PEOPLE = 6

/** Local-only selection on the display-oriented frame, in normalized image coordinates. */
@Serializable
data class PersonTarget(
    val anchorUs: Long,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val upperColor: Int,
    val lowerColor: Int,
    val torso: PersonTorso? = null,
) {
    init {
        require(anchorUs >= 0 && left in 0f..1f && right in 0f..1f && top in 0f..1f && bottom in 0f..1f)
        require(left < right && top < bottom && upperColor in 0..0xffffff && lowerColor in 0..0xffffff)
    }
    internal val width get() = right - left
    internal val height get() = bottom - top
    internal val centerX get() = (right + left) * .5f
    internal val centerY get() = (bottom + top) * .5f
}

/** Torso center and diameter in both image axes, computed from the same four visible joints. */
@Serializable
data class PersonTorso(val x: Float, val y: Float, val spanX: Float, val spanY: Float) {
    init {
        require(x in 0f..1f && y in 0f..1f)
        require(spanX.isFinite() && spanX > 0f && spanY.isFinite() && spanY > 0f)
    }
}

/** Plausible nested estimates, ordered by decreasing silhouette area. */
internal fun nestedPosePair(candidates: List<PersonTarget>, minimumContainment: Float = .95f): Pair<PersonTarget, PersonTarget>? {
    if (candidates.size != 2) return null
    val (a, b) = candidates
    val areaA = a.width * a.height
    val areaB = b.width * b.height
    val (larger, smaller) = if (areaA >= areaB) a to b else b to a
    val smallerArea = minOf(areaA, areaB)
    if (maxOf(areaA, areaB) / smallerArea !in 1.20f..2.80f) return null
    val width = (minOf(a.right, b.right) - maxOf(a.left, b.left)).coerceAtLeast(0f)
    val height = (minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)).coerceAtLeast(0f)
    if (width * height < minimumContainment * smallerArea) return null
    val core = larger.torso ?: return null
    val other = smaller.torso ?: return null
    val shift = hypot((core.x - other.x) / core.spanX, (core.y - other.y) / core.spanY)
    val color = colorDifference(larger.upperColor, smaller.upperColor) + colorDifference(larger.lowerColor, smaller.lowerColor)
    if (shift > .38f || other.spanY / core.spanY !in .72f..1.40f || color > .14f) return null
    return larger to smaller
}

/** The picker and video inference must measure the same geometry and clothing samples. */
internal fun indexedPersonTargets(result: PoseLandmarkerResult, bitmap: Bitmap, sourceUs: Long): List<IndexedValue<PersonTarget>> =
    result.landmarks().mapIndexedNotNull { index, points ->
        if (points.size != 33 || result.worldLandmarks().getOrNull(index)?.size != 33) return@mapIndexedNotNull null
        fun visible(i: Int) = points[i].x().isFinite() && points[i].y().isFinite() &&
            points[i].visibility().orElse(0f) >= .35f
        if (!listOf(11, 12, 23, 24).all(::visible)) return@mapIndexedNotNull null
        val usable = points.indices.filter(::visible)
        val left = usable.minOf { points[it].x() }.coerceIn(0f, 1f)
        val right = usable.maxOf { points[it].x() }.coerceIn(0f, 1f)
        val top = usable.minOf { points[it].y() }.coerceIn(0f, 1f)
        val bottom = usable.maxOf { points[it].y() }.coerceIn(0f, 1f)
        if (right - left < .008f || bottom - top < .02f) return@mapIndexedNotNull null

        // Take nine interior samples on the shoulder/hip quadrilateral. Channel medians
        // reduce sensitivity to jersey logos, specular highlights and camera noise.
        fun torsoColor(depth: Float): Int {
            val pixels = IntArray(9)
            var n = 0
            for (row in -1..1) {
                val down = depth + row * .04f
                for (col in -1..1) {
                    val across = .5f + col * .18f
                    fun mix(a: Float, b: Float, amount: Float) = a + (b - a) * amount
                    val sx = mix(points[11].x(), points[12].x(), across)
                    val sy = mix(points[11].y(), points[12].y(), across)
                    val hx = mix(points[23].x(), points[24].x(), across)
                    val hy = mix(points[23].y(), points[24].y(), across)
                    val x = (mix(sx, hx, down).coerceIn(0f, 1f) * (bitmap.width - 1)).roundToInt()
                    val y = (mix(sy, hy, down).coerceIn(0f, 1f) * (bitmap.height - 1)).roundToInt()
                    pixels[n++] = bitmap.getPixel(x, y)
                }
            }
            fun median(shift: Int) = pixels.map { (it ushr shift) and 255 }.sorted()[4]
            return (median(16) shl 16) or (median(8) shl 8) or median(0)
        }
        val joints = listOf(11, 12, 23, 24).map { points[it] }
        val cx = joints.sumOf { it.x().toDouble() }.toFloat() / 4
        val cy = joints.sumOf { it.y().toDouble() }.toFloat() / 4
        // Pixel-space RMS diameter is insensitive to in-plane rotation; convert to each normalized axis.
        val diameter = sqrt(joints.sumOf {
            val dx = (it.x() - cx) * bitmap.width
            val dy = (it.y() - cy) * bitmap.height
            (dx * dx + dy * dy).toDouble()
        }).toFloat()
        val torso = if (cx in 0f..1f && cy in 0f..1f && diameter.isFinite() && diameter >= 1f)
            PersonTorso(cx, cy, diameter / bitmap.width, diameter / bitmap.height) else null
        IndexedValue(index, PersonTarget(sourceUs, left, top, right, bottom, torsoColor(.3f), torsoColor(.93f), torso))
    }

@Serializable
internal data class FocusedBodyReference(val target: PersonTarget, val imagePose: List<MotionLandmark>) {
    init { require(imagePose.validImagePose()) }
}

private fun List<MotionLandmark>.validImagePose() = size == 33 && all {
    it.x.isFinite() && it.y.isFinite() && it.z.isFinite() && it.visibility in 0.0..1.0
}

@Serializable
internal data class TrackerCheckpoint(
    val lastSeen: PersonTarget, val ambiguous: Boolean = false,
    val recoveryCandidate: PersonTarget? = null, val recoveryFrames: Int = 0,
    val lastImagePose: List<MotionLandmark>? = null,
    val nestedDuplicateUs: Long? = null,
    val focusedBody: FocusedBodyReference? = null,
) {
    init {
        require(recoveryFrames in 0..2 && (recoveryCandidate == null) == (recoveryFrames == 0))
        require(nestedDuplicateUs == null || ambiguous && nestedDuplicateUs >= 0 && nestedDuplicateUs != lastSeen.anchorUs)
        require(lastImagePose == null || lastImagePose.validImagePose())
    }
}

/** Never use a detector's order as a persistent identity. No face embeddings or source frames are kept. */
internal class PersonTracker(private val anchor: PersonTarget, checkpoint: TrackerCheckpoint? = null, private val backwards: Boolean = false) {
    var state: TrackerCheckpoint = checkpoint ?: TrackerCheckpoint(anchor)
        private set

    fun choose(sourceUs: Long, candidates: List<PersonTarget>, imagePoses: List<List<MotionLandmark>?> = emptyList()): Int? {
        val last = state.lastSeen
        val elapsedUs = elapsed(sourceUs, last.anchorUs)
        if (elapsedUs !in 0..8_000_000L) return null
        // After sustained loss or indistinguishable overlap, require several independent
        // observations of distinguishable people. A sole bystander cannot take over.
        if (state.nestedDuplicateUs != null) return recoverNestedDuplicate(sourceUs, candidates, imagePoses)
        if (state.ambiguous || elapsedUs > 500_000L) return reacquire(candidates,imagePoses)
        val elapsed = elapsedUs / 1_000_000f
        val travelX = .035f + last.width * (.45f + elapsed * 2f)
        val travelY = .025f + last.height * (.24f + elapsed)
        val scores = mutableListOf<IndexedValue<Float>>()
        val outlines = mutableListOf<Float>()
        val recentTorso = if (elapsedUs in 1..85_000L) RecentTorso.from(last,state.lastImagePose) else null
        for ((index, candidate) in candidates.withIndex()) {
            val pose = imagePoses.getOrNull(index)
            if (recentTorso?.contradicts(candidate,pose) == true) continue
            val upper = colorDifference(candidate.upperColor, anchor.upperColor)
            val lower = colorDifference(candidate.lowerColor, anchor.lowerColor)
            val appearance = if (upper <= .48f && lower <= .48f && upper + lower <= .64f) {
                upper + lower
            } else {
                // Clothing sampled on a twisted torso can include the background. Require agreement from
                // the last measured head, shoulders and hips before referring to more recent colors.
                if (recentTorso?.agrees(pose) != true) continue
                val recentUpper = colorDifference(candidate.upperColor,last.upperColor)
                val recentLower = colorDifference(candidate.lowerColor,last.lowerColor)
                if (maxOf(recentUpper,recentLower) > .32f || minOf(recentUpper,recentLower) > .12f ||
                    recentUpper + recentLower > .38f) continue
                recentUpper + recentLower
            }
            val position = hypot((candidate.centerX - last.centerX) / travelX, (candidate.centerY - last.centerY) / travelY)
            val scale = abs(ln(candidate.height / last.height))
            val outline = if (position <= 1f && scale <= .65f) position + .4f * scale else null
            if (outline != null) outlines += outline + 2f * appearance

            val previous = last.torso
            val cost = if (previous == null) outline ?: continue else {
                val core = candidate.torso ?: continue
                val displacement = hypot((core.x - previous.x) / (.035f + previous.spanX * (.45f + elapsed * 2f)),
                    (core.y - previous.y) / (.025f + previous.spanY * (.45f + elapsed * 2f)))
                val sizeChange = abs(ln(core.spanY / previous.spanY))
                if (displacement > 1f || sizeChange > .45f) continue
                // Missing wrists/legs can halve an outline in a single frame. Ignore that outline
                // only with strong clothing agreement and consistent center and scale of the torso.
                if (outline == null && (appearance > .24f || sizeChange > .23f)) continue
                displacement + .4f * sizeChange
            }
            scores += IndexedValue(index, cost + 2f * appearance)
        }
        scores.sortBy { it.value }
        outlines.sort()
        val outlineTie = outlines.size > 1 && outlines[1] - outlines[0] < .23f
        val scoreTie = scores.size > 1 && scores[1].value - scores[0].value < .23f
        val selected = if (outlineTie || scoreTie) {
            // Pose detection may return two overlapping estimates of one athlete. Only resolve
            // the tie if one eligible body uniquely continues the immediately preceding sample.
            val recent = if (elapsedUs <= 90_000) recentMatch(last, candidates) else null
            val winner = recent ?: if (elapsedUs <= 50_000)
                continuingSkeleton(last, state.lastImagePose, candidates, imagePoses) else null
            if (winner == null || scores.none { it.index == winner }) {
                val nestedDuplicate = last.anchorUs != anchor.anchorUs && elapsedUs in 1..50_000 &&
                    scores.size == 2 && nestedPairNear(last, candidates) != null
                state = state.copy(ambiguous = true, nestedDuplicateUs = sourceUs.takeIf { nestedDuplicate })
                return null
            }
            winner
        } else scores.firstOrNull()?.index ?: return null
        state = TrackerCheckpoint(candidates[selected], lastImagePose = imagePoses.getOrNull(selected),
            focusedBody = recentFocusedBody(sourceUs))
        return selected
    }

    fun distantCropAnchor(sourceUs: Long): PersonTarget? = state.lastSeen.takeIf {
        anchor.needsDistantCrop() && !state.ambiguous && elapsed(sourceUs,it.anchorUs) in 0..1_200_000L
    }

    fun confirmDistantCrop(sourceUs: Long, fresh: PoseObservation): Boolean {
        if (!corroboratesDistantCrop(sourceUs,fresh)) return false
        state = TrackerCheckpoint(fresh.target,lastImagePose=fresh.pose.imageLandmarks)
        return true
    }

    fun corroboratesDistantCrop(sourceUs: Long, fresh: PoseObservation): Boolean {
        val prior = distantCropAnchor(sourceUs) ?: return false
        return fresh.target.anchorUs == sourceUs && matchesDistantCrop(anchor,prior,fresh.target)
    }

    /** An occluded latest estimate can have a shortened torso. Confirm an independent observation
     * with the original selection while both still describe the same small region and time. */
    fun corroboratesTorsoOnlyObservation(sourceUs: Long, fresh: PoseObservation): Boolean {
        val prior = distantCropAnchor(sourceUs) ?: return false
        val previousBody = prior.torso ?: return false
        val observedBody = fresh.target.torso ?: return false
        val anchorBody = anchor.torso ?: return false
        return anchor.needsTorsoOnlyCrop() && fresh.target.anchorUs == sourceUs &&
            matchesDistantCrop(anchor,anchor,fresh.target) &&
            abs(previousBody.x-observedBody.x) <= .80f*anchorBody.spanX &&
            abs(previousBody.y-observedBody.y) <= .95f*anchorBody.spanY
    }

    fun confirmFocusedDuplicate(before: TrackerCheckpoint, sourceUs: Long, candidates: List<PersonTarget>,
        poses: List<List<MotionLandmark>?>, fresh: PoseObservation): Boolean {
        if (fresh.target.anchorUs != sourceUs || !state.ambiguous || before.lastSeen != state.lastSeen) return false
        val freshImage = fresh.pose.imageLandmarks ?: return false
        val confirmed = !before.ambiguous && elapsed(sourceUs, before.lastSeen.anchorUs) in 1..50_000 &&
            coincidentBoxes(candidates) && corroboratesOneBody(before.lastSeen, before.lastImagePose, poses, freshImage)
        val seed = if (confirmed) TrackerCheckpoint(before.lastSeen, lastImagePose = before.lastImagePose) else {
            val (reference, larger, smaller) = focusedComparison(sourceUs, candidates) ?: return false
            // A short, nested estimate may contain malformed distal joints. The independent
            // view also needs the same torso as the smaller estimate in this frame.
            if (!sameRecentBody(fresh.target, smaller, maxShift = .30f) ||
                !corroboratesTrackedBody(reference.target, reference.imagePose, freshImage) ||
                !corroboratesTrackedBody(reference.target, poses.getOrNull(candidates.indexOf(larger)), freshImage)) return false
            TrackerCheckpoint(reference.target, lastImagePose = reference.imagePose)
        }
        val independent = PersonTracker(anchor, seed, backwards)
        if (independent.choose(sourceUs, listOf(fresh.target), listOf(freshImage)) != 0) return false
        state = independent.state.copy(focusedBody = FocusedBodyReference(fresh.target, freshImage))
        return true
    }

    fun confirmDistantContinuation(sourceUs: Long, fresh: PoseObservation, sameFrame: List<MotionLandmark>?): Boolean {
        val last = state.lastSeen
        val pose = fresh.pose.imageLandmarks ?: return false
        if (state.ambiguous || sourceUs != fresh.target.anchorUs || elapsed(sourceUs,last.anchorUs) !in 1..85_000L ||
            last.height > .48f || (last.torso?.spanY ?: 1f) > .15f ||
            !corroboratesTrackedBody(last,state.lastImagePose,pose)) return false
        if (!sameRecentBody(last,fresh.target,maxShift=.30f,maxScale=.22f) &&
            !corroboratesTrackedBody(last,sameFrame,pose)) return false
        state = TrackerCheckpoint(fresh.target,lastImagePose=pose)
        return true
    }

    fun confirmUprightContinuation(before: TrackerCheckpoint, reference: PoseObservation, fresh: PoseObservation): Boolean {
        if (before.ambiguous || state.ambiguous || elapsed(fresh.target.anchorUs,reference.target.anchorUs) !in 1..360_000L ||
            !hasUprightSupport(reference.pose) || !hasUprightSupport(fresh.pose)) return false
        state = TrackerCheckpoint(fresh.target,lastImagePose=fresh.pose.imageLandmarks)
        return true
    }

    /** A wider crop shortlist still needs fresh measurements and does not permit solo recovery. */
    fun focusedPairAnchor(sourceUs: Long, candidates: List<PersonTarget>): PersonTarget? =
        focusedComparison(sourceUs, candidates)?.reference?.target

    private data class FocusedComparison(val reference: FocusedBodyReference, val larger: PersonTarget, val smaller: PersonTarget)

    private fun focusedComparison(sourceUs: Long, candidates: List<PersonTarget>): FocusedComparison? {
        if (!state.ambiguous) return null
        val last = state.lastImagePose?.let { FocusedBodyReference(state.lastSeen, it) }
        for (reference in listOfNotNull(recentFocusedBody(sourceUs), last).distinctBy { it.target.anchorUs }) {
            if (elapsed(sourceUs, reference.target.anchorUs) !in 1..180_000) continue
            val (larger, smaller) = nestedPairNear(reference.target, candidates, minimumContainment = .85f) ?: continue
            return FocusedComparison(reference, larger, smaller)
        }
        return null
    }

    fun focusedRefinementAnchor(sourceUs: Long): PersonTarget? {
        val recent = recentFocusedBody(sourceUs)?.target ?: return null
        val current = state.lastSeen
        return recent.takeIf { current.anchorUs == sourceUs && !sameRecentBody(recent, current) &&
            sameRecentBody(recent, current, maxShift = .30f, maxScale = .24f) }
    }

    fun confirmFocusedRefinement(sourceUs: Long, fresh: PoseObservation): Boolean {
        val reference = recentFocusedBody(sourceUs) ?: return false
        val image = fresh.pose.imageLandmarks ?: return false
        if (state.lastSeen.anchorUs != sourceUs || fresh.target.anchorUs != sourceUs ||
            !sameRecentBody(reference.target, fresh.target) ||
            !corroboratesTrackedBody(reference.target, reference.imagePose, image) ||
            !corroboratesTrackedBody(reference.target, state.lastImagePose, image)) return false
        state = TrackerCheckpoint(fresh.target, lastImagePose = image, focusedBody = FocusedBodyReference(fresh.target, image))
        return true
    }

    private fun recentFocusedBody(sourceUs: Long): FocusedBodyReference? = state.focusedBody?.takeIf {
        elapsed(sourceUs, it.target.anchorUs) in 1..180_000
    }

    fun confirmFocusedRecovery(before: TrackerCheckpoint, sourceUs: Long, fresh: PoseObservation): Boolean {
        val image = fresh.pose.imageLandmarks ?: return false
        if (before.nestedDuplicateUs == null || state.nestedDuplicateUs == null || before.lastSeen != state.lastSeen ||
            fresh.target.anchorUs != sourceUs || !corroboratesTrackedBody(before.lastSeen, before.lastImagePose, image)) return false
        val independent = PersonTracker(anchor, before, backwards)
        val confirmed = independent.choose(sourceUs, listOf(fresh.target), listOf(image)) == 0
        if (confirmed) state = independent.state.copy(focusedBody = FocusedBodyReference(fresh.target, image))
        else if (independent.state.recoveryCandidate?.anchorUs == sourceUs) state = independent.state
        return confirmed
    }

    private fun recentMatch(last: PersonTarget, candidates: List<PersonTarget>): Int? {
        val previous = last.torso ?: return null
        val ranked = candidates.mapIndexed { index, candidate ->
            val torso = candidate.torso ?: return null
            val motion = hypot((torso.x - previous.x) / previous.spanX, (torso.y - previous.y) / previous.spanY)
            val size = abs(ln(torso.spanY / previous.spanY))
            val colors = colorDifference(last.upperColor, candidate.upperColor) +
                colorDifference(last.lowerColor, candidate.lowerColor)
            IndexedValue(index, motion + size + 2f * colors)
        }.sortedBy { it.value }
        val best = ranked.first()
        if (best.value >= .6f || ranked[1].value - best.value <= .12f) return null
        val winner = candidates[best.index]
        val winnerSpan = checkNotNull(winner.torso).spanY
        // At a crossing, a slight position advantage alone does not establish identity.
        val lookalike = candidates.withIndex().any { (index, other) ->
            index != best.index && abs(ln(winnerSpan / checkNotNull(other.torso).spanY)) <= .11f &&
                colorDifference(winner.upperColor, other.upperColor) +
                    colorDifference(winner.lowerColor, other.lowerColor) <= .2f
        }
        return best.index.takeUnless { lookalike }
    }

    /** A second outline expanded around the same recent torso can be a duplicate pose.
     * Equal-size lookalikes and partially crossing outlines use the ordinary ambiguity guard. */
    private fun nestedPairNear(last: PersonTarget, candidates: List<PersonTarget>, minimumContainment: Float = .95f):
        Pair<PersonTarget, PersonTarget>? {
        val pair = nestedPosePair(candidates, minimumContainment) ?: return null
        val (larger, smaller) = pair
        return pair.takeIf { sameRecentBody(last, larger) && sameRecentBody(last, smaller, maxShift = .30f) &&
            sameRecentBody(larger, smaller, maxShift = .30f) }
    }

    /** Retain ambiguity until the recent torso and its successor agree on three distinct frames. */
    private fun recoverNestedDuplicate(sourceUs: Long, candidates: List<PersonTarget>,
        imagePoses: List<List<MotionLandmark>?>): Int? {
        val last = state.lastSeen
        val previous = state.recoveryCandidate
        val priorUs = previous?.anchorUs ?: checkNotNull(state.nestedDuplicateUs)
        val inWindow = elapsed(sourceUs, last.anchorUs) in 1..180_000 && elapsed(sourceUs, priorUs) in 1..75_000
        if (inWindow && (candidates.isEmpty() || nestedPairNear(last, candidates) != null)) {
            // Misses and repeated nested boxes can interrupt the solo evidence, but the original
            // measurement still limits this episode to a short window in either direction.
            state = state.copy(nestedDuplicateUs = sourceUs, recoveryCandidate = null, recoveryFrames = 0)
            return null
        }
        val candidate = candidates.singleOrNull()
        if (!inWindow || candidate == null || candidate.anchorUs != sourceUs) {
            state = state.copy(nestedDuplicateUs = null, recoveryCandidate = null, recoveryFrames = 0)
            return reacquire(candidates)
        }
        val agreesWithLast = sameRecentBody(last, candidate)
        if (!agreesWithLast && sameRecentBody(last, candidate, maxShift = .30f, maxScale = .20f)) {
            // A biased but nearby estimate cannot count as a witness. Preserve the last confirmed
            // witness's timestamp so weak frames cannot extend the confirmation window.
            state = state.copy(nestedDuplicateUs = sourceUs)
            return null
        }
        if (!agreesWithLast || previous != null && !sameRecentBody(previous, candidate)) {
            state = state.copy(nestedDuplicateUs = null, recoveryCandidate = null, recoveryFrames = 0)
            return reacquire(candidates)
        }
        if (state.recoveryFrames < 2) {
            state = state.copy(recoveryCandidate = candidate, recoveryFrames = state.recoveryFrames + 1)
            return null
        }
        state = TrackerCheckpoint(candidate, lastImagePose = imagePoses.firstOrNull(), focusedBody = recentFocusedBody(sourceUs))
        return 0
    }

    private fun sameRecentBody(prior: PersonTarget, current: PersonTarget, maxShift: Float = .15f, maxScale: Float = .12f): Boolean {
        val a = prior.torso ?: return false
        val b = current.torso ?: return false
        val shift = hypot((b.x - a.x) / a.spanX, (b.y - a.y) / a.spanY)
        val scale = abs(ln(b.spanY / a.spanY))
        val colors = colorDifference(prior.upperColor, current.upperColor) + colorDifference(prior.lowerColor, current.lowerColor)
        return shift <= maxShift && scale <= maxScale && colors <= .10f
    }

    private fun reacquire(candidates: List<PersonTarget>, poses: List<List<MotionLandmark>?> = emptyList()): Int? {
        val last = state.lastSeen
        val colors = candidates.mapIndexed { i, c -> IndexedValue(i,
            colorDifference(c.upperColor, anchor.upperColor) + colorDifference(c.lowerColor, anchor.lowerColor)) }
            .sortedBy { it.value }
        val best = colors.firstOrNull()
        val fresh = best?.let { candidates[it.index] }
        val distinct = colors.size >= 2 && best!!.value < .24f && colors[1].value - best.value > .32f
        val reframed = !state.ambiguous && candidates.size==1 && fresh!=null &&
            reframedSubject(anchor,last,state.lastImagePose,fresh,poses.singleOrNull())
        if (fresh == null || !reframed && (!distinct || abs(ln(fresh.height / last.height)) > .45f ||
            abs(fresh.centerX - last.centerX) > .08f + last.width * 1.6f ||
            abs(fresh.centerY - last.centerY) > .05f + last.height * .55f)) {
            state = state.copy(recoveryCandidate = null, recoveryFrames = 0)
            return null
        }
        val previous = state.recoveryCandidate
        val continuous = previous != null && elapsed(fresh.anchorUs, previous.anchorUs) in 1..220_000L &&
            abs(fresh.centerX - previous.centerX) < .025f + fresh.width * .35f &&
            abs(fresh.centerY - previous.centerY) < .025f + fresh.height * .2f
        val observed = if (continuous) state.recoveryFrames + 1 else 1
        if (observed < 3) {
            state = state.copy(recoveryCandidate = fresh, recoveryFrames = observed)
            return null
        }
        state = TrackerCheckpoint(fresh,lastImagePose=poses.getOrNull(checkNotNull(best).index))
        return best.index
    }

    private fun elapsed(current: Long, previous: Long) = if (backwards) previous - current else current - previous
}

internal fun PersonTarget.needsDistantCrop(): Boolean {
    val body = torso ?: return false
    return width <= .15f && (height <= .39f && body.spanY <= .105f || needsTorsoOnlyCrop())
}

/** The feet can be hidden by foreground equipment although the selected torso is clear. */
internal fun PersonTarget.needsTorsoOnlyCrop(): Boolean {
    val body = torso ?: return false
    return width <= .15f && height <= .30f && body.spanY in .106f.. .17f && body.spanY >= .55f*height
}

internal fun matchesDistantCrop(anchor: PersonTarget, prior: PersonTarget, fresh: PersonTarget): Boolean {
    val a=prior.torso ?: return false
    val b=fresh.torso ?: return false
    val shift=hypot((b.x-a.x)/a.spanX,(b.y-a.y)/a.spanY)
    val outfit=colorDifference(fresh.upperColor,anchor.upperColor)+colorDifference(fresh.lowerColor,anchor.lowerColor)
    return shift<=.85f && abs(ln(b.spanY/a.spanY))<=.50f && outfit<=.45f
}

private fun reframedSubject(anchor: PersonTarget, prior: PersonTarget, previous: List<MotionLandmark>?,
    fresh: PersonTarget, pose: List<MotionLandmark>?): Boolean {
    if (previous?.size!=33 || pose?.size!=33) return false
    fun y(p: List<MotionLandmark>,j: Int)=(p[j].y+p[j+1].y)*.5
    val beforeShoulder=y(previous,11)
    val beforeHip=y(previous,23)
    val upperCrop = beforeShoulder < .11 || beforeHip < .18 && beforeShoulder-beforeHip > .08
    // Once the framing drops the feet, a collapsed torso estimate can become the last checkpoint.
    val lowerCrop = beforeHip > .60 && abs(beforeHip-beforeShoulder) < .065 &&
        (27..28).any { previous[it].visibility < .40 || previous[it].y >= 1.0 }
    val clipped = upperCrop || lowerCrop
    if (!clipped || (listOf(0,11,12,23,24)).any { pose[it].visibility<.65 || pose[it].y !in .015.. .985 }) return false
    val freshCore=fresh.torso ?: return false
    val start=anchor.torso ?: return false
    val previousCore=prior.torso ?: return false
    val upper=colorDifference(fresh.upperColor,anchor.upperColor)
    val lower=colorDifference(fresh.lowerColor,anchor.lowerColor)
    return y(pose,23)-y(pose,11)>.055 && freshCore.spanY/start.spanY in .57f..2.8f &&
        abs(freshCore.x-previousCore.x)<.32f && upper<=.30f && lower<=.30f && upper+lower<=.40f
}

internal fun colorDifference(a: Int, b: Int): Float {
    fun delta(shift: Int) = (((a ushr shift) and 255) - ((b ushr shift) and 255)) / 255f
    val red = delta(16)
    val green = delta(8)
    val blue = delta(0)
    val brightness = (red + green + blue) / 3
    return .6f * abs(brightness) + maxOf(abs(red - brightness), abs(green - brightness), abs(blue - brightness))
}
