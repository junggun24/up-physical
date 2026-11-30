package com.upphysical.app.motionviewer

import com.upphysical.motion.*
import kotlin.test.*

class AthleteRetargetTest {
    private val rest = AthleteRetarget.names.associateWith {
        when {
            it.endsWith("Forearm") || it.endsWith("Hand") -> Vec3(.24, -.08, .04)
            it.endsWith("UpperArm") -> Vec3(.16, .01, -.04)
            it.endsWith("Foot") || it.endsWith("Shin") -> Vec3(0.0, -.36, .02)
            else -> Vec3(0.0, .2, 0.0)
        }
    }

    @Test fun overheadSwingMovesCollarAndKeepsTheRaisedArmAndBentElbowOnTheirObservedAxes() {
        val rig = AthleteRetarget(rest)
        fun segment(from: Int, to: Int, start: Vec3, end: Vec3) =
            AvatarSegment(from,to, checkNotNull(segmentTransform(start,end,.04)))
        val shoulder = Vec3(.18,.50,0.0)
        val elbow = shoulder + Vec3(.03,.24,.02)
        val wrist = elbow + Vec3(-.20,-.08,.12)
        val torso = segmentTransform(Vec3.ZERO,Vec3(0.0,.50,0.0),.18,.12,Vec3(1.0,0.0,0.0))!!
        val avatar = AvatarPose(torso = torso, pelvisFrame = torso, segments = listOf(segment(11,13,shoulder,elbow),
            segment(13,15,elbow,wrist)))
        val result = rig.evaluate(avatar)
        fun rotate(m: FloatArray,p: Vec3) = Vec3(
            m[0]*p.x + m[4]*p.y + m[8]*p.z, m[1]*p.x + m[5]*p.y + m[9]*p.z, m[2]*p.x + m[6]*p.y + m[10]*p.z)
        fun world(p: Vec3, vararg parentChain: String) = parentChain.fold(p) { v, id ->
            rotate(result.transforms.getValue(id),v)
        }
        val upper = world(rest.getValue("LeftForearm"),"LeftUpperArm","LeftClavicle","Chest","Hips")
        val lower = world(rest.getValue("LeftHand"),"LeftForearm","LeftUpperArm","LeftClavicle","Chest","Hips")
        assertTrue(upper.normalized()!!.dot((elbow-shoulder).normalized()!!) > .99999)
        assertTrue(lower.normalized()!!.dot((wrist-elbow).normalized()!!) > .99999)
        assertTrue(world(rest.getValue("LeftUpperArm"),"LeftClavicle").y > rest.getValue("LeftUpperArm").y)
        assertEquals(1f,result.correctives[0])
        assertEquals(0f,result.correctives[1])
        assertTrue(result.correctives[2] > .5)
        assertTrue(rig.pose(AvatarPose()).isEmpty())
    }
}
