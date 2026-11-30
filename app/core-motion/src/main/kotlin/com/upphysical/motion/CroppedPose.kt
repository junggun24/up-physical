package com.upphysical.motion

import kotlin.math.abs

/** The visible shoe below edge-clipped hips contradicts a fully inverted torso. */
internal fun MotionFrame.croppedPoseInversion(): Boolean {
    val image = imageLandmarks ?: return false
    if (!(11..12).all(::visibleInSource) || !(23..24).all(::visibleInSource)) return false
    val hips = (image[23].y + image[24].y) * .5
    val shoulders = (image[11].y + image[12].y) * .5
    if (hips > .22 || shoulders-hips < .045) return false
    val visibleShoeBelow = (0..1).any { side ->
        val ankle = 27+side
        val toe = 31+side
        visibleInSource(ankle) && visibleInSource(toe) &&
            image[ankle].y >= hips+.075 && image[toe].y >= hips+.11
    }
    // At the very edge, a strong inverted torso with both estimated lower legs
    // pointing down has no consistent upside-down interpretation, even if shoes are obscured.
    val edgeContradiction = hips <= .16 && shoulders-hips >= .12 &&
        (27..28).all { image[it].y>=hips+.065 } && (31..32).all { image[it].y>=hips+.10 } &&
        (25..26).none { visibleInSource(it) && image[it].y<hips-.04 }
    return visibleShoeBelow || edgeContradiction
}

/** Bridge the short edge interval where shoulders collapse or their assignments flip,
 * corroborated by two consistent poses on either side. Strong, unclipped swings stay measured. */
internal fun croppedArmBracket(index: Int, at: (Int) -> MotionFrame?): Pair<MotionFrame, MotionFrame>? {
    fun clipped(frame: MotionFrame): Boolean {
        val p = frame.imageLandmarks ?: return false
        return minOf(p[11].y,p[12].y) < .045 &&
            (15..16).any { p[it].visibility < .55 && p[it].y < .10 }
    }
    val center = at(index)?.takeIf(::clipped) ?: return null
    val leftIndex = if (at(index-1)?.let(::clipped)==true) index-2 else index-1
    val rightIndex = if (at(index+1)?.let(::clipped)==true) index+2 else index+1
    if (rightIndex-leftIndex !in 2..3) return null
    val left = at(leftIndex) ?: return null
    val right = at(rightIndex) ?: return null
    val a = left.imageLandmarks ?: return null
    val b = right.imageLandmarks ?: return null
    val p = center.imageLandmarks ?: return null
    if (!compatibleTorso(left,right) || (13..16).any { minOf(a[it].visibility,b[it].visibility)<.65 }) return null
    val frames = (leftIndex..rightIndex).map { at(it) ?: return null }
    if (frames.zipWithNext().any { (u,v) -> v.timestampUs-u.timestampUs !in 1..42_000 }) return null
    val lateral = a[11].x-a[12].x
    val otherLateral = b[11].x-b[12].x
    if (abs(lateral) < .085 || lateral*otherLateral <= 0 || abs(otherLateral/lateral) !in .65..1.55) return null
    val hips = a[23].x-a[24].x
    val otherHips = b[23].x-b[24].x
    if (abs(hips) < .045 || hips*otherHips <= 0) return null
    val current = p[11].x-p[12].x
    val currentHips = p[23].x-p[24].x
    val exchanged = current*lateral < 0 && currentHips*hips < 0
    val compressed = abs(current) < .48*minOf(abs(lateral),abs(otherLateral)) &&
        abs(currentHips) < .48*minOf(abs(hips),abs(otherHips))
    return if (exchanged || compressed) left to right else null
}
