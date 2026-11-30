package com.upphysical.motion

import kotlin.math.abs
import kotlin.math.hypot

/** Dampen a local depth reversal only when the same leg follows a smooth path in the image.
 * Corrections are symmetric in source time and leave screen positions and visibility intact. */
internal class LegDepthWindow(private val at: (Int) -> MotionFrame?) {
    private val frames = mutableMapOf<Int, MotionFrame?>()
    private val changed = mutableMapOf<Int, Set<Int>>()

    fun correctedBetween(interpolated: Boolean): Set<Int> =
        changed[0].orEmpty() + if (interpolated) changed[1].orEmpty() else emptySet()

    fun applyTo(index: Int, base: MotionFrame?): MotionFrame? {
        val original = base?.landmarks ?: return base
        val corrected = frame(index)?.landmarks ?: return base
        val joints = changed[index] ?: return base
        val result = original.toMutableList()
        joints.forEach { result[it] = corrected[it] }
        return base.copy(landmarks = result)
    }

    private fun frame(index: Int): MotionFrame? = frames.getOrPut(index) {
        val center = at(index) ?: return@getOrPut null
        val points = center.landmarks ?: return@getOrPut center
        val image = center.imageLandmarks ?: return@getOrPut center
        if ((0..1).none { center.visibleInSource(25 + it) }) return@getOrPut center
        val left = at(index - 1) ?: return@getOrPut center
        val right = at(index + 1) ?: return@getOrPut center
        if (center.timestampUs - left.timestampUs !in 1..42_000L || right.timestampUs - center.timestampUs !in 1..42_000L)
            return@getOrPut center
        val before = left.landmarks ?: return@getOrPut center
        val after = right.landmarks ?: return@getOrPut center
        val imageBefore = left.imageLandmarks ?: return@getOrPut center
        val imageAfter = right.imageLandmarks ?: return@getOrPut center
        fun torsoAxis(p: List<MotionLandmark>) = (v(p[11]) + v(p[12]) - v(p[23]) - v(p[24])) * .5
        val bodyLength = torsoAxis(points).length()
        val screenAxis = torsoAxis(image)
        // A low or reclined torso can be strongly foreshortened along its long axis.
        val screenLength = maxOf(hypot(screenAxis.x, screenAxis.y),
            hypot(image[11].x - image[12].x, image[11].y - image[12].y),
            hypot(image[23].x - image[24].x, image[23].y - image[24].y))
        if (bodyLength !in .16.. .9 || screenLength < .035) return@getOrPut center
        val t = (center.timestampUs - left.timestampUs).toDouble() / (right.timestampUs - left.timestampUs)
        val output = points.toMutableList()
        val joints = mutableSetOf<Int>()
        var matchingTorso: Boolean? = null

        fun damp(joint: Int, chain: List<Int>, affected: List<Int>, motionJoints: List<Int> = chain) {
            if (chain.any { !left.visibleInSource(it) || !center.visibleInSource(it) || !right.visibleInSource(it) }) return
            val z = points[joint].z
            val lz = before[joint].z
            val rz = after[joint].z
            if ((z - lz) * (z - rz) <= 0.0) return
            val reversal = minOf(abs(z - lz), abs(z - rz))
            val depthSupport = ramp(reversal, .012, .045) * (1 - ramp(abs(lz - rz), .04, .15))
            if (depthSupport == 0.0) return
            fun imageResidual(id: Int): Double {
                val expected = v(imageBefore[id]) * (1 - t) + v(imageAfter[id]) * t
                return hypot(image[id].x - expected.x, image[id].y - expected.y) / screenLength
            }
            val residual = motionJoints.maxOf(::imageResidual)
            val travel = motionJoints.maxOf { id ->
                hypot(imageBefore[id].x - imageAfter[id].x, imageBefore[id].y - imageAfter[id].y) / screenLength
            }
            val support = depthSupport * (1 - ramp(residual, .025, .16)) * (1 - ramp(travel, .12, .30))
            val cap = minOf(.08, bodyLength * .17)
            val shift = ((lz + t * (rz - lz) - z) * .88 * support).coerceIn(-cap, cap)
            if (abs(shift) < .001) return
            if (matchingTorso == null) matchingTorso = compatibleTorso(left, center) &&
                compatibleTorso(center, right) && compatibleTorso(left, right)
            if (matchingTorso != true) return
            affected.forEach { id -> output[id] = points[id].copy(z = points[id].z + shift) }
            joints += affected
        }

        for (side in 0..1) {
            val hip = 23 + side
            val knee = 25 + side
            val shoe = listOf(27 + side, 29 + side, 31 + side)
            damp(knee, listOf(hip, knee, shoe.first()), listOf(knee))
            // Translation preserves the shoe angle. Heel/toe image motion can be
            // real rotation around a steady ankle, so judge movement at the ankle and knee.
            damp(shoe.first(), listOf(knee) + shoe, shoe, motionJoints = listOf(knee, shoe.first()))
        }
        if (joints.isEmpty()) center else center.copy(landmarks = output).also { changed[index] = joints }
    }

    private fun v(p: MotionLandmark) = Vec3(p.x, p.y, p.z)

    private fun ramp(value: Double, start: Double, end: Double): Double {
        val fraction = ((value - start) / (end - start)).coerceIn(0.0, 1.0)
        return fraction * fraction * (3 - 2 * fraction)
    }
}
