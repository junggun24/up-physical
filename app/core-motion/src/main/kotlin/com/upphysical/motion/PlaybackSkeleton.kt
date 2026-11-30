package com.upphysical.motion

import kotlin.math.acos
import kotlin.math.sin

/** Display calibration from reliable observations. Bounded sampling keeps long recordings seekable. */
internal class PlaybackSkeleton(frames: Sequence<MotionFrame>) {
    private val lengths = DoubleArray(33)
    init {
        val samples = Array(33) { mutableListOf<Double>() }
        for (frame in frames) {
            val points = frame.landmarks ?: continue
            for (child in listOf(13, 14, 15, 16, 25, 26, 27, 28)) {
                val parent = child - 2
                if (minOf(points[parent].visibility, points[child].visibility) < .8) continue
                if (frame.imageLandmarks != null && !(frame.visibleInSource(parent) && frame.visibleInSource(child))) continue
                val length = (points[child].graphicsPosition() - points[parent].graphicsPosition()).length()
                if (length in .08.. .80) samples[child].add(length)
            }
        }
        for ((id, values) in samples.withIndex()) {
            if (values.size < 5) continue
            values.sort()
            val median = (values[(values.size - 1) / 2] + values[values.size / 2]) * .5
            if (values.count { it in median * .85..median * 1.15 } * 3 >= values.size * 2) lengths[id] = median
        }
    }

    fun length(id: Int) = lengths[id].takeIf { it > 0 }
}

internal fun calibrationSamples(frames: List<MotionFrame>): Sequence<MotionFrame> {
    val count = minOf(frames.size, 96)
    return (0 until count).asSequence().map { frames[it * frames.lastIndex / maxOf(1, count - 1)] }
}

/** Shortest-arc interpolation of the visible bone direction. Roll is unobservable from two points. */
internal fun swingDirection(a: List<MotionLandmark>, b: List<MotionLandmark>, parent: Int, child: Int, t: Double): Vec3? {
    fun axis(p: List<MotionLandmark>) = Vec3(p[child].x - p[parent].x, p[child].y - p[parent].y,
        p[child].z - p[parent].z).normalized()
    val start = axis(a) ?: return null
    val end = axis(b) ?: return null
    val dot = start.dot(end).coerceIn(-1.0, 1.0)
    if (dot < -.98) return null // The two endpoints cannot resolve the bend plane.
    if (dot > .9995) return (start * (1 - t) + end * t).normalized()
    val angle = acos(dot)
    return (start * sin((1 - t) * angle) + end * sin(t * angle)) * (1 / sin(angle))
}
