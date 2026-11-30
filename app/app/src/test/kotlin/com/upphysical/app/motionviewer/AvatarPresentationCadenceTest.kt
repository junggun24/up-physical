package com.upphysical.app.motionviewer

import com.upphysical.app.tennis.RacketPlaybackMode
import com.upphysical.motion.AvatarPose
import com.upphysical.motion.DisplayPoseSample
import com.upphysical.motion.MotionFrame
import com.upphysical.motion.MotionFrameSource
import com.upphysical.motion.MotionLandmark
import com.upphysical.motion.Vec3
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AvatarPresentationCadenceTest {
    @Test fun presentationKeepsDistinctTimesAt120And180Hz() {
        for (refreshRate in listOf(120, 180)) {
            val durationUs = 1_000_000L
            var previousUs = -1L
            val accepted = (0..refreshRate).map { it * durationUs / refreshRate }.filter { requestedUs ->
                shouldPresentAvatarFrame(previousUs, requestedUs, durationUs).also { if (it) previousUs = requestedUs }
            }
            assertEquals("$refreshRate Hz display samples", refreshRate + 1, accepted.size)
        }
    }

    @Test fun sourceGridRoundTripsFlooredTimestampsAndExactEnd() {
        for (tick in listOf(0L, 1L, 2L, 59L, 60L, 61L, 216_001L)) {
            val time = AvatarPoseGrid.time(tick)
            assertEquals(tick, AvatarPoseGrid.tickAtOrBefore(time))
            assertEquals(tick, AvatarPoseGrid.tickAtOrBefore(time + 8_000))
            assertEquals(time + 9_000, AvatarPoseGrid.next(time, time + 9_000))
            assertEquals(AvatarPoseGrid.time(tick + 1), AvatarPoseGrid.next(time + 8_000, time + 30_000))
        }
        assertFalse(shouldPresentAvatarFrame(30_000, 30_000, 100_000))
        assertFalse(shouldPresentAvatarFrame(100_000, 100_000, 100_000))
    }

    @Test fun intermediateDisplayUsesARigidLimbAndHandContinuousRacket() {
        val left = key(0, 0.0, .1f, racketAngle = 170.0)
        val right = key(16_666, 60.0, .5f, racketAngle = -170.0)
        val segment = AvatarPoseSegment.prepare(left, right, source())
        val middle = segment.sample(8_333)
        assertTrue(middle.interpolated)
        assertEquals(8_333L, middle.poseUs)
        assertSame(left.rig, segment.sample(left.us).rig)
        assertSame(right.rig, segment.sample(right.us).rig)
        assertSame(right.rig, segment.sample(right.us + 1).rig)
        val matrix = middle.rig.transforms.getValue("RightForearm")
        assertEquals(.25, matrix[12].toDouble(), 1e-6)
        assertEquals(Math.toRadians(30.0), RigRotation.fromMatrix(matrix).distance(RigRotation.identity), 1e-6)
        for (us in listOf(5_555L, 11_111L)) {
            val at180Hz = segment.sample(us)
            val orientation = RigRotation.fromMatrix(at180Hz.rig.transforms.getValue("RightForearm"))
            assertTrue(at180Hz.interpolated)
            assertEquals(us, at180Hz.poseUs)
            assertEquals(Math.toRadians(60.0) * us / right.us, orientation.distance(RigRotation.identity), 1e-6)
        }
        assertEquals(.3, middle.rig.correctives[0].toDouble(), 1e-6)
        assertEquals(16, middle.racket?.wristIndex)
        assertEquals(-1.0, middle.racket!!.x.toDouble(), 1e-6)
        assertEquals(0.0, middle.racket.y.toDouble(), 1e-6)
    }

    @Test fun sampleDoesNotCrossHoldMissingCutOrWristIdentity() {
        val left = key(0, 0.0, .1f)
        val right = key(16_666, 45.0, .9f)
        val candidates = listOf(
            right.copy(display = right.display.copy(referenceUs = 250_000)) to source(),
            right.copy(display = right.display.copy(sample = null)) to source(),
            right.copy(display = right.display.copy(sample = DisplayPoseSample(frame(16_666, imageOffset = .5), false))) to source(),
            right.copy(racket = right.racket!!.copy(direction = right.racket.direction.copy(wristIndex = 15))) to source(),
            right to source(MotionFrame(8_333, null, null)),
        )
        for ((heldOrCut, recording) in candidates) {
            val segment = AvatarPoseSegment.prepare(left, heldOrCut, recording)
            assertFalse(segment.sample(8_333).interpolated)
            assertSame(left.rig, segment.sample(8_333).rig)
            assertSame(heldOrCut.rig, segment.sample(16_666).rig)
        }
    }

    @Test fun ambiguousHalfTurnDoesNotInventAnAxisAndTaperDoesNotPop() {
        val left = key(0, 0.0, 0f)
        fun sample(angle: Double): RigRotation {
            val right = key(16_666, angle, .5f)
            val segment = AvatarPoseSegment.prepare(left, right, source())
            return RigRotation.fromMatrix(segment.sample(8_333).rig.transforms.getValue("RightForearm"))
        }
        assertEquals(0.0, sample(179.9).distance(sample(180.1)), 1e-6)
        assertTrue(sample(144.9).distance(sample(145.1)) < Math.toRadians(1.0))
    }

    private fun key(us: Long, angle: Double, morph: Float, racketAngle: Double = 0.0): AvatarPoseKey {
        val display = ViewerPose(AvatarPose(), DisplayPoseSample(frame(us), inferred = false))
        val rig = AthleteRetarget.Result(mapOf(
            "RightForearm" to RigRotation.exp(Vec3(0.0, 0.0, Math.toRadians(angle))).basis().matrix(Vec3(.25, 0.0, 0.0)),
        ), floatArrayOf(morph))
        val racketRad = Math.toRadians(racketAngle)
        val racket = DisplayedRacket(AthleteRacketDirection(16, cos(racketRad).toFloat(), sin(racketRad).toFloat()), RacketPlaybackMode.Observed)
        return AvatarPoseKey(us, display, DisplayStatus(PoseStatus.Ready), rig, racket)
    }

    private fun frame(us: Long, imageOffset: Double = 0.0): MotionFrame {
        val world = List(33) { i -> MotionLandmark(if (i % 2 == 0) -.15 else .15, if (i < 23) -.4 else .0, 0.0, .99) }
        val image = List(33) { i -> MotionLandmark((if (i % 2 == 0) .43 else .57) + imageOffset, if (i < 23) .37 else .56, 0.0, .99) }
        return MotionFrame(us, world, image)
    }

    private fun source(interior: MotionFrame? = null) = object : MotionFrameSource {
        override val durationUs = 16_666L
        override fun frameAt(positionUs: Long): MotionFrame? = interior?.takeIf { it.timestampUs == positionUs }
        override fun nextRecordedUs(afterUs: Long, throughUs: Long): Long? =
            interior?.timestampUs?.takeIf { it > afterUs && it <= throughUs }
    }
}
