package com.upphysical.motion

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt

/** Repair an isolated arm-depth mirror or spread a corroborated depth jump across its observed transition. */
internal class ArmDepthWindow(private val at: (Int) -> MotionFrame?) {
    private val changed = mutableMapOf<Int, MutableSet<Int>>()

    fun correctedBetween(interpolated: Boolean): Set<Int> {
        val first = changed[0].orEmpty()
        return if (interpolated) first + changed[1].orEmpty() else first
    }

    fun frame(index: Int): MotionFrame? {
        val center = at(index) ?: return null
        val points = center.landmarks ?: return center
        var result: MutableList<MotionLandmark>? = null
        for (shoulder in 11..12) {
            val bounds = repairBounds(index, center, shoulder) ?: depthHandoff(index, center, shoulder)
                ?: compressedDepthBounds(index, center, shoulder) ?: projectedMotionDepthPeak(index,center,shoulder)
                ?: depthSignRunBeforeMiss(index,center,shoulder)
            val elbow = shoulder + 2
            val wrist = shoulder + 4
            val depths = bounds?.let { (left,right) ->
                val t = fraction(center,left,right)
                fun blend(joint: Int) = depth(left,joint,shoulder)*(1-t) + depth(right,joint,shoulder)*t
                blend(elbow) to blend(wrist)
            } ?: quietProfileDepth(index,center,shoulder) ?: continue
            val out = result ?: points.toMutableList().also { result = it }
            out[elbow] = points[elbow].copy(z=points[shoulder].z+depths.first)
            out[wrist] = points[wrist].copy(z=points[shoulder].z+depths.second)
            val wristShift = out[wrist].z - points[wrist].z
            for (finger in wrist + 2..wrist + 6 step 2) out[finger] = points[finger].copy(z = points[finger].z + wristShift)
            changed.getOrPut(index) { mutableSetOf() }.addAll(listOf(elbow, wrist))
        }
        return result?.let { center.copy(landmarks = it) } ?: center
    }

    /** Two dubious depths can be bounded by a measured arm whose direction survives a single miss. */
    private fun depthSignRunBeforeMiss(index: Int, center: MotionFrame, shoulder: Int): Pair<MotionFrame,MotionFrame>? {
        if (!armVisible(center,shoulder) || center.visibleInSource(27-shoulder)) return null
        val elbow = shoulder+2
        val wrist = shoulder+4
        for (start in index-2 until index) {
            val first = at(start)?.takeIf { armVisible(it,shoulder) } ?: continue
            val last = at(start+3)?.takeIf { armVisible(it,shoulder) } ?: continue
            val miss = at(start+4) ?: continue
            val witness = at(start+5)?.takeIf { armVisible(it,shoulder) } ?: continue
            if (miss.landmarks!=null || !compatibleTorso(first,last) || !compatibleTorso(last,witness)) continue
            val middle = (start+1..start+2).mapNotNull(at)
            if (middle.size!=2 || (listOf(first)+middle+listOf(last,miss,witness))
                    .zipWithNext().any { (a,b) -> b.timestampUs-a.timestampUs !in 1..24_000L }) continue
            val scale = projected(first,shoulder+12,shoulder).length()
            if (scale !in .10.. .21) continue
            val firstDepth = depth(first,wrist,shoulder)
            val direction = if (firstDepth<0) -1.0 else 1.0
            if (abs(firstDepth)<.072 || listOf(last,witness).any { row ->
                    direction*depth(row,wrist,shoulder)<.17 || direction*depth(row,wrist,elbow)<.055
                }) continue
            if (listOf(elbow,wrist).any {
                    (projected(last,it,shoulder)-projected(witness,it,shoulder)).length()>.14*scale
                }) continue
            val agrees = middle.all { row ->
                if (!armVisible(row,shoulder) || row.visibleInSource(27-shoulder) ||
                    direction*depth(row,wrist,shoulder)>-.060) return@all false
                val t = fraction(row,first,last)
                listOf(elbow,wrist).all { joint ->
                    val expected = projected(first,joint,shoulder)*(1-t)+projected(last,joint,shoulder)*t
                    (projected(row,joint,shoulder)-expected).length()<=.21*scale
                }
            }
            if (agrees) return first to last
        }
        return null
    }

    /** Preserve a fast, nearly linear screen trajectory while fixing a one-sample depth overshoot. */
    private fun projectedMotionDepthPeak(index: Int,center: MotionFrame,shoulder: Int): Pair<MotionFrame,MotionFrame>? {
        if (!armVisible(center,shoulder)) return null
        val left = at(index-1)?.takeIf { armVisible(it,shoulder) } ?: return null
        val right = at(index+1)?.takeIf { armVisible(it,shoulder) } ?: return null
        val previousStep = center.timestampUs-left.timestampUs
        val nextStep = right.timestampUs-center.timestampUs
        if (previousStep !in 1..42_000 || nextStep !in 1..42_000 ||
            !compatibleTorso(left,center) || !compatibleTorso(center,right) || !compatibleTorso(left,right)) return null
        val scale = projected(center,shoulder+12,shoulder).length()
        if (scale !in .04.. .22) return null
        val t = fraction(center,left,right)
        val elbow = shoulder+2
        val wrist = shoulder+4
        val travel = (projected(right,wrist,shoulder)-projected(left,wrist,shoulder)).length()/scale
        val farHidden = !center.visibleInSource(27-shoulder)
        val fastReach = scale >= .08 && farHidden && previousStep<=24_000 && nextStep<=24_000 && travel in .30.. .72
        val foreshortened = scale >= .08 && farHidden && travel in .10.. .30 &&
            projected(center,wrist,shoulder).length() < .36*scale &&
            projected(center,wrist,elbow).length() < .20*scale
        val distantExtension = scale < .08 && travel <= .24 &&
            listOf(left,center,right).all { projected(it,wrist,elbow).length() >= .25*scale }
        if (!fastReach && !foreshortened && !distantExtension) return null
        for (joint in listOf(elbow,wrist)) {
            val from = projected(left,joint,shoulder)
            val to = projected(right,joint,shoulder)
            val tolerance = when {
                fastReach -> .11
                distantExtension && joint==elbow -> .20
                distantExtension -> .15
                joint==wrist -> .08
                else -> .17
            }
            if ((projected(center,joint,shoulder)-(from*(1-t)+to*t)).length() > tolerance*scale) return null
        }
        val elbowDepth = depth(center,elbow,shoulder)
        val wristDepth = depth(center,wrist,shoulder)
        val elbowBounds = listOf(depth(left,elbow,shoulder),depth(right,elbow,shoulder))
        val wristBounds = listOf(depth(left,wrist,shoulder),depth(right,wrist,shoulder))
        if (distantExtension && (wristBounds[0]*wristBounds[1] <= 0 ||
            abs(wristBounds[0]-wristBounds[1]) > .06 || wristDepth*wristBounds[0] >= 0)) return null
        val upperLimit = if (fastReach) .035 else if (distantExtension) .11 else .085
        val wristLimit = if (fastReach) .11 else if (distantExtension) .30 else .20
        val behind = elbowDepth < elbowBounds.min()-upperLimit && wristDepth < wristBounds.min()-wristLimit
        val ahead = elbowDepth > elbowBounds.max()+upperLimit && wristDepth > wristBounds.max()+wristLimit
        return if (behind || ahead) left to right else null
    }

    /** A foreshortened, screen-stationary arm can alternate depth solutions while the far arm is hidden. */
    private fun quietProfileDepth(index: Int, center: MotionFrame, shoulder: Int): Pair<Double,Double>? {
        if (!armVisible(center,shoulder)) return null
        val farWrist = 27-shoulder
        val elbow = shoulder+2
        val wrist = shoulder+4
        val scale = projected(center,shoulder+12,shoulder).length()
        if (scale < .035 || projected(center,11,12).length() > .24*scale ||
            projected(center,wrist,shoulder).length() > .27*scale ||
            projected(center,elbow,shoulder).length() > .48*scale) return null
        val rows = (index-2..index+2).map { at(it) ?: return null }
        val limits = rows.last().timestampUs-rows.first().timestampUs
        if (limits !in 1..168_000L || rows.zipWithNext().any { (a,b) -> b.timestampUs-a.timestampUs !in 1..42_000L }) return null
        if (rows.any { row -> !armVisible(row,shoulder) || !compatibleTorso(center,row) ||
                row.imageLandmarks!![farWrist].visibility > .18 || row.imageLandmarks[farWrist-2].visibility > .22 ||
                (projected(row,wrist,shoulder)-projected(center,wrist,shoulder)).length() > .065*scale ||
                (projected(row,elbow,shoulder)-projected(center,elbow,shoulder)).length() > .10*scale }) return null
        val weights = rows.map { 1.0-abs(it.timestampUs-center.timestampUs)/115_000.0 }
        fun depthMean(joint: Int) = rows.indices.sumOf { i -> weights[i]*depth(rows[i],joint,shoulder) } / weights.sum()
        val a = depthMean(elbow)
        val b = depthMean(wrist)
        return (a to b).takeIf { maxOf(abs(a-depth(center,elbow,shoulder)),abs(b-depth(center,wrist,shoulder))) >= .009 }
    }

    private fun compressedDepthBounds(index: Int, center: MotionFrame, shoulder: Int): Pair<MotionFrame, MotionFrame>? {
        if (!armVisible(center, shoulder)) return null
        val left = at(index - 1)?.takeIf { armVisible(it, shoulder) } ?: return null
        val right = at(index + 1)?.takeIf { armVisible(it, shoulder) } ?: return null
        if (center.timestampUs-left.timestampUs !in 1..42_000L || right.timestampUs-center.timestampUs !in 1..42_000L ||
            !compatibleTorso(left,center) || !compatibleTorso(center,right) || !compatibleTorso(left,right)) return null
        fun point(frame: MotionFrame, joint: Int) = frame.landmarks!![joint].let { Vec3(it.x,it.y,it.z) }
        val body = (point(center,shoulder+12)-point(center,shoulder)).length()
        val scale = projected(center,shoulder+12,shoulder).length()
        if (body < .15 || scale < .035) return null
        val t = fraction(center,left,right)
        for (joint in intArrayOf(shoulder+2,shoulder+4)) {
            val z0 = depth(left,joint,shoulder)
            val z1 = depth(right,joint,shoulder)
            val expected = z0+(z1-z0)*t
            val measured = depth(center,joint,shoulder)
            val threshold = if (joint==shoulder+2) .10 else .24
            if (z0*z1 <= 0 || measured*expected <= 0 || abs(z1-z0) > .13*body ||
                abs(expected)-abs(measured) < threshold*body) return null
            val from = projected(left,joint,shoulder)
            val to = projected(right,joint,shoulder)
            if ((to-from).length() > .22*scale ||
                (projected(center,joint,shoulder)-(from+(to-from)*t)).length() > .09*scale) return null
            fun length(frame: MotionFrame) = (point(frame,joint)-point(frame,joint-2)).length()
            if (length(center) > .94*minOf(length(left),length(right))) return null
        }
        return left to right
    }

    private fun depthHandoff(index: Int, center: MotionFrame, shoulder: Int): Pair<MotionFrame, MotionFrame>? {
        if (!armVisible(center, shoulder)) return null
        val torso = checkNotNull(center.imageLandmarks)
        val imageScale = hypot(torso[shoulder].x - torso[shoulder + 12].x, torso[shoulder].y - torso[shoulder + 12].y)
        if (imageScale < .035 || hypot(torso[11].x - torso[12].x, torso[11].y - torso[12].y) > .35 * imageScale) return null
        val farWrist = 27 - shoulder
        val elbow = shoulder + 2
        val wrist = shoulder + 4
        for (edge in index - 1..index + 2) {
            val before = at(edge - 1)?.takeIf { armVisible(it, shoulder) } ?: continue
            val after = at(edge)?.takeIf { armVisible(it, shoulder) } ?: continue
            val oldVisibility = before.imageLandmarks!![farWrist].visibility
            val newVisibility = after.imageLandmarks!![farWrist].visibility
            if (minOf(oldVisibility, newVisibility) > .25 || maxOf(oldVisibility, newVisibility) < .65) continue
            val oldUpper = depth(before, elbow, shoulder)
            val oldLower = depth(before, wrist, elbow)
            val newUpper = depth(after, elbow, shoulder)
            val newLower = depth(after, wrist, elbow)
            if (oldUpper * newUpper >= 0 || oldLower * newLower >= 0 || oldUpper * oldLower <= 0) continue
            val p = checkNotNull(before.landmarks)
            val body = Vec3(p[shoulder].x - p[shoulder + 12].x, p[shoulder].y - p[shoulder + 12].y,
                p[shoulder].z - p[shoulder + 12].z).length()
            if (body < .15 || abs(newUpper - oldUpper) < .22 * body || abs(newLower - oldLower) < .30 * body) continue
            if (listOf(elbow, wrist).any { (projected(after, it, shoulder) - projected(before, it, shoulder)).length() > .14 * imageScale }) continue

            val window = (edge - 3..edge + 2).mapNotNull(at)
            if (window.size != 6 || window.last().timestampUs - window.first().timestampUs !in 1..210_000L ||
                window.zipWithNext().any { (a,b) -> b.timestampUs - a.timestampUs !in 1..42_000L }) continue
            val first = window.first()
            val last = window.last()
            if (window.any { !armVisible(it, shoulder) || !compatibleTorso(first, it) } ||
                listOf(elbow, wrist).any { joint -> window.any { frame ->
                    val a = projected(first, joint, shoulder)
                    val b = projected(last, joint, shoulder)
                    (projected(frame, joint, shoulder) - (a + (b - a) * fraction(frame, first, last))).length() > .18 * imageScale
                } }) continue
            return first to last
        }
        return null
    }

    private fun projected(frame: MotionFrame, joint: Int, shoulder: Int): Vec3 = frame.imageLandmarks!!.let {
        Vec3(it[joint].x - it[shoulder].x, it[joint].y - it[shoulder].y, 0.0)
    }

    private fun repairBounds(index: Int, center: MotionFrame, shoulder: Int): Pair<MotionFrame, MotionFrame>? {
        if (!armVisible(center, shoulder)) return null
        val before = at(index - 1) ?: return null
        val after = at(index + 1) ?: return null
        fun opposite(frame: MotionFrame): Boolean {
            if (!armVisible(frame, shoulder)) return false
            return depth(frame, shoulder + 2, shoulder) * depth(center, shoulder + 2, shoulder) < 0 &&
                depth(frame, shoulder + 4, shoulder + 2) * depth(center, shoulder + 4, shoulder + 2) < 0
        }
        val reversedBefore = opposite(before)
        val reversedAfter = opposite(after)
        if (!reversedBefore && !reversedAfter) return null
        val left = if (reversedBefore) before else at(index - 2) ?: return null
        val right = if (reversedAfter) after else at(index + 2) ?: return null
        if (right.timestampUs - left.timestampUs !in 1..65_000 || !opposite(left) || !opposite(right)) return null
        if (!compatibleTorso(left, right)) return null
        val hip = shoulder + 12
        val w = checkNotNull(left.landmarks)
        val s = checkNotNull(left.imageLandmarks)
        val dx = w[hip].x - w[shoulder].x
        val dy = w[hip].y - w[shoulder].y
        val dz = w[hip].z - w[shoulder].z
        val body = sqrt(dx * dx + dy * dy + dz * dz)
        val imageBody = hypot(s[hip].x - s[shoulder].x, s[hip].y - s[shoulder].y)
        if (body < .15 || imageBody < .035) return null
        for (bound in listOf(left, right)) {
            if (abs(depth(bound, shoulder + 2, shoulder)) < .14 * body ||
                abs(depth(bound, shoulder + 4, shoulder + 2)) < .07 * body) return null
        }
        val direction = if (depth(left, shoulder + 2, shoulder) > 0) 1 else -1
        // Require both bounding links to point into the same half-space (arm toward/away from camera).
        if (direction * depth(left, shoulder + 4, shoulder + 2) <= 0) return null
        fun suspicious(frame: MotionFrame): Boolean {
            if (!armVisible(frame, shoulder) || !compatibleTorso(left, frame) || !compatibleTorso(frame, right)) return false
            if (direction * depth(frame, shoulder + 2, shoulder) >= 0 ||
                direction * depth(frame, shoulder + 4, shoulder + 2) >= 0 ||
                direction * depth(frame, shoulder + 4, shoulder) > -.20 * body) return false
            val image = checkNotNull(frame.imageLandmarks)
            val end = checkNotNull(right.imageLandmarks)
            val t = fraction(frame, left, right)
            if (t !in 0.0..1.0) return false
            for (joint in intArrayOf(shoulder + 2, shoulder + 4)) {
                val ex = s[joint].x - s[shoulder].x
                val ey = s[joint].y - s[shoulder].y
                val predictedX = ex + t * (end[joint].x - end[shoulder].x - ex)
                val predictedY = ey + t * (end[joint].y - end[shoulder].y - ey)
                if (hypot(image[joint].x - image[shoulder].x - predictedX,
                        image[joint].y - image[shoulder].y - predictedY) > .16 * imageBody) return false
            }
            return true
        }
        if (!suspicious(center) || !reversedBefore && !suspicious(before) || !reversedAfter && !suspicious(after)) return null
        return left to right
    }

    private fun fraction(center: MotionFrame, left: MotionFrame, right: MotionFrame) =
        (center.timestampUs - left.timestampUs).toDouble() / (right.timestampUs - left.timestampUs)

    private fun depth(frame: MotionFrame, child: Int, parent: Int) = frame.landmarks!!.let { it[child].z - it[parent].z }

    private fun armVisible(frame: MotionFrame, shoulder: Int): Boolean {
        val world = frame.landmarks ?: return false
        val image = frame.imageLandmarks ?: return false
        for (i in intArrayOf(shoulder, shoulder + 2, shoulder + 4, shoulder + 12)) {
            if (minOf(world[i].visibility, image[i].visibility) < .6 ||
                image[i].x !in 0.0..1.0 || image[i].y !in 0.0..1.0) return false
        }
        return true
    }
}
