package com.upphysical.motion

import java.util.zip.GZIPInputStream
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.*

class DisplayPoseSampleTest {
    private fun observed(us: Long, imageX: Double = .0, worldX: Double = .0): MotionFrame {
        val body = List(33) { i ->
            val x = if (i % 2 == 0) .15 else -.15
            MotionLandmark(x + worldX, if (i < 20) -.45 else 0.0, .03, .9)
        }
        val image = body.map { p -> p.copy(x = .5 + imageX + p.x * .5, y = .55 + p.y * .5) }
        return MotionFrame(us, body, image)
    }
    private fun recording(frames: List<MotionFrame>) = MotionPreview(captureId = "7911d026-2942-48cd-bf8b-f28b17b42d1e",
        sourceSha256 = "a".repeat(64), modelId = "test", modelSha256 = "b".repeat(64), durationUs = 3_000_000L, frames = frames)
    private fun missing(us: Long) = MotionFrame(us, null)

    @Test fun subframeAndWholeMissesAcrossChunksAreFlaggedWhileRawCoverageAndStrictPlaybackStayMissing() {
        val frames = listOf(observed(0), missing(30_000), missing(60_000), missing(90_000), observed(120_000, worldX = .04))
        val data = recording(frames)
        val infos = frames.mapIndexed { i, f -> MotionChunkInfo("chunk-%08d.json".format(i), f.timestampUs, f.timestampUs, 1) }
        val index = MotionRecordingIndex(captureId = data.captureId, sourceSha256 = data.sourceSha256, modelId = data.modelId,
            modelSha256 = data.modelSha256, durationUs = data.durationUs, chunks = infos)
        val chunked = ChunkedMotionTimeline(index, { info -> data.copy(frames = listOf(frames[infos.indexOf(info)])) })
        val legacy = MotionTimeline(data)
        for (source in listOf(chunked, legacy)) {
            for (us in listOf(75_000L, 2_000L, 115_000L, 60_000L)) {
                val sample = assertNotNull(source.displaySampleAt(us))
                assertTrue(sample.inferred)
                assertEquals(us, sample.frame.timestampUs)
                assertEquals(-.15 + .04 * us / 120_000, sample.frame.landmarks!![11].x, 1e-6)
                assertNull(source.playbackFrameAt(us)?.landmarks)
            }
            assertNull(source.frameAt(60_000)?.landmarks)
            assertFalse(source.displaySampleAt(120_000)!!.inferred)
        }
    }

    @Test fun briefReversalInImageAndWorldIsBridgedOnlyBetweenMatchingUprightOrInvertedEndpoints() {
        fun turn(f: MotionFrame) = f.copy(landmarks = f.landmarks!!.map { it.copy(y = -it.y, z = -it.z) },
            imageLandmarks = f.imageLandmarks!!.map { it.copy(y = 1.1 - it.y) })
        fun source(fs: List<MotionFrame>) = MotionTimeline(recording(fs))
        val a = observed(0)
        val b = turn(observed(16_666))
        val c = turn(observed(33_333))
        val d = observed(50_000)
        val flick = source(listOf(a,b,c,d))
        for (us in listOf(8_000L,16_666L,25_000L,33_333L,43_000L)) {
            val fixed = assertNotNull(flick.displaySampleAt(us))
            assertTrue(fixed.inferred)
            assertTrue(fixed.frame.landmarks!![11].y < 0)
        }
        assertEquals(b, flick.frameAt(16_666))
        assertFalse(flick.displaySampleAt(0)!!.inferred)
        // Athlete remains inverted, changes plane in only one coordinate system, or cut occurs.
        assertFalse(source(listOf(a,b,c,turn(d))).displaySampleAt(16_666)!!.inferred)
        assertFalse(source(listOf(a,b.copy(imageLandmarks = a.imageLandmarks),d)).displaySampleAt(16_666)!!.inferred)
        assertFalse(source(listOf(a,b,observed(50_000,imageX=.5))).displaySampleAt(16_666)!!.inferred)
        assertFalse(source(listOf(a,b,d.copy(timestampUs=160_000))).displaySampleAt(16_666)!!.inferred)
        val inverted = source(listOf(turn(a),observed(16_666),turn(d))).displaySampleAt(16_666)!!
        assertTrue(inverted.inferred && inverted.frame.landmarks!![11].y > 0)
    }

    @Test fun adjacentTwoFrameReversalAtThirtyFpsKeepsBothBoundaryPoses() {
        val poses = (0..3).map { n ->
            val pose = observed(n * 1_000_000L / 30)
            if (n !in 1..2) pose else pose.copy(
                landmarks = pose.landmarks!!.map { it.copy(y = -it.y, z = -it.z) },
                imageLandmarks = pose.imageLandmarks!!.map { it.copy(y = 1.1 - it.y) },
            )
        }
        val timeline = MotionTimeline(recording(poses))
        for (us in listOf(20_000L, 33_333L, 50_000L, 66_666L, 80_000L)) {
            val sample = assertNotNull(timeline.displaySampleAt(us))
            assertTrue(sample.inferred, "Interpolate across both bad native frames at $us")
            assertTrue(sample.frame.landmarks!![11].y < 0)
        }
        poses.forEach { assertEquals(it, timeline.frameAt(it.timestampUs)) }
        val sparse = MotionTimeline(recording(poses.mapIndexed { n, frame -> frame.copy(timestampUs = n * 40_000L) }))
        assertFalse(sparse.displaySampleAt(40_000L)!!.inferred)
        val missing = MotionTimeline(recording(poses.mapIndexed { n, frame -> if (n == 2) missing(frame.timestampUs) else frame }))
        assertFalse(missing.displaySampleAt(33_333L)!!.inferred)
    }

    @Test fun matchingEndpointsRepairReversedTorsoWithInterveningMissingRows() {
        val before = observed(0)
        val after = observed(166_667, worldX = .025)
        fun turned(us: Long): MotionFrame {
            val f = observed(us)
            return f.copy(landmarks = f.landmarks!!.map { it.copy(y = -it.y) },
                imageLandmarks = f.imageLandmarks!!.map { it.copy(y = .875 - it.y) })
        }
        val bad = turned(66_667)
        val frames = listOf(before, missing(33_333), bad, missing(100_000), turned(133_333), after)
        val timeline = MotionTimeline(recording(frames))
        for (us in listOf(33_333L, 66_667L, 83_333L, 100_000L, 133_333L, 145_000L)) {
            val output = assertNotNull(timeline.displaySampleAt(us))
            assertTrue(output.inferred)
            assertTrue(output.frame.landmarks!![11].y < 0, "Reversed false observation at $us")
        }
        assertEquals(bad, timeline.frameAt(bad.timestampUs))
        assertFalse(timeline.displaySampleAt(after.timestampUs)!!.inferred)
        val changedSubject = MotionTimeline(recording(frames.dropLast(1) + observed(after.timestampUs,imageX = .3)))
        assertFalse(changedSubject.displaySampleAt(bad.timestampUs)!!.inferred)
        val realTurn = MotionTimeline(recording(frames.dropLast(1) + turned(after.timestampUs)))
        assertFalse(realTurn.displaySampleAt(bad.timestampUs)!!.inferred)
    }

    @Test fun plantedShoeAndPelvisCanCorroborateTheTorsoAcrossOneBadObservationDuringARealTurn() {
        fun poseAt(us: Long, reversed: Boolean = false, turning: Boolean = false, shiftShoe: Double = .0): MotionFrame {
            val base = observed(us)
            val world = base.landmarks!!.mapIndexed { i,p -> when {
                i in 11..12 -> p.copy(y=if (reversed) .44 else -.44,z=if (turning) .33 else .0)
                i in 23..24 -> p.copy(y=.0,z=.0)
                i in 27..32 -> p.copy(y=if(reversed) -.22 else .62,z=.0,visibility=.99)
                else -> p.copy(visibility=.99)
            } }
            val image = base.imageLandmarks!!.mapIndexed { i,p -> when {
                i==0 -> p.copy(y=if(reversed) .72 else .45,visibility=.99)
                i in 11..12 -> p.copy(y=if(reversed) .68 else .49)
                i in 23..24 -> p.copy(y=if(reversed) .51 else .62)
                i in 27..32 -> p.copy(x=p.x+shiftShoe,y=if(reversed) .42 else .88,visibility=.99)
                else -> p
            } }
            return base.copy(landmarks=world,imageLandmarks=image)
        }
        val a=poseAt(0)
        val b=poseAt(33_333,reversed=true)
        val c=poseAt(66_666,turning=true)
        val clip=MotionTimeline(recording(listOf(a,b,c)))
        assertTrue(clip.displaySampleAt(33_333)!!.inferred)
        assertEquals(b,clip.frameAt(33_333))
        val changedShoe=MotionTimeline(recording(listOf(a,b,poseAt(66_666,turning=true,shiftShoe=.22))))
        assertFalse(changedShoe.displaySampleAt(33_333)!!.inferred)
    }

    @Test fun projectedShoulderHipExchangeWithForwardLeanIsCorrectedOnlyForPlayback() {
        // Simplified screen and world torso axes from the 3.90 s serve landing.
        fun frame(us: Long, sy: Double, hy: Double, worldY: Double, worldZ: Double): MotionFrame {
            val f = observed(us)
            return f.copy(landmarks = f.landmarks!!.mapIndexed { i, p ->
                if (i < 20) p.copy(y = worldY, z = worldZ) else p.copy(y = .0, z = .0)
            }, imageLandmarks = f.imageLandmarks!!.mapIndexed { i, p -> p.copy(y = if (i < 20) sy else hy) })
        }
        val left = frame(0, .69, .78, -.43, -.14)
        val swapped = frame(16_667, .77, .71, .31, -.32)
        val right = frame(33_333, .70, .75, -.23, -.27)
        fun timeline(middle: MotionFrame) = MotionTimeline(recording(listOf(left, middle, right)))
        val replay = timeline(swapped)
        for (us in listOf(8_333L, 16_667L, 25_000L)) {
            val sample = assertNotNull(replay.displaySampleAt(us))
            assertTrue(sample.inferred)
            assertTrue(sample.frame.landmarks!![11].y < 0)
        }
        assertEquals(swapped, replay.frameAt(swapped.timestampUs))
        // Two nearby people with opposite torso axes, far apart in the frame.
        val displaced = swapped.copy(imageLandmarks = swapped.imageLandmarks!!.map { it.copy(x = it.x + .25) })
        assertFalse(timeline(displaced).displaySampleAt(16_667)!!.inferred)
        val depthOnly = swapped.copy(landmarks = left.landmarks)
        assertFalse(timeline(depthOnly).displaySampleAt(16_667)!!.inferred)

        // On landing, one shoulder of the next sample is ~30 cm from the previous
        // sample in world space. Both match the next measured pose independently.
        val rebound = right.copy(landmarks = right.landmarks!!.mapIndexed { i, p ->
            if (i == 12) p.copy(z = -.39) else p
        })
        val settled = frame(50_000, .69, .77, -.36, -.17)
        fun landing(end: MotionFrame) = MotionTimeline(recording(listOf(left, swapped, rebound, end)))
        assertTrue(landing(settled).displaySampleAt(16_667)!!.inferred)
        assertFalse(landing(settled.copy(timestampUs = 180_000)).displaySampleAt(16_667)!!.inferred)
    }

    @Test fun oneFrameBilateralSwapInActualReturnIsBridgedWithoutAffectingSustainedTurns() {
        val input = javaClass.getResourceAsStream("/motion/return-bilateral-swap.json.gz")
        assumeTrue(input != null, "Optional local device replay is absent. See the Android replay fixture notes.")
        val data = GZIPInputStream(checkNotNull(input))
            .bufferedReader().use { MotionJson.decodeFromString(MotionPreview.serializer(), it.readText()) }
        val left = data.frames[1]
        val flipped = data.frames[2]
        val right = data.frames[3]
        val source = MotionTimeline(data)
        fun shoulderOrder(f: MotionFrame): Double = f.imageLandmarks!![12].x - f.imageLandmarks[11].x
        assertTrue(shoulderOrder(left) > .04 && shoulderOrder(flipped) < -.02 && shoulderOrder(right) > .04)
        for (us in listOf(left.timestampUs + 10_000, flipped.timestampUs, right.timestampUs - 10_000)) {
            val sample = assertNotNull(source.displaySampleAt(us))
            assertTrue(sample.inferred, "One-frame bilateral identity flip remains visible at $us")
            assertTrue(shoulderOrder(sample.frame) > .04)
        }
        assertEquals(flipped, source.frameAt(flipped.timestampUs))
        assertFalse(source.displaySampleAt(left.timestampUs)!!.inferred)
        assertFalse(source.displaySampleAt(right.timestampUs)!!.inferred)

        val sustained = data.copy(frames = data.frames.take(3) + data.frames.drop(3).map { f ->
            flipped.copy(timestampUs = f.timestampUs)
        })
        val sustainedSample = MotionTimeline(sustained).displaySampleAt(flipped.timestampUs)!!
        assertFalse(sustainedSample.inferred)
        assertTrue(shoulderOrder(sustainedSample.frame) < -.02)

        // A cut to another pose with reversed labels has no same-position support.
        val displaced = flipped.copy(imageLandmarks = flipped.imageLandmarks!!.map { it.copy(x = it.x + .2) })
        val cut = data.copy(frames = data.frames.toMutableList().apply { set(2, displaced) })
        assertFalse(MotionTimeline(cut).displaySampleAt(flipped.timestampUs)!!.inferred)
    }

    @Test fun aBrieflyLostHeadCanUseAnAdjacentObservedHeadWithoutPromotingVisibility() {
        fun head(us: Long, confidence: Double) = observed(us).let { frame ->
            fun ears(points: List<MotionLandmark>, halfWidth: Double, rise: Double) = points.toMutableList().apply {
                for (id in 7..8) this[id] = this[id].copy(x = (this[11].x + this[12].x) / 2 + if (id==7) -halfWidth else halfWidth,
                    y = this[11].y - rise, visibility = confidence)
            }
            frame.copy(landmarks = ears(frame.landmarks!!, .075, .15), imageLandmarks = ears(frame.imageLandmarks!!,.038,.075))
        }
        val blank = head(16_666,.08)
        fun sample(next: MotionFrame) = MotionTimeline(recording(listOf(missing(0), blank, next))).displaySampleAt(16_666)!!
        val fitted = sample(head(33_333,.95))
        assertTrue(fitted.recoveredJoints.containsAll(listOf(7, 8)))
        val guide = AvatarGeometry.build(fitted.frame, recoveredJoints=fitted.recoveredJoints)
        assertTrue(guide.headEstimated)
        assertNotNull(guide.skull)
        assertFalse(guide.hasFaceDirection)
        assertEquals(.08, fitted.frame.landmarks!![7].visibility)
        assertNull(AvatarGeometry.build(blank,includeLegGuides=false).skull)
        assertTrue(sample(head(150_000,.95)).recoveredJoints.isEmpty())
        assertTrue(sample(head(33_333,.95).copy(imageLandmarks = observed(33_333,imageX=.5).imageLandmarks)).recoveredJoints.isEmpty())
    }

    @Test fun onlyTimeAndIdentityCompatibleEndpointsCanBridge() {
        val a = observed(0)
        val b = observed(100_000, imageX = .01)
        fun sample(start: MotionFrame = a, end: MotionFrame = b) =
            MotionTimeline(recording(listOf(start, missing(50_000), end))).displaySampleAt(50_000)
        assertNotNull(sample())
        assertNull(sample(end = b.copy(timestampUs = 350_000)))
        assertNull(sample(end = observed(100_000, imageX = .45)))
        val distant = b.imageLandmarks!!.map { p -> p.copy(x = .5 + (p.x - .5) * .5, y = .5 + (p.y - .5) * .5) }
        assertNull(sample(end = b.copy(imageLandmarks = distant)))
        assertNotNull(sample(end = b.copy(timestampUs = 250_000)))
        assertNull(sample(end = b.copy(timestampUs = 250_001)))
        assertNull(sample(end = b.copy(imageLandmarks = null)))
        assertNull(sample(end = b.copy(landmarks = b.landmarks!!.map { it.copy(visibility = .2) })))
        assertNull(sample(end = observed(100_000, worldX = .9)))
    }

    @Test fun noExtrapolationAtStartOrEndAndNormalInterpolationIsNotAGapEstimate() {
        val source = MotionTimeline(recording(listOf(missing(0), observed(30_000), observed(60_000), missing(90_000))))
        assertNull(source.displaySampleAt(10_000))
        assertNull(source.displaySampleAt(90_000))
        assertFalse(source.displaySampleAt(48_000)!!.inferred)
        assertNull(source.displaySampleAt(90_001))
    }
}
