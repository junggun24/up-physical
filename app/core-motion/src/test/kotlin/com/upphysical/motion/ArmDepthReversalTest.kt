package com.upphysical.motion

import kotlin.test.*

class ArmDepthReversalTest {
    private fun frames(reversed: IntRange, screenJump: Boolean = false): List<MotionFrame> =
        (0..9).map { i ->
            val flip = i in reversed
            val world = MutableList(33) { MotionLandmark(.0, .0, .0, .95) }
            for (id in listOf(11, 12, 23, 24))
                world[id] = world[id].copy(x = if (id % 2 == 0) -.14 else .14, y = if (id < 20) -.4 else .0)
            world[14] = MotionLandmark(-.29 + i * .01, -.47, if (flip) .04 else -.16, .95)
            world[16] = MotionLandmark(-.41 + i * .02, -.55, if (flip) .20 else -.29, .95)
            for (id in listOf(18, 20, 22)) world[id] = world[16].copy(z = world[16].z + .03)
            val image = world.mapIndexed { id, p -> p.copy(x = .5 + p.x * .3 +
                (if (screenJump && flip && id == 16) .12 else .0), y = .5 + p.y * .3) }
            MotionFrame(i * 16_667L, world, image)
        }

    private fun timeline(frames: List<MotionFrame>) = MotionTimeline(MotionPreview(
        captureId = "7911d026-2942-48cd-bf8b-f28b17b42d1e", sourceSha256 = "a".repeat(64),
        modelId = "fixture", modelSha256 = "b".repeat(64), durationUs = frames.last().timestampUs + 1, frames = frames))

    @Test fun briefDepthExcursionWithContinuousImageMotionIsRepairedForPlaybackOnly() {
        for (range in listOf(4..4, 4..5)) {
            val raw = frames(range)
            val timeline = timeline(raw)
            for (i in range) {
                val sample = timeline.displaySampleAt(raw[i].timestampUs)!!
                val points = sample.frame.landmarks!!
                assertTrue(points[16].z - points[12].z < -.15, "Wrist still flipped at frame $i")
                assertTrue(points[14].z < points[12].z)
                assertEquals(.03, points[20].z - points[16].z, 1e-7)
                assertEquals(raw[i].imageLandmarks, sample.frame.imageLandmarks)
                assertEquals(raw[i], timeline.frameAt(raw[i].timestampUs))
                assertEquals(raw[i].landmarks!![16].visibility, points[16].visibility)
            }
        }
    }

    @Test fun sustainedDepthOrIndependentImageChangeIsPreserved() {
        for (raw in listOf(frames(4..6), frames(4..5, screenJump = true))) {
            val pose = timeline(raw).displaySampleAt(raw[4].timestampUs)!!.frame.landmarks!!
            assertTrue(pose[16].z > pose[12].z)
        }
    }
}
