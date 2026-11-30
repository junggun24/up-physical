package com.upphysical.motion

private val sidePairs = listOf(1 to 4, 2 to 5, 3 to 6, 7 to 8, 9 to 10) +
    (11..31 step 2).map { it to it+1 }

/** A two-row exchange of hips, shoulders and hands can occur even when the nose stays on the same trajectory. */
internal fun reconcileDistantBodyLabels(center: MotionFrame, index: Int,
    at: (Int) -> MotionFrame?): MotionFrame {
    val image = center.imageLandmarks ?: return center
    if (bodyAxis(image).length() !in .038.. .085 || !center.visibleInSource(0)) return center
    for (start in index-2 until index) {
        val rows = (start..start+3).mapNotNull(at)
        if (rows.size != 4 || rows.zipWithNext().any { (a,b) -> b.timestampUs-a.timestampUs !in 1..42_000L }) continue
        val (left, first, second, right) = rows
        val a = left.imageLandmarks ?: continue
        val b = right.imageLandmarks ?: continue
        val axisA = bodyAxis(a)
        val axisB = bodyAxis(b)
        val heightA = axisA.length()
        val heightB = axisB.length()
        val scale = (heightA+heightB) * .5
        val ids = listOf(11,15,23)
        if (scale !in .038.. .085 || heightB/heightA !in .72..1.38 ||
            axisA.dot(axisB) < .75*heightA*heightB || (midpoint(a,23)-midpoint(b,23)).length() > .65*scale ||
            listOf(left,right).any { endpoint ->
                !endpoint.visibleInSource(0) || ids.any { !endpoint.visibleInSource(it) || !endpoint.visibleInSource(it+1) }
            }) continue

        fun exchanged(row: MotionFrame): Boolean {
            val screen = row.imageLandmarks ?: return false
            if (!row.visibleInSource(0)) return false
            val t = (row.timestampUs-left.timestampUs).toDouble()/(right.timestampUs-left.timestampUs)
            fun expected(id: Int) = planar(a[id])*(1-t)+planar(b[id])*t
            if ((planar(screen[0])-expected(0)).length() > .22*scale) return false
            for (id in ids) {
                if (minOf(screen[id].visibility,screen[id+1].visibility) < .30) return false
                val directLeft = expected(id)
                val directRight = expected(id+1)
                val measuredLeft = planar(screen[id])
                val measuredRight = planar(screen[id+1])
                val direction = directLeft-directRight
                val measuredDirection = measuredLeft-measuredRight
                if (direction.length() < .36*scale || direction.dot(measuredDirection) >= 0) return false
                val switchedLeft = (directLeft-measuredRight).length()
                val switchedRight = (directRight-measuredLeft).length()
                val direct = (directLeft-measuredLeft).length()+(directRight-measuredRight).length()
                if (maxOf(switchedLeft,switchedRight) > .56*scale || switchedLeft+switchedRight > .66*direct) return false
            }
            return true
        }
        if (exchanged(first) && exchanged(second)) {
            val world = center.landmarks ?: return center
            return center.copy(landmarks = swapBodySides(world), imageLandmarks = swapBodySides(image))
        }
    }
    return center
}

/**
 * A simultaneous switch of ears, shoulders and hips can momentarily turn an upright
 * avatar by half a revolution. A real turn passes through a narrow shoulder projection.
 */
internal fun reconcileUprightBodyLabels(center: MotionFrame, index: Int, at: (Int) -> MotionFrame?): MotionFrame {
    val current = facingSample(center) ?: return center
    val ear = planar(current.image[7]) - planar(current.image[8])
    if (ear.x * current.order < .012 * current.scale) return center

    fun anchor(step: Int): Pair<Int, FacingSample>? {
        var previous = current
        for (offset in 1..(MAX_POSE_ANALYSIS_FPS * 145 / 1000 + 1)) {
            val candidate = index + offset * step
            val next = at(candidate)?.let(::facingSample) ?: return null
            if (kotlin.math.abs(next.frame.timestampUs - center.timestampUs) > 145_000 ||
                !neighboringBody(previous, next)) return null
            if (next.order != current.order) return candidate to next
            previous = next
        }
        return null
    }

    val (beforeIndex, before) = anchor(-1) ?: return center
    val (afterIndex, after) = anchor(1) ?: return center
    val interval = after.frame.timestampUs - before.frame.timestampUs
    if (interval !in 1..190_000L) return center
    fun corroborates(anchor: FacingSample, frame: MotionFrame?): Boolean = frame?.let(::facingSample)?.let {
        it.order == anchor.order && neighboringBody(anchor, it)
    } ?: false
    if (!corroborates(before, at(beforeIndex - 1)) && !corroborates(after, at(afterIndex + 1))) return center

    val fraction = (center.timestampUs - before.frame.timestampUs).toDouble() / interval
    val world = swapBodySides(current.world)
    fun withPosition(point: MotionLandmark, p: Vec3) = point.copy(x = p.x, y = -p.y, z = -p.z)
    // Swapped detections sometimes collapse the hip axis as well. Recover only
    // the affected bilateral axis while retaining the measured pair's center.
    for (joint in listOf(7, 11, 23)) {
        val from = before.world[joint].graphicsPosition() - before.world[joint + 1].graphicsPosition()
        val to = after.world[joint].graphicsPosition() - after.world[joint + 1].graphicsPosition()
        val target = from * (1 - fraction) + to * fraction
        val left = world[joint].graphicsPosition()
        val right = world[joint + 1].graphicsPosition()
        val observed = left - right
        if (target.length() < .06 || (observed.length() / target.length() in .75..1.45 &&
                observed.dot(target) >= .88 * observed.length() * target.length())) continue
        val middle = (left + right) * .5
        world[joint] = withPosition(world[joint], middle + target * .5)
        world[joint + 1] = withPosition(world[joint + 1], middle - target * .5)
    }
    fun ears(points: List<MotionLandmark>) = (points[7].graphicsPosition() + points[8].graphicsPosition()) * .5
    fun face(points: List<MotionLandmark>) = points[0].graphicsPosition() - ears(points)
    val front = face(before.world)
    val back = face(after.world)
    val observedFace = face(world)
    if (minOf(front.length(), back.length()) >= .035 && front.dot(back) > .5 * front.length() * back.length()) {
        val reference = front * (1 - fraction) + back * fraction
        // The mislabeled detections can also put the nose behind both ears.
        // Preserve the 2D nose observation and restore the contradicted 3D direction.
        if (observedFace.dot(reference) < 0) world[0] = withPosition(world[0], ears(world) + reference)
    }
    return center.copy(landmarks = world, imageLandmarks = swapBodySides(current.image))
}

private data class FacingSample(
    val frame: MotionFrame, val world: List<MotionLandmark>, val image: List<MotionLandmark>,
    val scale: Double, val order: Int,
)

private val facingJoints = listOf(0, 7, 8, 11, 12, 23, 24)

private fun facingSample(frame: MotionFrame): FacingSample? {
    val image = frame.imageLandmarks ?: return null
    val world = frame.landmarks ?: return null
    if (facingJoints.any { !frame.visibleInSource(it) }) return null
    val axis = bodyAxis(image)
    val scale = axis.length()
    if (scale < .085 || axis.y > -.80 * scale) return null
    val shoulder = image[11].x - image[12].x
    val order = if (shoulder > 0) 1 else -1
    if (kotlin.math.abs(shoulder) < .22 * scale ||
        order * (image[23].x - image[24].x) < .055 * scale ||
        order * (world[11].x - world[12].x) < .08) return null
    return FacingSample(frame, world, image, scale, order)
}

private fun neighboringBody(a: FacingSample, b: FacingSample): Boolean {
    if (kotlin.math.abs(a.frame.timestampUs - b.frame.timestampUs) !in 1..45_000L || b.scale / a.scale !in .74..1.35) return false
    val travel = .24 * minOf(a.scale, b.scale)
    return (midpoint(a.image, 23) - midpoint(b.image, 23)).length() <= travel &&
        (planar(a.image[0]) - planar(b.image[0])).length() <= travel
}

private fun swapBodySides(points: List<MotionLandmark>) = points.toMutableList().apply {
    for ((left,right) in sidePairs) {
        this[left] = points[right]
        this[right] = points[left]
    }
}

private fun planar(point: MotionLandmark) = Vec3(point.x,point.y,0.0)

private fun midpoint(points: List<MotionLandmark>, id: Int) = (planar(points[id])+planar(points[id+1]))*.5

private fun bodyAxis(points: List<MotionLandmark>) = midpoint(points,11)-midpoint(points,23)
