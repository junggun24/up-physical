package com.upphysical.motion

import kotlin.math.hypot

/** Query-local cache for display-only arm repairs. No estimate crosses a gap. */
internal class ArmLabelWindow(private val at: (Int) -> MotionFrame?) {
    private val frames = mutableMapOf<Int, MotionFrame?>()
    private val repaired = mutableMapOf<Int, Set<Int>>()
    private val observations = mutableMapOf<Int, MotionFrame?>()

    private fun raw(index: Int): MotionFrame? = if (index in observations) observations[index] else
        at(index).also { observations[index] = it }

    fun repairedBetween(interpolated: Boolean): Set<Int> =
        if (interpolated) repaired[0].orEmpty() + repaired[1].orEmpty() else repaired[0].orEmpty()

    fun frame(index: Int): MotionFrame? = frames.getOrPut(index) {
        val center = raw(index) ?: return@getOrPut null
        exchangedArms(center, index)?.let {
            repaired[index] = setOf(13, 14, 15, 16)
            return@getOrPut it
        }
        val crossing = if ((11..16).all(center::visibleInSource)) repairCrossedWrist(center,raw(index-1),raw(index+1)) else null
        val (corrected, joints) = crossing ?: repairProfileFaceAttachment(center, index, ::raw)
            ?: repairProfileArm(center,index,::raw)
            ?: repairInwardArmDuringFold(center,index,::raw) ?: return@getOrPut center
        repaired[index] = joints
        corrected
    }

    private fun exchangedArms(center: MotionFrame, index: Int): MotionFrame? {
        val world = center.landmarks ?: return null
        val middle = center.imageLandmarks ?: return null
        if ((11..16).any { !center.visibleInSource(it) }) return null
        val before = raw(index - 1) ?: return null
        val after = raw(index + 1) ?: return null
        if (center.timestampUs - before.timestampUs !in 1..40_000 || after.timestampUs - center.timestampUs !in 1..40_000)
            return null
        val left = before.imageLandmarks ?: return null
        val right = after.imageLandmarks ?: return null
        val leftWorld = before.landmarks ?: return null
        val rightWorld = after.landmarks ?: return null
        val supportedArm = (0..1).any { side ->
            listOf(11 + side, 13 + side, 15 + side).all { before.visibleInSource(it) && after.visibleInSource(it) }
        }
        if (!supportedArm) return null

        val torsoIds = listOf(11, 12, 23, 24)
        val span = hypot(torsoIds.maxOf { middle[it].x } - torsoIds.minOf { middle[it].x },
            torsoIds.maxOf { middle[it].y } - torsoIds.minOf { middle[it].y })
        if (span < .035) return null
        fun distance(a: MotionLandmark, b: MotionLandmark) = hypot(a.x - b.x, a.y - b.y)
        fun exchanged(id: Int, relativeSeparation: Double): Boolean {
            if (listOf(left, right).any { frame -> (id..id + 1).any { joint ->
                    frame[joint].visibility < .25 || frame[joint].x !in 0.0..1.0 || frame[joint].y !in 0.0..1.0
                } }) return false
            val separation = minOf(distance(left[id], left[id + 1]), distance(middle[id], middle[id + 1]),
                distance(right[id], right[id + 1]))
            if (separation < relativeSeparation * span) return false
            if ((id..id + 1).any { distance(left[it], right[it]) > .35 * separation }) return false
            return listOf(left, right).all { bound ->
                val same = distance(middle[id], bound[id]) + distance(middle[id + 1], bound[id + 1])
                val reversed = distance(middle[id], bound[id + 1]) + distance(middle[id + 1], bound[id])
                reversed < .25 * same
            }
        }
        if (!exchanged(13, .28) || !exchanged(15, .45) || !compatibleTorso(before, after) ||
            !compatibleTorso(before, center) || !compatibleTorso(center, after)) return null

        val t = (center.timestampUs - before.timestampUs).toDouble() / (after.timestampUs - before.timestampUs)
        val points = world.toMutableList()
        for (joint in 13..22) {
            val a = leftWorld[joint]
            val b = rightWorld[joint]
            points[joint] = points[joint].copy(x = a.x + t * (b.x - a.x), y = a.y + t * (b.y - a.y),
                z = a.z + t * (b.z - a.z))
        }
        return center.copy(landmarks = points)
    }
}
