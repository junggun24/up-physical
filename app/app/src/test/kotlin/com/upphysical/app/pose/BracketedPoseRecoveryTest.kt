package com.upphysical.app.pose

import com.upphysical.motion.MotionFrame
import com.upphysical.motion.MotionLandmark
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class BracketedPoseRecoveryTest {
    @Test fun aMeasuredOccludedTorsoCanBeMatchedByTheHeadAndShouldersWithinTwoAnchors() {
        fun small(us: Long,x: Float,skin: Boolean = false) = observation(us,x).let {
            it.copy(target=it.target.copy(left=x-.05f,right=x+.05f,top=.20f,bottom=.45f,
                upperColor=if (skin) 0xae8274 else 0x202028,lowerColor=if (skin) 0xc9a89c else 0x191619,
                torso=PersonTorso(x,.35f,.075f,if (skin) .054f else .134f)))
        }
        fun chosen(o: PoseObservation) = PoseBracketFrame(o.target.anchorUs,o.pose,selected=o)
        val bridge = BracketedPoseRecovery(occludedTorso=true)
        val good = small(250_000,.51f,skin=true)
        val other = small(270_000,.68f,skin=true)
        bridge.offer(chosen(small(100_000,.50f)))
        bridge.offer(PoseBracketFrame(250_000,MotionFrame(250_000,null),candidate=good))
        bridge.offer(PoseBracketFrame(270_000,MotionFrame(270_000,null),candidate=other))
        val recovered = bridge.offer(chosen(small(434_000,.52f)))
        assertSame(good.pose.landmarks,recovered.first().frame.landmarks)
        assertNull(recovered[1].frame.landmarks)
    }

    private fun observation(us: Long, x: Float, color: Int = 0x603020): PoseObservation {
        val target = PersonTarget(us, x - .13f, .14f, x + .13f, .86f, color, 0x181818,
            PersonTorso(x, .48f, .15f, .23f))
        val joints = List(33) { index ->
            MotionLandmark(x.toDouble() + if (index % 2 == 0) .03 else -.03,
                .30 + index * .012, 0.0, .98)
        }
        return PoseObservation(target, MotionFrame(us, joints, joints))
    }

    private fun selected(us: Long, x: Float) = observation(us, x).let {
        PoseBracketFrame(us, it.pose, selected = it, checkpoint = TrackerCheckpoint(it.target))
    }

    @Test fun returnsTheActualMeasuredFrameBetweenTwoObservations() {
        val bridge = BracketedPoseRecovery()
        val first = selected(100_000, .46f)
        val last = selected(166_000, .50f)
        val candidate = observation(133_000, .48f)
        val missing = PoseBracketFrame(133_000, MotionFrame(33_000, null), candidate = candidate,
            checkpoint = first.checkpoint)
        assertEquals(listOf(first), bridge.offer(first))
        assertTrue(bridge.offer(missing).isEmpty())
        val frames = bridge.offer(last)
        assertEquals(listOf(133_000L, 166_000L), frames.map { it.sourceUs })
        assertEquals(33_000L, frames.first().frame.timestampUs)
        assertSame(candidate.pose.landmarks, frames.first().frame.landmarks)
        assertEquals(first.checkpoint, frames.first().checkpoint)
        assertSame(last, frames.last())
    }

    @Test fun rejectsAnUnrelatedCandidateAndLeavesAFrameWithNoEvidenceMissing() {
        val bridge = BracketedPoseRecovery()
        bridge.offer(selected(100_000, .46f))
        val wrong = PoseBracketFrame(130_000, MotionFrame(130_000, null),
            candidate = observation(130_000, .48f, 0x20b0ff))
        val noDetection = PoseBracketFrame(160_000, MotionFrame(160_000, null))
        bridge.offer(wrong)
        bridge.offer(noDetection)
        val frames = bridge.offer(selected(190_000, .50f))
        assertNull(frames[0].frame.landmarks)
        assertNull(frames[1].frame.landmarks)
    }

    @Test fun reverseTraversalUsesBothAnchorsAndPreservesReverseOrder() {
        val bridge = BracketedPoseRecovery()
        bridge.offer(selected(190_000, .49f))
        val candidate = observation(155_000, .48f)
        bridge.offer(PoseBracketFrame(155_000, MotionFrame(155_000, null), candidate = candidate))
        val frames = bridge.offer(selected(120_000, .47f))
        assertEquals(listOf(155_000L, 120_000L), frames.map { it.sourceUs })
        assertSame(candidate.pose.landmarks, frames.first().frame.landmarks)
    }

    @Test fun canResumeWithinTheBracketFromTheLastMeasuredCheckpoint() {
        val first = observation(100_000, .46f)
        val checkpoint = TrackerCheckpoint(first.target, lastImagePose = first.pose.imageLandmarks)
        val candidate = observation(130_000, .48f)
        val bridge = BracketedPoseRecovery(checkpoint)
        assertTrue(bridge.offer(PoseBracketFrame(130_000, MotionFrame(30_000, null), candidate = candidate)).isEmpty())
        val recovered = bridge.offer(selected(160_000, .50f)).first()
        assertEquals(30_000L, recovered.frame.timestampUs)
        assertSame(candidate.pose.landmarks, recovered.frame.landmarks)
    }

    @Test fun unfinishedAndLongGapsRemainMissing() {
        val bridge = BracketedPoseRecovery()
        bridge.offer(selected(100_000, .46f))
        val pending = PoseBracketFrame(140_000, MotionFrame(140_000, null), candidate = observation(140_000, .47f))
        assertTrue(bridge.offer(pending).isEmpty())
        assertEquals(listOf(pending), bridge.finish())
        assertNull(pending.frame.landmarks)

        bridge.offer(selected(200_000, .46f))
        val gap = PoseBracketFrame(240_000, MotionFrame(240_000, null), candidate = observation(240_000, .47f))
        bridge.offer(gap)
        assertEquals(gap, bridge.offer(selected(380_000, .50f)).first())
    }

    @Test fun distantReadWithChangedAppearanceNeedsConsistentTorsoAndTwoTrackedEndpoints() {
        fun distant(us: Long, x: Float, color: Int = 0x603020): PoseObservation = observation(us,x,color).let {
            it.copy(target=it.target.copy(top=.3f,bottom=.7f,torso=PersonTorso(x,.48f,.10f,.12f)))
        }
        fun selected(o: PoseObservation) = PoseBracketFrame(o.target.anchorUs,o.pose,selected=o)
        val bridge = BracketedPoseRecovery()
        bridge.offer(selected(distant(100_000,.46f)))
        val middle = distant(233_000,.47f,0xf0d810)
        val wrong = distant(267_000,.67f,0xf0d810)
        val miss = PoseBracketFrame(233_000,MotionFrame(233_000,null),distantCandidate=middle)
        assertTrue(bridge.offer(miss).isEmpty())
        assertTrue(bridge.offer(PoseBracketFrame(267_000,MotionFrame(267_000,null),distantCandidate=wrong)).isEmpty())
        val result = bridge.offer(selected(distant(333_000,.48f)))
        assertSame(middle.pose.landmarks,result.first().frame.landmarks)
        assertNull(result[1].frame.landmarks)
    }
}
