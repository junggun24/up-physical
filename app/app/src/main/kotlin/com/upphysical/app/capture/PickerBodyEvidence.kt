package com.upphysical.app.capture

import com.upphysical.app.pose.PersonTarget
import com.upphysical.app.pose.corroboratesOneBody
import com.upphysical.app.pose.nestedPosePair
import com.upphysical.motion.MotionLandmark
import kotlin.math.abs
import kotlin.math.hypot

/** Resolve a nested pose only when a focused view of the same pixels independently finds one body. */
internal fun verifiedPickerDuplicate(candidates: List<PersonTarget>, poses: List<List<MotionLandmark>?>,
    observe: (PersonTarget) -> List<MotionLandmark>?): PersonTarget? {
    val (full, partial) = nestedPosePair(candidates) ?: return null
    val fullPose = poses.getOrNull(candidates.indexOf(full))?.takeIf { it.size == 33 } ?: return null
    val partialPose = poses.getOrNull(candidates.indexOf(partial))?.takeIf { it.size == 33 } ?: return null
    val focused = observe(full)?.takeIf { it.size == 33 } ?: return null
    if (corroboratesOneBody(full, fullPose, listOf(fullPose, partialPose), focused)) return full

    val torso = full.torso ?: return null
    val head = partialPose[0]
    if (head.visibility < .60 || listOf(11, 12, 23, 24).any { fullPose[it].visibility < .60 }) return null
    val shoulderX = (fullPose[11].x + fullPose[12].x) / 2
    val shoulderY = (fullPose[11].y + fullPose[12].y) / 2
    val axisX = ((fullPose[23].x + fullPose[24].x) / 2 - shoulderX) / torso.spanX
    val axisY = ((fullPose[23].y + fullPose[24].y) / 2 - shoulderY) / torso.spanY
    val length = hypot(axisX, axisY)
    if (length < .40) return null
    val x = (head.x - shoulderX) / torso.spanX
    val y = (head.y - shoulderY) / torso.spanY
    // A truncated pose can assign the upper body to the same person's shoulder and chest.
    val axial = (x * axisX + y * axisY) / (length * length)
    if (axial !in 0.0..0.85 || abs(x * axisY - y * axisX) / length > .80) return null

    fun distance(a: MotionLandmark, b: MotionLandmark) = hypot((a.x - b.x) / torso.spanX, (a.y - b.y) / torso.spanY)
    fun groupError(pose: List<MotionLandmark>, joints: IntRange): Double? {
        val a = joints.map { focused[it] }.filter { it.visibility >= .60 }
        val b = joints.map { pose[it] }.filter { it.visibility >= .60 }
        if (a.isEmpty() || b.isEmpty()) return null
        return maxOf(a.maxOf { p -> b.minOf { q -> distance(p, q) } }, b.maxOf { q -> a.minOf { p -> distance(p, q) } })
    }
    fun agrees(pose: List<MotionLandmark>, joints: IntRange, tolerance: Double) =
        groupError(pose, joints)?.let { it <= tolerance } == true
    fun disagrees(pose: List<MotionLandmark>, joints: IntRange, tolerance: Double) =
        groupError(pose, joints)?.let { it >= tolerance } == true

    val fullAgrees = agrees(fullPose, 0..0, .55) && agrees(fullPose, 11..12, .55) && agrees(fullPose, 23..24, .55) &&
        agrees(fullPose, 25..26, .55) && agrees(fullPose, 27..28, .65)
    // Both legs must be present in the secondary estimate and map to the very same pixels.
    val partialAgrees = (25..28).all { partialPose[it].visibility >= .60 && focused[it].visibility >= .60 } &&
        agrees(partialPose, 25..26, .50) && agrees(partialPose, 27..28, .45)
    val displacedUpperBody = disagrees(partialPose, 0..0, .90) && disagrees(partialPose, 11..12, .65)
    return full.takeIf { fullAgrees && partialAgrees && displacedUpperBody }
}
