package com.upphysical.motion

import kotlin.math.abs
import kotlin.math.sqrt

data class Vec3(val x: Double, val y: Double, val z: Double) {
    operator fun plus(b: Vec3) = Vec3(x + b.x, y + b.y, z + b.z)
    operator fun minus(b: Vec3) = Vec3(x - b.x, y - b.y, z - b.z)
    operator fun times(scale: Double) = Vec3(x * scale, y * scale, z * scale)
    fun dot(b: Vec3) = x * b.x + y * b.y + z * b.z
    fun cross(b: Vec3) = Vec3(y * b.z - z * b.y, z * b.x - x * b.z, x * b.y - y * b.x)
    fun length() = sqrt(dot(this))
    fun normalized(): Vec3? = length().takeIf { it.isFinite() && it > 1e-7 }?.let { this * (1.0 / it) }
    companion object { val ZERO = Vec3(0.0, 0.0, 0.0) }
}

fun MotionLandmark.graphicsPosition() = Vec3(x, -y, -z)

data class SegmentTransform(val center: Vec3, val length: Double, val matrix: FloatArray)

/** Column-major transform of a capped unit cylinder, local Y=-0.5..0.5, radius=1. */
fun segmentTransform(start: Vec3, end: Vec3, radius: Double, depthRadius: Double = radius, lateralAxis: Vec3? = null): SegmentTransform? {
    if (!radius.isFinite() || !depthRadius.isFinite() || radius <= 0 || depthRadius <= 0) return null
    val delta = end - start
    val length = delta.length()
    val y = delta.normalized() ?: return null
    val reference = if (abs(y.z) < .9) Vec3(0.0, 0.0, 1.0) else Vec3(1.0, 0.0, 0.0)
    val x = (lateralAxis?.let { it - y * it.dot(y) } ?: y.cross(reference)).normalized() ?: return null
    val z = x.cross(y).normalized() ?: return null
    val center = (start + end) * .5
    val matrix = floatArrayOf(
        (x.x * radius).toFloat(), (x.y * radius).toFloat(), (x.z * radius).toFloat(), 0f,
        (y.x * length).toFloat(), (y.y * length).toFloat(), (y.z * length).toFloat(), 0f,
        (z.x * depthRadius).toFloat(), (z.y * depthRadius).toFloat(), (z.z * depthRadius).toFloat(), 0f,
        center.x.toFloat(), center.y.toFloat(), center.z.toFloat(), 1f,
    )
    if (matrix.any { !it.isFinite() }) return null
    return SegmentTransform(center, length, matrix)
}

enum class GuideSurface { LINK, HAND, SHOE }
data class AvatarSegment(
    val fromId: Int, val toId: Int, val transform: SegmentTransform,
    val guideMaterial: Float = 0f, val guideSurface: GuideSurface = GuideSurface.LINK,
)
data class AvatarJoint(val id: Int, val position: Vec3, val radius: Double)
data class AvatarPose(
    val segments: List<AvatarSegment> = emptyList(),
    val joints: List<AvatarJoint> = emptyList(),
    val torso: SegmentTransform? = null,
    val head: AvatarJoint? = null,
    val pelvisFrame: SegmentTransform? = null,
    val neck: SegmentTransform? = null,
    val skull: SegmentTransform? = null,
    val palms: List<AvatarSegment> = emptyList(),
    val shoes: List<AvatarSegment> = emptyList(),
    val hasFaceDirection: Boolean = false,
    val estimatedLegs: List<AvatarSegment> = emptyList(),
    val neutralLegs: List<AvatarSegment> = emptyList(),
    val estimatedArms: List<AvatarSegment> = emptyList(),
    val neutralArms: List<AvatarSegment> = emptyList(),
    val torsoEstimated: Boolean = false,
    val headEstimated: Boolean = false,
) {
    val hasEstimatedLimbs get() = estimatedLegs.isNotEmpty() || estimatedArms.isNotEmpty() || torsoEstimated || headEstimated
    val hasNeutralLimbs get() = neutralLegs.isNotEmpty() || neutralArms.isNotEmpty()
    fun coveredByGuide(id: Int) = estimatedArms.any { it.fromId == id || it.toId == id } ||
        neutralArms.any { it.fromId == id || it.toId == id } ||
        estimatedLegs.any { it.fromId == id || it.toId == id } || neutralLegs.any { it.fromId == id || it.toId == id }
}

object AvatarGeometry {
    const val MIN_VISIBILITY = .6
    private val limbPairs = listOf(
        11 to 13, 13 to 15, 12 to 14, 14 to 16,
        15 to 17, 15 to 19, 15 to 21, 17 to 19,
        16 to 18, 16 to 20, 16 to 22, 18 to 20,
        23 to 25, 25 to 27, 24 to 26, 26 to 28,
        27 to 29, 29 to 31, 27 to 31, 28 to 30, 30 to 32, 28 to 32,
    )
    private val jointIds = (11..32)
    val bodyJointCount: Int get() = jointIds.count()

    fun build(frame: MotionFrame?, minVisibility: Double = MIN_VISIBILITY, includeLegGuides: Boolean = true,
              recoveredJoints: Set<Int> = emptySet(), neutralPelvisWeight: Double = 0.0): AvatarPose {
        val points = frame?.landmarks ?: return AvatarPose()
        if (points.size != 33) return AvatarPose()
        fun point(id: Int): Vec3? = points[id].takeIf {
            it.visibility.isFinite() && it.visibility >= minVisibility && it.x.isFinite() && it.y.isFinite() && it.z.isFinite()
        }?.graphicsPosition()
        val observed = Array(33) { point(it) }
        val supported = if (includeLegGuides && recoveredJoints.isNotEmpty()) Array(33) { id ->
            observed[id] ?: points[id].takeIf { id in recoveredJoints && it.x.isFinite() && it.y.isFinite() && it.z.isFinite() }?.graphicsPosition()
        } else observed
        val segments = limbPairs.mapNotNull { (a, b) ->
            val start = observed[a] ?: return@mapNotNull null
            val end = observed[b] ?: return@mapNotNull null
            val length = (end - start).length()
            val radius = limbRadius(a, length)
            segmentTransform(start, end, radius)?.let { AvatarSegment(a, b, it) }
        }
        val joints = jointIds.mapNotNull { id -> observed[id]?.let { AvatarJoint(id, it, jointRadius(id)) } }
        val shoulder = midpoint(supported[11], supported[12])
        val hip = midpoint(supported[23], supported[24])
        fun trunkFrame(left: Int, right: Int): SegmentTransform? {
            if (shoulder == null || hip == null) return null
            val lateral = supported[left]!! - supported[right]!!
            return segmentTransform(hip, shoulder, lateral.length() * .5, lateral.length() * .32, lateral)
        }
        val earCenter = midpoint(supported[7], supported[8])
        val headEstimated = earCenter != null && (observed[7] == null || observed[8] == null)
        val earSpan = if (earCenter != null) supported[7]!! - supported[8]!! else Vec3.ZERO
        val headRadius = (earSpan.length() * .57).coerceIn(.068, .105)
        val head = earCenter?.let { AvatarJoint(0, it, headRadius) }
        val neck = if (shoulder != null && earCenter != null) {
            segmentTransform(shoulder, earCenter, headRadius * .58)
        } else null
        val lateral = earSpan.normalized()
        val towardNose = earCenter?.takeUnless { headEstimated }?.let { observed[0]?.minus(it) }
        val faceUp = if (towardNose != null && lateral != null) towardNose.cross(lateral).normalized() else null
        val skull = if (earCenter != null) {
            // The face is featureless when its direction cannot be resolved.
            (faceUp ?: shoulder?.let { (earCenter - it).normalized() })?.let {
                segmentTransform(earCenter - it * headRadius * 1.13, earCenter + it * headRadius * 1.46,
                    headRadius, headRadius * 1.14, lateral)
            }
        } else null
        val palms = (0..1).mapNotNull { side ->
            val wrist = observed[15 + side] ?: return@mapNotNull null
            val pinky = observed[17 + side] ?: return@mapNotNull null
            val index = observed[19 + side] ?: return@mapNotNull null
            val spread = index - pinky
            val width = (spread.length() * .58).coerceIn(.026, .049)
            segmentTransform(wrist, (pinky + index) * .5, width, width * .48, spread)?.let {
                AvatarSegment(15 + side, 19 + side, it)
            }
        }
        val shoes = (0..1).mapNotNull { side ->
            val ankle = observed[27 + side] ?: return@mapNotNull null
            val heel = observed[29 + side] ?: return@mapNotNull null
            val toe = observed[31 + side] ?: return@mapNotNull null
            val forward = toe - heel
            val width = (forward.length() * .235).coerceIn(.036, .065)
            val across = forward.cross(ankle - heel)
            segmentTransform(heel, toe, width, width, across)?.let { AvatarSegment(29 + side, 31 + side, it) }
        }
        val torso = trunkFrame(11, 12)
        val pelvis = if(neutralPelvisWeight>0 && hip!=null && torso!=null) {
            val lateral=supported[23]!!-supported[24]!!
            val right=lateral.normalized()
            val up=right?.let { (Vec3(0.0,1.0,0.0)-it*it.y).normalized() }
            // Preserve the actual hip midpoint and lateral roll/yaw. Only unobserved pelvis
            // pitch is a stage-up convention; the independent measured torso is untouched.
            up?.let { target ->
                val original=(shoulder!!-hip).normalized()!!
                val weight=neutralPelvisWeight.coerceIn(0.0,1.0)
                val dot=original.dot(target).coerceIn(-1.0,1.0)
                val axis=original.cross(target).normalized() ?: right!!
                val angle=kotlin.math.acos(dot)*weight
                val blended=if(dot>.99999)target else original*kotlin.math.cos(angle)+axis.cross(original)*kotlin.math.sin(angle)
                segmentTransform(hip,hip+blended*torso.length,lateral.length()*.5,lateral.length()*.32,lateral)
            } ?: trunkFrame(23,24)
        } else trunkFrame(23, 24)
        val guides = if (includeLegGuides && pelvis != null && torso != null) {
            limbGuides(frame, observed, supported, torso, pelvis, palms, shoes)
        } else null
        return AvatarPose(segments, joints, torso, head, pelvis, neck, skull, palms, shoes, faceUp != null,
            estimatedLegs = guides?.estimatedLegs.orEmpty(), neutralLegs = guides?.neutralLegs.orEmpty(),
            estimatedArms = guides?.estimatedArms.orEmpty(), neutralArms = guides?.neutralArms.orEmpty(),
            torsoEstimated = torso != null && listOf(11, 12, 23, 24).any { observed[it] == null }, headEstimated = headEstimated)
    }

    private fun midpoint(a: Vec3?, b: Vec3?) = if (a != null && b != null) (a + b) * .5 else null

    private fun jointRadius(id: Int) = when (id) {
        11, 12 -> .052
        13, 14 -> .036
        15, 16 -> .024
        in 17..22 -> .012
        23, 24 -> .063
        25, 26 -> .048
        27, 28 -> .031
        else -> .022
    }
}
