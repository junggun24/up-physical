package com.upphysical.app.motionviewer

import com.upphysical.motion.AvatarGeometry
import com.upphysical.motion.AvatarPose
import com.upphysical.motion.DisplayPoseSample
import com.upphysical.motion.MotionFrameSource
import com.upphysical.motion.neutralLowerWeightAt
import kotlin.math.abs

private const val MAX_REFERENCE_AGE_US = 250_000L

internal data class ViewerPose(
    val avatar: AvatarPose,
    val sample: DisplayPoseSample? = null,
    val referenceUs: Long? = null,
    val lowerReferenceWeight: Double = 0.0,
)

internal val AvatarPose.hasBody: Boolean
    get() = joints.isNotEmpty() || head != null || hasEstimatedLimbs || hasNeutralLimbs

/** Only the normal viewer substitutes a stationary reference. Keep its PTS separate from the cursor. */
internal fun MotionFrameSource.viewerPoseAt(positionUs: Long, observedOnly: Boolean = false): ViewerPose {
    if (observedOnly) return ViewerPose(AvatarGeometry.build(frameAt(positionUs), includeLegGuides = false))

    val sample = displaySampleAt(positionUs)
    val lowerWeight=neutralLowerWeightAt(positionUs,sample?.frame)
    val avatar = AvatarGeometry.build(sample?.frame, recoveredJoints = sample?.recoveredJoints.orEmpty(), neutralPelvisWeight = lowerWeight)
    if (avatar.hasBody) return ViewerPose(avatar, sample, lowerReferenceWeight=lowerWeight)
    val reference = referenceFrameAt(positionUs)
        ?.takeIf { abs(positionUs-it.timestampUs) <= MAX_REFERENCE_AGE_US } ?: return ViewerPose(avatar)
    val held = displaySampleAt(reference.timestampUs)
    val referenceWeight=neutralLowerWeightAt(reference.timestampUs,held?.frame)
    val heldPose = AvatarGeometry.build(held?.frame, recoveredJoints = held?.recoveredJoints.orEmpty(), neutralPelvisWeight = referenceWeight)
    return ViewerPose(if (heldPose.hasBody) heldPose else AvatarGeometry.build(reference, neutralPelvisWeight = referenceWeight), referenceUs = reference.timestampUs, lowerReferenceWeight=referenceWeight)
}
