package com.upphysical.app.motionviewer

import com.upphysical.app.tennis.*
import com.upphysical.motion.*
import java.nio.file.Files
import kotlin.math.*
import kotlin.test.*

class AthleteRacketTest {
    private fun translation(x: Float = 0f, y: Float = 0f, z: Float = 0f) = floatArrayOf(
        1f,0f,0f,0f, 0f,1f,0f,0f, 0f,0f,1f,0f, x,y,z,1f)

    @Test fun translatedRigAttachesGripToPalmAndUsesDisplayPixelAspect() {
        val names = listOf("RightHand","RightForearm","RightUpperArm","RightClavicle","Chest","Hips")
        val rig = names.associateWith { translation() }.toMutableMap()
        rig["Hips"] = translation(.2f,.6f,-.4f)
        rig["RightHand"] = translation(.3f)
        val matrix = assertNotNull(AthleteRacketDirection.fromImage(16,.25f,.50f,.45f,.10f,200,100)?.transform(rig))
        val invSqrt2 = .70710677f
        assertEquals(invSqrt2,matrix[4],1e-5f)
        assertEquals(invSqrt2,matrix[5],1e-5f)
        assertEquals(0f,matrix[6])
        assertEquals(.4954f,matrix[12]+matrix[4]*.005f,1e-5f)
        assertEquals(.5689f,matrix[13]+matrix[5]*.005f,1e-5f)
        assertEquals(-.349f,matrix[14],1e-5f)
        assertNull(AthleteRacketDirection.fromImage(15,.25f,.50f,.45f,.10f,200,100)?.transform(rig))
        assertNull(AthleteRacketDirection.fromImage(16,.25f,.50f,.25f,.50f,200,100))
    }

    @Test fun heldAndInferredBodiesKeepADisplayRacketWithoutClaimingAnObservation() {
        val temp = Files.createTempDirectory("display-racket").toFile()
        try {
            val id = RacketTrackIdentity(temp.name, "e".repeat(64), 0, 100_000)
            writeRacketTrack(temp, id, 200, 100) { emit ->
                emit(RacketObservation(0,16,.25f,.50f,.45f,.10f,.95f))
            }
            val source = object : MotionFrameSource {
                override val durationUs = id.durationUs
                override fun frameAt(positionUs: Long): MotionFrame? = null
            }
            val playback = RacketPlayback(checkNotNull(openRacketTrack(temp,id)), source)
            val torso = checkNotNull(segmentTransform(Vec3.ZERO, Vec3(0.0,.4,0.0), .1))
            val body = ViewerPose(AvatarPose(torso = torso))
            assertEquals(RacketPlaybackMode.Observed, body.displayedRacket(0,playback)?.mode)
            assertNotEquals(RacketPlaybackMode.Observed, assertNotNull(body.copy(referenceUs = 0).displayedRacket(90_000,playback)).mode)
            assertNull(body.displayedRacket(0,playback,observedOnly = true))
            val headOnly = AvatarPose(head = AvatarJoint(0,Vec3.ZERO,.1))
            assertNull(ViewerPose(headOnly).displayedRacket(0,playback))
            val inferred = DisplayPoseSample(MotionFrame(0,null),true)
            assertNotEquals(RacketPlaybackMode.Observed, assertNotNull(body.copy(sample = inferred).displayedRacket(0,playback)).mode)
        } finally { temp.deleteRecursively() }
    }

    @Test fun longRacketGapRemainsAttachedAndAnIsolatedFlipDoesNotReachTheRig() {
        val temp = Files.createTempDirectory("display-racket-jumps").toFile()
        try {
            val id = RacketTrackIdentity(temp.name, "f".repeat(64), 0, 2_000_000)
            fun row(us: Long, headOffset: Float, wrist: Int = 16) =
                RacketObservation(us,wrist,.5f,.5f,.5f+headOffset,.5f,.8f)
            val flip = row(33_333,-.2f,15)
            writeRacketTrack(temp,id,200,200) { emit ->
                listOf(row(0,.2f),flip,row(66_667,.2f),row(100_000,.2f),row(1_900_000,.12f)).forEach(emit)
            }
            val source = object : MotionFrameSource {
                override val durationUs = id.durationUs
                override fun frameAt(positionUs: Long): MotionFrame? = null
            }
            val track = checkNotNull(openRacketTrack(temp,id))
            val playback = RacketPlayback(track, source)
            val body = ViewerPose(AvatarPose(torso = checkNotNull(segmentTransform(Vec3.ZERO,Vec3(0.0,.4,0.0),.1))))
            val repaired = assertNotNull(body.displayedRacket(33_333,playback))
            assertNotEquals(RacketPlaybackMode.Observed,repaired.mode)
            assertEquals(16,repaired.direction.wristIndex)
            assertTrue(repaired.direction.x > .96f)
            val gap = assertNotNull(body.displayedRacket(1_000_000,playback))
            assertNotEquals(RacketPlaybackMode.Observed,gap.mode)
            assertEquals(16,gap.direction.wristIndex)
            assertEquals(flip,track.at(33_333))
            body.displayedRacket(1_900_000,playback)
            assertEquals(gap,body.displayedRacket(1_000_000,playback))
        } finally { temp.deleteRecursively() }
    }

    @Test fun explicitTennisWithoutAnySidecarUsesTheRenderedHandsFullTransform() {
        assertTrue(shouldDisplayRacket(" 테니스 ",false))
        assertTrue(shouldDisplayRacket("Tennis",false))
        assertFalse(shouldDisplayRacket("일반운동",false))
        assertFalse(shouldDisplayRacket("미지정",false))
        assertTrue(shouldDisplayRacket("일반운동",true))
        val body = ViewerPose(AvatarPose(torso = checkNotNull(segmentTransform(Vec3.ZERO,Vec3(0.0,.4,0.0),.1))))
        assertNull(body.displayedRacket(0,null))
        val displayed = assertNotNull(body.displayedRacket(0,null,showEstimated=true))
        assertEquals(RacketPlaybackMode.Estimated,displayed.mode)
        assertNull(body.displayedRacket(0,null,observedOnly=true,showEstimated=true))
        val bones = listOf("RightHand","RightForearm","RightUpperArm","RightClavicle","Chest","Hips")
        val rig = bones.associateWith { translation() }.toMutableMap()
        val rest = assertNotNull(displayed.direction.transform(rig))
        val turn = RigRotation.exp(Vec3(.7,-.5,.6)).basis()
        val wrist = Vec3(.27,-.45,.1)
        rig["RightHand"] = turn.matrix(wrist)
        val moved = assertNotNull(displayed.direction.transform(rig))
        assertEquals(16,displayed.direction.wristIndex)
        for (column in listOf(0,4,8,12)) {
            val expected = turn.world(Vec3(rest[column].toDouble(),rest[column+1].toDouble(),rest[column+2].toDouble())) +
                if (column == 12) wrist else Vec3.ZERO
            assertEquals(expected.x,moved[column].toDouble(),1e-6)
            assertEquals(expected.y,moved[column+1].toDouble(),1e-6)
            assertEquals(expected.z,moved[column+2].toDouble(),1e-6)
        }
    }

    @Test fun coherentFastTurnSurvivesWhileAnIsolatedSameHandReverseGetsCorrected() {
        val temp = Files.createTempDirectory("display-racket-rotation").toFile()
        try {
            val id = RacketTrackIdentity(temp.name,"9".repeat(64),0,1_000_000)
            val source = object : MotionFrameSource {
                override val durationUs = id.durationUs
                override fun frameAt(positionUs: Long): MotionFrame? = null
            }
            val body = ViewerPose(AvatarPose(torso=checkNotNull(segmentTransform(Vec3.ZERO,Vec3(0.0,.4,0.0),.1))))
            fun turn(angles: List<Number>): Pair<RacketTrack,List<RacketObservation>> {
                val points = angles.mapIndexed { i, degrees ->
                    val a = Math.toRadians(degrees.toDouble())
                    RacketObservation(i*33_333L,16,.5f,.5f,(.5+.16*cos(a)).toFloat(),(.5+.16*sin(a)).toFloat(),.9f)
                }
                writeRacketTrack(temp,id,200,200) { emit -> points.forEach(emit) }
                return checkNotNull(openRacketTrack(temp,id)) to points
            }
            val (fastTrack,fast) = turn(listOf(0,35,70,105,140,175,210))
            val fastPlayback = RacketPlayback(fastTrack,source)
            fast.forEach { row ->
                val displayed = assertNotNull(body.displayedRacket(row.positionUs,fastPlayback))
                assertEquals(RacketPlaybackMode.Observed,displayed.mode)
                val expected = assertNotNull(AthleteRacketDirection.fromImage(16,row.gripX,row.gripY,row.headX,row.headY,200,200))
                assertEquals(expected.x,displayed.direction.x,1e-6f)
                assertEquals(expected.y,displayed.direction.y,1e-6f)
            }
            val (spikeTrack,spike) = turn(listOf(0,4,137,12,16))
            val spikePlayback = RacketPlayback(spikeTrack,source)
            val middle = spike[2].positionUs
            val repaired = assertNotNull(body.displayedRacket(middle,spikePlayback))
            assertEquals(RacketPlaybackMode.Interpolated,repaired.mode)
            assertEquals(Math.toRadians(8.0),atan2(-repaired.direction.y.toDouble(),repaired.direction.x.toDouble()),1e-5)
            assertEquals(spike[2],spikePlayback.at(middle))

            fun nearBoundary(residual: Double): AthleteRacketDirection {
                val (track,rows) = turn(listOf(0,0,12.5+residual,25,25))
                return assertNotNull(body.displayedRacket(rows[2].positionUs,RacketPlayback(track,source))).direction
            }
            val below = nearBoundary(144.9)
            val above = nearBoundary(145.1)
            assertTrue(hypot(below.x-above.x,below.y-above.y) < .02f)
        } finally { temp.deleteRecursively() }
    }

    @Test fun estimatedHeadingDoesNotHalfTurnWhenRenderedHandCrossesTheOppositeDirection() {
        val bones = listOf("RightHand","RightForearm","RightUpperArm","RightClavicle","Chest","Hips")
        val grip = RigRotation.from(Basis.identity.aim(Basis.identity.y,Vec3(-.23,.96,.16)))
        val direction = AthleteRacketDirection(16,0f,1f,.5f)
        fun shaft(degrees: Double): RigRotation {
            val turn = RigRotation.exp(Vec3(0.0,0.0,Math.toRadians(degrees)))
            val rig = bones.associateWith { translation() }.toMutableMap()
            rig["RightHand"] = (turn*grip.inverse()).basis().matrix(Vec3.ZERO)
            return RigRotation.fromMatrix(assertNotNull(direction.transform(rig)))
        }
        assertTrue(Math.toDegrees(shaft(179.9).distance(shaft(180.1))) < 1.0)
    }

    @Test fun leftHandedClipKeepsItsRacketOnTheLeftThroughAnOppositeHandBurst() {
        checkStableDisplayHand(primary=15, falseFrom=9, falseThrough=14)
    }

    @Test fun longWrongHandRunNeverTeleportsTheRacketOrAppearsAsOwnedEvidence() {
        checkStableDisplayHand(primary=16, falseFrom=12, falseThrough=34)
    }

    private fun checkStableDisplayHand(primary: Int, falseFrom: Int, falseThrough: Int) {
        val temp = Files.createTempDirectory("display-racket-owner").toFile()
        try {
            val id = RacketTrackIdentity(temp.name,"8".repeat(64),0,2_000_000)
            val interval = 33_333L
            val rows = (0..58).map { i ->
                val wrong = i in falseFrom..falseThrough
                RacketObservation(i*interval,if (wrong) 31-primary else primary,.5f,.5f,if (wrong) .3f else .7f,.5f,.95f)
            }
            writeRacketTrack(temp,id,200,200) { emit -> rows.forEach(emit) }
            val source = object : MotionFrameSource {
                override val durationUs = id.durationUs
                override fun frameAt(positionUs: Long): MotionFrame? = null
            }
            val raw = checkNotNull(openRacketTrack(temp,id))
            val playback = RacketPlayback(raw,source)
            val body = ViewerPose(AvatarPose(torso=checkNotNull(segmentTransform(Vec3.ZERO,Vec3(0.0,.4,0.0),.1))))
            val forward = rows.associate { row -> row.positionUs to assertNotNull(body.displayedRacket(row.positionUs,playback)) }
            assertEquals(setOf(primary),forward.values.map { it.direction.wristIndex }.toSet())
            for (i in falseFrom..falseThrough) {
                val row = rows[i]
                assertNotEquals(RacketPlaybackMode.Observed,forward.getValue(row.positionUs).mode)
                assertEquals(row,raw.at(row.positionUs))
            }
            rows.asReversed().forEach { assertEquals(forward[it.positionUs],body.displayedRacket(it.positionUs,playback)) }
        } finally { temp.deleteRecursively() }
    }
}
