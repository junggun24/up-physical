package com.upphysical.motion

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.test.*

class StablePlaybackTest {
    @Test fun aDistantProfileArmDoesNotJumpFromTheTorsoToTheFaceAndBack() {
        for (index in listOf(4, 5, 7)) {
            val (timeline, raw) = playbackMoment("distant-arm-face-attachment", index)
            val display = assertNotNull(timeline.displaySampleAt(raw.timestampUs))
            val image = assertNotNull(display.frame.imageLandmarks)
            assertTrue(15 in display.recoveredJoints, "frame $index")
            assertTrue(image[15].y >= image[11].y - .028, "frame $index")
            assertEquals(assertNotNull(raw.imageLandmarks)[16].x, image[16].x)
            assertEquals(raw.imageLandmarks[16].y, image[16].y)
            assertEquals(raw, timeline.frameAt(raw.timestampUs))
        }
        val (timeline, raw) = playbackMoment("distant-arm-face-attachment", 6)
        assertFalse(15 in assertNotNull(timeline.displaySampleAt(raw.timestampUs)).recoveredJoints)
    }

    @Test fun aFalseFaceAttachmentDoesNotBecomeTheArmReferenceAtAnObservationGap() {
        for (index in listOf(0, 2, 10)) {
            val (timeline, raw) = playbackMoment("distant-arm-face-attachment", index)
            val display = assertNotNull(timeline.displaySampleAt(raw.timestampUs))
            val image = assertNotNull(display.frame.imageLandmarks)
            assertTrue(15 in display.recoveredJoints, "frame $index")
            assertTrue(image[15].y >= image[11].y - .02, "frame $index")
            assertEquals(raw, timeline.frameAt(raw.timestampUs))
        }
        val (timeline, missing) = playbackMoment("distant-arm-face-attachment", 11)
        assertNull(missing.landmarks)
        assertEquals(missing, timeline.frameAt(missing.timestampUs))
    }

    @Test fun aMissingRowUsesTheRepairedArmsAtItsInterpolationBounds() {
        val (timeline, missing) = playbackMoment("distant-arm-face-attachment", 1)
        val display = assertNotNull(timeline.displaySampleAt(missing.timestampUs))
        val image = assertNotNull(display.frame.imageLandmarks)
        assertTrue(display.inferred)
        assertTrue(image[15].y >= image[11].y - .02)
        assertEquals(missing, timeline.frameAt(missing.timestampUs))
    }

    @Test fun aDistantProfileDoesNotTurnAndShowItsHiddenHandOnReacquisition() {
        for (frame in 9..10) {
            val (timeline, raw) = playbackMoment("distant-profile-reentry-turn", frame)
            val adjusted = assertNotNull(timeline.displaySampleAt(raw.timestampUs))
            assertTrue(adjusted.inferred, "reacquired frame $frame")
            assertFalse(adjusted.frame.visibleInSource(16), "occluded wrist at frame $frame")
            assertEquals(raw, timeline.frameAt(raw.timestampUs))
        }
    }

    @Test fun aDistantProfileWaitsForItsForearmAndShouldersToReturnTogether() {
        for (index in 17..18) {
            val (timeline, raw) = playbackMoment("distant-profile-reentry-turn", index)
            val display = assertNotNull(timeline.displaySampleAt(raw.timestampUs))
            assertTrue(display.inferred, "frame $index")
            assertFalse(display.frame.visibleInSource(16))
            assertEquals(raw, timeline.frameAt(raw.timestampUs))
        }
    }

    @Test fun aMovingProfileBridgesAShortGapWhenTheNewViewIsCorroborated() {
        val (timeline, raw) = playbackMoment("distant-profile-descent-gap", 6)
        assertNull(raw.landmarks)
        assertTrue(assertNotNull(timeline.displaySampleAt(raw.timestampUs)).inferred)
        assertEquals(raw, timeline.frameAt(raw.timestampUs))
    }

    @Test fun anExtendedDistantArmKeepsItsScreenPathAcrossAOneFrameDepthReversal() {
        val (timeline, raw) = playbackMoment("distant-arm-depth-overshoot", 3)
        val display = assertNotNull(timeline.displaySampleAt(raw.timestampUs))
        assertTrue(16 in display.depthCorrectedJoints)
        val world = assertNotNull(display.frame.landmarks)
        assertTrue(world[16].z < world[12].z)
        assertEquals(assertNotNull(raw.imageLandmarks)[16], assertNotNull(display.frame.imageLandmarks)[16])
        assertEquals(raw, timeline.frameAt(raw.timestampUs))
    }

    @Test fun aDistantBodyKeepsItsSideLabelsAcrossATwoFrameSwap() {
        for (index in 4..5) {
            val (timeline, raw) = playbackMoment("distant-temporary-body-label-swap", index)
            val adjusted = assertNotNull(timeline.displaySampleAt(raw.timestampUs))
            val image = assertNotNull(adjusted.frame.imageLandmarks)
            assertTrue(image[11].x > image[12].x, "shoulders at $index")
            assertTrue(image[15].x > image[16].x, "wrists at $index")
            assertTrue(image[23].x > image[24].x, "hips at $index")
            assertEquals(assertNotNull(raw.imageLandmarks)[0], image[0])
            assertEquals(raw, timeline.frameAt(raw.timestampUs))
        }
    }

    @Test fun steadyHandsAndShoesBridgeACollapseOfTheTorsoEstimate() {
        val (timeline, raw) = playbackMoment("stalled-hands-with-torso-collapse", 3)
        assertTrue(assertNotNull(timeline.displaySampleAt(raw.timestampUs)).inferred)
        assertTrue(assertNotNull(timeline.displaySampleAt(raw.timestampUs+40_000)).inferred)
        assertEquals(raw,timeline.frameAt(raw.timestampUs))
    }

    @Test fun aFrontFacingRopeWorkoutKeepsItsBodyLabelsThroughBriefExchanges() {
        val recording = assertNotNull(javaClass.getResourceAsStream("/rope-full-body-label-switch.json"))
            .bufferedReader().use { MotionJson.decodeFromString<MotionPreview>(it.readText()) }
        val timeline = MotionTimeline(recording)
        val exchanged = setOf(120_000L, 160_000L, 200_000L, 680_000L, 720_000L,
            1_320_000L, 1_480_000L, 1_840_000L, 1_880_000L, 1_920_000L, 5_760_000L, 5_800_000L)
        for (raw in recording.frames.filter { it.timestampUs in exchanged }) {
            val image = assertNotNull(raw.imageLandmarks)
            assertTrue(image[11].x < image[12].x, "raw at ${raw.timestampUs}")
            val display = assertNotNull(timeline.displaySampleAt(raw.timestampUs))
            val corrected = assertNotNull(display.frame.imageLandmarks)
            val world = assertNotNull(display.frame.landmarks)
            assertFalse(display.inferred, "whole pose replaced at ${raw.timestampUs}")
            for (side in listOf(7, 11, 23)) {
                assertTrue(corrected[side].x > corrected[side + 1].x, "image joint $side at ${raw.timestampUs}")
                assertTrue(world[side].x > world[side + 1].x, "world joint $side at ${raw.timestampUs}")
            }
            assertEquals(image[0], corrected[0])
            assertEquals(raw, timeline.frameAt(raw.timestampUs))
        }
        for (us in listOf(216_666L, 733_333L, 1_500_000L, 5_816_666L)) {
            val display = assertNotNull(timeline.displaySampleAt(us))
            val skull = assertNotNull(AvatarGeometry.build(display.frame).skull)
            assertTrue(skull.matrix[10] > 0, "head facing at $us")
        }
    }

    @Test fun aRealHalfTurnKeepsTheNewFacingWhenTheShouldersPassThroughProfile() {
        val (_, front) = playbackMoment("rope-full-body-label-switch", 7)
        val image = assertNotNull(front.imageLandmarks)
        val world = assertNotNull(front.landmarks)
        val screenCenter = (image[23].x + image[24].x) / 2
        val rows = (0..8).map { index ->
            val angle = (index - 2).coerceIn(0, 4) * Math.PI / 4
            val cos = kotlin.math.cos(angle)
            val sin = kotlin.math.sin(angle)
            MotionFrame(index * 40_000L, world.map {
                it.copy(x = it.x * cos + it.z * sin, z = -it.x * sin + it.z * cos)
            }, image.map { it.copy(x = screenCenter + (it.x - screenCenter) * cos) })
        }
        for (index in rows.indices) {
            assertSame(rows[index], reconcileUprightBodyLabels(rows[index], index, rows::getOrNull))
        }
        assertTrue(rows.last().imageLandmarks!![11].x < rows.last().imageLandmarks!![12].x)
    }

    @Test fun aForeshortenedReachCanKeepMovingAcrossAnIsolatedDepthOvershoot() {
        val (timeline, raw) = playbackMoment("foreshortened-arm-depth-flash", 6)
        val corrected = assertNotNull(timeline.displaySampleAt(raw.timestampUs))
        assertTrue(15 in corrected.depthCorrectedJoints)
        for (joint in listOf(11, 13, 15)) {
            assertEquals(assertNotNull(raw.imageLandmarks)[joint], assertNotNull(corrected.frame.imageLandmarks)[joint])
        }
        assertEquals(raw, timeline.frameAt(raw.timestampUs))
    }

    @Test fun aWristOutlierDuringAnArmCrossingDoesNotExtendTheForearm() {
        val (timeline, raw) = playbackMoment("crossing-arm-screen-spike", 6)
        val corrected = assertNotNull(timeline.displaySampleAt(raw.timestampUs))
        assertTrue(15 in corrected.recoveredJoints)
        val screen = assertNotNull(corrected.frame.imageLandmarks)
        assertTrue(screen[15].x in .38.. .55)
        assertEquals(assertNotNull(raw.imageLandmarks)[16], screen[16])
        assertEquals(raw, timeline.frameAt(raw.timestampUs))
    }

    private fun playbackMoment(name: String, index: Int): Pair<MotionTimeline, MotionFrame> {
        val recording = assertNotNull(javaClass.getResourceAsStream("/$name.json"))
            .bufferedReader().use { MotionJson.decodeFromString<MotionPreview>(it.readText()) }
        return MotionTimeline(recording) to recording.frames[index]
    }

    @Test fun aRapidReachWithTwoDepthSignErrorsUsesTheObservedEndsAcrossOneMiss() {
        val recording = assertNotNull(javaClass.getResourceAsStream("/occluded-raising-arm-depth-gap.json"))
            .bufferedReader().use { MotionJson.decodeFromString<MotionPreview>(it.readText()) }
        val timeline = MotionTimeline(recording)
        for (index in 5..6) {
            val raw = recording.frames[index]
            val display = assertNotNull(timeline.displaySampleAt(raw.timestampUs))
            assertTrue(16 in display.depthCorrectedJoints)
            val corrected = assertNotNull(display.frame.landmarks)
            assertTrue(corrected[16].z<corrected[12].z)
            assertEquals(raw,timeline.frameAt(raw.timestampUs))
        }
        val supported = assertNotNull(timeline.displaySampleAt(recording.frames[7].timestampUs))
        assertFalse(16 in supported.depthCorrectedJoints)
    }

    @Test fun aLargeInwardArmEstimateIsRepairedWhenAnAdjacentRowCorroboratesIt() {
        val recording = assertNotNull(javaClass.getResourceAsStream("/folded-wrist-confidence-peak.json"))
            .bufferedReader().use { MotionJson.decodeFromString<MotionPreview>(it.readText()) }
        val timeline = MotionTimeline(recording)
        val raw = recording.frames[6]
        val display = assertNotNull(timeline.displaySampleAt(raw.timestampUs))
        val image = assertNotNull(display.frame.imageLandmarks)
        assertTrue(16 in display.recoveredJoints)
        assertTrue(image[16].x>image[14].x)
        assertEquals(raw,timeline.frameAt(raw.timestampUs))
        assertFalse(16 in assertNotNull(timeline.displaySampleAt(recording.frames[7].timestampUs)).recoveredJoints)
    }

    @Test fun aTransientTorsoDepthPeakDoesNotTurnBothOccludedHands() =
        assertDepthBracket("profile-torso-depth-peak",6..6)

    @Test fun depthRecoveryCanCrossOneMissingObservationWhenTheNearArmRemainsContinuous() =
        assertDepthBracket("profile-depth-reentry-gap",4..6)

    @Test fun aFoldDoesNotReplaceAnOccludedWristWithAnIsolatedObservation() {
        val recording = assertNotNull(javaClass.getResourceAsStream("/folded-wrist-confidence-peak.json"))
            .bufferedReader().use { MotionJson.decodeFromString<MotionPreview>(it.readText()) }
        val timeline = MotionTimeline(recording)
        val raw = recording.frames[5]
        val display = assertNotNull(timeline.displaySampleAt(raw.timestampUs))
        assertTrue(raw.visibleInSource(15))
        assertFalse(display.frame.visibleInSource(15))
        assertTrue(display.frame.visibleInSource(16))
        assertEquals(raw,timeline.frameAt(raw.timestampUs))
    }

    @Test fun rapidScreenMovementKeepsItsPathWhileAnIsolatedDepthOvershootIsRepaired() {
        val recording = assertNotNull(javaClass.getResourceAsStream("/occluded-wrist-flash.json"))
            .bufferedReader().use { MotionJson.decodeFromString<MotionPreview>(it.readText()) }
        val timeline = MotionTimeline(recording)
        val raw = recording.frames[3]
        val display = assertNotNull(timeline.displaySampleAt(raw.timestampUs))
        assertTrue(16 in display.depthCorrectedJoints)
        assertEquals(raw.imageLandmarks,display.frame.imageLandmarks)
        assertEquals(raw,timeline.frameAt(raw.timestampUs))
    }

    private fun assertDepthBracket(name: String, repaired: IntRange) {
        val recording = assertNotNull(javaClass.getResourceAsStream("/$name.json"))
            .bufferedReader().use { MotionJson.decodeFromString<MotionPreview>(it.readText()) }
        val timeline = MotionTimeline(recording)
        for (index in repaired) {
            val raw = recording.frames[index]
            assertTrue(assertNotNull(timeline.displaySampleAt(raw.timestampUs)).inferred,"$name at $index")
            assertEquals(raw,timeline.frameAt(raw.timestampUs))
        }
        for (index in listOf(repaired.first-1,repaired.last+1)) {
            assertFalse(assertNotNull(timeline.displaySampleAt(recording.frames[index].timestampUs)).inferred)
        }
    }

    @Test fun aSingleWristHintDoesNotExposeAnOtherwiseOccludedArm() {
        val recording = assertNotNull(javaClass.getResourceAsStream("/occluded-wrist-flash.json"))
            .bufferedReader().use { MotionJson.decodeFromString<MotionPreview>(it.readText()) }
        val source = MotionTimeline(recording)
        val moment = recording.frames[4]
        val sample = assertNotNull(source.displaySampleAt(moment.timestampUs))
        assertTrue(moment.visibleInSource(15))
        assertFalse(sample.frame.visibleInSource(15))
        assertTrue(sample.frame.visibleInSource(16))
        for (index in listOf(4,6)) {
            val frame = assertNotNull(source.displaySampleAt(recording.frames[index].timestampUs))
            val avatar = AvatarGeometry.build(frame.frame,recoveredJoints=frame.recoveredJoints)
            assertTrue(avatar.neutralArms.any { it.fromId==13 && it.toId==15 })
        }
        assertEquals(moment,source.frameAt(moment.timestampUs))
    }

    @Test fun aDistantDepthCollapseCanRecoverOverTwoUnevenSteps() {
        val recording = assertNotNull(javaClass.getResourceAsStream("/distant-two-step-depth-collapse.json"))
            .bufferedReader().use { MotionJson.decodeFromString<MotionPreview>(it.readText()) }
        val source = MotionTimeline(recording)
        for (index in 4..5) {
            val frame = recording.frames[index]
            assertTrue(assertNotNull(source.displaySampleAt(frame.timestampUs)).inferred)
            assertEquals(frame,source.frameAt(frame.timestampUs))
        }
        assertFalse(assertNotNull(source.displaySampleAt(recording.frames[6].timestampUs)).inferred)
    }

    @Test fun aCompressedPoseBeforeOneMissingObservationBridgesToTheNextMeasuredWrists() {
        val recording = assertNotNull(javaClass.getResourceAsStream("/distant-wrist-hole-edge.json"))
            .bufferedReader().use { MotionJson.decodeFromString<MotionPreview>(it.readText()) }
        val source = MotionTimeline(recording)
        val frames = recording.frames
        assertTrue(assertNotNull(source.displaySampleAt(frames[5].timestampUs)).inferred)
        assertTrue(assertNotNull(source.displaySampleAt(frames[6].timestampUs)).inferred)
        val resumed = assertNotNull(source.displaySampleAt(frames[7].timestampUs))
        assertFalse(resumed.inferred)
        assertTrue(15 in resumed.recoveredJoints)
        assertFalse(16 in resumed.recoveredJoints)
        assertEquals(frames[5],source.frameAt(frames[5].timestampUs))
        assertEquals(frames[7],source.frameAt(frames[7].timestampUs))
    }

    @Test fun collapsedObservationsAndAMissingFrameCanShareOneDistantBracket() {
        val recording = assertNotNull(javaClass.getResourceAsStream("/distant-compressed-reacquisition.json"))
            .bufferedReader().use { MotionJson.decodeFromString<MotionPreview>(it.readText()) }
        val source = MotionTimeline(recording)
        for (frame in recording.frames.subList(4,8)) {
            assertTrue(assertNotNull(source.displaySampleAt(frame.timestampUs)).inferred)
            assertEquals(frame,source.frameAt(frame.timestampUs))
        }
        assertFalse(assertNotNull(source.displaySampleAt(recording.frames[8].timestampUs)).inferred)
    }

    @Test fun anIsolatedCollapsedPoseDoesNotBreakADistantTrackWithObservedEnds() {
        val recording = assertNotNull(javaClass.getResourceAsStream("/distant-torso-interrupted.json"))
            .bufferedReader().use { MotionJson.decodeFromString<MotionPreview>(it.readText()) }
        val source = MotionTimeline(recording)
        for (frame in recording.frames.subList(4,10)) {
            assertTrue(assertNotNull(source.displaySampleAt(frame.timestampUs)).inferred)
            assertEquals(frame,source.frameAt(frame.timestampUs))
        }
        assertFalse(assertNotNull(source.displaySampleAt(recording.frames[10].timestampUs)).inferred)
    }

    @Test fun aDistantTorsoCanCollapseInDepthWhileTheScreenWristsRemainContinuous() {
        val recording = assertNotNull(javaClass.getResourceAsStream("/distant-torso-mild-collapse.json"))
            .bufferedReader().use { MotionJson.decodeFromString<MotionPreview>(it.readText()) }
        val source = MotionTimeline(recording)
        val bad = recording.frames[3]
        assertTrue(assertNotNull(source.displaySampleAt(bad.timestampUs)).inferred)
        assertEquals(bad,source.frameAt(bad.timestampUs))
        for (boundary in listOf(recording.frames[2],recording.frames[4])) {
            assertFalse(assertNotNull(source.displaySampleAt(boundary.timestampUs)).inferred)
        }
    }

    @Test fun distantTorsoCollapseDoesNotDriveTheWristThroughTheBody() {
        val recording = assertNotNull(javaClass.getResourceAsStream("/distant-torso-collapse.json"))
            .bufferedReader().use { MotionJson.decodeFromString<MotionPreview>(it.readText()) }
        val source = MotionTimeline(recording)
        val frames = recording.frames
        val before = frames[2]
        val after = frames[6]
        val bad = frames[5]
        for (sampleUs in listOf(before.timestampUs+10_000, bad.timestampUs)) {
            val sample = assertNotNull(source.displaySampleAt(sampleUs))
            assertTrue(sample.inferred)
            val fraction = (sampleUs-before.timestampUs).toDouble()/(after.timestampUs-before.timestampUs)
            val firstX = before.imageLandmarks!![15].x
            val expectedX = firstX + fraction*(after.imageLandmarks!![15].x-firstX)
            assertEquals(expectedX,sample.frame.imageLandmarks!![15].x,1e-6)
        }
        assertEquals(bad,source.frameAt(bad.timestampUs))
        assertFalse(assertNotNull(source.displaySampleAt(after.timestampUs)).inferred)
    }

    @Test fun anIsolatedWristBorrowedFromTheOtherArmUsesItsOriginalTrajectory() {
        val fixture=assertNotNull(javaClass.getResourceAsStream("/wrist-crossing.json"))
            .bufferedReader().use { MotionJson.decodeFromString<MotionPreview>(it.readText()) }
        val source=MotionTimeline(fixture)
        val us=fixture.frames[1].timestampUs
        val measured=assertNotNull(source.frameAt(us))
        val replay=assertNotNull(source.displaySampleAt(us))
        assertTrue(15 in replay.recoveredJoints)
        assertEquals(measured.imageLandmarks!![16],replay.frame.imageLandmarks!![16])
        assertTrue(replay.frame.imageLandmarks!![15].x-measured.imageLandmarks!![15].x > .10)
    }

    private val dt = 20_000L
    private fun frame(i: Int, x: Double): MotionFrame = MotionFrame(i * dt,
        List(33) { MotionLandmark(x, -.3, .02, 1.0) })

    private fun preview(frames: List<MotionFrame>) = MotionPreview(captureId = "7911d026-2942-48cd-bf8b-f28b17b42d1e",
        sourceSha256 = "a".repeat(64), modelId = "legacy", modelSha256 = "b".repeat(64),
        durationUs = frames.last().timestampUs + 1, frames = frames)

    @Test fun aCroppedFalseInversionDoesNotBecomeTheGapReference() {
        val point = MotionLandmark(.5,.12,.0,1.0)
        val image = List(33) { point }.toMutableList()
        for (id in 27..32) image[id] = point.copy(y=.46)
        val good = frame(0,.1).copy(imageLandmarks=image.mapIndexed { id,p ->
            if (id in 23..24) p.copy(y=.42) else p
        })
        val cropped = good.copy(timestampUs=dt,imageLandmarks=image.mapIndexed { id,p ->
            when (id) {
                in 11..12 -> p.copy(y=.34)
                in 27..32 -> p.copy(visibility=.15)
                else -> p
            }
        })
        val source = MotionTimeline(preview(listOf(good,cropped,MotionFrame(2*dt,null))))
        assertEquals(cropped,source.frameAt(dt))
        assertNull(source.displaySampleAt(dt))
        assertEquals(good,source.referenceFrameAt(2*dt))
    }

    @Test fun aGenuineInversionCanStillBeUsedWhenFeetAreAboveTheHips() {
        val image = List(33) { id ->
            MotionLandmark(.5,when (id) {
                in 11..12 -> .35
                in 23..24 -> .15
                in 25..32 -> .035
                else -> .42
            },.0,1.0)
        }
        val upsideDown = frame(0,.1).copy(imageLandmarks=image)
        val source = MotionTimeline(preview(listOf(upsideDown,MotionFrame(dt,null))))
        assertNotNull(source.displaySampleAt(0))
        assertEquals(upsideDown,source.referenceFrameAt(dt))
    }

    @Test fun twoClippedSwappedFramesUseTheirMeasuredBrackets() {
        val screen = List(33) { j ->
            val x = if (j%2==1) .75 else .31
            MotionLandmark(x,when (j) {
                in 11..12 -> .032
                in 23..24 -> .35
                else -> .06
            },.0,.98)
        }
        val world = screen.map { it.copy(x=(it.x-.5)*.7,y=it.y-.35) }
        val before = MotionFrame(0,world,screen)
        fun bad(i: Int) = MotionFrame(i*40_000L,world,screen.mapIndexed { id,p ->
            when (id) {
                in 11..12, in 23..24 -> p.copy(x=1.05-p.x)
                15 -> p.copy(visibility=.15)
                else -> p
            }
        })
        val source=MotionTimeline(preview(listOf(before,bad(1),bad(2),before.copy(timestampUs=120_000))))
        for (i in 1..2) {
            val us=i*40_000L
            val display=assertNotNull(source.displaySampleAt(us))
            assertTrue(display.inferred)
            assertEquals(bad(i),source.frameAt(us))
            assertEquals(screen[11].x,display.frame.imageLandmarks!![11].x,1e-9)
        }
    }

    @Test fun alternatingJitterShrinksWhileASwingPeakAndItsTimeSurvive() {
        val samples = listOf(.007, -.007, .007, -.007, .19, .025, .013, .010)
        val source = MotionTimeline(preview(samples.mapIndexed(::frame)))
        val quiet = source.playbackFrameAt(dt * 2)!!.landmarks!!.first().x
        val peak = source.playbackFrameAt(dt * 4)!!
        assertTrue(abs(quiet) < .003)
        assertTrue(peak.landmarks!!.first().x > .185)
        assertEquals(dt * 4, peak.timestampUs)
        assertEquals(samples[2], source.frameAt(dt * 2)!!.landmarks!!.first().x)
        assertNull(peak.imageLandmarks)
    }

    @Test fun interpolatesByActualPtsButNeverConnectsMissingObservationsOrIncreasesConfidence() {
        val start = frame(0, .1)
        val end = frame(1, .3).copy(timestampUs = 80_000)
        val weak = end.landmarks!!.toMutableList().apply { this[5] = this[5].copy(visibility = .2) }
        val source = MotionTimeline(preview(listOf(start, end.copy(landmarks = weak),
            MotionFrame(99_000, null), frame(6, .35), frame(16, .55))))
        val middle = source.playbackFrameAt(20_000)!!
        assertEquals(.15, middle.landmarks!![0].x, 1e-6)
        assertEquals(.2, middle.landmarks!![5].visibility)
        for (t in listOf(90_000L, 99_000L, 110_000L, 220_000L)) assertNull(source.playbackFrameAt(t)?.landmarks)
    }

    @Test fun aRotatingForearmKeepsMeasuredLengthAndCarriesHandMarkers() {
        val frames = (0..3).map { n ->
            val angle = if (n < 2) 0.0 else Math.PI * .5
            val points = List(33) { MotionLandmark(0.0, 0.0, 0.0, .0) }.toMutableList()
            points[13] = MotionLandmark(0.0, 0.0, 0.0, 1.0)
            points[15] = MotionLandmark(.3 * kotlin.math.cos(angle), .3 * kotlin.math.sin(angle), 0.0, 1.0)
            points[17] = points[15].copy(z = .04)
            MotionFrame(n * dt, points)
        }
        val points = MotionTimeline(preview(frames)).playbackFrameAt(dt + dt / 2)!!.landmarks!!
        assertEquals(.3, hypot(points[15].x, points[15].y), 1e-6)
        assertEquals(points[15].x, points[17].x, 1e-6)
        assertEquals(points[15].y, points[17].y, 1e-6)
    }

    @Test fun sparseChunksAndRandomSeeksEqualLegacySamplingWithoutReadingWholeRecording() {
        val frames = (0..99).map { frame(it, kotlin.math.sin(it * .1)) }
        val recording = preview(frames)
        val info = frames.mapIndexed { i, f -> MotionChunkInfo("chunk-%08d.json".format(i), f.timestampUs, f.timestampUs, 1) }
        val index = MotionRecordingIndex(captureId = recording.captureId, sourceSha256 = recording.sourceSha256, modelId = recording.modelId,
            modelSha256 = recording.modelSha256, durationUs = recording.durationUs, chunks = info)
        val loads = mutableListOf<String>()
        val chunked = ChunkedMotionTimeline(index, { chunk ->
            loads.add(chunk.fileName)
            recording.copy(frames = listOf(frames[info.indexOf(chunk)]))
        })
        val legacy = MotionTimeline(recording)
        listOf(85 * dt + 13_000, 3 * dt, 54 * dt + 3_000, 0, frames.last().timestampUs).forEach { us ->
            loads.clear()
            assertEquals(legacy.playbackFrameAt(us), chunked.playbackFrameAt(us))
            assertTrue(loads.distinct().size <= 4)
        }
    }
}
