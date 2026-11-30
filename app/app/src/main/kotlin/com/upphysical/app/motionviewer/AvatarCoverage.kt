package com.upphysical.app.motionviewer

import com.upphysical.motion.AvatarPose
import com.upphysical.motion.AvatarSegment
import com.upphysical.motion.GuideSurface
import com.upphysical.motion.visibleInSource
import com.upphysical.motion.MotionFrameSource
import kotlinx.serialization.Serializable

/** Counts over the saved analysis timestamps (including explicit misses), not video duration or joint accuracy. */
@Serializable
internal data class AvatarCoverage(
    val total: Int, val observed: Int, val imageTracked: Int, val majorJointsVisible: Int,
    val bodyDrawn: Int, val allLimbsDrawn: Int, val completeAvatarDrawn: Int,
    val interpolated: Int, val held: Int, val withEstimates: Int, val withNeutral: Int,
    val leftWristVisible: Int, val rightWristVisible: Int,
    val leftArmVisible: Int, val rightArmVisible: Int, val leftLegVisible: Int, val rightLegVisible: Int,
) {
    init {
        require(total >= 0 && observed in 0..total && imageTracked in 0..observed)
        val sides = listOf(leftArmVisible, rightArmVisible, leftLegVisible, rightLegVisible)
        require(majorJointsVisible >= 0 && sides.all { it in majorJointsVisible..imageTracked })
        require(leftWristVisible in leftArmVisible..imageTracked && rightWristVisible in rightArmVisible..imageTracked)
        require(bodyDrawn in 0..total && allLimbsDrawn in 0..bodyDrawn && completeAvatarDrawn in 0..allLimbsDrawn)
        require(held in 0..bodyDrawn && interpolated in 0..(total - held))
        require(withEstimates in 0..bodyDrawn && withNeutral in 0..bodyDrawn)
    }
}

private val majorJointIds = intArrayOf(11, 13, 15, 12, 14, 16, 23, 25, 27, 24, 26, 28)

/** Eight upper/lower arm/leg links, two palm shells and two shoe shells. Guide segments are display only. */
private fun AvatarPose.geometryMask(): Int {
    var mask = 0
    fun count(segment: AvatarSegment) {
        val root = segment.fromId
        val bit = when {
            segment.guideSurface == GuideSurface.HAND -> 8 + (root - 15)
            segment.guideSurface == GuideSurface.SHOE -> 10 + (root - 29)
            segment.toId != root + 2 -> return
            root in 11..14 -> root - 11
            root in 23..26 -> 4 + root - 23
            else -> return
        }
        mask = mask or (1 shl bit)
    }
    segments.forEach(::count)
    estimatedArms.forEach(::count)
    estimatedLegs.forEach(::count)
    neutralArms.forEach(::count)
    neutralLegs.forEach(::count)
    palms.forEach { mask = mask or (1 shl (8 + it.fromId - 15)) }
    shoes.forEach { mask = mask or (1 shl (10 + it.fromId - 29)) }
    return mask
}

/** Walk source PTS exactly once. Call off the main thread and pass a cancellation check for long videos. */
internal fun measureAvatarCoverage(source: MotionFrameSource, checkActive: () -> Unit = {}): AvatarCoverage {
    var total = 0
    var observed = 0
    var imageTracked = 0
    var majorJointsVisible = 0
    var leftWristVisible = 0
    var rightWristVisible = 0
    var bodyDrawn = 0
    var allLimbsDrawn = 0
    var completeAvatarDrawn = 0
    var interpolated = 0
    var held = 0
    var withEstimates = 0
    var withNeutral = 0
    val visibleLimbs = IntArray(4)
    var previous = -1L
    while (true) {
        checkActive()
        val us = source.nextRecordedUs(previous, source.durationUs) ?: break
        check(us > previous && us <= source.durationUs) { "잘못된 분석 프레임 시각입니다" }
        val raw = checkNotNull(source.frameAt(us)?.takeIf { it.timestampUs == us }) { "저장된 분석 프레임을 읽을 수 없습니다" }
        total++
        val world = raw.landmarks
        val image = raw.imageLandmarks
        if (world != null) observed++
        if (world != null && image != null) {
            imageTracked++
            if (raw.visibleInSource(15)) leftWristVisible++
            if (raw.visibleInSource(16)) rightWristVisible++
            var visibleCount = 0
            for (limb in visibleLimbs.indices) {
                val visible = (0..2).all { joint ->
                    raw.visibleInSource(majorJointIds[limb * 3 + joint])
                }
                if (visible) {
                    visibleLimbs[limb]++
                    visibleCount++
                }
            }
            if (visibleCount == 4) majorJointsVisible++
        }
        val display = source.viewerPoseAt(us)
        val avatar = display.avatar
        if (avatar.hasBody) bodyDrawn++
        val parts = avatar.geometryMask()
        if (avatar.torso != null && parts and 0xff == 0xff) {
            allLimbsDrawn++
            if ((avatar.head != null || avatar.skull != null) && parts and 0xfff == 0xfff) completeAvatarDrawn++
        }
        if (display.sample?.inferred == true) interpolated++
        if (display.referenceUs != null) held++
        if (avatar.hasEstimatedLimbs || !display.sample?.recoveredJoints.isNullOrEmpty()) withEstimates++
        if (avatar.hasNeutralLimbs) withNeutral++
        previous = us
    }
    return AvatarCoverage(total, observed, imageTracked, majorJointsVisible, bodyDrawn, allLimbsDrawn,
        completeAvatarDrawn, interpolated, held, withEstimates, withNeutral,
        leftWristVisible, rightWristVisible, visibleLimbs[0], visibleLimbs[1], visibleLimbs[2], visibleLimbs[3])
}
