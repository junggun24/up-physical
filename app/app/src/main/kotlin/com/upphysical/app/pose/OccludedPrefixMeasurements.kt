package com.upphysical.app.pose

import com.upphysical.motion.MotionLandmark
import kotlin.math.hypot

/** Extend a selected track over adjacent independently measured heads and shoulders. */
internal fun extendOccludedPrefix(
    selected: PersonTarget,
    descending: List<PoseBracketFrame>,
    observations: List<CandidateFrame>,
): List<PoseBracketFrame> {
    if (!selected.needsTorsoOnlyCrop()) return descending
    val first = descending.indexOfLast { it.frame.landmarks != null }
    if (first < 0) return descending
    var references = descending.subList(maxOf(0,first-3),first+1).mapNotNull { row ->
        if (row.frame.landmarks==null) null else row.selected ?: row.candidate
    }
    if (references.isEmpty()) return descending
    val extension = mutableListOf<Pair<Int,PoseObservation>>()
    for (index in first+1 until descending.size) {
        val row = observations[observations.lastIndex-index]
        if (references.none { it.target.anchorUs-row.sourceUs in 1..100_000L }) break
        val match = row.people.filter { candidate -> references.any { previous ->
            val elapsed = previous.target.anchorUs-row.sourceUs
            elapsed in 1..100_000L && matchesVisibleUpperBody(previous,candidate,elapsed)
        } }.singleOrNull() ?: continue
        extension += index to match
        references = listOf(match)
    }
    if (extension.size < 2) return descending
    val result = descending.toMutableList()
    for ((index,measurement) in extension) {
        val row = result[index]
        result[index] = row.copy(frame=measurement.pose.copy(timestampUs=row.frame.timestampUs))
    }
    return result
}

private fun matchesVisibleUpperBody(previous: PoseObservation, current: PoseObservation, elapsedUs: Long): Boolean {
    val a = previous.pose.imageLandmarks ?: return false
    val b = current.pose.imageLandmarks ?: return false
    if (current.pose.landmarks == null) return false
    val priorBody = previous.target.torso ?: return false
    val body = current.target.torso ?: return false
    val xScale = minOf(priorBody.spanX,body.spanX).coerceIn(.028f,.20f)
    val yScale = minOf(priorBody.spanY,body.spanY).coerceIn(.050f,.36f)
    val tolerance = .29 + elapsedUs/260_000.0
    fun visible(point: MotionLandmark) = point.visibility >= .58 && point.x in .01.. .99 && point.y in .01.. .99
    fun follows(i: Int) = visible(a[i]) && visible(b[i]) &&
        hypot((a[i].x-b[i].x)/xScale,(a[i].y-b[i].y)/yScale) <= tolerance
    if (!follows(0)) return false
    val shoulders = (11..12).count(::follows)
    if (shoulders==0) return false
    // Independently tracked ears can corroborate identity while one shoulder turns behind equipment.
    if (follows(7) && follows(8)) {
        fun faceRadius(points: List<MotionLandmark>) = (7..8).maxOf { ear ->
            hypot((points[ear].x-points[0].x)/xScale,(points[ear].y-points[0].y)/yScale)
        }
        val radius = faceRadius(a)
        if (radius >= .06 && faceRadius(b)/radius in .55..1.75) return true
    }
    if (shoulders<2) return false
    fun shoulderSpan(points: List<MotionLandmark>) = hypot(
        (points[11].x-points[12].x)/xScale,(points[11].y-points[12].y)/yScale)
    val priorWidth = shoulderSpan(a)
    val width = shoulderSpan(b)
    if (priorWidth < .16 || width/priorWidth !in .63..1.56) return false
    // A visible ear or elbow gives independent support when the torso color samples hit an occluder.
    return listOf(7,8,13,14).any(::follows)
}
