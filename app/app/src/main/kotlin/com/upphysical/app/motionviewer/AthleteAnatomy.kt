package com.upphysical.app.motionviewer

import com.upphysical.motion.Vec3
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tanh

/** Conservative display envelopes in this asset's local bone frames. The root translation,
 * authored offsets and source observations are never edited. */
internal class AthleteAnatomy(rest: Map<String, Vec3>) {
    private data class Limb(val name: String, val arm: Vec3, val forearm: Vec3, val thigh: Vec3, val shin: Vec3)

    private val limbs = listOf("Left", "Right").map { side ->
        fun axis(part: String) = rest.getValue(side + part).normalized()
        val arm = axis("Forearm")
        val forearm = axis("Hand")
        val thigh = axis("Shin")
        val shin = axis("Foot")
        if (arm == null || forearm == null || thigh == null || shin == null) null else Limb(side, arm, forearm, thigh, shin)
    }

    fun constrain(result: AthleteRetarget.Result, observedShoes: Map<Int, Double> = emptyMap()): AthleteRetarget.Result {
        if (result.transforms.isEmpty()) return result
        var output: MutableMap<String, FloatArray>? = null
        fun matrix(name: String) = (output ?: result.transforms)[name]
        fun read(name: String) = matrix(name)?.let(RigTransform::read)
        fun update(name: String, original: RigTransform, rotation: Basis) {
            val transforms = output ?: result.transforms.toMutableMap().also { output = it }
            transforms[name] = rotation.matrix(original.position)
        }
        fun bend(name: String, proximal: Vec3, distal: Vec3, start: Double, limit: Double) {
            val bone = read(name) ?: return
            val direction = bone.rotation.world(distal)
            val limited = bendDirection(proximal, direction, start, limit) ?: return
            update(name, bone, bone.rotation.aim(distal, limited))
        }

        for ((side, limb) in limbs.withIndex()) {
            if (limb == null) continue
            bend(limb.name + "Forearm", limb.arm, limb.forearm, 153.0, 166.0)
            bend(limb.name + "Hand", limb.forearm, limb.forearm, 78.0, 95.0)

            val shinName = limb.name + "Shin"
            val footName = limb.name + "Foot"
            val thigh = read(limb.name + "Thigh") ?: continue
            val shin = read(shinName) ?: continue
            val foot = read(footName) ?: continue
            val lower = shin.rotation.world(limb.shin)
            val folded = bendDirection(limb.thigh, lower, 145.0, 160.0)
            val shoeEvidence = rotationEase(observedShoes[side] ?: 0.0, .60, .83)
            val forward = if (shoeEvidence > 0.0) {
                forwardKnee(thigh.rotation, shin.rotation.compose(foot.rotation), limb.thigh, folded ?: lower, shoeEvidence)
            } else null
            val corrected = forward ?: folded ?: continue
            val knee = shin.rotation.aim(limb.shin, corrected)
            update(shinName, shin, knee)
            // A degree-of-freedom limit at the knee does not need to turn the shoe.
            update(footName, foot, shin.rotation.compose(foot.rotation).relativeTo(knee))
        }

        val neck = read("Neck")
        val head = read("Head")
        if (neck != null && head != null) {
            val combined = RigRotation.from(neck.rotation.compose(head.rotation)).log()
            val angle = combined.length()
            val limited = softLimit(angle, 112.0, 130.0)
            if (limited < angle) {
                val restrained = RigRotation.exp(combined * (limited * directionSupport(angle) / angle)).basis()
                update("Head", head, restrained.relativeTo(neck.rotation))
            }
        }
        return output?.let { result.copy(transforms = it) } ?: result
    }

    /** The femur can rotate independently of the pelvis. Only use its forward bend limit
     * when the thigh is under the body and the observed shoe corroborates that direction. */
    private fun forwardKnee(thigh: Basis, shoe: Basis, axis: Vec3, direction: Vec3, shoeEvidence: Double): Vec3? {
        val upper = thigh.world(axis)
        val alignment = rotationEase(-upper.y, .80, .96)
        if (alignment == 0.0) return null
        val forward = (Basis.identity.z - upper * upper.z).normalized() ?: return null
        val toe = thigh.world(shoe.z)
        val planarToe = (toe - upper * toe.dot(upper)).normalized() ?: return null
        val support = alignment * shoeEvidence * rotationEase(planarToe.dot(forward), .78, .94)
        if (support == 0.0) return null
        val forwardLocal = thigh.local(forward)
        val component = direction.dot(forwardLocal).coerceIn(-1.0, 1.0)
        val angle = asin(component)
        val bound = softLimit(angle, 13.0, 21.0)
        if (bound >= angle) return null
        val adjusted = angle + (bound - angle) * support
        val other = (direction - forwardLocal * component).normalized() ?: axis
        return other * cos(adjusted) + forwardLocal * sin(adjusted)
    }

    private fun bendDirection(proximal: Vec3, distal: Vec3, start: Double, limit: Double): Vec3? {
        val projection = proximal.dot(distal).coerceIn(-1.0, 1.0)
        if (projection >= cos(Math.toRadians(start))) return null
        val angle = acos(projection)
        val limited = softLimit(angle, start, limit) * directionSupport(angle)
        // Near an opposite direction there is no reliable bend plane. Fade to the
        // parent axis instead of picking a different hanging direction per frame.
        val tangent = (distal - proximal * projection).normalized() ?: return proximal
        return proximal * cos(limited) + tangent * sin(limited)
    }

    private fun directionSupport(angle: Double) = 1.0 - rotationEase(Math.toDegrees(angle), 166.0, 179.5)

    private fun softLimit(angle: Double, startDegrees: Double, limitDegrees: Double): Double {
        val start = Math.toRadians(startDegrees)
        if (angle <= start) return angle
        val width = Math.toRadians(limitDegrees - startDegrees)
        return start + width * tanh((angle - start) / width)
    }
}
