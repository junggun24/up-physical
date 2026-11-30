package com.upphysical.app.tennis

import kotlin.math.hypot
import kotlin.math.max

@kotlinx.serialization.Serializable
internal data class TennisImpact(val fromUs: Long, val throughUs: Long, val x: Float, val y: Float,
    val flight: Map<Long, FlightPoint> = emptyMap())
internal data class ImpactSample(val us: Long, val ball: EquipmentBox?, val racket: EquipmentBox?)

internal fun estimateTennisImpact(frames: List<TennisSceneFrame>): TennisImpact? {
    val image = frames.firstOrNull()?.image ?: return null
    return impactFromSamples(frames.map { ImpactSample(it.positionUs, it.equipment.ball, it.equipment.racket) },
        image.width, image.height) ?: movingBallImpact(frames)
}

private data class Pixel(val x: Double, val y: Double) {
    operator fun plus(other: Pixel) = Pixel(x + other.x, y + other.y)
    operator fun minus(other: Pixel) = Pixel(x - other.x, y - other.y)
    operator fun times(scale: Double) = Pixel(x * scale, y * scale)
    fun dot(other: Pixel) = x * other.x + y * other.y
    fun length() = hypot(x, y)
}

private data class BallObservation(val us: Long, val center: Pixel, val radius: Double)

private fun ballRun(start: BallObservation, middle: BallObservation, end: BallObservation): Pixel? {
    if (middle.us - start.us !in 1..42_000 || end.us - middle.us !in 1..42_000) return null
    val displacement = end.center - start.center
    if (displacement.length() < max(3.0, start.radius)) return null
    val velocity = displacement * (1.0 / (end.us - start.us))
    val prediction = start.center + velocity * (middle.us - start.us).toDouble()
    if ((middle.center - prediction).length() > max(2.5, middle.radius * .9)) return null
    return velocity
}

/** Intersect the projected incoming and outgoing ball tracks in time. A box overlap alone is insufficient. */
internal fun impactFromSamples(samples: List<ImpactSample>, width: Int, height: Int): TennisImpact? {
    if (width <= 0 || height <= 0 || samples.zipWithNext().any { (a,b) -> a.us >= b.us }) return null
    val balls = samples.mapNotNull { sample ->
        sample.ball?.let { box ->
            val center = Pixel((box.left + box.right) * width * .5, (box.top + box.bottom) * height * .5)
            BallObservation(sample.us, center, max((box.right-box.left)*width, (box.bottom-box.top)*height)*.5)
        }
    }
    val candidates = mutableListOf<TennisImpact>()
    for (six in balls.windowed(6)) {
        val before = six[2]
        val after = six[3]
        val span = after.us - before.us
        if (span !in 1..42_000) continue
        val incoming = ballRun(six[0], six[1], before) ?: continue
        val outgoing = ballRun(after, six[4], six[5]) ?: continue
        val relative = incoming - outgoing
        if (relative.length() < .65 * max(incoming.length(), outgoing.length())) continue
        val separation = before.center - (after.center - outgoing * span.toDouble())
        val meeting = -separation.dot(relative) / relative.dot(relative)
        if (meeting !in 0.0..span.toDouble()) continue
        val a = before.center + incoming * meeting
        val b = after.center + outgoing * (meeting - span)
        val tolerance = max(2.5, (before.radius + after.radius) * .65)
        if ((a-b).length() > tolerance) continue
        val center = (a+b) * .5
        if (samples.none { s ->
            val racket = s.racket
            s.us in before.us..after.us && racket != null &&
                center.x in (racket.left*width-tolerance)..(racket.right*width+tolerance) &&
                center.y in (racket.top*height-tolerance)..(racket.bottom*height+tolerance)
        }) continue
        candidates += TennisImpact(before.us, after.us, (center.x/width).toFloat(), (center.y/height).toFloat())
    }
    // Two plausible changes in a short window do not support a unique marker.
    return candidates.singleOrNull()
}
