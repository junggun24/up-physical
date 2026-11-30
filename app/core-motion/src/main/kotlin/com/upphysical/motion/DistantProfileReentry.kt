package com.upphysical.motion

import kotlin.math.abs
import kotlin.math.hypot

/** The far wrist can appear on a false frontal pose immediately after a short gap in a side view. */
internal fun distantProfileReentryBracket(index: Int, at: (Int) -> MotionFrame?): Pair<MotionFrame, MotionFrame>? {
    val center = at(index) ?: return null
    if (center.landmarks != null && !hasBothWrists(center) &&
        distantProfile(center)?.let(::incompleteArmReentry) != true) return null
    for (start in index-7 until index) {
        val first = at(start)?.let(::distantProfile) ?: continue
        for (end in maxOf(index-1,start+4)..start+8) {
            val last = at(end)?.let(::distantProfile) ?: continue
            val duration = last.frame.timestampUs-first.frame.timestampUs
            val scale = (first.scale+last.scale)*.5
            if (duration !in 115_000..250_000 || last.scale/first.scale !in .73..1.37 ||
                first.direction!=last.direction || first.farWrist!=last.farWrist ||
                !compatibleProfile(first,last,scale)) continue

            val window = (start..end).mapNotNull(at)
            if (window.size!=end-start+1 || window.zipWithNext().any { (a,b) -> b.timestampUs-a.timestampUs !in 1..44_000 }) continue
            val interior = window.subList(1,window.lastIndex)
            if (interior.first().landmarks!=null || interior.count { it.landmarks==null } !in 1..4) continue
            val measured = interior.filter { it.landmarks!=null }
            if (measured.size !in 2..3) continue
            val faceOffsets = measured.mapNotNull { row ->
                if (!hasBothWrists(row)) return@mapNotNull null
                val points = checkNotNull(row.imageLandmarks)
                if (!row.visibleInSource(0)) return@mapNotNull null
                val hips = midpoint(points,23)
                val t = (row.timestampUs-first.frame.timestampUs).toDouble()/duration
                val expected = first.hips*(1-t)+last.hips*t
                if ((hips-expected).length() > .72*scale) return@mapNotNull null
                -first.direction*(points[0].x-hips.x)
            }
            if (faceOffsets.size!=measured.size || faceOffsets.any { it<=.10*scale } ||
                faceOffsets.count { it>.35*scale }<2) continue
            val complete = profileArmReentryEnd(first,last,end,at)
            if (complete != null && index < end + 2) return first.frame to complete.frame
            if (index < end) return first.frame to last.frame
        }
    }
    return null
}

private fun incompleteArmReentry(profile: DistantProfile): Boolean {
    val screen = checkNotNull(profile.frame.imageLandmarks)
    val near = 31 - profile.farWrist
    return shoulderWidth(screen) > .62 * profile.scale &&
        abs(screen[near].y-screen[near-4].y) < .16 * profile.scale
}

private fun profileArmReentryEnd(first: DistantProfile, partial: DistantProfile, index: Int,
    at: (Int) -> MotionFrame?): DistantProfile? {
    if (!incompleteArmReentry(partial)) return null
    val second = at(index+1)?.let(::distantProfile)?.takeIf(::incompleteArmReentry) ?: return null
    val complete = at(index+2)?.let(::distantProfile) ?: return null
    val witness = at(index+3)?.let(::distantProfile) ?: return null
    val rows = listOf(partial,second,complete,witness)
    if (complete.frame.timestampUs-first.frame.timestampUs > 250_000 ||
        rows.any { it.direction!=first.direction || it.farWrist!=first.farWrist } ||
        rows.zipWithNext().any { (a,b) -> b.frame.timestampUs-a.frame.timestampUs !in 1..44_000L }) return null
    for (pose in listOf(complete,witness)) {
        val screen = checkNotNull(pose.frame.imageLandmarks)
        val near = 31-pose.farWrist
        if (shoulderWidth(screen) > .50*pose.scale || screen[near].y-screen[near-4].y < .55*pose.scale) return null
    }
    val scale = (first.scale+complete.scale)*.5
    if (complete.scale/first.scale !in .73..1.37 || !compatibleProfile(first,complete,scale) ||
        !compatibleTorso(complete.frame,witness.frame)) return null
    return complete
}

private fun shoulderWidth(screen: List<MotionLandmark>) =
    hypot(screen[11].x-screen[12].x,screen[11].y-screen[12].y)

private data class DistantProfile(val frame: MotionFrame, val hips: Vec3, val scale: Double,
    val direction: Int, val farWrist: Int)

private fun distantProfile(frame: MotionFrame): DistantProfile? {
    val screen = frame.imageLandmarks ?: return null
    if (!frame.visibleInSource(0) || !(11..12).all(frame::visibleInSource) || !(23..24).all(frame::visibleInSource)) return null
    val hips = midpoint(screen,23)
    val torso = midpoint(screen,11)-hips
    val scale = torso.length()
    val face = screen[0].x-hips.x
    if (scale !in .047.. .095 || -torso.y<.75*scale || abs(face)<.43*scale) return null
    val far = (15..16).singleOrNull { wrist ->
        screen[wrist].visibility<=.45 && screen[31-wrist].visibility>=.78 && frame.visibleInSource(31-wrist)
    } ?: return null
    return DistantProfile(frame,hips,scale,if (face<0) -1 else 1,far)
}

private fun hasBothWrists(frame: MotionFrame): Boolean = (15..16).all { wrist ->
    frame.visibleInSource(wrist) && (frame.imageLandmarks?.get(wrist)?.visibility ?: 0.0)>=.72
}

private fun compatibleProfile(first: DistantProfile, last: DistantProfile, scale: Double): Boolean {
    if (compatibleTorso(first.frame,last.frame)) return true
    val displacement = last.hips-first.hips
    if (abs(displacement.x)>.85*scale || abs(displacement.y)>.28*scale) return false
    val screen = checkNotNull(last.frame.imageLandmarks)
    // Fit torso shape after removing a bounded horizontal walking displacement.
    val aligned = last.frame.copy(imageLandmarks = screen.map { point -> point.copy(x=point.x-displacement.x) })
    return compatibleTorso(first.frame,aligned)
}

private fun midpoint(points: List<MotionLandmark>, index: Int): Vec3 =
    Vec3((points[index].x+points[index+1].x)*.5,(points[index].y+points[index+1].y)*.5,0.0)

/** A descending side view can move farther than the ordinary torso match permits while observations are missing. */
internal fun corroboratesMovingProfileGap(first: MotionFrame, last: MotionFrame,
    at: (Int) -> MotionFrame?): Boolean {
    if (last.timestampUs-first.timestampUs !in 155_000..225_000) return false
    val firstScreen = first.imageLandmarks ?: return false
    val lastScreen = last.imageLandmarks ?: return false
    if (!first.visibleInSource(0) || !last.visibleInSource(0) ||
        (15..16).any { firstScreen[it].visibility !in .45..<.60 }) return false
    val firstHips = midpoint(firstScreen,23)
    val lastHips = midpoint(lastScreen,23)
    val firstAxis = midpoint(firstScreen,11)-firstHips
    val lastAxis = midpoint(lastScreen,11)-lastHips
    val a = firstAxis.length()
    val b = lastAxis.length()
    val scale = (a+b)*.5
    val direction = if (firstAxis.x<0) -1 else 1
    if (scale !in .085.. .14 || a/b !in .85..1.18 || firstAxis.dot(lastAxis)<.85*a*b ||
        direction*firstAxis.x<.75*a || direction*lastAxis.x<.58*b ||
        direction*(firstScreen[0].x-firstHips.x)<.62*scale || direction*(lastScreen[0].x-lastHips.x)<.40*scale ||
        abs(firstHips.x-lastHips.x)>.23*scale || lastHips.y-firstHips.y !in .35*scale.. .72*scale) return false
    val far = (15..16).singleOrNull { wrist ->
        lastScreen[wrist].visibility<.36 && lastScreen[31-wrist].visibility>.75
    } ?: return false
    val local = (-6..8).mapNotNull(at)
    val gap = local.filter { it.timestampUs in (first.timestampUs+1) until last.timestampUs }
    if (gap.size !in 4..5 || gap.any { it.landmarks!=null } ||
        (listOf(first)+gap+last).zipWithNext().any { (u,v) -> v.timestampUs-u.timestampUs !in 25_000..45_000 }) return false
    val witness = local.firstOrNull { it.timestampUs-last.timestampUs in 25_000..85_000 && it.landmarks!=null } ?: return false
    val screen = witness.imageLandmarks ?: return false
    return screen[far].visibility<.36 && screen[31-far].visibility>.75 &&
        compatibleTorso(last,witness) && (midpoint(screen,23)-lastHips).length()<.23*scale
}
