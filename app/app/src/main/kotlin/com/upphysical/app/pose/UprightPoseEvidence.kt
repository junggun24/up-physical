package com.upphysical.app.pose

import com.upphysical.motion.MotionFrame
import com.upphysical.motion.MotionLandmark
import com.upphysical.motion.visibleInSource
import kotlin.math.abs

internal fun hasUprightSupport(frame: MotionFrame): Boolean {
    val p = frame.imageLandmarks ?: return false
    if (listOf(0,11,12,23,24).any { !frame.visibleInSource(it) }) return false
    val hips = (p[23].y+p[24].y)*.5
    val shoulders = (p[11].y+p[12].y)*.5
    val body = hips-shoulders
    return body >= .045 && p[0].y < hips-.36*body && (0..1).any { side ->
        listOf(27+side,29+side,31+side).all(frame::visibleInSource) &&
            p[27+side].y > hips+.55*body && p[29+side].y > hips+.65*body
    }
}

internal fun upsideDownEstimate(frame: MotionFrame): Boolean {
    val p = frame.imageLandmarks ?: return false
    if (listOf(0,11,12,23,24).any { !frame.visibleInSource(it) }) return false
    val hips = (p[23].y+p[24].y)*.5
    val shoulders = (p[11].y+p[12].y)*.5
    val body = shoulders-hips
    return body >= .055 && p[0].y > shoulders+.15*body &&
        (0..1).any { frame.visibleInSource(25+it) && p[25+it].y < hips-.14*body }
}

/** Outside the usual orientation trials, require an independently observed shoe in the same region. */
internal fun retainsVisibleShoe(reference: PoseObservation, candidate: PoseObservation): Boolean {
    val scale = reference.target.torso?.spanY ?: return false
    fun floor(frame: MotionFrame): MotionLandmark? {
        val image = frame.imageLandmarks ?: return null
        return (0..1).mapNotNull { side ->
            val heel = 29+side
            val toe = 31+side
            if (listOf(27+side,heel,toe).all(frame::visibleInSource)) {
                if (image[heel].y >= image[toe].y) image[heel] else image[toe]
            } else null
        }.maxByOrNull { it.y }
    }
    val prior = floor(reference.pose) ?: return false
    val current = floor(candidate.pose) ?: return false
    return abs(current.y-prior.y) <= .36*scale && abs(current.x-prior.x) <= .55*scale
}
