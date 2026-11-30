package com.upphysical.motion

import kotlin.math.*
import kotlin.test.*

class RotationPlaybackTest {
    private fun frame(n: Int, length: Double = .30, angle: Double = 0.0): MotionFrame {
        val points = MutableList(33) { MotionLandmark(.0, .0, .0, .0) }
        points[13] = MotionLandmark(.0, .0, .0, .95)
        points[15] = MotionLandmark(length * cos(angle), length * sin(angle), .0, .95)
        points[19] = points[15].copy(z = .04)
        return MotionFrame(n * 40_000L, points, points.map { it.copy(x = .5 + it.x, y = .5 + it.y) })
    }

    private fun source(frames: List<MotionFrame>) = MotionTimeline(MotionPreview(
        captureId = "7911d026-2942-48cd-bf8b-f28b17b42d1e", sourceSha256 = "a".repeat(64),
        modelId = "fixture", modelSha256 = "b".repeat(64), durationUs = frames.last().timestampUs + 1, frames = frames))

    private fun arms(n: Int, swap: Boolean): MotionFrame {
        val left = Vec3(-.18, -.43, 0.0)
        val right = Vec3(.18, -.43, 0.0)
        val points = List(33) { id ->
            val anatomicalId = if (swap && id in 13..22) id + if (id % 2 == 0) -1 else 1 else id
            val p = when (anatomicalId) {
                11 -> left
                12 -> right
                23 -> Vec3(-.12, 0.0, 0.0)
                24 -> Vec3(.12, 0.0, 0.0)
                13 -> left + Vec3(-.05, .24, .01)
                14 -> right + Vec3(.22, -.05, .01)
                15,17,19,21 -> left + Vec3(-.04, .48, .03)
                16,18,20,22 -> right + Vec3(.46, -.10, .04)
                else -> Vec3(0.0, -.1, 0.0)
            }
            MotionLandmark(p.x, p.y, p.z, .95)
        }
        return MotionFrame(n*40_000L, points, points.map { it.copy(x=.5+it.x*.4,y=.5+it.y*.4) })
    }

    @Test fun anIsolatedArmLabelExchangeIsRepairedOnBothSidesOfItsPresentationTime() {
        val frames = (0..8).map { arms(it, it==4) }
        val timeline = source(frames)
        val expected = arms(4, false).landmarks!!
        for (us in 140_000L..180_000L step 20_000) {
            val sample = assertNotNull(timeline.displaySampleAt(us))
            assertTrue(setOf(13,14,15,16).all { it in sample.recoveredJoints })
            val pose = sample.frame.landmarks!!
            assertTrue(abs(pose[15].y-expected[15].y)<.03)
            assertTrue(abs(pose[16].y-expected[16].y)<.03)
        }
        assertEquals(frames[4], timeline.frameAt(160_000))
    }

    @Test fun aSustainedChangeOrMissingBracketStaysOutsideArmLabelRepair() {
        val moving = source((0..8).map { arms(it, it>=4) })
        assertTrue(moving.displaySampleAt(160_000)!!.recoveredJoints.none { it in 13..16 })
        val broken = source((0..8).map { i ->
            arms(i,i==4).let { if(i==5) it.copy(landmarks=null,imageLandmarks=null) else it }
        })
        assertTrue(broken.displaySampleAt(160_000)!!.recoveredJoints.none { it in 13..16 })
    }

    private fun profileArm(n: Int, folded: Boolean = false, farArmVisible: Boolean = false): MotionFrame {
        val world = arms(n, false).landmarks!!.toMutableList()
        world[12] = MotionLandmark(.18, -.43, 0.0, .98)
        world[14] = MotionLandmark(.22, -.23, .02, .98)
        world[16] = if (folded) MotionLandmark(.20, -.46, -.22, .98) else MotionLandmark(.25, -.04, .03, .98)
        for (id in listOf(18,20,22)) world[id] = world[16].copy(x=world[16].x+.02, y=world[16].y+.03)
        for (id in listOf(13,15)) world[id] = world[id].copy(visibility=if (farArmVisible) .95 else .2)
        val screen = world.map { it.copy(x=.5+it.x*.35,y=.6+it.y*.35,z=0.0) }.toMutableList()
        screen[11] = screen[11].copy(x=.492,y=.505)
        screen[12] = screen[12].copy(x=.510,y=.505)
        screen[23] = screen[23].copy(x=.495,y=.605)
        screen[24] = screen[24].copy(x=.513,y=.605)
        screen[14] = screen[14].copy(x=.516,y=.553)
        screen[16] = if (folded) screen[16].copy(x=.513,y=.498) else screen[16].copy(x=.530,y=.589)
        return MotionFrame(n*40_000L,world,screen)
    }

    @Test fun isolatedFoldTowardTheShoulderIsRejectedWhenOppositeArmIsHiddenAndBracketsAgree() {
        val frames = (0..8).map { profileArm(it,folded=it==4) }
        val timeline = source(frames)
        val bad = frames[4]
        val output = assertNotNull(timeline.displaySampleAt(bad.timestampUs))
        assertTrue(setOf(14,16).all { it in output.recoveredJoints })
        assertTrue(output.frame.landmarks!![16].y>-.16)
        assertEquals(bad.imageLandmarks,output.frame.imageLandmarks)
        assertEquals(bad,timeline.frameAt(bad.timestampUs))
        for (us in listOf(150_000L,170_000L)) {
            val subframe = assertNotNull(timeline.displaySampleAt(us))
            assertTrue(16 in subframe.recoveredJoints && subframe.frame.landmarks!![16].y>-.16)
        }
    }

    @Test fun observedFastOrUnbracketedArmMovementCannotBeReplacedByTheProfileRepair() {
        fun corrected(frames: List<MotionFrame>) = source(frames).displaySampleAt(160_000)!!.recoveredJoints
        assertTrue(16 !in corrected((0..8).map { profileArm(it,folded=it==4,farArmVisible=true) }))
        assertTrue(16 !in corrected((0..8).map { profileArm(it,folded=it>=4) }))
        assertTrue(16 !in corrected((0..8).map { profileArm(it,folded=it in setOf(2,4,6)) }))
        val frames = (0..8).map { profileArm(it,folded=it==4) }
        assertTrue(16 !in corrected(frames.mapIndexed { i,f -> if(i==3) f.copy(landmarks=null,imageLandmarks=null) else f }))
        val cut = frames.mapIndexed { i,f ->
            if (i<5) f else f.copy(imageLandmarks=f.imageLandmarks!!.map { it.copy(x=it.x+.31) })
        }
        assertTrue(16 !in corrected(cut))
    }

    @Test fun consecutiveFalseFoldsAreReconstructedOnlyInsideAnObservedBracket() {
        val frames = (0..12).map { profileArm(it,folded=it in 4..8) }
        val timeline = source(frames)
        for (i in 4..8) {
            val output = assertNotNull(timeline.displaySampleAt(frames[i].timestampUs))
            assertTrue(16 in output.recoveredJoints, "Lost bracketed frame $i")
            assertTrue(output.frame.landmarks!![16].y>-.16)
            assertEquals(frames[i],timeline.frameAt(frames[i].timestampUs))
        }
        val tooLong = source((0..19).map { profileArm(it,folded=it in 4..12) })
        assertTrue(16 !in tooLong.displaySampleAt(320_000)!!.recoveredJoints)
        val miss = source(frames.mapIndexed { i,f -> if(i==6) f.copy(landmarks=null,imageLandmarks=null) else f })
        assertTrue(16 !in miss.displaySampleAt(160_000)!!.recoveredJoints)
    }

    @Test fun corroboratedWristLabelChangeHasABoundedReleaseWhenTheLaterArmIsUnknown() {
        fun sequence(witness: Boolean): List<MotionFrame> = (0..18).map { i ->
            val f = profileArm(i,folded=i>=4)
            if (i<4 || !witness) f else {
                val world = f.landmarks!!.toMutableList()
                val image = f.imageLandmarks!!.toMutableList()
                world[15] = world[15].copy(visibility=.92)
                image[15] = image[15].copy(x=.533,y=.591,visibility=.92)
                f.copy(landmarks=world,imageLandmarks=image)
            }
        }
        val frames = sequence(true)
        val timeline = source(frames)
        val first = assertNotNull(timeline.displaySampleAt(160_000))
        assertTrue(16 in first.recoveredJoints && first.frame.landmarks!![16].y>-.16)
        assertTrue(16 in timeline.displaySampleAt(240_000)!!.recoveredJoints)
        val settled = assertNotNull(timeline.displaySampleAt(640_000))
        assertTrue(16 !in settled.recoveredJoints && settled.frame.landmarks!![16].y<-.36)
        assertEquals(frames[4],timeline.frameAt(160_000))
        assertTrue(16 !in source(sequence(false)).displaySampleAt(160_000)!!.recoveredJoints)
    }

    @Test fun aStableWeakWristTraceCanCorroborateTheEndOfALongFalseFold() {
        fun sequence(consistent: Boolean) = (0..15).map { i ->
            val f = profileArm(i,folded=i<10)
            val image = f.imageLandmarks!!.toMutableList()
            image[15] = image[15].copy(x=if(consistent || i>=10) .531 else .65 + .024 * (i % 2), y=.590)
            f.copy(imageLandmarks=image)
        }
        val frames = sequence(true)
        val timeline = source(frames)
        val fixed = timeline.displaySampleAt(360_000)!!
        assertTrue(16 in fixed.recoveredJoints && fixed.frame.landmarks!![16].y>-.16)
        assertTrue(16 !in timeline.displaySampleAt(0)!!.recoveredJoints)
        assertEquals(frames[9],timeline.frameAt(360_000))
        assertTrue(16 !in source(sequence(false)).displaySampleAt(360_000)!!.recoveredJoints)
    }

    @Test fun abruptArmDepthHandoffDuringProfileDisocclusionIsSpreadAcrossMeasuredFrames() {
        fun sequence(visibleMotion: Boolean) = (0..10).map { i ->
            val frame = profileArm(i)
            val world = frame.landmarks!!.toMutableList()
            val image = frame.imageLandmarks!!.toMutableList()
            val direction = if (i < 5) 1 else -1
            world[14] = world[14].copy(y = -.31, z = .16 * direction)
            for (id in 16..22 step 2) world[id] = world[id].copy(y = -.48, z = .32 * direction)
            image[14] = image[14].copy(y = .54 - .001 * i)
            image[16] = image[16].copy(y = .50 - .002 * i - if (visibleMotion && i >= 5) .07 else .0)
            image[15] = image[15].copy(visibility = if (i < 5) .08 else .82)
            frame.copy(landmarks = world, imageLandmarks = image)
        }
        val frames = sequence(false)
        val timeline = source(frames)
        val sample = timeline.displaySampleAt(200_000)!!
        assertTrue(setOf(14,16).all { it in sample.depthCorrectedJoints })
        assertTrue(abs(sample.frame.landmarks!![16].z) < .22)
        assertEquals(frames[5].imageLandmarks, sample.frame.imageLandmarks)
        assertEquals(frames[5], timeline.frameAt(200_000))
        assertTrue(16 !in source(sequence(true)).displaySampleAt(200_000)!!.depthCorrectedJoints)
    }

    @Test fun isolatedDepthCompressionWithAContinuousScreenPathIsRepaired() {
        fun frames(fast: Boolean) = (0..8).map { i ->
            val base = profileArm(i)
            val depth = if (i == 4) .035 else .14
            val world = base.landmarks!!.toMutableList()
            val screen = base.imageLandmarks!!.toMutableList()
            world[14] = world[14].copy(z=-depth)
            world[16] = world[16].copy(x=.24,y=-.03,z=-2*depth)
            screen[14] = screen[14].copy(x=.516+.001*i)
            screen[16] = screen[16].copy(x=.530+.002*i+(if (i==4 && fast) .055 else .0))
            base.copy(landmarks=world,imageLandmarks=screen)
        }
        val clip = frames(false)
        val timeline = source(clip)
        val sample = timeline.displaySampleAt(160_000)!!
        assertTrue(16 in sample.depthCorrectedJoints)
        assertTrue(sample.frame.landmarks!![16].z < -.19)
        assertEquals(clip[4].imageLandmarks,sample.frame.imageLandmarks)
        assertEquals(clip[4],timeline.frameAt(160_000))
        assertTrue(16 !in source(frames(true)).displaySampleAt(160_000)!!.depthCorrectedJoints)
    }

    @Test fun quietProfileArmUsesLocalDepthEvidenceWithoutSmoothingASwing() {
        fun poses(fast: Boolean) = (0..8).map { i ->
            val pose = profileArm(i)
            val world = pose.landmarks!!.toMutableList()
            val image = pose.imageLandmarks!!.toMutableList()
            world[14] = world[14].copy(z=if (i==4) -.01 else -.075)
            world[16] = world[16].copy(z=if (i==4) .14 else -.04)
            image[13] = image[13].copy(visibility=.06)
            image[15] = image[15].copy(visibility=.10)
            image[14] = image[14].copy(x=.521,y=.535)
            image[16] = image[16].copy(x=.527+(if (fast && i>=4) .045 else .0),y=.503)
            pose.copy(landmarks=world,imageLandmarks=image)
        }
        val input = poses(false)
        val recording = source(input)
        val sample = recording.displaySampleAt(160_000)!!
        assertTrue(16 in sample.depthCorrectedJoints)
        assertTrue(abs(sample.frame.landmarks!![16].z) < .105)
        assertEquals(input[4].imageLandmarks,sample.frame.imageLandmarks)
        assertEquals(input[4],recording.frameAt(160_000))
        assertTrue(16 !in source(poses(true)).displaySampleAt(160_000)!!.depthCorrectedJoints)
    }

    @Test fun exchangedLegsRecoverTheirMeasuredAnatomicalSidesAcrossABriefBracket() {
        fun legs(i: Int, exchanged: Boolean): MotionFrame {
            val base = arms(i,false)
            val world = base.landmarks!!.toMutableList()
            val screen = base.imageLandmarks!!.toMutableList()
            for (joint in 25..32) {
                val side = (joint%2==0) xor exchanged
                val x = if (side) .33 else -.26
                val level = (joint-25)/2
                world[joint] = MotionLandmark(x, .22+.15*level, .02,.99)
                screen[joint] = MotionLandmark(.5+.5*x, .62+.07*level,0.0,.99)
            }
            return base.copy(landmarks=world,imageLandmarks=screen)
        }
        val input = (0..9).map { legs(it,it in 3..6) }
        val sample = source(input).displaySampleAt(160_000)!!
        assertTrue(setOf(27,28,29,30,31,32).all { it in sample.recoveredJoints })
        assertEquals(input[4].imageLandmarks!![28],sample.frame.imageLandmarks!![27])
        assertEquals(input[4],source(input).frameAt(160_000))
        assertTrue(27 !in source((0..9).map { legs(it,it>=3) }).displaySampleAt(160_000)!!.recoveredJoints)
    }

    @Test fun stableLengthAndConstantAngularSpeedDuringFastSwing() {
        val frames = (0..12).map { frame(it, if (it in 6..8) .35 else .30, if (it >= 7) PI / 2 else .0) }
        val timeline = source(frames)
        val us = 250_000L
        val pose = timeline.displaySampleAt(us)!!.frame.landmarks!!
        val wrist = pose[15]
        assertEquals(.30, hypot(wrist.x, wrist.y), 1e-6)
        fun endpointAngle(i: Int): Double {
            val p = timeline.displaySampleAt(frames[i].timestampUs)!!.frame.landmarks!![15]
            return atan2(p.y, p.x)
        }
        // The jitter filter acts on both endpoints. Interpolate exactly between those displayed angles.
        assertEquals(endpointAngle(6) * .75 + endpointAngle(7) * .25, atan2(wrist.y, wrist.x), 1e-6)
        assertEquals(.04, pose[19].z - wrist.z, 1e-6)
        assertEquals(frames[6], timeline.frameAt(240_000))
        timeline.displaySampleAt(450_000)
        assertEquals(pose, timeline.displaySampleAt(us)!!.frame.landmarks)
    }

    @Test fun savedChunksRecoverOccludedWristOnTheArcWithoutCountingItAsObserved() {
        val frames = (0..23).map { n ->
            val raw = frame(n, angle = if (n < 12) .0 else PI / 2)
            val world = raw.landmarks!!.toMutableList()
            for (id in listOf(11, 12, 23, 24)) world[id] = MotionLandmark(if (id % 2 == 0) .12 else -.12,
                if (id < 20) -.3 else .0, .0, .95)
            if (n == 12) world[15] = world[15].copy(visibility = .2)
            raw.copy(landmarks = world, imageLandmarks = world.map { it.copy(x = it.x + .5, y = it.y + .5) })
        }
        val parts = frames.chunked(12)
        val infos = parts.mapIndexed { i, part -> MotionChunkInfo("chunk-%08d.json".format(i),
            part.first().timestampUs, part.last().timestampUs, part.size) }
        val index = MotionRecordingIndex(captureId = "7911d026-2942-48cd-bf8b-f28b17b42d1e",
            sourceSha256 = "a".repeat(64), modelId = "fixture", modelSha256 = "b".repeat(64),
            durationUs = frames.last().timestampUs + 1, chunks = infos)
        val timeline = ChunkedMotionTimeline(index, { info -> MotionPreview(captureId = index.captureId,
            sourceSha256 = index.sourceSha256, modelId = index.modelId, modelSha256 = index.modelSha256,
            durationUs = index.durationUs, frames = parts[infos.indexOf(info)]) })
        val us = frames[12].timestampUs
        val sample = assertNotNull(timeline.displaySampleAt(us))
        assertTrue(15 in sample.recoveredJoints)
        val wrist = sample.frame.landmarks!![15]
        assertEquals(.30, hypot(wrist.x, wrist.y), 1e-6)
        assertEquals(PI / 4, atan2(wrist.y, wrist.x), 1e-6)
        assertEquals(.2, wrist.visibility)
        assertEquals(frames[12], timeline.frameAt(us))
    }
}
