package com.upphysical.motion

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MannequinGeometryTest {
    private fun figure() = MutableList(33) { MotionLandmark(0.0, 0.0, 0.0, 0.0) }.apply {
        fun joint(i: Int, x: Double, y: Double, z: Double) { this[i] = MotionLandmark(x, -y, -z, .95) }
        joint(11, .20, .48, 0.0); joint(12, -.20, .48, 0.0)
        joint(23, 0.0, 0.0, -.14); joint(24, 0.0, 0.0, .14)
        joint(7, .08, .67, 0.0); joint(8, -.08, .67, 0.0); joint(0, 0.0, .66, .10)
        joint(15, .5, .3, .02); joint(17, .53, .19, .02); joint(19, .46, .18, .02)
        joint(27, .10, -.80, 0.0); joint(29, .10, -.88, -.05); joint(31, .10, -.89, .18)
    }

    @Test fun `shirt follows both hip and shoulder twist with measured widths`() {
        val pose = AvatarGeometry.build(MotionFrame(0, figure()))
        val hip = assertNotNull(pose.pelvisFrame).matrix
        val shoulder = assertNotNull(pose.torso).matrix
        assertEquals(.14f, kotlin.math.abs(hip[2]), .0001f)
        assertEquals(.20f, kotlin.math.abs(shoulder[0]), .0001f)
        assertEquals(hip[13], shoulder[13])
    }

    @Test fun `palm shoe neck and head appear only with usable observations`() {
        val data = figure()
        val pose = AvatarGeometry.build(MotionFrame(0, data))
        assertTrue(pose.palms.single().transform.length > .08)
        val shoe = pose.shoes.single().transform
        assertTrue(shoe.matrix[9] > 0f) // top of shoe points towards the ankle
        assertNotNull(pose.neck)
        assertTrue(assertNotNull(pose.skull).matrix[5] > 0f)
        data[17] = data[17].copy(visibility = .1)
        data[29] = data[29].copy(visibility = .1)
        data[8] = data[8].copy(visibility = .1)
        val partial = AvatarGeometry.build(MotionFrame(0, data))
        assertTrue(partial.palms.isEmpty() && partial.shoes.isEmpty())
        assertNull(partial.skull)
        assertNull(partial.neck)
        assertTrue(partial.joints.any { it.id == 15 })
    }

    @Test fun `partial fingertip and toe observations keep shaped hand and foot estimates`() {
        val data = figure().apply {
            this[17] = this[17].copy(visibility = .1)
            this[29] = this[29].copy(visibility = .1)
        }
        val motion = MotionFrame(0, data)
        val shown = AvatarGeometry.build(motion)
        val hand = shown.estimatedArms.single { it.guideSurface == GuideSurface.HAND }
        val shoe = shown.estimatedLegs.single { it.guideSurface == GuideSurface.SHOE }
        assertTrue((hand.end(-.5) - data[15].graphicsPosition()).length() < 1e-5)
        assertTrue((hand.end(.5) - data[19].graphicsPosition()).length() < .025)
        assertTrue((shoe.end(.5) - data[31].graphicsPosition()).length() < 1e-5)
        assertTrue(hand.guideMaterial >= 1f && shoe.guideMaterial >= 1f)
        assertTrue(shown.palms.isEmpty() && shown.shoes.isEmpty())
        val observed = AvatarGeometry.build(motion, includeLegGuides = false)
        assertTrue(observed.estimatedArms.isEmpty() && observed.estimatedLegs.isEmpty())
    }

    @Test fun `neutral limbs only complete unobserved chains and never change the measured geometry`() {
        val data = figure() // Left foot is visible, right leg is unobserved.
        val raw = AvatarGeometry.build(MotionFrame(0, data), includeLegGuides = false)
        val display = AvatarGeometry.build(MotionFrame(0, data))
        assertTrue(raw.neutralLegs.isEmpty())
        assertEquals(listOf(24 to 26, 26 to 28, 30 to 32), display.neutralLegs.map { it.fromId to it.toId })
        assertEquals(raw.joints, display.joints)
        assertTrue(display.segments.none { it.toId == 26 || it.toId == 28 })
        assertTrue(display.shoes.none { it.toId == 32 })
        // Out-of-view estimates at arbitrary positions cannot steer the neutral guides.
        data[26] = MotionLandmark(40.0, -32.0, 22.0, .05)
        val moved = AvatarGeometry.build(MotionFrame(0, data)).neutralLegs
        assertEquals(display.neutralLegs.map { it.transform.center }, moved.map { it.transform.center })
        // A tracked right thigh replaces its guide. Only the rest extends from the measured knee.
        data[26] = MotionLandmark(.12, .31, -.11, .85)
        val partial = AvatarGeometry.build(MotionFrame(0, data))
        assertTrue(partial.segments.any { it.fromId == 24 && it.toId == 26 })
        assertEquals(listOf(26, 30), partial.neutralLegs.map { it.fromId })
        val calf = partial.neutralLegs.first().transform.matrix
        assertEquals(.12, (calf[12] - .5 * calf[4]), 1e-6)
        assertEquals(-.31, (calf[13] - .5 * calf[5]), 1e-6)
        data[28] = MotionLandmark(.15, .66, -.06, .9)
        assertEquals(listOf(GuideSurface.SHOE), AvatarGeometry.build(MotionFrame(0, data)).neutralLegs.map { it.guideSurface })
    }

    @Test fun `neutral legs require observed torso and a resolvable pelvic basis`() {
        val data = figure()
        data[11] = data[11].copy(visibility = .1)
        assertTrue(AvatarGeometry.build(MotionFrame(0, data)).neutralLegs.isEmpty())
        val collapsed = figure().apply { this[24] = this[23] }
        assertTrue(AvatarGeometry.build(MotionFrame(0, collapsed)).neutralLegs.isEmpty())
        assertTrue(AvatarGeometry.build(MotionFrame(0, null)).neutralLegs.isEmpty())
    }

    @Test fun `uncertain legs follow only in-frame proportionate observations in a connected chain`() {
        val world = figure().apply {
            this[26] = MotionLandmark(.10, .38, -.05, .36)
            this[28] = MotionLandmark(.12, .75, -.06, .34)
        }
        val image = MutableList(33) { MotionLandmark(.5, .5, 0.0, .95) }.apply {
            this[26] = MotionLandmark(.52, .68, 0.0, .36)
            this[28] = MotionLandmark(.54, .84, 0.0, .34)
        }
        fun display() = AvatarGeometry.build(MotionFrame(0, world, image))
        fun rightEstimated() = display().estimatedLegs.filter { it.fromId % 2 == 0 }
        val shown = display()
        assertEquals(listOf(24 to 26, 26 to 28), rightEstimated().map { it.fromId to it.toId })
        assertTrue(shown.joints.none { it.id == 26 || it.id == 28 })
        assertEquals(listOf(GuideSurface.SHOE), shown.neutralLegs.map { it.guideSurface })
        assertTrue(AvatarGeometry.build(MotionFrame(0, world)).estimatedLegs.none { it.fromId % 2 == 0 })
        assertTrue(AvatarGeometry.build(MotionFrame(0, world, image), includeLegGuides = false).estimatedLegs.isEmpty())
        // The ankle can guide a hinge; the out-of-frame or implausible knee must not steer it.
        image[26] = image[26].copy(x = 1.08)
        val fitted = rightEstimated().single { it.fromId == 24 }.end(.5)
        world[26] = world[26].copy(y = 1.65)
        image[26] = image[26].copy(x = .52)
        assertEquals(fitted, rightEstimated().single { it.fromId == 24 }.end(.5))
        world[26] = world[26].copy(y = .38)
        image[28] = image[28].copy(visibility = .19)
        val mixed = display()
        assertEquals(listOf(24), mixed.estimatedLegs.filter { it.fromId % 2 == 0 }.map { it.fromId })
        assertEquals(listOf(26, 30), mixed.neutralLegs.map { it.fromId })
    }

    private fun AvatarSegment.end(t: Double): Vec3 = transform.matrix.let {
        Vec3(it[12] + t * it[4], it[13] + t * it[5], it[14] + t * it[6])
    }

    @Test fun `a missing elbow and knee connect to their supported wrist and ankle`() {
        val data = figure()
        val pose = AvatarGeometry.build(MotionFrame(0, data))
        for ((chain, id) in listOf(pose.estimatedArms to 11, pose.estimatedLegs to 23)) {
            val upper = chain.single { it.fromId == id }
            val lower = chain.single { it.fromId == id + 2 }
            assertTrue((upper.end(-.5) - data[id].graphicsPosition()).length() < 1e-5)
            assertTrue((upper.end(.5) - lower.end(-.5)).length() < 1e-5)
            assertTrue((lower.end(.5) - data[id + 4].graphicsPosition()).length() < 1e-5)
            assertTrue(upper.transform.length > .12 && lower.transform.length > .12)
        }
        val strict = AvatarGeometry.build(MotionFrame(0, data), includeLegGuides = false)
        assertTrue(strict.estimatedArms.isEmpty() && strict.estimatedLegs.isEmpty())
    }

    @Test fun `fresh temporal joint evidence drives amber geometry without elevating its saved confidence`() {
        val data = figure()
        data[13] = MotionLandmark(.41, -.41, -.09, .1)
        val frame = MotionFrame(0, data)
        val display = AvatarGeometry.build(frame, recoveredJoints = setOf(13))
        assertTrue((display.estimatedArms.single { it.fromId == 11 }.end(.5) - data[13].graphicsPosition()).length() < 1e-5)
        assertTrue(display.joints.none { it.id == 13 })
        assertEquals(.1, frame.landmarks!![13].visibility)
    }

    @Test fun `confidence thresholds blend displayed arm position across both cutoffs`() {
        val data = figure()
        data[15] = data[15].copy(visibility = .01)
        val image = MutableList(33) { MotionLandmark(.5, .5, 0.0, .95) }.apply {
            this[13] = MotionLandmark(.69, .58, 0.0, .95)
        }
        fun elbow(conf: Double): Vec3 {
            data[13] = MotionLandmark(.48, -.40, -.05, conf)
            val p = AvatarGeometry.build(MotionFrame(0, data, image))
            return (p.segments + p.estimatedArms + p.neutralArms).single { it.fromId == 11 && it.toId == 13 }.end(.5)
        }
        assertTrue((elbow(.249) - elbow(.251)).length() < .003)
        assertTrue((elbow(.599) - elbow(.601)).length() < .003)
        assertTrue((elbow(.251) - elbow(.599)).length() > .1)
    }

    @Test fun `missing hand and shoe geometry terminates at the supported wrist and ankle`() {
        val data = figure().apply {
            for (i in listOf(17, 19, 21, 29, 31)) this[i] = this[i].copy(visibility = .1)
        }
        val frame = MotionFrame(0, data)
        val p = AvatarGeometry.build(frame)
        val hand = p.neutralArms.single { it.fromId == 15 && it.guideSurface == GuideSurface.HAND }
        val shoe = p.neutralLegs.single { it.fromId == 29 && it.guideSurface == GuideSurface.SHOE }
        assertTrue((hand.end(-.5) - data[15].graphicsPosition()).length() < 1e-5)
        assertTrue((shoe.end(-.5) - data[27].graphicsPosition()).length() < .09)
        assertTrue(p.palms.isEmpty() && p.shoes.isEmpty())
        val strict = AvatarGeometry.build(frame, includeLegGuides = false)
        assertTrue(strict.neutralArms.isEmpty() && strict.neutralLegs.isEmpty())
        val complete = AvatarGeometry.build(MotionFrame(0, figure()))
        assertTrue(complete.neutralArms.none { it.fromId == 15 && it.guideSurface == GuideSurface.HAND })
        assertTrue(complete.neutralLegs.none { it.fromId == 29 && it.guideSurface == GuideSurface.SHOE })
    }

    @Test fun `visible fingertips stay attached as weak wrist evidence returns`() {
        val data = figure()
        val screen = MutableList(33) { MotionLandmark(.45, .40, 0.0, .95) }.apply {
            this[15] = MotionLandmark(.65, .52, 0.0, .95)
        }
        fun wrist(conf: Double): Vec3 {
            data[15] = data[15].copy(visibility = conf)
            val p = AvatarGeometry.build(MotionFrame(0, data, screen))
            val lower = p.estimatedArms.single { it.fromId == 13 && it.toId == 15 }
            val link = p.estimatedArms.single { it.fromId == 15 && it.toId == 19 && it.guideSurface == GuideSurface.LINK }
            assertTrue((lower.end(.5) - link.end(-.5)).length() < 1e-5)
            assertTrue((data[19].graphicsPosition() - link.end(.5)).length() < 1e-5)
            return lower.end(.5)
        }
        assertTrue((wrist(.249) - wrist(.251)).length() < .002)
        assertTrue((wrist(.599) - data[15].graphicsPosition()).length() < .002)
    }
}
