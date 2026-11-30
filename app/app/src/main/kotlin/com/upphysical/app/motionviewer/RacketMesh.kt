package com.upphysical.app.motionviewer

import com.upphysical.app.tennis.TennisSceneFrame
import com.upphysical.app.tennis.estimatedHead
import com.upphysical.motion.AvatarPose
import com.upphysical.motion.MotionFrame
import com.upphysical.motion.Vec3
import com.upphysical.motion.segmentTransform
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

internal data class RacketDirection(val us: Long, val wrist: Int, val axis: Vec3) {
    fun transformFor(avatar: AvatarPose, positionUs: Long?) = if (positionUs != us) null else {
        avatar.joints.firstOrNull { it.id == wrist }?.let { hand ->
            // Illustrative adult racket, held at the grip. Face and axis lie in the camera image plane.
            segmentTransform(hand.position - axis * .055, hand.position + axis * .615, .67, .67)
        }
    }
}

internal fun racketDirection(frame: TennisSceneFrame?, pose: MotionFrame?): RacketDirection? {
    if (frame == null || frame.positionUs != pose?.timestampUs) return null
    val points = pose.imageLandmarks ?: return null
    val head = frame.equipment.estimatedHead(points, frame.image.width, frame.image.height) ?: return null
    val wrist = points[head.wristIndex]
    val axis = Vec3((head.x - wrist.x) * frame.image.width, (wrist.y - head.y) * frame.image.height, 0.0)
    return axis.normalized()?.let { RacketDirection(frame.positionUs, head.wristIndex, it) }
}

/** Open elliptical hoop, throat, wrapped grip and a string bed. Local Y spans -0.5 to +0.5. */
internal object RacketMesh {
    fun vertices(): FloatArray {
        val vertices = ArrayList<Float>()
        fun tube(a: Vec3, b: Vec3, radius: Double, rgb: Int) {
            val side = Vec3(-(b.y-a.y), b.x-a.x, 0.0).normalized() ?: return
            fun vertex(center: Vec3, index: Int) {
                val angle = index * PI / 3
                val normal = side * cos(angle) + Vec3(0.0, 0.0, sin(angle))
                val point = center + normal * radius
                for (v in listOf(point.x,point.y,point.z,normal.x,normal.y,normal.z)) vertices.add(v.toFloat())
                for (shift in listOf(16, 8, 0)) vertices.add(((rgb shr shift) and 255) / 255f)
            }
            for (i in 0 until 6) {
                vertex(a,i); vertex(b,i); vertex(a,i+1)
                vertex(a,i+1); vertex(b,i); vertex(b,i+1)
            }
        }
        fun p(x: Double, y: Double) = Vec3(x, y, 0.0)
        val rim = 0xFFB455
        tube(p(0.0,-.5), p(0.0,-.26), .028, 0xE7E2D7)
        tube(p(0.0,-.26), p(0.0,-.16), .017, rim)
        val cx = .175; val cy = .222; val y = .274
        fun hoop(t: Double) = p(cx * cos(t), y + cy * sin(t))
        for (sign in listOf(-1,1)) tube(p(0.0,-.16),p(sign * cx * .707,y - cy * .707),.012,rim)
        for (i in 0 until 32) tube(hoop(i * PI / 16),hoop((i+1) * PI / 16),.012,rim)
        for (i in -3..3) {
            val fraction = i / 4.0
            val extent = sqrt(1 - fraction * fraction)
            tube(p(fraction*cx,y-extent*cy),p(fraction*cx,y+extent*cy),.0035,0xDCE5D9)
            tube(p(-extent*cx,y+fraction*cy),p(extent*cx,y+fraction*cy),.0035,0xDCE5D9)
        }
        return vertices.toFloatArray()
    }
}
