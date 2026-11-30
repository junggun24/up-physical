package com.upphysical.app.pose

import com.upphysical.motion.MotionFrame
import com.upphysical.motion.MotionLandmark
import kotlin.math.abs
import kotlin.math.hypot

internal data class PoseBracketFrame(
    val sourceUs: Long,
    val frame: MotionFrame,
    val selected: PoseObservation? = null,
    val candidate: PoseObservation? = null,
    val checkpoint: TrackerCheckpoint? = null,
    val distantCandidate: PoseObservation? = null,
)

/** Holds only a short sequence of rejected measured candidates between two selected-person observations. */
internal class BracketedPoseRecovery(
    checkpoint: TrackerCheckpoint? = null,
    private val occludedTorso: Boolean = false,
    private val onRecovered: (Long) -> Unit = {},
) {
    private var anchor = checkpoint?.takeUnless { it.ambiguous }?.let { state ->
        state.lastImagePose?.let { Anchor(state.lastSeen, it) }
    }
    private val pending = mutableListOf<PoseBracketFrame>()

    fun offer(sample: PoseBracketFrame): List<PoseBracketFrame> {
        val before = anchor
        val selected = sample.selected
        if (selected != null) {
            val after = selected.pose.imageLandmarks?.let { Anchor(selected.target, it) }
            anchor = after
            if (pending.isEmpty()) return listOf(sample)
            val completed = pending.map { gap ->
                val measurement = gap.candidate?.takeIf {
                    before != null && after != null && (agreesWithBoth(before, after, it, gap.sourceUs) ||
                        occludedTorso && upperBodyAgreesWithBoth(before,after,it,gap.sourceUs))
                }
                    ?: gap.distantCandidate?.takeIf {
                        before != null && after != null && agreesWithBoth(before, after, it, gap.sourceUs, distant = true)
                    }
                if (measurement == null) gap else {
                    onRecovered(gap.sourceUs)
                    gap.copy(frame = measurement.pose.copy(timestampUs = gap.frame.timestampUs))
                }
            }
            pending.clear()
            return completed + sample
        }

        val elapsed = before?.let { abs(sample.sourceUs - it.target.anchorUs) }
        val distant = sample.distantCandidate != null || pending.any { it.distantCandidate != null }
        val span = when {
            occludedTorso -> OCCLUDED_BRACKET_US
            distant -> DISTANT_BRACKET_US
            else -> MAX_BRACKET_US
        }
        val capacity = when {
            occludedTorso -> 22
            distant -> 16
            else -> MAX_PENDING_FRAMES
        }
        if (elapsed == null || elapsed !in 1 until span || pending.size == capacity) {
            return finish() + sample
        }
        if (pending.isEmpty() && sample.candidate == null && sample.distantCandidate == null) return listOf(sample)
        pending += sample
        return emptyList()
    }

    fun finish(): List<PoseBracketFrame> {
        val remaining = pending.toList()
        pending.clear()
        anchor = null
        return remaining
    }
}

private data class Anchor(val target: PersonTarget, val image: List<MotionLandmark>)

private const val MAX_BRACKET_US = 175_000L
private const val DISTANT_BRACKET_US = 260_000L
private const val OCCLUDED_BRACKET_US = 360_000L
private const val MAX_PENDING_FRAMES = 11
private val TORSO_JOINTS = intArrayOf(11, 12, 23, 24)

/** Verify a sole measured proposal where equipment hid the hips and the sampled outfit is unreliable. */
private fun upperBodyAgreesWithBoth(before: Anchor,after: Anchor,candidate: PoseObservation,sourceUs: Long): Boolean {
    val first = before.target.torso ?: return false
    val last = after.target.torso ?: return false
    val mid = candidate.target.torso ?: return false
    val span = after.target.anchorUs-before.target.anchorUs
    if (abs(span) !in 1..OCCLUDED_BRACKET_US || candidate.target.anchorUs != sourceUs ||
        maxOf(before.target.width,after.target.width,candidate.target.width) > .22f ||
        last.spanY/first.spanY !in .57f..1.75f ||
        mid.spanY >= .96f*maxOf(first.spanY,last.spanY)) return false
    val t = (sourceUs-before.target.anchorUs).toDouble()/span
    if (t <= 0.0 || t >= 1.0) return false
    val xScale = maxOf(first.spanX,last.spanX)
    val yScale = maxOf(first.spanY,last.spanY)
    val current = candidate.pose.imageLandmarks ?: return false
    val world = candidate.pose.landmarks ?: return false
    if (!current.validMeasurements() || !world.validMeasurements() ||
        (11..16).count { current[it].visibility >= .60 } < 4) return false

    val upper = listOf(0,11,12)
    return upper.all { i ->
        val a = before.image[i]
        val b = after.image[i]
        val point = current[i]
        if (minOf(a.visibility,b.visibility,point.visibility) < .65) return@all false
        if (hypot((a.x-b.x)/xScale,(a.y-b.y)/yScale) > .85) return@all false
        val x = a.x+(b.x-a.x)*t
        val y = a.y+(b.y-a.y)*t
        hypot((point.x-x)/xScale,(point.y-y)/yScale) <= .50
    }
}

private fun agreesWithBoth(before: Anchor, after: Anchor, candidate: PoseObservation, sourceUs: Long,
    distant: Boolean = false): Boolean {
    val start = before.target
    val end = after.target
    val seen = candidate.target
    val span = end.anchorUs - start.anchorUs
    if (abs(span) !in 1..(if (distant) DISTANT_BRACKET_US else MAX_BRACKET_US) || seen.anchorUs != sourceUs) return false
    val fraction = (sourceUs - start.anchorUs).toDouble() / span
    if (fraction <= 0.0 || fraction >= 1.0) return false

    fun similar(a: PersonTarget, b: PersonTarget): Boolean {
        val upper = colorDifference(a.upperColor, b.upperColor)
        val lower = colorDifference(a.lowerColor, b.lowerColor)
        return upper <= .30f && lower <= .30f && upper + lower <= .42f
    }
    if (!similar(start, end) || !distant && (!similar(start, seen) || !similar(end, seen))) return false
    val first = start.torso ?: return false
    val last = end.torso ?: return false
    val torso = seen.torso ?: return false
    if (distant && (maxOf(first.spanY,last.spanY) > .15f || maxOf(start.height,end.height) > .48f)) return false
    val scaleX = maxOf(first.spanX, last.spanX).toDouble()
    val scaleY = maxOf(first.spanY, last.spanY).toDouble()
    val expectedScale = first.spanY + (last.spanY - first.spanY) * fraction
    if (last.spanY / first.spanY !in .68f..1.48f || torso.spanY / expectedScale !in .66..1.40) return false

    val past = before.image
    val future = after.image
    val image = candidate.pose.imageLandmarks ?: return false
    val world = candidate.pose.landmarks ?: return false
    if (past.size != 33 || future.size != 33 || !image.validMeasurements() || !world.validMeasurements() ||
        (11..32).count { image[it].visibility >= .49 } < 8) return false

    var count = 0
    var sum = 0.0
    for (joint in TORSO_JOINTS) {
        val a = past[joint]
        val b = future[joint]
        val p = image[joint]
        if (a.visibility < .42 || b.visibility < .42 || p.visibility < .51) continue
        val x = a.x + (b.x - a.x) * fraction
        val y = a.y + (b.y - a.y) * fraction
        val error = hypot((p.x - x) / scaleX, (p.y - y) / scaleY)
        if (!error.isFinite() || error > .52) return false
        count++
        sum += error
    }
    return count >= 3 && sum <= .30 * count
}

private fun List<MotionLandmark>.validMeasurements(): Boolean = size == 33 && all {
    it.x.isFinite() && it.y.isFinite() && it.z.isFinite() && it.visibility in 0.0..1.0
}
