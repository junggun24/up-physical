package com.upphysical.app.motionviewer

import com.upphysical.motion.AvatarJoint
import com.upphysical.motion.AvatarPose
import com.upphysical.motion.Vec3
import kotlin.test.*

class RacketMeshTest {
    @Test fun requiresSelectedObservedWristAndSameTimestamp() {
        val hand = AvatarJoint(16, Vec3(.2,.4,.1), .025)
        val avatar = AvatarPose(joints=listOf(hand))
        val direction = RacketDirection(50L,16, Vec3(0.0,1.0,0.0))
        val transform = assertNotNull(direction.transformFor(avatar, 50L))
        assertTrue(transform.center.y > hand.position.y)
        assertEquals(hand.position.z, transform.center.z, 1e-8)
        assertNull(direction.transformFor(avatar, 51L))
        assertNull(direction.copy(wrist=15).transformFor(avatar,50L))
        assertNull(direction.transformFor(AvatarPose(),50L))
    }

    @Test fun meshHasGripOpenHeadAndStrings() {
        val data = RacketMesh.vertices()
        assertTrue(data.size % 27 == 0 && data.all { it.isFinite() })
        val points = data.toList().chunked(9)
        assertTrue(points.any { it[1] < -.45f })
        assertTrue(points.any { it[0] > .16f && it[1] > .12f })
        assertTrue(points.any { it[1] > .48f })
        assertTrue(points.all { kotlin.math.abs(it[2]) < .05f })
    }
}
