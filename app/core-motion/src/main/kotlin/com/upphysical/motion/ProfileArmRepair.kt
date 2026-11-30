package com.upphysical.motion

private const val MAX_BRACKET_US = 248_000L
private const val RELEASE_START_US = 120_000L
private const val RELEASE_END_US = 440_000L
private const val REENTRY_END_US = 360_000L

/** Replace a brief label attachment to the face when the same arm is supported near the torso on both sides. */
internal fun repairProfileFaceAttachment(center: MotionFrame, index: Int,
    at: (Int) -> MotionFrame?): Pair<MotionFrame, Set<Int>>? {
    for (side in 0..1) {
        val current = faceAttachmentArm(center, side)?.takeIf { it.atFace } ?: continue
        fun endpoint(from: Int, direction: Int, start: MotionFrame): FaceAttachmentArm? {
            var previous = start
            for (offset in 1..2) {
                val row = at(from + direction * offset) ?: return null
                if (!adjacent(previous, row) || !compatibleTorso(previous, row)) return null
                val arm = faceAttachmentArm(row, side) ?: return null
                if (arm.atTorso) return arm
                if (!arm.atFace) return null
                previous = row
            }
            return null
        }
        val past = endpoint(index, -1, center)
        val future = endpoint(index, 1, center)
        val (left, right) = if (past != null && future != null) {
            past to future
        } else if (past == null) {
            val peer = listOf(index - 2, index + 2).firstOrNull { other ->
                val gap = at((other + index) / 2) ?: return@firstOrNull false
                val row = at(other) ?: return@firstOrNull false
                gap.landmarks == null && adjacent(row, gap) && adjacent(center, gap) &&
                    compatibleTorso(center, row) && faceAttachmentArm(row, side)?.atFace == true
            } ?: continue
            val last = maxOf(index, peer)
            val firstTorso = endpoint(last, 1, at(last) ?: continue) ?: continue
            val witness = (last + 2..last + 4).mapNotNull { offset ->
                at(offset)?.let { faceAttachmentArm(it, side) }
            }.firstOrNull { arm -> arm.atTorso && arm.frame.timestampUs - firstTorso.frame.timestampUs in 1..104_000L }
                ?: continue
            if (!compatibleTorso(firstTorso.frame, witness.frame)) continue
            firstTorso to firstTorso
        } else {
            val reappeared = profileTorsoAfterGap(center, index, side, at) ?: continue
            past to reappeared
        }
        val elapsed = right.frame.timestampUs - left.frame.timestampUs
        if (elapsed !in 0..235_000L) continue
        val t = if (elapsed == 0L) 0.0 else (center.timestampUs - left.frame.timestampUs).toDouble() / elapsed
        val wristY = left.wristY * (1 - t) + right.wristY * t
        val depthWristY = left.worldWristY * (1 - t) + right.worldWristY * t
        if (wristY - current.wristY < .20 || depthWristY - current.worldWristY < .13) continue
        val (frame, joints) = interpolateArm(center, side, left.frame, right.frame, fraction = t)
        val image = checkNotNull(center.imageLandmarks)
        val before = checkNotNull(left.frame.imageLandmarks)
        val after = checkNotNull(right.frame.imageLandmarks)
        val shoulder = 11 + side
        val corrected = image.mapIndexed { joint, point ->
            if (joint !in (13 + side)..(21 + side) step 2) point else {
                val a = before[joint].screenPoint() - before[shoulder].screenPoint()
                val b = after[joint].screenPoint() - after[shoulder].screenPoint()
                val value = image[shoulder].screenPoint() + a * (1 - t) + b * t
                point.copy(x = value.x, y = value.y)
            }
        }
        return frame.copy(imageLandmarks = corrected) to joints
    }
    return null
}

private data class FaceAttachmentArm(val frame: MotionFrame, val wristY: Double, val worldWristY: Double,
    val atFace: Boolean, val atTorso: Boolean)

private fun profileTorsoAfterGap(center: MotionFrame, index: Int, side: Int,
    at: (Int) -> MotionFrame?): FaceAttachmentArm? {
    var previous = center
    for (step in 1..6) {
        val row = at(index + step) ?: return null
        if (!adjacent(previous, row)) return null
        if (row.landmarks == null) {
            previous = row
            continue
        }
        if (step !in 4..6) return null
        val arm = faceAttachmentArm(row, side)?.takeIf { it.atTorso && it.wristY > .40 } ?: return null
        val witness = at(index + step + 1) ?: return null
        if (!adjacent(row, witness) || !compatibleTorso(row, witness) ||
            faceAttachmentArm(witness, side)?.let { it.atTorso && it.wristY > .40 } != true) return null
        val a = checkNotNull(center.imageLandmarks)
        val b = checkNotNull(row.imageLandmarks)
        val scale = torsoProjection(a)
        val hipsTravel = ((b[23].screenPoint() + b[24].screenPoint()) -
            (a[23].screenPoint() + a[24].screenPoint())) * .5
        if (kotlin.math.abs(hipsTravel.x) > .35 * scale || hipsTravel.length() > scale ||
            torsoProjection(b) / scale !in .65..1.25) return null
        return arm
    }
    return null
}

private fun faceAttachmentArm(frame: MotionFrame, side: Int): FaceAttachmentArm? {
    val image = frame.imageLandmarks ?: return null
    val world = frame.landmarks ?: return null
    val shoulder = 11 + side
    val elbow = 13 + side
    val wrist = 15 + side
    if (!frame.visibleInSource(0) || !(shoulder..wrist step 2).all(frame::visibleInSource) ||
        image[14 - side].visibility > .43) return null
    val scale = torsoProjection(image)
    val width = (image[11].screenPoint() - image[12].screenPoint()).length()
    val torsoY = (image[23].y + image[24].y - image[11].y - image[12].y) * .5
    if (scale !in .050.. .140 || width > .47 * scale || torsoY < .70 * scale) return null
    val wristY = (image[wrist].y - image[shoulder].y) / scale
    val elbowY = (image[elbow].y - image[shoulder].y) / scale
    val worldWristY = world[wrist].y - world[shoulder].y
    val faceDistance = (image[wrist].screenPoint() - image[0].screenPoint()).length()
    val atFace = width <= .31 * scale && wristY <= -.30 && elbowY <= 0 && worldWristY <= -.18 &&
        faceDistance <= .72 * scale
    val atTorso = wristY >= -.24 && elbowY >= -.10 && worldWristY >= -.133
    return FaceAttachmentArm(frame, wristY, worldWristY, atFace, atTorso)
}

/** Bridge a short inward arm estimate during a strongly foreshortened reach. */
internal fun repairInwardArmDuringFold(center: MotionFrame,index: Int,at: (Int) -> MotionFrame?): Pair<MotionFrame,Set<Int>>? {
    val image = foldedReachImage(center) ?: return null
    for (side in 0..1) {
        val shoulder = 11+side
        if (!farArmWeak(center,side) || !(shoulder..shoulder+4 step 2).all(center::visibleInSource)) continue
        val elbow = shoulder+2
        val wrist = shoulder+4
        fun segments(p: List<MotionLandmark>) =
            (p[elbow].screenPoint()-p[shoulder].screenPoint()) to (p[wrist].screenPoint()-p[elbow].screenPoint())
        fun pointsOut(p: List<MotionLandmark>, direction: Double): Boolean {
            val (upper,forearm) = segments(p)
            return direction*upper.x>=.007 && direction*forearm.x>=.008 && upper.y>=.018 && forearm.y>=.012
        }
        fun pointsIn(p: List<MotionLandmark>, direction: Double): Boolean {
            val (upper,forearm) = segments(p)
            return direction*upper.x<=-.004 && direction*forearm.x<=-.002 && upper.y>=.018 && forearm.y>=.012
        }
        for (leftIndex in index-2 until index) {
            val left = at(leftIndex) ?: continue
            val start = foldedReachImage(left) ?: continue
            val direction = if (segments(start).first.x>0) 1.0 else -1.0
            if (!pointsOut(start,direction) || !pointsIn(image,direction)) continue
            for (rightIndex in leftIndex+3..leftIndex+4) {
                if (rightIndex<=index) continue
                val right = at(rightIndex) ?: continue
                val finish = foldedReachImage(right) ?: continue
                if (!pointsOut(finish,direction) || !compatibleTorso(left,right) ||
                    listOf(left,right).any { frame -> !(shoulder..wrist step 2).all(frame::visibleInSource) }) continue
                val rows = (leftIndex..rightIndex).mapNotNull(at)
                if (rows.size!=rightIndex-leftIndex+1 ||
                    rows.zipWithNext().any { (a,b) -> b.timestampUs-a.timestampUs !in 1..24_000L }) continue
                val projected = rows.mapNotNull(::foldedReachImage)
                if (projected.size!=rows.size ||
                    projected.any { (it[0].screenPoint()-image[0].screenPoint()).length() > .016 }) continue
                val inward = rows.drop(1).dropLast(1).filter { row -> pointsIn(checkNotNull(row.imageLandmarks),direction) }
                if (inward.size!=2 || inward.any { !farArmWeak(it,side) } ||
                    direction*(start[wrist].x-image[wrist].x)<.035 ||
                    direction*(finish[wrist].x-image[wrist].x)<.025) continue
                val expectedForearmTravel = direction*(segments(start).second.x+segments(finish).second.x)*.5
                if (-direction*segments(image).second.x < .30*expectedForearmTravel) continue
                // The planar reach is observable, while a folded pose offers weak depth evidence.
                // Retain more of the current arm when its elbow was tracked confidently.
                val weight = (.18+2*(.98-image[elbow].visibility)).coerceIn(.20,.58)
                val (frame,joints) = interpolateArm(center,side,left,right,weight)
                val t = (center.timestampUs-left.timestampUs).toDouble()/(right.timestampUs-left.timestampUs)
                val repaired = image.mapIndexed { joint, point ->
                    if (joint in elbow..wrist+6 step 2) {
                        val x = start[joint].x*(1-t)+finish[joint].x*t
                        val y = start[joint].y*(1-t)+finish[joint].y*t
                        point.copy(x=point.x+weight*(x-point.x),y=point.y+weight*(y-point.y))
                    } else point
                }
                return frame.copy(imageLandmarks=repaired) to joints
            }
        }
    }
    return null
}

private fun foldedReachImage(frame: MotionFrame): List<MotionLandmark>? {
    val image = frame.imageLandmarks ?: return null
    return image.takeIf { frame.visibleInSource(0) && torsoProjection(image) in .008.. .035 }
}

/** Repair a profile-view wrist label transfer using a bracket or a corroborated, bounded anchor. */
internal fun repairProfileArm(center: MotionFrame, index: Int, at: (Int) -> MotionFrame?): Pair<MotionFrame, Set<Int>>? {
    val scale = profileScale(center) ?: return null
    val (side, current) = (0..1).mapNotNull { side ->
        armProjection(center, side)?.takeIf { it.shortened(scale) }?.let { side to it }
    }.singleOrNull() ?: return null

    fun bracket(direction: Int, maxUs: Long): ArmBracket? {
        val skipped = mutableListOf<ArmRow>()
        var previous = center
        for (step in 1..26) {
            val offset = index + direction * step
            val frame = at(offset) ?: return null
            if (profileScale(frame) == null || !adjacent(previous, frame) ||
                (frame.timestampUs - center.timestampUs) * direction > maxUs || !compatibleTorso(center, frame)) return null
            val arm = armProjection(frame, side) ?: return null
            val row = ArmRow(frame, arm)
            if (matchingExtension(arm, arm, scale)) return ArmBracket(offset, row, skipped)
            if (!arm.shortened(scale)) return null
            skipped += row
            previous = frame
        }
        return null
    }
    fun corroborates(bracket: ArmBracket, direction: Int): Boolean {
        val anchor = bracket.endpoint
        val witness = at(bracket.index + direction) ?: return false
        return adjacent(witness, anchor.frame) && compatibleTorso(witness, anchor.frame) &&
            armProjection(witness, side)?.let { matchingExtension(it, anchor.arm, scale) } == true
    }
    val left = bracket(-1, RELEASE_END_US)
    val right = bracket(1, REENTRY_END_US)
    val centerRow = ArmRow(center, current)
    val throughCenter = left?.skipped?.asReversed().orEmpty() + centerRow
    if (left != null && right != null &&
        acceptsBracket(left.endpoint, right.endpoint, throughCenter + right.skipped, side, scale) &&
        (corroborates(left, -1) || corroborates(right, 1))) {
        return interpolateArm(center, side, left.endpoint.frame, right.endpoint.frame)
    }
    releaseFromPast(center, index, at, left?.takeIf { corroborates(it, -1) }, throughCenter, side, scale)
        ?.let { return it }
    if (right == null || !corroborates(right, 1)) return null
    return repairBeforeExtension(centerRow, at, right, side, scale)
}

private fun releaseFromPast(center: MotionFrame, index: Int, at: (Int) -> MotionFrame?, left: ArmBracket?,
    throughCenter: List<ArmRow>, side: Int, scale: Double): Pair<MotionFrame, Set<Int>>? {
    if (left == null) return null
    val anchor = left.endpoint
    val age = center.timestampUs - anchor.frame.timestampUs
    if (age !in 1 until RELEASE_END_US || !farArmWeak(anchor.frame, side)) return null
    val first = throughCenter.first()
    val second = throughCenter.getOrNull(1) ?: at(index + 1)?.let { next ->
        armProjection(next, side)?.let { ArmRow(next, it) }
    } ?: return null
    if (!adjacent(anchor.frame, first.frame) || !adjacent(first.frame, second.frame) ||
        !compatibleTorso(anchor.frame, second.frame) || profileScale(second.frame) == null) return null
    if (throughCenter.any { !it.arm.reversesAgainst(anchor.arm, scale) } ||
        !second.arm.reversesAgainst(anchor.arm, scale)) return null
    // The far wrist needs to appear at the last reliable near-wrist position on two rows.
    // A sustained forearm fold without this extra image evidence is left as observed.
    if (!wristTransferred(first, anchor, side, scale) || !wristTransferred(second, anchor, side, scale)) return null
    return releaseArm(center, side, anchor.frame, age)
}

private fun repairBeforeExtension(center: ArmRow, at: (Int) -> MotionFrame?, right: ArmBracket,
    side: Int, scale: Double): Pair<MotionFrame, Set<Int>>? {
    val anchor = right.endpoint
    val age = anchor.frame.timestampUs - center.frame.timestampUs
    if (age !in 1 until REENTRY_END_US || !farArmWeak(anchor.frame, side)) return null
    val image = checkNotNull(anchor.frame.imageLandmarks)
    val anchorWrist = image[15 + side].screenPoint()
    fun trace(frame: MotionFrame): Vec3? {
        val p = frame.imageLandmarks?.get(16 - side) ?: return null
        if (!farArmWeak(frame, side) || p.visibility <= 0.0) return null
        return p.screenPoint().takeIf { (it - anchorWrist).length() <= .24 * scale }
    }
    if ((listOf(center) + right.skipped).any { trace(it.frame) == null }) return null
    // The weak opposite label must stay in one part of the image through the fold.
    val evidence = (right.index - 4 until right.index).map { at(it) ?: return null }
    if (!(evidence + anchor.frame).zipWithNext().all { (a, b) -> adjacent(a, b) }) return null
    val traces = evidence.map { trace(it) ?: return null }
    if (traces.any { (it - traces.last()).length() > .12 * scale }) return null
    if (evidence.count { frame -> compatibleTorso(frame, anchor.frame) &&
            armProjection(frame, side)?.reversesAgainst(anchor.arm, scale) == true } < 2 ||
        evidence.any { !compatibleTorso(it, anchor.frame) || profileScale(it) == null }) return null
    return releaseArm(center.frame, side, anchor.frame, age, REENTRY_END_US)
}

private data class ArmRow(val frame: MotionFrame, val arm: ArmProjection)
private data class ArmBracket(val index: Int, val endpoint: ArmRow, val skipped: List<ArmRow>)

private fun acceptsBracket(left: ArmRow, right: ArmRow, skipped: List<ArmRow>, side: Int, scale: Double): Boolean {
    val span = right.frame.timestampUs - left.frame.timestampUs
    if (span !in 1..MAX_BRACKET_US || !compatibleTorso(left.frame, right.frame) ||
        !matchingExtension(left.arm, right.arm, scale)) return false
    var reversed = 0
    for (row in skipped) {
        if (!farArmWeak(row.frame, side)) return false
        val t = (row.frame.timestampUs - left.frame.timestampUs).toDouble() / span
        val predicted = left.arm.wrist * (1 - t) + right.arm.wrist * t
        val residual = (row.arm.wrist - predicted).length()
        if (row.arm.reversesAgainst(left.arm, scale) && row.arm.reversesAgainst(right.arm, scale)) {
            if (residual < .40 * scale) return false
            reversed++
        } else if (row.arm.strongFold(scale) || residual < .22 * scale) return false
    }
    return reversed >= minOf(2, skipped.size)
}

private fun wristTransferred(row: ArmRow, anchor: ArmRow, side: Int, scale: Double): Boolean {
    val image = row.frame.imageLandmarks ?: return false
    val wrist = 16 - side
    if (!row.frame.visibleInSource(wrist)) return false
    val relative = image[wrist].screenPoint() - image[11 + side].screenPoint()
    return (relative - anchor.arm.wrist).length() <= .34 * scale
}

private fun interpolateArm(center: MotionFrame, side: Int, before: MotionFrame, after: MotionFrame,
    weight: Double = 1.0,
    fraction: Double = (center.timestampUs - before.timestampUs).toDouble() / (after.timestampUs - before.timestampUs),
): Pair<MotionFrame, Set<Int>> {
    val world = checkNotNull(center.landmarks)
    val leftWorld = checkNotNull(before.landmarks)
    val rightWorld = checkNotNull(after.landmarks)
    val t = fraction
    val shoulder = 11 + side
    val wrist = 15 + side
    val adjusted = world.toMutableList()
    fun estimate(joint: Int): Vec3 = world[shoulder].worldPoint() +
        (leftWorld[joint].worldPoint() - leftWorld[shoulder].worldPoint()) * (1 - t) +
        (rightWorld[joint].worldPoint() - rightWorld[shoulder].worldPoint()) * t
    for (joint in (13 + side)..(21 + side) step 2) {
        val position = if (joint <= wrist || (before.visibleInSource(joint) && after.visibleInSource(joint))) {
            estimate(joint)
        } else estimate(wrist) + world[joint].worldPoint() - world[wrist].worldPoint()
        val observed = world[joint].worldPoint()
        val fitted = observed+(position-observed)*weight
        adjusted[joint] = world[joint].copy(x = fitted.x, y = fitted.y, z = fitted.z)
    }
    return center.copy(landmarks = adjusted) to setOf(13 + side, wrist)
}

private fun releaseArm(center: MotionFrame, side: Int, anchor: MotionFrame, age: Long,
    endUs: Long = RELEASE_END_US): Pair<MotionFrame, Set<Int>>? {
    val world = checkNotNull(center.landmarks)
    val held = checkNotNull(anchor.landmarks)
    val shoulder = 11 + side
    val elbow = 13 + side
    val wrist = 15 + side
    val x = (world[11].worldPoint() - world[12].worldPoint()).normalized() ?: return null
    val y = (world[11].worldPoint() + world[12].worldPoint() - world[23].worldPoint() - world[24].worldPoint()).normalized() ?: return null
    val z = x.cross(y).normalized() ?: return null
    val fraction = ((age - RELEASE_START_US).toDouble() / (endUs - RELEASE_START_US)).coerceIn(0.0, 1.0)
    val fade = fraction * fraction * (3 - 2 * fraction)
    val result = world.toMutableList()
    fun write(joint: Int, position: Vec3) {
        result[joint] = world[joint].copy(x = position.x, y = position.y, z = position.z)
    }
    for (joint in listOf(elbow, wrist)) {
        val parent = joint - 2
        val a = held[joint].worldPoint() - held[parent].worldPoint()
        val b = world[joint].worldPoint() - world[parent].worldPoint()
        val from = a.normalized() ?: return null
        val to = b.normalized() ?: return null
        val length = a.length() * (1 - fade) + b.length() * fade
        write(joint, result[parent].worldPoint() + fadeArmDirection(from, to, z, x, fade) * length)
    }
    for (joint in (17 + side)..(21 + side) step 2) {
        val a = held[joint].worldPoint() - held[wrist].worldPoint()
        val b = world[joint].worldPoint() - world[wrist].worldPoint()
        write(joint, result[wrist].worldPoint() + a * (1 - fade) + b * fade)
    }
    return center.copy(landmarks = result) to setOf(elbow, wrist)
}

private data class ArmProjection(val wrist: Vec3, val screenForearm: Vec3, val worldForearm: Vec3, val bend: Double)

private fun ArmProjection.shortened(scale: Double) = bend <= .25 && wrist.length() <= .52 * scale
private fun ArmProjection.strongFold(scale: Double) = bend <= -.55 && wrist.length() <= .36 * scale
private fun ArmProjection.reversesAgainst(reference: ArmProjection, scale: Double) = strongFold(scale) &&
    screenForearm.dot(reference.screenForearm) <= -.20 && worldForearm.dot(reference.worldForearm) <= .35

private fun farArmWeak(frame: MotionFrame, side: Int): Boolean {
    val image = frame.imageLandmarks ?: return false
    return minOf(image[14 - side].visibility, image[16 - side].visibility) <= .4
}

private fun profileScale(frame: MotionFrame): Double? {
    val image = frame.imageLandmarks ?: return null
    val width = (image[11].screenPoint() - image[12].screenPoint()).length()
    val scale = torsoProjection(image)
    return scale.takeIf { it >= .035 && width <= .38 * it }
}

private fun armProjection(frame: MotionFrame, side: Int): ArmProjection? {
    val image = frame.imageLandmarks ?: return null
    val world = frame.landmarks ?: return null
    val shoulder = 11 + side
    val elbow = 13 + side
    val wrist = 15 + side
    if (listOf(shoulder, elbow, wrist).any { !frame.visibleInSource(it) }) return null
    val upper = image[elbow].screenPoint() - image[shoulder].screenPoint()
    val lower = image[wrist].screenPoint() - image[elbow].screenPoint()
    val scale = torsoProjection(image)
    if (scale < .035 || minOf(upper.length(), lower.length()) < .12 * scale) return null
    val screenDirection = checkNotNull(lower.normalized())
    val worldDelta = world[wrist].worldPoint() - world[elbow].worldPoint()
    if (worldDelta.length() < .07) return null
    return ArmProjection(upper + lower, screenDirection, checkNotNull(worldDelta.normalized()),
        checkNotNull(upper.normalized()).dot(screenDirection))
}

private fun matchingExtension(a: ArmProjection, b: ArmProjection, scale: Double): Boolean =
    minOf(a.bend, b.bend) >= .65 && minOf(a.wrist.length(), b.wrist.length()) >= .53 * scale &&
        (a.wrist - b.wrist).length() <= .23 * scale && a.screenForearm.dot(b.screenForearm) >= .80 &&
        a.worldForearm.dot(b.worldForearm) >= .75

private fun adjacent(a: MotionFrame, b: MotionFrame) = kotlin.math.abs(a.timestampUs - b.timestampUs) in 1..42_000L

private fun torsoProjection(p: List<MotionLandmark>) =
    ((p[11].screenPoint() + p[12].screenPoint() - p[23].screenPoint() - p[24].screenPoint()) * .5).length()

private fun MotionLandmark.screenPoint() = Vec3(x, y, 0.0)
private fun MotionLandmark.worldPoint() = Vec3(x, y, z)
