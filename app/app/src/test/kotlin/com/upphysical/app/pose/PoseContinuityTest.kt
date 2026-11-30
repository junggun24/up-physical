package com.upphysical.app.pose

import com.upphysical.motion.MotionFrame
import com.upphysical.motion.MotionLandmark
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PoseContinuityTest {
    private val torso = PersonTorso(.50f, .5f, .1f, .16f)
    private val last = PersonTarget(0, .4f, .2f, .6f, .8f, 0x604040, 0x909090, torso)
    private val athlete = last.copy(anchorUs = 16_666)
    private val duplicate = athlete.copy(torso = torso.copy(spanX = .045f, spanY = .072f))
    private val joints = List(33) { MotionLandmark(.48 + it % 2 * .04, .2 + it * .017, 0.0, .95) }
    private val collapsed = joints.map { it.copy(y = .50 + (it.y - .50) * .45) }

    @Test fun pickerCanRecheckANearlyContainedBodyFromTheSameFrame() {
        val full = PersonTarget(17_255_000, .29966724f, .4653359f, .43886122f, .701826f, 0x242225, 0x262326,
            PersonTorso(.35979977f, .5248616f, .10621865f, .059913956f))
        val partial = PersonTarget(17_255_000, .30533051f, .5107157f, .444637f, .69780916f, 0x222224, 0x222428,
            PersonTorso(.38293758f, .52051914f, .08325797f, .0469627f))
        assertEquals(full to partial, nestedPosePair(listOf(full, partial)))
    }

    @Test fun aSingleCropMustCorroborateBothNearlyCoincidentFullFrameBodies() {
        val coincident = joints.map { it.copy(x = it.x + .001) }
        assertEquals(true, corroboratesOneBody(last, joints, listOf(joints, coincident), joints))
        val crossing = joints.mapIndexed { i, p -> if (i in listOf(15,16,25,26,27,28)) p.copy(x = p.x + .07) else p }
        assertEquals(false, corroboratesOneBody(last, joints, listOf(joints, crossing), joints))
        assertEquals(false, corroboratesOneBody(last, crossing, listOf(joints, coincident), joints))
        val occluded = joints.mapIndexed { i, p -> if (i >= 25) p.copy(visibility = .1) else p }
        assertEquals(false, corroboratesOneBody(last, joints, listOf(joints, occluded), joints))
    }

    @Test fun newEvidenceCanResolveOnlyTheCurrentOverlap() {
        val before = TrackerCheckpoint(last, lastImagePose = joints)
        val tracker = PersonTracker(last, before)
        val targets = listOf(athlete, athlete.copy(left = athlete.left + .001f))
        val poses = listOf(joints, joints)
        val fresh = PoseObservation(athlete, MotionFrame(athlete.anchorUs, joints, joints))
        assertNull(tracker.choose(athlete.anchorUs, targets, poses))
        assertEquals(false, tracker.confirmFocusedDuplicate(tracker.state, 30_000, targets, poses, fresh))
        assertEquals(false, tracker.confirmFocusedDuplicate(before, 80_000, targets, poses, fresh))
        assertEquals(false, tracker.confirmFocusedDuplicate(before, athlete.anchorUs,
            listOf(athlete, athlete.copy(left = .55f)), poses, fresh))
        assertEquals(true, tracker.confirmFocusedDuplicate(before, athlete.anchorUs, targets, poses, fresh))
        assertEquals(TrackerCheckpoint(athlete, lastImagePose = joints, focusedBody = FocusedBodyReference(athlete, joints)), tracker.state)
    }

    @Test fun recentAnatomyResolvesCollapsedDuplicateOnly() {
        assertEquals(1, continuingSkeleton(last, joints, listOf(duplicate, athlete), listOf(collapsed, joints)))
        assertNull(continuingSkeleton(last, joints, listOf(athlete, athlete), listOf(collapsed, joints)))
        assertNull(continuingSkeleton(last, joints, listOf(duplicate, athlete), listOf(joints, joints)))
        assertNull(continuingSkeleton(last, joints, listOf(duplicate, athlete), listOf(null, joints)))
    }

    @Test fun aNestedPairNeedsTheFocusedPoseToAgreeWithTheTrackedBodyAndItsLargerEstimate() {
        val before = TrackerCheckpoint(last.copy(anchorUs = 1_000), lastImagePose = joints)
        val tracker = PersonTracker(last, before)
        val nested = athlete.copy(left = .42f, right = .58f, top = .27f)
        val targets = listOf(nested, athlete)
        val poses = listOf(collapsed, joints)
        assertNull(tracker.choose(athlete.anchorUs, targets, poses))
        assertEquals(athlete.anchorUs, tracker.state.nestedDuplicateUs)
        assertEquals(false, corroboratesOneBody(before.lastSeen, joints, poses, joints))
        val conflicting = PoseObservation(athlete, MotionFrame(athlete.anchorUs, collapsed, collapsed))
        assertEquals(false, tracker.confirmFocusedDuplicate(before, athlete.anchorUs, targets, poses, conflicting))
        val fresh = PoseObservation(athlete, MotionFrame(athlete.anchorUs, joints, joints))
        assertEquals(true, tracker.confirmFocusedDuplicate(before, athlete.anchorUs, targets, poses, fresh))
        assertEquals(athlete, tracker.state.lastSeen)

        val crossing = PersonTracker(last, before)
        val equal = listOf(athlete.copy(left = .401f, right = .601f), athlete)
        assertNull(crossing.choose(athlete.anchorUs, equal, poses))
        assertNull(crossing.state.nestedDuplicateUs)
        assertEquals(false, crossing.confirmFocusedDuplicate(before, athlete.anchorUs, equal, poses, fresh))
    }

    @Test fun eachFocusedNativeFrameCanCountOnceDuringPendingRecovery() {
        val before = TrackerCheckpoint(last.copy(anchorUs = 1_000), lastImagePose = joints)
        val tracker = PersonTracker(last, before)
        val nested = athlete.copy(left = .42f, right = .58f, top = .27f)
        assertNull(tracker.choose(athlete.anchorUs, listOf(athlete, nested), listOf(joints, collapsed)))
        for (index in 1..3) {
            val at = athlete.anchorUs + index * 16_666L
            val checkpoint = tracker.state
            assertNull(tracker.choose(at, emptyList()))
            val fresh = PoseObservation(athlete.copy(anchorUs = at), MotionFrame(at, joints, joints))
            assertEquals(index == 3, tracker.confirmFocusedRecovery(checkpoint, at, fresh))
            if (index < 3) {
                assertEquals(index, tracker.state.recoveryFrames)
                assertEquals(false, tracker.confirmFocusedRecovery(checkpoint, at, fresh))
                assertEquals(index, tracker.state.recoveryFrames)
            } else assertEquals(at, tracker.state.lastSeen.anchorUs)
        }
    }

    @Test fun slightlyOffsetOverlappingEstimatesNeedSameFrameEvidenceToResumeTracking() {
        // Device descriptors from the second stall, with controlled test joint measurements to
        // check that widening the crop shortlist alone does not publish either primary estimate.
        fun detected(us: Long, left: Float, top: Float, right: Float, bottom: Float, upper: Int, lower: Int,
            x: Float, y: Float, spanX: Float, spanY: Float) =
            PersonTarget(us, left, top, right, bottom, upper, lower, PersonTorso(x, y, spanX, spanY))
        val previous = detected(7_066_677, .5762436f, .36630905f, .7363895f, .5666417f, 2237480, 2434859,
            .662158f, .42219687f, .1262048f, .07118739f)
        val at = 7_083_500L
        val smaller = detected(at, .5706681f, .39472136f, .6840826f, .5587604f, 2434859, 2435118,
            .66099155f, .43072405f, .13073298f, .07374157f)
        val larger = detected(at, .5817713f, .36791655f, .73884976f, .56255394f, 2237479, 2434859,
            .6623003f, .42363465f, .124699645f, .07033839f)
        val tracker = PersonTracker(previous.copy(anchorUs = 4_753_000), TrackerCheckpoint(previous, lastImagePose = joints))
        val before = tracker.state
        val targets = listOf(smaller, larger)
        val poses = listOf(collapsed, joints)
        assertNull(tracker.choose(at, targets, poses))
        assertNull(tracker.state.nestedDuplicateUs)
        val agreeing = PoseObservation(larger, MotionFrame(at, joints, joints))
        assertEquals(false, tracker.confirmFocusedDuplicate(before, at, targets, poses,
            agreeing.copy(pose = MotionFrame(at, collapsed, collapsed))))
        assertEquals(true, tracker.confirmFocusedDuplicate(before, at, targets, poses, agreeing))
        assertEquals(larger, tracker.state.lastSeen)
    }

    @Test fun aRecentIndependentBodyRemainsEvidenceAfterAnOrdinaryScaleJump() {
        // Actual descriptors around the next recorded stall. The joint arrays provide
        // controlled identity evidence rather than claiming a measured crop at 7.184455s.
        fun detected(us: Long, left: Float, top: Float, right: Float, bottom: Float, upper: Int, lower: Int,
            x: Float, y: Float, spanX: Float, spanY: Float) =
            PersonTarget(us, left, top, right, bottom, upper, lower, PersonTorso(x, y, spanX, spanY))
        val last = detected(7_133_977, .5815692f, .3668084f, .73529613f, .567163f, 2237480, 2500651,
            .6617284f, .42426458f, .12919652f, .07287492f)
        val tracker = PersonTracker(last.copy(anchorUs = 4_753_000), TrackerCheckpoint(last, lastImagePose = joints))
        val firstUs = 7_150_800L
        val primary = listOf(
            detected(firstUs, .5784895f, .39419547f, .6783227f, .5544411f, 2500650, 2500654,
                .6585304f, .4325472f, .13855518f, .07815378f),
            detected(firstUs, .59209824f, .3661499f, .7347032f, .56371564f, 2237480, 2500650,
                .66113603f, .42331812f, .12569197f, .07089813f),
        )
        val first = detected(firstUs, .5771873f, .36605597f, .7344502f, .56811494f, 2237480, 2434858,
            .66196364f, .42465872f, .13061424f, .07367459f)
        val beforeFirst = tracker.state
        assertNull(tracker.choose(firstUs, primary, listOf(collapsed, joints)))
        assertEquals(true, tracker.confirmFocusedDuplicate(beforeFirst, firstUs, primary, listOf(collapsed, joints),
            PoseObservation(first, MotionFrame(firstUs, joints, joints))))

        val biased = detected(7_167_633, .6014408f, .36720955f, .7371877f, .5420935f, 2237736, 2434859,
            .66205394f, .4193486f, .11182441f, .06307595f)
        assertEquals(0, tracker.choose(biased.anchorUs, listOf(biased), listOf(joints)))
        assertEquals(biased, tracker.state.lastSeen)

        val at = 7_184_455L
        val larger = detected(at, .59003454f, .36606902f, .7291661f, .56582385f, 2237480, 2500650,
            .6607412f, .4236618f, .12670799f, .07147123f)
        val smaller = detected(at, .5801977f, .39495468f, .6734142f, .56014115f, 2500650, 2500398,
            .65745723f, .43258917f, .13326113f, .075167604f)
        val before = tracker.state
        assertNull(tracker.choose(at, listOf(larger, smaller), listOf(joints, collapsed)))
        assertEquals(true, tracker.confirmFocusedDuplicate(before, at, listOf(larger, smaller), listOf(joints, collapsed),
            PoseObservation(larger, MotionFrame(at, joints, joints))))
        assertEquals(larger, tracker.state.lastSeen)
    }
}
