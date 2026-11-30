package com.upphysical.app.pose

import com.upphysical.motion.MotionLandmark
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln

/** Evidence from measured core joints before appearance or box scoring. */
internal class RecentTorso(private val body: PersonTorso, private val points: List<MotionLandmark>) {
    fun contradicts(candidate: PersonTarget, pose: List<MotionLandmark>?): Boolean {
        val next = supportedTorso(pose) ?: return false
        val core = candidate.torso ?: return false
        val priorShoulder = midpoint(points,11)
        val priorHip = midpoint(points,23)
        val shoulder = midpoint(next,11)
        val hip = midpoint(next,23)
        val height = body.spanY
        val width = body.spanX
        val wasHeadUp = priorHip.y-priorShoulder.y >= .45*height &&
            priorShoulder.y-points[0].y >= .15*height
        // A reversed head/hip order inside the same torso region must not become the next tracking reference.
        if (wasHeadUp && shoulder.y-hip.y >= .17*height && next[0].y-hip.y >= .25*height &&
            hypot((core.x-body.x)/width,(core.y-body.y)/height) <= .60) return true
        val priorOffset = priorHip.x-priorShoulder.x
        val nextOffset = hip.x-shoulder.x
        return abs(priorOffset) >= .15*width && abs(nextOffset) >= .22*width && priorOffset*nextOffset < 0 &&
            abs(hip.x-priorHip.x) >= .62*width && intArrayOf(0,11,12).all { distance(next, it) < .40 }
    }

    fun agrees(pose: List<MotionLandmark>?): Boolean {
        val next = supportedTorso(pose) ?: return false
        val displacements = coreJoints.map { distance(next,it) }
        return displacements.all { it <= .30 } ||
            displacements.count { it <= .24 } >= 4 && displacements.all { it <= .40 }
    }

    private fun distance(pose: List<MotionLandmark>, joint: Int) =
        hypot((pose[joint].x-points[joint].x)/body.spanX,(pose[joint].y-points[joint].y)/body.spanY)

    private fun midpoint(pose: List<MotionLandmark>, joint: Int) =
        ImagePoint((pose[joint].x+pose[joint+1].x)*.5,(pose[joint].y+pose[joint+1].y)*.5)

    private data class ImagePoint(val x: Double, val y: Double)

    companion object {
        private val coreJoints = intArrayOf(0,11,12,23,24)

        fun from(target: PersonTarget, pose: List<MotionLandmark>?): RecentTorso? {
            val body = target.torso ?: return null
            return supportedTorso(pose)?.let { RecentTorso(body,it) }
        }

        private fun supportedTorso(pose: List<MotionLandmark>?) = pose?.takeIf { p ->
            p.size == 33 && coreJoints.all { p[it].visibility >= .65 && p[it].x in 0.0..1.0 && p[it].y in 0.0..1.0 }
        }
    }
}

// Compare only equally visible, anatomically corresponding joints across the candidates.
// A collapsed duplicate that changes shoulder/hip ordering or limb placement cannot win by its box.
internal fun continuingSkeleton(last: PersonTarget, prior: List<MotionLandmark>?, targets: List<PersonTarget>,
    poses: List<List<MotionLandmark>?>): Int? {
    val core = last.torso ?: return null
    if (prior?.size != 33 || targets.size < 2 || targets.size != poses.size || poses.any { it?.size != 33 }) return null
    val joints = listOf(0, 11, 12, 13, 14, 15, 16, 23, 24, 25, 26, 27, 28).filter { i ->
        prior[i].visibility >= .65 && poses.all { it!![i].visibility >= .65 }
    }
    if (joints.size < 7 || joints.none { it >= 25 } || joints.none { it in 11..16 }) return null
    val ranked = poses.mapIndexed { index, pose ->
        val displacement = joints.map { i ->
            hypot((pose!![i].x - prior[i].x) / core.spanX, (pose[i].y - prior[i].y) / core.spanY)
        }.sorted()
        // Favor broad agreement; a close shoulder or stationary ankle alone is insufficient.
        IndexedValue(index, displacement[(displacement.size - 1) * 3 / 4])
    }.sortedBy { it.value }
    val best = ranked.first()
    if (best.value > .20 || ranked[1].value - best.value < .18) return null
    val winner = targets[best.index]
    val size = winner.torso?.spanY ?: return null
    // Real lookalikes in a crossing retain the ambiguity protection.
    if (targets.withIndex().any { (i, other) ->
            i != best.index && (other.torso == null || abs(ln(other.torso.spanY / size)) < .12f &&
                colorDifference(other.upperColor, winner.upperColor) + colorDifference(other.lowerColor, winner.lowerColor) < .20f)
        }) return null
    return best.index
}

/** Ask the still detector for an independent view only when two video boxes cover the same silhouette. */
internal fun coincidentBoxes(targets: List<PersonTarget>): Boolean {
    if (targets.size != 2) return false
    val (a, b) = targets
    val width = (minOf(a.right, b.right) - maxOf(a.left, b.left)).coerceAtLeast(0f)
    val height = (minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)).coerceAtLeast(0f)
    val intersection = width * height
    return intersection >= .80f * (a.width * a.height + b.width * b.height - intersection)
}

// Seen from a different crop, one measured body must agree with both estimates from head to feet.
// The pairs are compared without handedness because a duplicate may be reversed in the camera view.
internal fun corroboratesOneBody(last: PersonTarget, prior: List<MotionLandmark>?, poses: List<List<MotionLandmark>?>,
    fresh: List<MotionLandmark>?): Boolean = poses.size == 2 && corroboratesTrackedBody(last, prior, fresh) &&
        poses.all { corroboratesTrackedBody(last, it, fresh) }

internal fun corroboratesTrackedBody(last: PersonTarget, prior: List<MotionLandmark>?, fresh: List<MotionLandmark>?): Boolean {
    val core = last.torso ?: return false
    if (prior?.size != 33 || fresh?.size != 33) return false
    val groups = listOf(listOf(0), listOf(11, 12), listOf(13, 14), listOf(15, 16), listOf(23, 24),
        listOf(25, 26), listOf(27, 28))
    fun distance(a: MotionLandmark, b: MotionLandmark) = hypot((a.x-b.x)/core.spanX, (a.y-b.y)/core.spanY)
    val distances = groups.map { indices ->
        val a = indices.map { fresh[it] }.filter { it.visibility >= .60 }
        val b = indices.map { prior[it] }.filter { it.visibility >= .60 }
        if (a.isEmpty() || b.isEmpty()) null else maxOf(
            a.maxOf { p -> b.minOf { q -> distance(p, q) } },
            b.maxOf { q -> a.minOf { p -> distance(p, q) } })
    }
    val seen = distances.filterNotNull().sorted()
    return distances[0] != null && distances[1] != null && distances[4] != null && distances[6] != null &&
        seen.size >= 5 && seen[seen.size/2] < .20 && seen.last() < .48
}
