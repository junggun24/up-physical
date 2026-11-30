package com.upphysical.app.motionviewer

import com.upphysical.motion.AvatarPose
import com.upphysical.motion.SegmentTransform
import com.upphysical.motion.Vec3
import kotlin.math.*

/** Orthogonal columns of a joint rotation. All operations use the asset's +Y up, +Z forward frame. */
internal data class Basis(val x: Vec3, val y: Vec3, val z: Vec3) {
    fun world(p: Vec3) = x * p.x + y * p.y + z * p.z
    fun local(p: Vec3) = Vec3(p.dot(x), p.dot(y), p.dot(z))
    fun relativeTo(parent: Basis) = Basis(parent.local(x), parent.local(y), parent.local(z))
    fun rotate(axis: Vec3, angle: Double): Basis {
        val c = cos(angle)
        val s = sin(angle)
        fun turn(p: Vec3) = p * c + axis.cross(p) * s + axis * (axis.dot(p) * (1 - c))
        return Basis(turn(x), turn(y), turn(z))
    }
    fun aim(bind: Vec3, direction: Vec3?): Basis {
        val a = world(bind).normalized() ?: return this
        val b = direction?.normalized() ?: return this
        val cross = a.cross(b)
        val dot = a.dot(b).coerceIn(-1.0, 1.0)
        if (cross.length() < 1e-7 && dot >= 0) return this
        val axis = cross.normalized() ?: a.cross(if (abs(a.dot(y)) < .8) y else x).normalized() ?: return this
        return rotate(axis, atan2(cross.length(), dot))
    }
    fun matrix(p: Vec3) = floatArrayOf(
        x.x.toFloat(), x.y.toFloat(), x.z.toFloat(), 0f, y.x.toFloat(), y.y.toFloat(), y.z.toFloat(), 0f,
        z.x.toFloat(), z.y.toFloat(), z.z.toFloat(), 0f, p.x.toFloat(), p.y.toFloat(), p.z.toFloat(), 1f)

    companion object {
        val identity = Basis(Vec3(1.0,0.0,0.0), Vec3(0.0,1.0,0.0), Vec3(0.0,0.0,1.0))
        fun from(frame: SegmentTransform): Basis {
            val m = frame.matrix
            fun column(i: Int) = checkNotNull(Vec3(m[i].toDouble(), m[i+1].toDouble(), m[i+2].toDouble()).normalized())
            return Basis(column(0), column(4), column(8))
        }
    }
}

internal class AthleteRetarget(private val rest: Map<String, Vec3>) {
    companion object {
        val names = listOf("Hips", "Chest", "Neck", "Head") + listOf("Left", "Right").flatMap { side ->
            listOf("Clavicle","UpperArm","Forearm","Hand","Thigh","Shin","Foot").map { side + it }
        }
    }
    init { require(names.all(rest::containsKey)) { "Incomplete athlete rig" } }

    /** Result contains local transforms. All limb translations stay at their authored bind lengths. */
    fun pose(avatar: AvatarPose): Map<String, FloatArray> = evaluate(avatar).transforms
    data class Result(val transforms: Map<String, FloatArray>, val correctives: FloatArray)

    fun evaluate(avatar: AvatarPose): Result {
        val torso = avatar.torso ?: return Result(emptyMap(), FloatArray(4))
        val hips = avatar.pelvisFrame ?: torso
        val pelvis = Basis.from(hips)
        val chest = Basis.from(torso)
        val output = HashMap<String,FloatArray>(names.size)
        val correctives = FloatArray(4)
        fun bone(name: String, rotation: Basis, parent: Basis, offset: Vec3 = rest.getValue(name)) {
            output[name] = rotation.relativeTo(parent).matrix(offset)
        }
        val hipCenter = hips.center - pelvis.y * (hips.length / 2)
        bone("Hips", pelvis, Basis.identity, hipCenter)
        bone("Chest", chest, pelvis)
        val neck = chest.aim(rest.getValue("Head"), avatar.neck?.let { Basis.from(it).y })
        bone("Neck", neck, chest)
        bone("Head", avatar.skull?.let(Basis::from) ?: neck, neck)

        val links = avatar.segments + avatar.estimatedArms + avatar.neutralArms + avatar.estimatedLegs + avatar.neutralLegs
        fun direction(a: Int, b: Int) = links.firstOrNull { it.fromId == a && it.toId == b }?.transform?.let { Basis.from(it).y }
        for ((s, side) in listOf("Left","Right").withIndex()) {
            fun bind(part: String) = rest.getValue(side + part)
            val upperDirection = direction(11+s,13+s)
            val foreDirection = direction(13+s,15+s)
            // Share elevation with the shoulder girdle when the arm reaches beyond horizontal.
            val elevation = upperDirection?.dot(chest.y)?.coerceIn(0.0,1.0) ?: 0.0
            val collarToShoulder = bind("UpperArm")
            val clavicle = chest.aim(collarToShoulder, chest.world(collarToShoulder) +
                chest.y * (elevation * .38 * collarToShoulder.length()))
            bone(side+"Clavicle", clavicle, chest)
            var upper = clavicle.aim(bind("Forearm"), upperDirection)
            if (upperDirection != null && foreDirection != null) {
                val axis = upperDirection
                val observed = foreDirection - axis * axis.dot(foreDirection)
                val distal = upper.world(bind("Hand"))
                val plane = (distal - axis * axis.dot(distal)).normalized()
                if (plane != null && observed.length() > .1) {
                    val observedPlane = observed * (1.0 / observed.length())
                    // Sinusoidal response is continuous when a projected bend crosses the
                    // antipode. At that singularity neither sign of humeral twist is determined.
                    val twist = axis.dot(plane.cross(observedPlane)).coerceIn(-1.0,1.0)
                    // Near full extension, the elbow plane carries almost no humeral roll information.
                    val weight = ((observed.length() - .1) / .4).coerceIn(0.0, 1.0)
                    upper = upper.rotate(axis, twist * PI*.5 * weight)
                }
                val flexion = acos(axis.dot(foreDirection).coerceIn(-1.0,1.0))
                correctives[2+s] = ((flexion - PI / 6) / Math.toRadians(80.0)).coerceIn(0.0,1.0).toFloat()
            }
            correctives[s] = (elevation / .7071).coerceAtMost(1.0).toFloat()
            bone(side+"UpperArm", upper, clavicle)
            val fore = upper.aim(bind("Hand"), foreDirection)
            bone(side+"Forearm", fore, upper)
            val palm = (avatar.palms + avatar.estimatedArms + avatar.neutralArms).firstOrNull {
                it.fromId == 15+s && it.toId == 19+s
            }
            bone(side+"Hand", fore.aim(bind("Hand"), palm?.let { Basis.from(it.transform).y }), fore)
            val thigh = pelvis.aim(bind("Shin"), direction(23+s,25+s))
            bone(side+"Thigh", thigh, pelvis)
            val shin = thigh.aim(bind("Foot"), direction(25+s,27+s))
            bone(side+"Shin", shin, thigh)
            val shoe = (avatar.shoes + avatar.estimatedLegs + avatar.neutralLegs).firstOrNull { it.fromId == 29+s && it.toId == 31+s }
            bone(side+"Foot", shin.aim(Basis.identity.z, shoe?.let { Basis.from(it.transform).y }), shin)
        }
        return Result(output, correctives)
    }
}
