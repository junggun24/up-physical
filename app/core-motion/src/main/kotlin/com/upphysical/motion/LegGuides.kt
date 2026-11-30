package com.upphysical.motion

import kotlin.math.sqrt

/** Rendering never changes the stored coordinates, their visibility, or the observed-joint count. */
internal class LimbGuides {
    val estimatedArms = mutableListOf<AvatarSegment>()
    val neutralArms = mutableListOf<AvatarSegment>()
    val estimatedLegs = mutableListOf<AvatarSegment>()
    val neutralLegs = mutableListOf<AvatarSegment>()
}

private fun Vec3.mix(to: Vec3, weight: Double) = this + (to - this) * weight

private data class Evidence(val position: Vec3, val weight: Double, val inference: Double = 0.0)

private fun confidenceWeight(visibility: Double): Double {
    val x = ((visibility - .25) / .35).coerceIn(0.0, 1.0)
    return x * x * (3 - 2 * x)
}

private fun SegmentTransform.axis(i: Int) =
    Vec3(matrix[i].toDouble(), matrix[i + 1].toDouble(), matrix[i + 2].toDouble()).normalized()

/** Two-link solution on the circle common to the two bone-length spheres. The pole is a
 * display convention in the body frame. It does not describe a measured elbow/knee bend. */
private fun hinge(root: Vec3, tip: Vec3, pole: Vec3, upper: Double, lower: Double): Vec3? {
    val offset = tip - root
    val axis = offset.normalized() ?: return null
    val reach = offset.length()
    val scale = maxOf(1.0, reach / (upper + lower))
    val a = upper * scale
    val b = lower * scale
    val along = ((a * a - b * b + reach * reach) / (2 * reach)).coerceIn(-a, a)
    val lift = sqrt(maxOf(0.0, a * a - along * along))
    val projected = pole - axis * pole.dot(axis)
    // As the tip becomes parallel to the pole its bend plane is underdetermined. Fade
    // the perpendicular displacement to zero instead of flipping the joint across the limb.
    return root + axis * along + projected * (lift / maxOf(projected.length(), .18))
}

internal fun limbGuides(frame: MotionFrame, observed: Array<Vec3?>, supported: Array<Vec3?>,
                        torso: SegmentTransform, pelvis: SegmentTransform,
                        palms: List<AvatarSegment>, shoes: List<AvatarSegment>): LimbGuides? {
    val world = frame.landmarks ?: return null
    val hipWidth = (supported[23]!! - supported[24]!!).length()
    if (pelvis.length !in .16.. .90 || hipWidth !in .07.. .64) return null
    val image = frame.imageLandmarks?.takeIf { it.size == 33 }
    val guides = LimbGuides()

    fun evidence(id: Int, anchorId: Int): Evidence? {
        supported[id]?.let { return Evidence(it, 1.0, if (observed[id] == null) 1.0 else 0.0) }
        if (image == null) return null
        val p = image[id]
        val anchor = image[anchorId]
        val v = minOf(world[id].visibility, p.visibility)
        if (v !in .25..1.0 || p.x !in .005.. .995 || p.y !in .005.. .995 ||
            anchor.x !in .005.. .995 || anchor.y !in .005.. .995) return null
        val dx = p.x - anchor.x; val dy = p.y - anchor.y
        if (dx * dx + dy * dy < .012 * .012) return null
        return Evidence(world[id].graphicsPosition(), confidenceWeight(v))
    }

    for (rootId in listOf(11, 12, 23, 24)) {
        val arm = rootId < 23
        val root = supported[rootId] ?: continue
        val basis = if (arm) torso else pelvis
        val up = basis.axis(4) ?: continue
        val forward = basis.axis(8) ?: continue
        val out = (basis.axis(0) ?: continue) * if (rootId % 2 == 1) 1.0 else -1.0
        val upper = if (arm) (.63 * torso.length).coerceIn(.18,.37) else (.86 * torso.length).coerceIn(.25,.49)
        val lower = upper * if (arm) .86 else .96
        val middleId = rootId + 2
        val tipId = rootId + 4
        val restUpper = (up * -1.0 + out * if (arm) .24 else .06).normalized()!!
        val restLower = (up * -1.0 + out * .03 + forward * if (arm) .15 else -.035).normalized()!!
        val restMiddle = root + restUpper * upper
        val bendPole = if (arm) out * .75 - forward * .60 else forward + out * .12
        val estimates = if (arm) guides.estimatedArms else guides.estimatedLegs
        val neutral = if (arm) guides.neutralArms else guides.neutralLegs

        // An observed midpoint is authoritative. Reject low-confidence outliers before they can
        // stretch the fitted arm/leg; a supported endpoint can independently locate a missing hinge.
        val middle = evidence(middleId, rootId)?.takeIf {
            observed[middleId] != null || (it.position - root).length() / upper in .4..1.55
        }
        val terminalIds = if (arm) listOf(tipId + 2, tipId + 4, tipId + 6) else listOf(tipId + 2, tipId + 4)
        val terminals = terminalIds.mapNotNull { id -> supported[id]?.let { id to it } }
        val directTip = evidence(tipId, rootId)?.takeIf {
            val distance = (it.position - root).length()
            distance in .025..(1.5 * (upper + lower)) &&
                (middle == null || observed[tipId] != null || (it.position - middle.position).length() / lower in .4..1.6)
        }
        // A confident fingertip/heel/toe can anchor the end of the chain even when its wrist/ankle
        // is obscured. The small anatomical offset, and the joint it supplies, remain inferred.
        val distalAnchor = if ((directTip?.weight ?: 0.0) < 1.0 && terminals.isNotEmpty()) {
            val center = terminals.map { it.second }.reduce(Vec3::plus) * (1.0 / terminals.size)
            val position = if (arm) center + ((root - center).normalized() ?: up) * (.31 * lower)
                else (supported[tipId + 2] ?: (center - forward * (.5 * lower))) + up * .055 + forward * .035
            position.takeIf { (it - root).length() in .04..(1.5 * (upper + lower)) }?.let { Evidence(it, 1.0, 1.0) }
        } else null
        val tip = when {
            directTip != null && distalAnchor != null -> Evidence(
                distalAnchor.position.mix(directTip.position, directTip.weight), 1.0, 1 - directTip.weight)
            else -> directTip ?: distalAnchor
        }
        val midWeight = middle?.weight ?: 0.0
        val tipWeight = tip?.weight ?: 0.0
        val initialMid = middle?.let { restMiddle.mix(it.position, midWeight) } ?: restMiddle
        val restTip = initialMid + restLower * lower
        val end = tip?.let { restTip.mix(it.position, tipWeight) } ?: restTip
        val fitted = if (tip != null && midWeight < 1.0) hinge(root, end, bendPole, upper, lower) else null
        val baseMid = fitted?.let { restMiddle.mix(it, tipWeight) } ?: restMiddle
        val mid = middle?.let { baseMid.mix(it.position, midWeight) } ?: baseMid

        fun part(from: Int, to: Int, transform: SegmentTransform?, support: Double, inferenceMix: Double,
                 shape: GuideSurface = GuideSurface.LINK) {
            if (transform == null) return
            // 0 = observed material; 1 = amber inference; 2 = striped rest material. Fading into
            // the observed surfaces at the threshold avoids a sudden change of both shape and color.
            val material = (2 - 2 * support + support * inferenceMix).toFloat()
            val segment = AvatarSegment(from, to, transform, material, shape)
            if (support > 0) estimates += segment else neutral += segment
        }
        val inferredMid = maxOf(midWeight, tipWeight * (1 - midWeight))
        val bendInference = (1 - midWeight) * tipWeight
        if (observed[rootId] == null || observed[middleId] == null) {
            val radius = limbRadius(rootId, (mid - root).length())
            part(rootId, middleId, segmentTransform(root, mid, radius), inferredMid,
                if (observed[rootId] == null) 1.0 else maxOf(middle?.inference ?: 0.0, bendInference))
        }
        if (observed[middleId] == null || observed[tipId] == null) {
            val radius = limbRadius(middleId, (end - mid).length())
            part(middleId, tipId, segmentTransform(mid, end, radius), tipWeight,
                maxOf(middle?.inference ?: 0.0, tip?.inference ?: 0.0, bendInference))
        }
        if (observed[tipId] == null) {
            for ((id, point) in terminals) {
                if ((point - end).length() < if (arm) .24 else .36) {
                    part(tipId, id, segmentTransform(end, point, if (arm) .013 else .026), 1.0, 1.0)
                }
            }
        }
        // A partial hand/foot still needs a surface. Use supported endpoints to orient it,
        // including briefly recovered joints. Its inferred roll, width or length remains amber.
        val measuredSurface = (if (arm) palms else shoes).any { it.fromId % 2 == rootId % 2 }
        if (measuredSurface) continue
        val distalDirection = (end - mid).normalized() ?: restLower
        fun terminal(id: Int, maxDistance: Double) = supported[id]?.takeIf {
            (it - end).length() in .008..maxDistance
        }
        if (arm) {
            val pinky = terminal(tipId + 2, .24)
            val index = terminal(tipId + 4, .24)
            val center = midpointOrSingle(pinky, index)
            val extent = center?.takeIf { (it - end).length() in .025.. .24 } ?: (end + distalDirection * (lower * .43))
            val spread = if (pinky != null && index != null) index - pinky else out
            val width = if (pinky != null && index != null) (spread.length() * .58).coerceIn(.026, .049) else .037
            val palm = segmentTransform(end, extent, width, width * .48, spread)
                ?: segmentTransform(end, extent, width, width * .48)
            part(tipId, tipId + 4, palm, if (center == null) 0.0 else 1.0, 1.0, GuideSurface.HAND)
        } else {
            val shinUp = distalDirection * -1.0
            val restForward = out.cross(shinUp) * if (rootId % 2 == 1) 1.0 else -1.0
            val heel = terminal(tipId + 2, .20)
            val toe = terminal(tipId + 4, .36)
            val sole = end - shinUp * .057
            val direction = when {
                heel != null && toe != null -> (toe - heel).normalized()
                toe != null -> (toe - sole).normalized()
                else -> null
            } ?: restForward.normalized() ?: forward
            val back = heel ?: (sole - direction * .045)
            val front = toe?.takeIf { (it - back).length() in .04.. .42 } ?: (back + direction * (upper * .56))
            val width = ((front - back).length() * .235).coerceIn(.036, .065)
            val soleAxis = (front - back).cross(end - back)
            val shoe = segmentTransform(back, front, width, width, soleAxis)
                ?: segmentTransform(back, front, width, width)
            part(tipId + 2, tipId + 4, shoe, if (heel == null && toe == null) 0.0 else 1.0, 1.0, GuideSurface.SHOE)
        }
    }
    return guides
}

private fun midpointOrSingle(a: Vec3?, b: Vec3?): Vec3? = when {
    a == null -> b
    b == null -> a
    else -> (a + b) * .5
}

internal fun limbRadius(from: Int, length: Double) = when (from) {
    11, 12 -> (.19 * length).coerceIn(.042, .067)
    13, 14 -> (.155 * length).coerceIn(.032, .055)
    23, 24 -> (.225 * length).coerceIn(.065, .115)
    25, 26 -> (.14 * length).coerceIn(.048, .078)
    in 15..22 -> .013
    else -> .026
}
