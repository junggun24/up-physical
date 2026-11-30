package com.upphysical.app.pose

import com.upphysical.motion.MotionFrame
import com.upphysical.motion.MotionLandmark
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertFailsWith

class PersonTrackerTest {
    private fun person(x: Float, color: Int, us: Long = 0) =
        PersonTarget(us, x - .08f, .1f, x + .08f, .9f, color, 0x303030)
    private val red = 0xcb3030
    private val blue = 0x2040c9

    @Test fun aSmallTorsoOnlySelectionKeepsTheNativeCropAvailable() {
        val target = PersonTarget(5_090_000,.480f,.223f,.580f,.443f,0x080010,0x101010,
            PersonTorso(.517f,.322f,.079f,.141f))
        val tracker = PersonTracker(target,backwards=true)
        assertEquals(target,tracker.distantCropAnchor(4_240_000))
        assertNull(tracker.distantCropAnchor(3_800_000))
        assertNull(PersonTracker(target.copy(bottom=.68f)).distantCropAnchor(target.anchorUs))

        val occluded = target.copy(anchorUs=4_170_833,torso=PersonTorso(.530f,.356f,.053f,.095f))
        val prefix = PersonTracker(target,TrackerCheckpoint(occluded),backwards=true)
        val fresh = PersonTarget(4_070_733,.410f,.18f,.576f,.592f,0x100e10,0x0a1019,
            PersonTorso(.490f,.385f,.091f,.161f))
        val pose = MotionFrame(fresh.anchorUs,null)
        assertEquals(false,prefix.corroboratesDistantCrop(fresh.anchorUs,PoseObservation(fresh,pose)))
        assertEquals(true,prefix.corroboratesTorsoOnlyObservation(fresh.anchorUs,PoseObservation(fresh,pose)))
        assertEquals(false,prefix.corroboratesTorsoOnlyObservation(fresh.anchorUs,
            PoseObservation(fresh.copy(upperColor=0xad8a7b,lowerColor=0xcaaaa4),pose)))
        assertEquals(occluded,prefix.state.lastSeen)
    }

    @Test fun tiltedRetryNeedsAVisibleShoeNearThePreviousMeasurement() {
        val target = person(.45f,red).copy(torso=PersonTorso(.45f,.56f,.12f,.15f))
        fun observation(vertical: Double, visibility: Double) = PoseObservation(target,
            MotionFrame(0,List(33) { MotionLandmark(.45,vertical,.0,visibility) },
                List(33) { MotionLandmark(.45,vertical,.0,visibility) }))
        val prior = observation(.86,.9)
        assertEquals(true,retainsVisibleShoe(prior,observation(.83,.9)))
        assertEquals(false,retainsVisibleShoe(prior,observation(.78,.9)))
        assertEquals(false,retainsVisibleShoe(prior,observation(.85,.19)))
    }

    @Test fun reorderedDetectionsFollowTheAnchorRatherThanSlotZero() {
        val anchor = person(.30f, red)
        val tracker = PersonTracker(anchor)
        assertEquals(1, tracker.choose(0, listOf(person(.7f, blue), anchor)))
        assertEquals(0, tracker.choose(20_000, listOf(person(.32f, red, 20_000), person(.68f, blue, 20_000))))
    }

    @Test fun aBystanderCannotTakeAnEmptySlotAndSimilarCandidatesYieldMissingData() {
        val anchor = person(.4f, red)
        val tracker = PersonTracker(anchor)
        assertEquals(0, tracker.choose(0, listOf(anchor)))
        assertNull(tracker.choose(20_000, listOf(person(.4f, blue, 20_000))))
        assertNull(tracker.choose(80_000, emptyList()))
        assertEquals(1, tracker.choose(140_000, listOf(person(.43f, blue, 140_000), person(.43f, red, 140_000))))
    }

    @Test fun unresolvedOverlapNeverTransfersIdentityEvenAfterRestart() {
        val anchor = person(.4f, red)
        val tracker = PersonTracker(anchor)
        assertNull(tracker.choose(40_000, listOf(person(.39f, red, 40_000), person(.41f, red, 40_000))))
        assertNull(PersonTracker(anchor, tracker.state).choose(80_000, listOf(person(.4f, red, 80_000))))
    }

    @Test fun aDistinctTargetCanReturnAfterOverlapButNeedsSeveralFrames() {
        val anchor = person(.4f, red)
        val tracker = PersonTracker(anchor)
        assertNull(tracker.choose(40_000, listOf(person(.39f, red, 40_000), person(.41f, red, 40_000))))
        for (frame in 1..3) {
            val us = 40_000L + frame * 30_000
            val target = person(.41f, red, us)
            val bystander = person(.65f, blue, us)
            val candidates = if (frame == 2) listOf(target, bystander) else listOf(bystander, target)
            if (frame < 3) assertNull(tracker.choose(us, candidates)) else assertEquals(1, tracker.choose(us, candidates))
        }
    }

    @Test fun backwardRecoveryPersistsAcrossWindowAndProcessBoundaries() {
        val anchor = person(.4f, red, 300_000)
        val tracker = PersonTracker(anchor, backwards = true)
        assertNull(tracker.choose(270_000, listOf(person(.39f, red, 270_000), person(.41f, red, 270_000))))
        fun candidates(us: Long) = listOf(person(.6f, blue, us), person(.4f, red, us))
        assertNull(tracker.choose(240_000, candidates(240_000)))
        assertNull(tracker.choose(210_000, candidates(210_000)))
        val resumed = PersonTracker(anchor, tracker.state, backwards = true)
        assertEquals(1, resumed.choose(180_000, candidates(180_000)))
    }

    @Test fun longAbsenceDoesNotHandTrackToSimilarLookingNewArrival() {
        val anchor = person(.4f, red)
        val tracker = PersonTracker(anchor)
        tracker.choose(0, listOf(anchor))
        assertNull(tracker.choose(5_000_000, listOf(person(.4f, red, 5_000_000))))
    }

    @Test fun aCroppedTrackMayResumeOnlyAfterRepeatedMeasuredOutfitAgreement() {
        val anchor = person(.48f, red).copy(torso=PersonTorso(.48f,.50f,.10f,.18f))
        fun pose(shoulder: Double, hip: Double) = List(33) { id ->
            MotionLandmark(if (id%2==0) .50 else .43, when(id) {
                11,12 -> shoulder
                23,24 -> hip
                else -> (shoulder-.10).coerceAtLeast(0.0)
            },.0,.97)
        }
        val partial=anchor.copy(anchorUs=3_600_000,top=0f,torso=PersonTorso(.50f,.18f,.12f,.20f))
        val tracker=PersonTracker(anchor,TrackerCheckpoint(partial,lastImagePose=pose(.07,.27)))
        val returned=anchor.copy(anchorUs=6_000_000,torso=PersonTorso(.45f,.64f,.18f,.33f))
        val screen=pose(.45,.78)
        assertNull(tracker.choose(5_960_000,listOf(returned.copy(anchorUs=5_960_000,upperColor=blue)),listOf(screen)))
        assertNull(tracker.choose(6_000_000,listOf(returned),listOf(screen)))
        assertNull(tracker.choose(6_040_000,listOf(returned.copy(anchorUs=6_040_000)),listOf(screen)))
        assertEquals(0,tracker.choose(6_080_000,listOf(returned.copy(anchorUs=6_080_000)),listOf(screen)))
    }

    @Test fun aCollapsedLowerCropMayResumeWhenTheTorsoReturns() {
        val anchor = person(.43f,red).copy(torso=PersonTorso(.43f,.48f,.10f,.22f))
        fun image(clipped: Boolean) = List(33) { joint ->
            val y = when (joint) {
                0 -> if (clipped) .56 else .39
                11,12 -> if (clipped) .63 else .49
                23,24 -> if (clipped) .67 else .72
                else -> .87
            }
            MotionLandmark(.44,y,.0,if (clipped && joint in 27..32) .24 else .97)
        }
        val prior = anchor.copy(anchorUs=9_640_000,torso=PersonTorso(.48f,.65f,.11f,.04f))
        val tracker = PersonTracker(anchor,TrackerCheckpoint(prior,lastImagePose=image(true)))
        for (i in 0..2) {
            val us = 10_520_000L+i*40_000L
            val fresh = anchor.copy(anchorUs=us,torso=PersonTorso(.49f,.61f,.12f,.23f))
            assertEquals(if (i==2) 0 else null,tracker.choose(us,listOf(fresh),listOf(image(false))))
        }
    }

    @Test fun restartUsesLastAcceptedBoxAndNeverRelocksAtTheOldAnchor() {
        val anchor = person(.20f, red)
        val tracker = PersonTracker(anchor)
        for (i in 0..25) {
            val us = i * 30_000L
            assertEquals(0, tracker.choose(us, listOf(person(.20f + i * .018f, red, us))))
        }
        val restored = PersonTracker(anchor, tracker.state)
        assertEquals(1, restored.choose(800_000, listOf(person(.2f, red, 800_000), person(.66f, red, 800_000))))
    }

    @Test fun changingVisibilityOfLegsDoesNotTransferOrBreakTheTrack() {
        val core = PersonTorso(.52f, .47f, .085f, .14f)
        val full = person(.52f, red).copy(top = .37f, bottom = .85f, torso = core)
        val tracker = PersonTracker(full.copy(torso = null)) // selection created by an older app
        assertEquals(0, tracker.choose(0, listOf(full)))
        val cropped = full.copy(anchorUs = 33_000, top = .37f, bottom = .60f,
            torso = core.copy(x = .523f))
        assertEquals(0, tracker.choose(33_000, listOf(cropped)))
        val resumed = PersonTracker(full, tracker.state)
        assertEquals(0, resumed.choose(66_000, listOf(full.copy(anchorUs = 66_000))))
        // A different core cannot take the slot even when clothing and the full outline match.
        val stranger = full.copy(anchorUs = 99_000, torso = core.copy(x = .63f))
        assertNull(resumed.choose(99_000, listOf(stranger)))
    }

    @Test fun matchingTorsosStillNeedDistinctPeopleAfterAnAmbiguousCrossing() {
        val core = PersonTorso(.4f, .4f, .1f, .2f)
        val anchor = person(.4f, red).copy(torso = core)
        val tracker = PersonTracker(anchor)
        val rival = anchor.copy(left = anchor.left + .005f, right = anchor.right + .005f,
            torso = core.copy(x = core.x + .005f))
        assertNull(tracker.choose(20_000, listOf(anchor.copy(anchorUs = 20_000), rival.copy(anchorUs = 20_000))))
        assertNull(PersonTracker(anchor, tracker.state).choose(40_000, listOf(rival.copy(anchorUs = 40_000))))
    }

    @Test fun competingServePosesNeedAnIndependentShortTermContinuityMatch() {
        // From the 60 Hz serve: separate estimates of the same near player's torso and clothing.
        fun serve(us: Long, left: Float, top: Float, right: Float, bottom: Float, upper: Int, lower: Int,
                  cx: Float, cy: Float, span: Float) =
            PersonTarget(us, left, top, right, bottom, upper, lower, PersonTorso(cx, cy, span, span * 984 / 660))
        val anchor = serve(3_500_000, .266f,.488f,.299f,.912f,0x81726f,0x675345,.284f,.661f,.067f)
        val last = serve(3_300_000, .209f,.558f,.329f,.953f,0x53463c,0xe5e0c2,.274f,.733f,.087f)
        val same = serve(3_283_333, .209f,.548f,.314f,.953f,0x54473d,0xece3d0,.273f,.737f,.087f)
        val competitor = serve(3_283_333, .209f,.592f,.311f,.952f,0x57483d,0xa29a8b,.270f,.731f,.075f)
        val checkpoint = TrackerCheckpoint(last)
        assertEquals(1, PersonTracker(anchor, checkpoint, true).choose(same.anchorUs, listOf(competitor, same)))
        // A similar second player, stale evidence or existing unresolved crossing must still yield missing.
        assertNull(PersonTracker(anchor, checkpoint, true).choose(same.anchorUs, listOf(same, same.copy(left = .21f))))
        assertNull(PersonTracker(anchor, checkpoint, true).choose(1_800_000,
            listOf(same.copy(anchorUs = 1_800_000), competitor.copy(anchorUs = 1_800_000))))
        assertNull(PersonTracker(anchor, checkpoint.copy(ambiguous = true), true).choose(same.anchorUs, listOf(same)))
    }

    @Test fun smallPositionAdvantageAloneCannotDisambiguateLookalikes() {
        val torso = PersonTorso(.4f, .47f, .085f, .14f)
        val last = person(.4f, red).copy(torso = torso)
        val same = last.copy(anchorUs = 20_000)
        val lookalike = same.copy(left = same.left + .015f, right = same.right + .015f,
            torso = torso.copy(x = torso.x + .015f))
        assertNull(PersonTracker(last).choose(20_000, listOf(same, lookalike)))
    }

    @Test fun aBriefNestedDuplicateDoesNotEndTrackingForTheRestOfTheVideo() {
        val (anchor, last, duplicate, single) = interruptedPracticeServe()
        val tracker = PersonTracker(anchor, TrackerCheckpoint(last))
        assertNull(tracker.choose(duplicate.first().anchorUs, duplicate))
        assertNull(tracker.choose(single[0].anchorUs, listOf(single[0])))
        assertNull(tracker.choose(single[1].anchorUs, listOf(single[1])))
        val resumed = PersonTracker(anchor, tracker.state)
        assertEquals(0, resumed.choose(single[2].anchorUs, listOf(single[2])))
        assertEquals(single[2], resumed.state.lastSeen)
    }

    @Test fun twoSimilarFullBodyCandidatesDoNotEnableSingleCandidateRecovery() {
        val (anchor, last, duplicate, single) = interruptedPracticeServe()
        val first = duplicate.first()
        val lookalike = first.copy(left = first.left + .004f, right = first.right + .004f,
            torso = first.torso!!.copy(x = first.torso.x + .004f))
        val tracker = PersonTracker(anchor, TrackerCheckpoint(last))
        assertNull(tracker.choose(first.anchorUs, listOf(first, lookalike)))
        for (candidate in single) assertNull(tracker.choose(candidate.anchorUs, listOf(candidate)))
        assertEquals(last, tracker.state.lastSeen)
    }

    @Test fun anIsolatedMissAndRepeatedNestedDuplicateDoNotEndTrackingInEitherDirection() {
        // Galaxy portrait source, in native PTS order around the first missing measurement at 6.730166s.
        fun target(us: Long, left: Float, top: Float, right: Float, bottom: Float, upper: Int, lower: Int,
            x: Float, y: Float, spanX: Float, spanY: Float) =
            PersonTarget(us, left, top, right, bottom, upper, lower, PersonTorso(x, y, spanX, spanY))
        val anchor = target(4_753_000, .68705076f, .36409664f, .78100264f, .6015239f, 2303788, 2368807,
            .7480138f, .43466726f, .14508967f, .081839636f)
        val last = target(6_713_344, .62071407f, .36772147f, .74026406f, .57044244f, 1975076, 2500911,
            .6672589f, .42449555f, .12802003f, .0722113f)
        val samples = listOf(
            6_730_166L to listOf(
                target(6_730_166, .6130659f, .36549073f, .7523328f, .57241094f, 1975076, 2435118,
                    .66605395f, .42293492f, .12904444f, .07278913f),
                target(6_730_166, .6084215f, .37609524f, .7171272f, .56823385f, 2500910, 2172199,
                    .6572337f, .43629652f, .13719061f, .07738408f),
            ),
            6_746_988L to emptyList(),
            6_763_822L to listOf(target(6_763_822, .6071052f, .36238402f, .7418969f, .56693226f, 1974822, 2501168,
                .6659773f, .42362145f, .13019043f, .07343554f)),
            6_780_644L to listOf(
                target(6_780_644, .59856874f, .36033934f, .73838717f, .5697125f, 2040871, 2369324,
                    .6666034f, .42233545f, .12835546f, .072400495f),
                target(6_780_644, .62039703f, .4044497f, .7041743f, .5636951f, 2434863, 2040871,
                    .6599615f, .44158438f, .12702248f, .07164861f),
            ),
            6_797_466L to listOf(target(6_797_466, .59470403f, .3574218f, .74555594f, .5710028f, 2040871, 2435375,
                .66871417f, .42174873f, .13688363f, .07721092f)),
            6_814_288L to listOf(target(6_814_288, .58543587f, .3566291f, .7462681f, .57197267f, 2106408, 2369581,
                .67000216f, .42144126f, .13293067f, .074981205f)),
            6_831_122L to listOf(target(6_831_122, .5770748f, .3567395f, .7341978f, .57133216f, 2040872, 2435120,
                .670153f, .42410237f, .14405137f, .08125398f)),
        )
        for (backwards in listOf(false, true)) {
            // Mirror the time axis to exercise the same evidence while scanning the prefix.
            fun time(us: Long) = if (backwards) 2 * last.anchorUs - us else us
            val seed = anchor.copy(anchorUs = time(anchor.anchorUs))
            var tracker = PersonTracker(seed, TrackerCheckpoint(last), backwards)
            for ((us, candidates) in samples.dropLast(1)) {
                assertNull(tracker.choose(time(us), candidates.map { it.copy(anchorUs = time(us)) }))
            }
            tracker = PersonTracker(seed, tracker.state, backwards)
            val (us, candidates) = samples.last()
            val measured = candidates.single().copy(anchorUs = time(us))
            assertEquals(0, tracker.choose(time(us), listOf(measured)), "backwards=$backwards")
            assertEquals(measured, tracker.state.lastSeen)
        }
    }

    @Test fun nestedDuplicateRecoveryAbstainsWhenTheOnlyCandidateMovesAwayOrArrivesLater() {
        val (anchor, last, duplicate, single) = interruptedPracticeServe()
        val mismatched = PersonTracker(anchor, TrackerCheckpoint(last))
        assertNull(mismatched.choose(duplicate.first().anchorUs, duplicate))
        assertNull(mismatched.choose(single[0].anchorUs, listOf(single[0])))
        val other = single[1].let {
            it.copy(left = it.left + .09f, right = it.right + .09f, torso = it.torso!!.copy(x = it.torso.x + .09f))
        }
        assertNull(mismatched.choose(other.anchorUs, listOf(other)))
        assertNull(mismatched.choose(single[2].anchorUs, listOf(single[2])))

        val stale = PersonTracker(anchor, TrackerCheckpoint(last))
        assertNull(stale.choose(duplicate.first().anchorUs, duplicate))
        for (candidate in single) {
            val late = candidate.copy(anchorUs = candidate.anchorUs + 400_000L)
            assertNull(stale.choose(late.anchorUs, listOf(late)))
        }
        assertEquals(last, stale.state.lastSeen)
    }

    @Test fun biasedSoloEstimatesDoNotEraseNearbyDistinctRecoveryObservations() {
        // Second interruption seen in the same clip: the smaller shifted estimate can also arrive alone.
        fun target(us: Long, left: Float, top: Float, right: Float, bottom: Float, upper: Int, lower: Int,
            x: Float, y: Float, spanX: Float, spanY: Float) =
            PersonTarget(us, left, top, right, bottom, upper, lower, PersonTorso(x, y, spanX, spanY))
        val anchor = target(4_753_000, .68705076f, .36409664f, .78100264f, .6015239f, 2303788, 2368807,
            .7480138f, .43466726f, .14508967f, .081839636f)
        val last = target(6_932_077, .5723208f, .361861f, .72994685f, .5658002f, 2040615, 2434348,
            .6670565f, .42175573f, .13240714f, .07468591f)
        val tracker = PersonTracker(anchor, TrackerCheckpoint(last))
        assertNull(tracker.choose(6_948_911, listOf(
            target(6_948_911, .571895f, .36272156f, .69139606f, .5580292f, 2434859, 2171687,
                .65911543f, .43452832f, .1308356f, .07379945f),
            target(6_948_911, .57358146f, .36760178f, .73151624f, .564605f, 2171686, 2434859,
                .66634464f, .4234327f, .12665714f, .071442544f),
        )))
        assertNull(tracker.choose(6_965_733, listOf(target(6_965_733, .57315457f, .36520627f, .6886144f,
            .5591409f, 2434859, 2237736, .6556809f, .43560624f, .124638505f, .0703039f))))
        assertNull(tracker.choose(6_982_555, listOf(target(6_982_555, .5725588f, .36896878f, .73099476f,
            .56516325f, 2105894, 2500652, .66505134f, .42337233f, .12861705f, .07254805f))))
        val witness = target(6_999_377, .57345265f, .3676093f, .7364604f, .5644823f, 2171687, 2434859,
            .6639488f, .42295605f, .13203043f, .07447341f)
        assertNull(tracker.choose(witness.anchorUs, listOf(witness)))
        assertNull(tracker.choose(7_016_200, listOf(target(7_016_200, .5748852f, .3695757f, .71751076f,
            .5627799f, 2303274, 2171687, .65613246f, .44178888f, .11378996f, .06418465f))))
        assertEquals(2, tracker.state.recoveryFrames)
        assertEquals(witness, tracker.state.recoveryCandidate)
        assertEquals(last, tracker.state.lastSeen)
    }

    private data class InterruptedServe(val anchor: PersonTarget, val last: PersonTarget,
        val duplicate: List<PersonTarget>, val single: List<PersonTarget>)

    /** Ordered detector descriptors from the exact 30fps clip surrounding the first missing pose. */
    private fun interruptedPracticeServe(): InterruptedServe {
        fun pose(us: Long, left: Float, top: Float, right: Float, bottom: Float, upper: Int, lower: Int,
            x: Float, y: Float, spanX: Float, spanY: Float) =
            PersonTarget(us, left, top, right, bottom, upper, lower, PersonTorso(x, y, spanX, spanY))
        return InterruptedServe(
            anchor = pose(8_957_500L, .4584143f, .41076264f, .5696009f, .6485381f, 9668743, 8682875,
                .51763654f, .47890407f, .15005565f, .0844063f),
            last = pose(11_488_733L, .42225617f, .40670207f, .5755195f, .65056884f, 8813176, 8880769,
                .5205989f, .47609484f, .14971122f, .084212564f),
            duplicate = listOf(
                pose(11_522_066L, .42969143f, .40799463f, .57756835f, .64236796f, 9273725, 9011841,
                    .51829255f, .47608447f, .15308869f, .08611239f),
                pose(11_522_066L, .40738294f, .35536352f, .5762831f, .6588346f, 9077118, 9209477,
                    .5168461f, .4697115f, .15803939f, .088897154f),
            ),
            single = listOf(
                pose(11_555_388L, .47250348f, .40870363f, .5805508f, .6560724f, 8616310, 8683133,
                    .5193213f, .4776144f, .15110514f, .08499663f),
                pose(11_588_711L, .46779397f, .40662766f, .58687466f, .6539064f, 8945789, 9077377,
                    .51863897f, .4773373f, .15133107f, .085123725f),
                pose(11_622_044L, .47139636f, .41014576f, .59004235f, .65786874f, 9010810, 9143684,
                    .52007556f, .47938636f, .15479858f, .087074205f),
            ),
        )
    }

    @Test fun invalidStoredSelectionIsRejected() {
        assertFailsWith<IllegalArgumentException> { person(Float.NaN, red) }
        assertFailsWith<IllegalArgumentException> { person(.4f, -1) }
    }
}
