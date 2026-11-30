package com.upphysical.motion

import kotlin.math.abs

/** Reassign measured knees and shoes when two agreeing anchors bracket a brief label exchange. */
fun reconcileMeasuredLegLabels(center: MotionFrame, index: Int, at: (Int) -> MotionFrame?): MotionFrame {
    val current = legLabelPose(center) ?: return center
    fun anchor(direction: Int): Pair<LegLabelPose, LegLabelPose>? {
        var prior = current
        for (step in 1..5) {
            val row = at(index + direction*step)?.let(::legLabelPose) ?: return null
            if (!nearby(prior,row)) return null
            if (row.order != current.order) {
                val witness = at(index + direction*(step+1))?.let(::legLabelPose) ?: return null
                return (row to witness).takeIf { nearby(row,witness) && witness.order == row.order }
            }
            prior = row
        }
        return null
    }
    val (left,leftWitness) = anchor(-1) ?: return center
    val (right,rightWitness) = anchor(1) ?: return center
    val span = right.frame.timestampUs-left.frame.timestampUs
    if (span !in 1..210_000L || left.order != right.order || right.scale/left.scale !in .68..1.47) return center
    val t = (center.timestampUs-left.frame.timestampUs).toDouble()/span
    fun error(side: Int, swapped: Boolean): Double {
        val observed = if (swapped) 1-side else side
        return (27..31 step 2).map { joint ->
            val predicted = left.image[joint+side]*(1-t)+right.image[joint+side]*t
            (current.image[joint+observed]-predicted).length()
        }.sorted()[1]
    }
    val x = error(0,true)
    val y = error(1,true)
    val scale = current.scale
    if (minOf(x,y) > .16*scale || (x+y) > 1.38*scale ||
        (0..1).any { error(it,false)-error(it,true) < .38*scale }) return center
    if ((0..1).any { side -> (left.image[27+side]-leftWitness.image[27+side]).length() > .44*left.scale ||
            (right.image[27+side]-rightWitness.image[27+side]).length() > .44*right.scale }) return center

    fun exchange(points: List<MotionLandmark>) = points.toMutableList().apply {
        for (joint in 25..31 step 2) {
            this[joint] = points[joint+1]
            this[joint+1] = points[joint]
        }
    }
    return center.copy(landmarks=exchange(checkNotNull(center.landmarks)),imageLandmarks=exchange(checkNotNull(center.imageLandmarks)))
}

private data class LegLabelPose(val frame: MotionFrame, val image: List<Vec3>, val pelvis: Vec3, val scale: Double, val order: Int)

private fun legLabelPose(frame: MotionFrame): LegLabelPose? {
    val points = frame.imageLandmarks ?: return null
    if (frame.landmarks == null || (25..32).any { !frame.visibleInSource(it) }) return null
    val image = points.map { Vec3(it.x,it.y,0.0) }
    val pelvis = (image[23]+image[24])*.5
    val body = pelvis-(image[11]+image[12])*.5
    val scale = body.length()
    val dx = image[27].x-image[28].x
    if (scale < .045 || body.y < .43*scale || abs(dx) < .52*scale) return null
    return LegLabelPose(frame,image,pelvis,scale,if (dx>0) 1 else -1)
}

private fun nearby(a: LegLabelPose,b: LegLabelPose) = abs(a.frame.timestampUs-b.frame.timestampUs) in 1..42_000L &&
    b.scale/a.scale in .68..1.47 && (a.pelvis-b.pelvis).length() < .48*minOf(a.scale,b.scale)
