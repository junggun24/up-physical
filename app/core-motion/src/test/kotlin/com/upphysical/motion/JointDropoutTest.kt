package com.upphysical.motion

import kotlin.test.*

class JointDropoutTest {
    private fun frame(us: Long, weak: Set<Int> = emptySet(), shift: Double = .0): MotionFrame {
        val world = List(33) { id ->
            val x = if (id % 2 == 0) .15 else -.15
            MotionLandmark(x + us * 1e-6, if (id < 20) -.45 else .0, .03, .92)
        }
        val image = world.map { p -> p.copy(x = .5 + shift + p.x * .5, y = .55 + p.y * .5) }
        fun withWeak(points: List<MotionLandmark>) = points.mapIndexed { id, p ->
            if (id in weak) p.copy(x = 3.0, visibility = .31) else p
        }
        return MotionFrame(us, withWeak(world), withWeak(image))
    }

    private fun recording(frames: List<MotionFrame>) = MotionPreview(captureId = "7911d026-2942-48cd-bf8b-f28b17b42d1e",
        sourceSha256 = "c".repeat(64), modelId = "test", modelSha256 = "d".repeat(64), durationUs = 5_000_000, frames = frames)

    @Test fun recoverOnlyBracketedJointsAndKeepMeasuredConfidenceOnExactAndFractionalTicks() {
        val data = recording(listOf(frame(0), frame(40_000, setOf(15, 25)), frame(60_000, setOf(15)), frame(100_000)))
        val source = MotionTimeline(data)
        val exact = assertNotNull(source.displaySampleAt(40_000))
        assertEquals(setOf(15, 25), exact.recoveredJoints)
        assertFalse(exact.inferred)
        val wrist = exact.frame.landmarks!![15]
        assertEquals(-.11, wrist.x, 1e-6)
        assertEquals(.31, wrist.visibility)
        assertEquals(.31, exact.frame.imageLandmarks!![15].visibility)
        assertEquals(.445, exact.frame.imageLandmarks!![15].x, 1e-6)
        assertEquals(3.0, source.frameAt(40_000)!!.landmarks!![15].x)
        assertEquals(.31, source.playbackFrameAt(40_000)!!.landmarks!![25].visibility)
        for (us in listOf(75_000L, 5_000L, 100_000L)) {
            val display = source.displaySampleAt(us)!!
            if (us == 100_000L) assertTrue(display.recoveredJoints.isEmpty())
            else assertEquals(-.15 + us * 1e-6, display.frame.landmarks!![15].x, 1e-6)
        }
    }

    @Test fun weakJointsDoNotBorrowAcrossLongGapsLostPeopleCameraCutsOrMissingEvidence() {
        val weak = frame(50_000, setOf(15))
        fun mask(frames: List<MotionFrame>) = MotionTimeline(recording(frames)).displaySampleAt(50_000)!!.recoveredJoints
        assertTrue(mask(listOf(weak, frame(100_000))).isEmpty())
        assertTrue(mask(listOf(frame(0), weak)).isEmpty())
        assertTrue(mask(listOf(frame(0), weak, frame(200_001))).isEmpty())
        assertTrue(mask(listOf(frame(0), MotionFrame(30_000, null), weak, frame(100_000))).isEmpty())
        assertTrue(mask(listOf(frame(0), weak, frame(100_000, shift = .45))).isEmpty())
        assertTrue(mask(listOf(frame(0), weak.copy(imageLandmarks = null), frame(100_000))).isEmpty())
    }

    @Test fun lookupsAreSharedAndBoundedEvenWhenEveryLimbIsMissingForMinutes() {
        val weak = (13..22).toSet() + (25..32).toSet()
        val source = (0..100).map { frame(it * 16_667L, weak) }
        var calls = 0
        val mid = 50
        val display = displaySample(source[mid].timestampUs, 100_000) { offset ->
            calls++
            source.getOrNull(mid + offset)
        }
        assertTrue(display!!.recoveredJoints.isEmpty())
        assertTrue(calls <= 32, "Expected bounded shared frame reads; got $calls")
    }

    @Test fun brieflyHiddenForearmFollowsTheObservedElbowDuringFastRotation() {
        fun posed(us: Long, elbowX: Double, wristX: Double, wristY: Double, weak: Boolean = false): MotionFrame {
            val frame = frame(us)
            val data = frame.landmarks!!.toMutableList()
            data[13] = MotionLandmark(elbowX, 0.0, 0.0, .9)
            data[15] = MotionLandmark(wristX, wristY, 0.0, if (weak) .2 else .9)
            return frame.copy(landmarks = data)
        }
        val source = MotionTimeline(recording(listOf(posed(0, 0.0, .3, 0.0),
            posed(50_000, .12, 3.0, 3.0, weak = true), posed(100_000, .18, .18, .3))))
        val sample = source.displaySampleAt(50_000)!!
        assertEquals(setOf(15), sample.recoveredJoints)
        val wrist = sample.frame.landmarks!![15]
        val elbow = sample.frame.landmarks!![13]
        assertEquals(.3, kotlin.math.hypot(wrist.x - elbow.x, wrist.y - elbow.y), 1e-6)
        assertTrue(wrist.x > elbow.x && wrist.y > elbow.y)
        assertEquals(.2, wrist.visibility)
    }

    @Test fun repeatedSeekAroundAChunkBoundaryMatchesLegacyResults() {
        val data = recording(listOf(frame(10_000), frame(40_000, setOf(15)), frame(80_000)))
        val infos = data.frames.mapIndexed { i, f -> MotionChunkInfo("chunk-%08d.json".format(i), f.timestampUs, f.timestampUs, 1) }
        val index = MotionRecordingIndex(captureId = data.captureId, sourceSha256 = data.sourceSha256, modelId = data.modelId,
            modelSha256 = data.modelSha256, durationUs = data.durationUs, chunks = infos)
        val chunked = ChunkedMotionTimeline(index, { part -> data.copy(frames = listOf(data.frames[infos.indexOf(part)])) })
        val legacy = MotionTimeline(data)
        for (us in listOf(40_000L, 12_000L, 63_000L, 40_000L)) {
            assertEquals(legacy.displaySampleAt(us), chunked.displaySampleAt(us))
            assertEquals(setOf(15), chunked.displaySampleAt(us)!!.recoveredJoints)
        }
    }
}
