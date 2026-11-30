package com.upphysical.app.motionviewer

import com.upphysical.motion.MotionFrame
import com.upphysical.motion.MotionLandmark
import com.upphysical.motion.MotionPreview
import com.upphysical.motion.MotionTimeline
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertEquals

class AvatarCoverageTest {
    private val points = List(33) { id ->
        val x = if (id % 2 == 0) -.14 else .14
        val y = when (id) {
            11, 12 -> -.45
            13, 14 -> -.22
            15, 16, 23, 24 -> 0.0
            25, 26 -> .39
            27, 28 -> .76
            else -> -.58
        }
        MotionLandmark(x, y, id * .001, .95)
    }
    private val image = points.map { it.copy(x = .45 + it.x, y = .4 + it.y * .4) }
    private fun measure(vararg frames: MotionFrame): AvatarCoverage {
        val timeline = MotionTimeline(MotionPreview(captureId = "7911d026-2942-48cd-bf8b-f28b17b42d1e",
            sourceSha256 = "a".repeat(64), modelId = "test", modelSha256 = "b".repeat(64),
            durationUs = 3_000_000, frames = frames.toList()))
        return measureAvatarCoverage(timeline)
    }

    @Test fun countsEachSavedTimestampOnceAndNeverCountsAHeldOrInferredPoseAsObserved() {
        val result = measure(MotionFrame(100_000, points, image), MotionFrame(124_000, null),
            MotionFrame(150_000, points, image), MotionFrame(300_000, null), MotionFrame(1_650_000, null))
        assertEquals(5, result.total)
        assertEquals(2, result.observed)
        assertEquals(2, result.majorJointsVisible)
        assertEquals(4, result.bodyDrawn)
        assertEquals(4, result.allLimbsDrawn)
        assertEquals(1, result.interpolated)
        assertEquals(1, result.held)
    }

    @Test fun sourceMeasureRequiresInFrameAndConfidentWorldAndImageLandmarksDespiteDrawableAvatar() {
        val lowWorld = points.toMutableList().apply { this[25] = this[25].copy(visibility = .59) }
        val lowImage = image.toMutableList().apply { this[25] = this[25].copy(visibility = .59) }
        val outside = image.toMutableList().apply { this[25] = this[25].copy(x = 1.01) }
        val result = measure(MotionFrame(0, lowWorld, image), MotionFrame(16_666, points, lowImage),
            MotionFrame(33_333, points, outside), MotionFrame(50_000, points))
        assertEquals(4, result.observed)
        assertEquals(3, result.imageTracked)
        assertEquals(0, result.majorJointsVisible)
        assertEquals(4, result.allLimbsDrawn)
    }

    @Test fun aSingleVisibleJointIsNotACompleteBodyAndMissingImageDataStaysUnknown() {
        val oneJoint = points.mapIndexed { id, point -> point.copy(visibility = if (id == 11) 1.0 else .01) }
        val result = measure(MotionFrame(0, oneJoint), MotionFrame(1_000_000, null))
        assertEquals(1, result.bodyDrawn)
        assertEquals(0, result.allLimbsDrawn)
        assertEquals(0, result.imageTracked)
        assertEquals(0, result.held)
    }

    @Test fun wristsHaveIndependentCountsOnTheOriginalTimeline() {
        val hiddenLeft = image.toMutableList().apply { this[15] = this[15].copy(visibility = .59) }
        val cutoff = image.toMutableList().apply { this[16] = this[16].copy(visibility = .60) }
        val result = measure(MotionFrame(0, points, hiddenLeft), MotionFrame(20_000, points, cutoff), MotionFrame(40_000, null))
        assertEquals(1, result.leftWristVisible)
        assertEquals(2, result.rightWristVisible)
        assertEquals(3, result.total)
    }

    @Test fun invalidCountsCannotBeRestoredAsValidCoverage() {
        val result = measure(MotionFrame(0, points, image))
        assertFailsWith<IllegalArgumentException> { result.copy(held = 2) }
        assertFailsWith<IllegalArgumentException> { result.copy(bodyDrawn = 0) }
        assertFailsWith<IllegalArgumentException> { result.copy(imageTracked = 0) }
        assertFailsWith<IllegalArgumentException> { result.copy(held = 1, interpolated = 1) }
    }
}
