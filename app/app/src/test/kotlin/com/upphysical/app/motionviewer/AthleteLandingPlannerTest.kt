package com.upphysical.app.motionviewer

import com.upphysical.motion.*
import java.io.File
import java.io.IOException
import kotlin.test.*

class AthleteLandingPlannerTest {

    @Test fun walkingPelvisAnticipatesTheFirstLowerContactAcrossAStateBoundary() {
        val plan = WalkingPelvisPlan(listOf(0L to .01, 40_000L to .01, 80_000L to -.025, 120_000L to -.026,
            400_000L to .01).map { (us, y) -> PelvisHeightSample(us, y) })
        assertEquals(-.025, assertNotNull(plan.heightAt(80_000)), 1e-8)
        assertEquals(-.013, assertNotNull(plan.heightAt(40_000)), 1e-8)
        assertEquals(-.019, assertNotNull(plan.heightAt(60_000)), 1e-8)
        assertNull(plan.heightAt(240_000))
    }

    @Test fun aLowerPlannedPelvisPreservesThePlantedSoleWorldPosition() {
        val recording = readGroundRecording("side-walking-contact")
        val source = MotionTimeline(recording)
        val planner = AthleteLandingPlanner.fromGlb(File("src/main/assets/athlete.glb").readBytes(), source)
        val us = recording.frames[12].timestampUs
        val original = planner.renderedAt(us, source.viewerPoseAt(us)).result
        val y = assertNotNull(original.transforms["Hips"])[13].toDouble()
        val lowered = planner.model.lowerPelvisKeepingFeet(original, y - .02)
        assertEquals(y - .02, assertNotNull(lowered.transforms["Hips"])[13].toDouble(), 1e-6)
        for ((index, side) in listOf("Left", "Right").withIndex()) {
            val before = assertNotNull(LandingChain.from(original.transforms, side)).foot
            val after = assertNotNull(LandingChain.from(lowered.transforms, side)).foot
            val delta = planner.model.soles[index].maxOf { (before.point(it) - after.point(it)).length() }
            assertTrue(delta < .002, "$side sole moved ${delta * 1000} mm")
        }
    }

    @Test fun aSideWalkingPlantKeepsTheActualOutsoleNearItsGroundAnchor() {
        val recording = readGroundRecording("side-walking-contact")
        val source = MotionTimeline(recording)
        val planner = AthleteLandingPlanner.fromGlb(File("src/main/assets/athlete.glb").readBytes(), source)
        val local = planner.model.walkingToePatch(0)
        for (stance in listOf(6..19, 76..91)) {
            val plants = stance.map { i ->
                val us = recording.frames[i].timestampUs
                val result = planner.renderedAt(us, source.viewerPoseAt(us)).result
                assertNotNull(LandingChain.from(result.transforms, "Left")).foot
            }
            val anchor = plants.first().point(local)
            val slip = plants.maxOf { foot ->
                val delta = foot.point(local) - anchor
                kotlin.math.hypot(delta.x, delta.z)
            }
            val penetration = plants.maxOf { foot ->
                FloorGrid.Y - planner.model.soles[0].minOf { foot.point(it).y }
            }
            assertTrue(slip < .020, "Horizontal sole drift was ${slip * 1000} mm in $stance")
            assertTrue(penetration < .004, "Sole penetration was ${penetration * 1000} mm in $stance")
        }
    }

    @Test fun sideWalkingSolesReleaseOnceWithinEachObservedDeparture() {
        val recording = readGroundRecording("side-walking-contact")
        val source = MotionTimeline(recording)
        val planner = AthleteLandingPlanner.fromGlb(File("src/main/assets/athlete.glb").readBytes(), source)
        val windows = listOf(24..26, 41..43, 58..60, 77..79)
        for ((step, window) in windows.withIndex()) {
            val side = step % 2
            val name = if (side == 0) "Left" else "Right"
            val search = (window.first - 3)..(window.last + 6)
            val clearance = (search.first - 1..search.last + 1).associateWith { i ->
                val us = recording.frames[i].timestampUs
                val result = planner.renderedAt(us, source.viewerPoseAt(us)).result
                val foot = assertNotNull(LandingChain.from(result.transforms, name)).foot
                planner.model.soles[side].minOf { foot.point(it).y } - FloorGrid.Y
            }
            val departures = search.filter { i -> clearance.getValue(i - 1) <= .008 &&
                clearance.getValue(i) > .008 && clearance.getValue(i + 1) > .008 }
            assertEquals(1, departures.size, "$name departures near $window were $departures")
            assertTrue(departures.single() in window)
        }
    }

    @Test fun aShortOpeningPlantGroundsBothSolesBeforeTheAthletePushesOff() {
        val recording = readGroundRecording("opening-push-off-contact")
        val source = MotionTimeline(recording)
        val planner = AthleteLandingPlanner.fromGlb(File("src/main/assets/athlete.glb").readBytes(), source)
        val first = recording.frames.first().timestampUs
        val rig = planner.renderedAt(first, source.viewerPoseAt(first)).result
        for ((side, name) in listOf("Left", "Right").withIndex()) {
            val foot = assertNotNull(LandingChain.from(rig.transforms, name)).foot
            val clearance = planner.model.soles[side].minOf { foot.point(it).y } - FloorGrid.Y
            assertTrue(clearance in 0.0..0.008, "First frame $name clearance ${clearance * 1000}mm")
        }
        assertEquals(0.0, planner.supportWeightAt(250_000))
    }

    @Test fun anOpeningThatIsAlreadyInFlightKeepsTheSolesFreeOfGroundCorrection() {
        val recording = readGroundRecording("opening-in-flight")
        val source = MotionTimeline(recording)
        val planner = AthleteLandingPlanner.fromGlb(File("src/main/assets/athlete.glb").readBytes(), source)
        assertEquals(0.0, planner.supportWeightAt(0))
        assertEquals(0.0, planner.supportWeightAt(66_666))
    }

    @Test fun aPreviouslyPlantedShoeCanWitnessASecondReboundWhenTheFarShoeDropsOut() =
        assertContactOpenings("dim-rope-single-shoe", listOf(9..11, 16..19, 25..27, 33..36))

    @Test fun aFrontalRopeJumpDoesNotPlantWhileItsShoesAreStillDescending() = assertContactOpenings(
        "front-rope-continuing-descent", listOf(13..16,55..58), listOf(11..12,53..54))

    @Test fun aFrontViewRopeJumpUsesTheSolesSettlingUnderTheBody() =
        assertContactOpenings("frontal-rope-contact", listOf(15..18))

    @Test fun jumpingJacksUseSupportAfterBothTheOpenAndClosedJump() = assertContactOpenings(
        "frontal-open-and-close-contacts", listOf(10..13, 35..38), listOf(31..34))

    @Test fun aNeighboringShoeCannotSuppressTheSelectedAthletesContact() =
        assertContactOpenings("contact-beside-another-athlete", listOf(9..12))

    @Test fun lowRopeJumpsStartSupportAtEachBounce() = assertContactOpenings(
        "repeated-low-rope-contacts", listOf(4..7, 19..22, 43..46), listOf(38..42))

    @Test fun lateralSplitStepLandsWithLittleVerticalMotion() = assertContactOpenings(
        "lateral-split-step-contact", listOf(25..28))

    @Test fun aCameraTiltDoesNotMoveBoxContactAfterTheShoesPlant() = assertContactOpenings(
        "moving-camera-box-contact", listOf(57..60), listOf(33..35))

    private fun assertContactOpenings(name: String, required: List<IntRange>, forbidden: List<IntRange> = emptyList()) {
        val recording = assertNotNull(javaClass.getResourceAsStream("/$name.json"))
            .bufferedReader().use { MotionJson.decodeFromString<MotionPreview>(it.readText()) }
        val planner = AthleteLandingPlanner.fromGlb(File("src/main/assets/athlete.glb").readBytes(), MotionTimeline(recording))
        val openings = recording.frames.map { planner.correctionAt(it.timestampUs) != null }
            .let { supports -> supports.indices.filter { supports[it] && (it == 0 || !supports[it - 1]) } }
        for (range in required) assertTrue(openings.any { it in range }, "$name expected $range, got $openings")
        for (range in forbidden) assertTrue(openings.none { it in range }, "$name rejected $range, got $openings")
    }

    @Test fun aFoldedAthleteCanLandWhenOnlyTheLeadingToeAndAnkleRemainMeasured() =
        assertFirstFixtureContact("folded-platform-contact",18..21)

    @Test fun aQuickLowReboundUsesMeasuredToesWhenAHeelTemporarilyDropsOut() =
        assertFirstFixtureContact("short-toe-rebound",7..10)

    @Test fun sustainedDescentDoesNotCountAsTheStartOfSupport() =
        assertFirstFixtureContact("toe-braking-timing",14..17)

    @Test fun lateralToeBrakingDoesNotStartSupportWhileBothFeetAreStillFalling() =
        assertFirstFixtureContact("bilateral-descent-toe-contact",17..20)

    @Test fun oneSidedToePlantPrecedesTheHeelSettlingOnASlopedEdge() =
        assertFirstFixtureContact("sloped-edge-toe-plant",16..18)

    @Test fun aShallowReboundCanLandOnTheFirstReliableFeetAfterASingleBadRow() =
        assertFirstFixtureContact("shallow-rebound-foot-dropout",13..15)

    @Test fun lateralBrakingOfOneFootDoesNotPrecedeItsContinuedDescent() =
        assertFirstFixtureContact("one-foot-descends-after-braking",21..24)

    private fun assertFirstFixtureContact(name: String,accepted: IntRange) {
        val recording = assertNotNull(javaClass.getResourceAsStream("/$name.json"))
            .bufferedReader().use { MotionJson.decodeFromString<MotionPreview>(it.readText()) }
        val planner = AthleteLandingPlanner.fromGlb(File("src/main/assets/athlete.glb").readBytes(),MotionTimeline(recording))
        val first = recording.frames.indexOfFirst { planner.correctionAt(it.timestampUs) != null }
        assertTrue(first in accepted,"$name landing starts at local frame $first, expected $accepted")
    }

    @Test fun alreadyPlantedShoesWhileCrouchingDoNotStartLanding() {
        val recording = assertNotNull(javaClass.getResourceAsStream("/planted-crouch.json"))
            .bufferedReader().use { MotionJson.decodeFromString<MotionPreview>(it.readText()) }
        val planner = AthleteLandingPlanner.fromGlb(File("src/main/assets/athlete.glb").readBytes(),MotionTimeline(recording))
        assertTrue(recording.frames.none { planner.correctionAt(it.timestampUs) != null })
    }

    @Test fun aPlantedSquatKeepsTheRenderedOutsoleAtTheFloorWithoutStartingALanding() {
        val recording = assertNotNull(javaClass.getResourceAsStream("/planted-squat-sole.json"))
            .bufferedReader().use { MotionJson.decodeFromString<MotionPreview>(it.readText()) }
        val source = MotionTimeline(recording)
        val planner = AthleteLandingPlanner.fromGlb(File("src/main/assets/athlete.glb").readBytes(), source)
        for (frame in recording.frames.drop(5).dropLast(5)) {
            val us = frame.timestampUs
            val view = source.viewerPoseAt(us)
            val rig = planner.renderedAt(us, view).result
            val clearances = listOf("Left", "Right").mapIndexed { side, name ->
                val foot = assertNotNull(LandingChain.from(rig.transforms, name)).foot
                planner.model.soles[side].minOf { foot.point(it).y } - FloorGrid.Y
            }
            assertNull(planner.correctionAt(us))
            assertTrue(clearances.all { it in 0.0..0.008 }, "Sole clearances ${clearances.map { it * 1000 }} mm at ${us} us")
        }
    }

    @Test fun aSlowBilateralDescentDoesNotStartStandingSupportBeforeTheShoesSettle() {
        val measured = (0..24).map { i ->
            val raw = frames[0]
            val us = i * 40_000L
            val image = checkNotNull(raw.imageLandmarks).mapIndexed { j, point ->
                if (j < 27) point else point.copy(y = .79 + minOf(i, 8) * .002)
            }
            LandingObservation(us, raw.copy(timestampUs = us, imageLandmarks = image))
        }
        val support = groundSupport(measured, measured.last().us).single()
        assertEquals(0.0, support.weightAt(measured[7].us))
        assertEquals(1.0, support.weightAt(measured[16].us))
    }

    @Test fun aClipThatOpensInAPlantedSquatStartsWithBothShoesOnTheFloor() {
        val recording = readGroundRecording("squat-at-clip-edge")
        val source = MotionTimeline(recording)
        val planner = AthleteLandingPlanner.fromGlb(File("src/main/assets/athlete.glb").readBytes(), source)
        val rig = planner.renderedAt(0, source.viewerPoseAt(0)).result
        for ((side, name) in listOf("Left", "Right").withIndex()) {
            val foot = assertNotNull(LandingChain.from(rig.transforms, name)).foot
            val clearance = planner.model.soles[side].minOf { foot.point(it).y } - FloorGrid.Y
            assertTrue(clearance in 0.0..0.008, "First frame $name clearance ${clearance * 1000}mm")
        }
    }

    @Test fun aMissingSourceTimestampDoesNotReleaseAStillMeasuredSquatAtTheEnd() {
        val recording = readGroundRecording("squat-final-sampling-gap")
        val source = MotionTimeline(recording)
        val planner = AthleteLandingPlanner.fromGlb(File("src/main/assets/athlete.glb").readBytes(), source)
        val us = recording.frames.last().timestampUs
        val rig = planner.renderedAt(us, source.viewerPoseAt(us)).result
        for ((side, name) in listOf("Left", "Right").withIndex()) {
            val foot = assertNotNull(LandingChain.from(rig.transforms, name)).foot
            val clearance = planner.model.soles[side].minOf { foot.point(it).y } - FloorGrid.Y
            assertTrue(clearance in 0.0..0.008, "Last frame $name clearance ${clearance * 1000}mm")
        }
    }

    @Test fun aSustainedBoxPlantBetweenLowerShoesDoesNotAttachToTheBaseFloor() {
        val recording = readGroundRecording("sustained-raised-box")
        val source = MotionTimeline(recording)
        val planner = AthleteLandingPlanner.fromGlb(File("src/main/assets/athlete.glb").readBytes(), source)
        for (frame in recording.frames.subList(44, 54)) {
            val us = frame.timestampUs
            val view = source.viewerPoseAt(us)
            val stable = planner.stable.sampleAt(us, view).result
            val landed = planner.correctionAt(us)?.apply(stable) ?: stable
            val actual = planner.renderedAt(us, view).result
            assertContentEquals(landed.transforms["Hips"], actual.transforms["Hips"], "Box hold at ${us}us")
        }
    }

    @Test fun aMeasuredSingleSupportShoeReachesTheFloorWhileTheOtherStaysRaised() {
        val recording = readGroundRecording("single-foot-balance")
        val source = MotionTimeline(recording)
        val planner = AthleteLandingPlanner.fromGlb(File("src/main/assets/athlete.glb").readBytes(), source)
        val us = recording.frames[24].timestampUs
        val view = source.viewerPoseAt(us)
        val stable = planner.stable.sampleAt(us, view).result
        val original = planner.correctionAt(us)?.apply(stable) ?: stable
        val grounded = planner.renderedAt(us, view).result
        fun clearance(result: AthleteRetarget.Result) = listOf("Left", "Right").mapIndexed { side, name ->
            val foot = assertNotNull(LandingChain.from(result.transforms, name)).foot
            planner.model.soles[side].minOf { foot.point(it).y } - FloorGrid.Y
        }
        val before = clearance(original)
        val after = clearance(grounded)
        assertTrue(after[0] in 0.0..0.008, "Planted sole clearance ${after[0] * 1000}mm")
        assertTrue(after[1] > .10)
        assertEquals(before[1] - before[0], after[1] - after[0], .0001)
        assertContentEquals(original.transforms["RightFoot"], grounded.transforms["RightFoot"])
    }

    @Test fun aSingleSupportTransitionEasesThePelvisWhileThePlantedShoeReachesTheFloor() {
        val recording = readGroundRecording("single-foot-balance")
        val source = MotionTimeline(recording)
        val planner = AthleteLandingPlanner.fromGlb(File("src/main/assets/athlete.glb").readBytes(), source)
        val rigs = recording.frames.map { (us) -> planner.renderedAt(us, source.viewerPoseAt(us)).result.transforms }
        val maxStep = rigs.zipWithNext { a, b ->
            kotlin.math.abs(b.getValue("Hips")[13] - a.getValue("Hips")[13])
        }.max()
        assertTrue(maxStep < .018, "Pelvis step ${maxStep * 1000}mm")
        for (i in 11..43) {
            val foot = assertNotNull(LandingChain.from(rigs[i], "Left")).foot
            val clearance = planner.model.soles[0].minOf { foot.point(it).y } - FloorGrid.Y
            assertTrue(kotlin.math.abs(clearance) < .008, "Frame $i sole clearance ${clearance * 1000}mm")
        }
    }

    @Test fun aDeepTwoFootStanceKeepsTheSolesGroundedWithoutSnappingThePelvisOnTheWayUp() {
        val recording = readGroundRecording("grounded-step-rise")
        val source = MotionTimeline(recording)
        val planner = AthleteLandingPlanner.fromGlb(File("src/main/assets/athlete.glb").readBytes(), source)
        val rigs = recording.frames.map { (us) -> planner.renderedAt(us, source.viewerPoseAt(us)).result.transforms }
        val maxStep = (16..32).maxOf { i ->
            kotlin.math.abs(rigs[i].getValue("Hips")[13] - rigs[i - 1].getValue("Hips")[13])
        }
        assertTrue(maxStep < .034, "Pelvis step ${maxStep * 1000}mm")
        for (i in 21..27) for ((side, name) in listOf("Left", "Right").withIndex()) {
            val foot = assertNotNull(LandingChain.from(rigs[i], name)).foot
            val clearance = planner.model.soles[side].minOf { foot.point(it).y } - FloorGrid.Y
            assertTrue(kotlin.math.abs(clearance) < .008, "Frame $i $name sole clearance ${clearance * 1000}mm")
        }
    }

    @Test fun aRisingStanceKeepsFloorSupportUntilTheObservedToesMoveAway() {
        val recording = readGroundRecording("grounded-step-rise")
        val source = MotionTimeline(recording)
        val planner = AthleteLandingPlanner.fromGlb(File("src/main/assets/athlete.glb").readBytes(), source)
        val lastPlanted = recording.frames[31].timestampUs
        val released = recording.frames[34].timestampUs
        assertTrue(planner.supportWeightAt(lastPlanted) > .60)
        val rig = planner.renderedAt(lastPlanted, source.viewerPoseAt(lastPlanted)).result
        for ((side, name) in listOf("Left", "Right").withIndex()) {
            val foot = assertNotNull(LandingChain.from(rig.transforms, name)).foot
            val clearance = planner.model.soles[side].minOf { foot.point(it).y } - FloorGrid.Y
            assertTrue(kotlin.math.abs(clearance) < .025, "$name sole clearance at toe release ${clearance * 1000}mm")
        }
        assertEquals(0.0, planner.supportWeightAt(released))
    }

    @Test fun aBoxStanceRemainsRaisedWhenTheBoxHidesTheShoesBeforeThePelvisCompletesItsDescent() {
        val recording = readGroundRecording("occluded-box-descent")
        val source = MotionTimeline(recording)
        val planner = AthleteLandingPlanner.fromGlb(File("src/main/assets/athlete.glb").readBytes(), source)
        for (frame in recording.frames.subList(57, 64)) {
            val us = frame.timestampUs
            val view = source.viewerPoseAt(us)
            assertEquals(0.0, planner.supportWeightAt(us), "The box at ${us}us is above the base floor")
            val base = planner.stable.sampleAt(us, view).result
            val landed = planner.correctionAt(us)?.apply(base) ?: base
            assertContentEquals(landed.transforms["Hips"], planner.renderedAt(us, view).result.transforms["Hips"])
        }
    }

    @Test fun aRepeatedStanceOnTheSameBoxUsesTheNearbyConfirmedHeightWhenOneDescentIsHidden() {
        val recording = readGroundRecording("repeated-box-stances")
        val source = MotionTimeline(recording)
        val planner = AthleteLandingPlanner.fromGlb(File("src/main/assets/athlete.glb").readBytes(), source)
        for (i in listOf(64, 138, 141, 145, 226)) {
            val us = recording.frames[i].timestampUs
            assertEquals(0.0, planner.supportWeightAt(us), "Stance at local frame $i should remain above the floor")
        }
    }

    private fun readGroundRecording(name: String): MotionPreview =
        assertNotNull(javaClass.getResourceAsStream("/$name.json")).bufferedReader()
            .use { MotionJson.decodeFromString<MotionPreview>(it.readText()) }

    @Test fun continuingHeelAndPelvisMotionCanFollowTheFirstToePlant() {
        val cases = listOf("lateral-foot-plant.json" to 12..15, "raised-foot-plant.json" to 8..11)
        for ((fixture,accepted) in cases) {
            val recording = assertNotNull(javaClass.getResourceAsStream("/"+fixture))
                .bufferedReader().use { MotionJson.decodeFromString<MotionPreview>(it.readText()) }
            val planner = AthleteLandingPlanner.fromGlb(File("src/main/assets/athlete.glb").readBytes(),MotionTimeline(recording))
            val first = recording.frames.indexOfFirst { planner.correctionAt(it.timestampUs) != null }
            assertTrue(first in accepted,"$fixture landing starts at local frame $first, expected $accepted")
        }
    }

    @Test fun shortReboundReturnsToTheObservedFloorDespiteAnUnstableFootLabel() {
        val recording = assertNotNull(javaClass.getResourceAsStream("/short-rebound-landing.json"))
            .bufferedReader().use { MotionJson.decodeFromString<MotionPreview>(it.readText()) }
        val source = MotionTimeline(recording)
        val planner = AthleteLandingPlanner.fromGlb(File("src/main/assets/athlete.glb").readBytes(),source)
        assertNull(planner.correctionAt(recording.frames[26].timestampUs))
        val airborneUs = recording.frames[26].timestampUs
        assertEquals(0.0, planner.supportWeightAt(airborneUs))
        val airborne = source.viewerPoseAt(airborneUs)
        assertSame(planner.stable.sampleAt(airborneUs, airborne).result, planner.renderedAt(airborneUs, airborne).result)
        assertNotNull(planner.correctionAt(recording.frames[27].timestampUs))
        assertEquals(recording.frames[27],source.frameAt(recording.frames[27].timestampUs))
    }

    @Test fun simultaneousLateralShoeBrakingCanConfirmLandingWithSmallVerticalTravel() {
        val left = listOf(.541, .555, .585, .585, .623, .663, .697, .721, .735, .734, .731)
        val right = listOf(.481, .467, .443, .442, .410, .377, .345, .320, .316, .315, .318)
        val pelvis = listOf(.625, .609, .592, .591, .583, .587, .600, .620, .630, .632, .644)
        val original = frames[0]
        fun observations(keepMoving: Boolean) = left.indices.map { i ->
            val time = (i+6)*1_000_000L/30
            val extra = if (keepMoving && i >= 8) (i-7)*.033 else 0.0
            val image = original.imageLandmarks!!.mapIndexed { joint, point ->
                when (joint) {
                    11,12 -> point.copy(y=pelvis[i]-.15)
                    23,24 -> point.copy(y=pelvis[i])
                    in 27..32 -> point.copy(x=if (joint%2==1) left[i]+extra else right[i]-extra,
                        y=when (joint) { 27,28 -> .82; 29,30 -> .83; else -> .86 })
                    else -> point
                }
            }
            LandingObservation(time,original.copy(timestampUs=time,imageLandmarks=image))
        }
        assertEquals(433_333L,nativeFootContacts(observations(false)).single().onsetUs)
        assertTrue(nativeFootContacts(observations(true)).isEmpty())
    }

    @Test fun twoShoesCanLandOnARaisedSurfaceAtNativeFrameTimes() {
        val soles = listOf(.78, .75, .71, .69, .69, .704, .728, .742, .742, .743, .743)
        val native = soles.mapIndexed { i, sole ->
            val original = frames[0]
            val image = original.imageLandmarks!!.mapIndexed { joint, p ->
                when (joint) {
                    in 27..32 -> p.copy(x = p.x + if (joint < 31 && i >= 8) .055 else 0.0,
                        y = sole - when (joint) { in 27..28 -> .04; in 29..30 -> .02; else -> 0.0 })
                    in 11..24 -> p.copy(y = p.y + if (i >= 5) (i-4)*.005 else 0.0)
                    else -> p
                }
            }
            original.copy(timestampUs=i*40_000L,imageLandmarks=image)
        }
        val clip = MotionTimeline(MotionPreview(captureId = "7911d026-2942-48cd-bf8b-f28b17b42d1e",
            sourceSha256 = "a".repeat(64), modelId = "fixture", modelSha256 = "b".repeat(64),
            durationUs = native.last().timestampUs + 1, frames = native))
        val planner = AthleteLandingPlanner.fromGlb(File("src/main/assets/athlete.glb").readBytes(),clip)
        assertNull(planner.correctionAt(200_000))
        assertNotNull(planner.correctionAt(240_000))
    }

    // A low, steady left shoe after both feet and the pelvis rise.
    private val frames = (0..60).map { i ->
        val world = MutableList(33) { MotionLandmark(.0, .0, .0, .98) }
        for (j in 11..16) world[j] = MotionLandmark(if (j % 2 == 1) .14 else -.14, -.46, .0, .98)
        for (j in 23..32) world[j] = MotionLandmark(if (j % 2 == 1) .095 else -.095,
            when (j) { 23, 24 -> .0; 25, 26 -> .40; else -> .79 }, if (j in 25..26) -.11 else .02, .98)
        val screen = world.mapIndexed { j, p -> p.copy(x = .5 + p.x * .25,
            y = .55 + p.y * .28 - (if (i in 16..26) .15 else .0) -
                (if (j >= 27 && j % 2 == 0) .09 else .0)) }
        MotionFrame(i * 1_000_000L / 30, world, screen)
    }
    private val recording = MotionTimeline(MotionPreview(captureId = "7911d026-2942-48cd-bf8b-f28b17b42d1e",
        sourceSha256 = "a".repeat(64), modelId = "fixture", modelSha256 = "b".repeat(64),
        durationUs = frames.last().timestampUs + 1, frames = frames))
    @Test fun missingNeighborDisablesOptionalLandingButLeavesCurrentRecordingReadable() {
        var failedReads = 0
        val damaged = object : MotionFrameSource by recording {
            override fun frameAt(positionUs: Long): MotionFrame? {
                if (positionUs == frames[20].timestampUs) {
                    failedReads++
                    throw IOException("Missing neighboring chunk")
                }
                return recording.frameAt(positionUs)
            }
        }
        val planner = AthleteLandingPlanner.fromGlb(File("src/main/assets/athlete.glb").readBytes(), damaged)
        assertNull(planner.correctionAt(frames[32].timestampUs))
        assertNull(planner.correctionAt(frames[33].timestampUs))
        assertEquals(1,failedReads)
        assertNotNull(damaged.frameAt(frames[32].timestampUs))
    }

    @Test fun stanceAfterFlightIsAutomaticAndFlightRemainsRaw() {
        val planner = AthleteLandingPlanner.fromGlb(File("src/main/assets/athlete.glb").readBytes(), recording)
        assertNull(planner.correctionAt(frames[21].timestampUs))
        val input = File("src/main/assets/athlete.glb").readBytes()
        val time = frames[32].timestampUs + 8_250
        val raw = recording.frameAt(time)
        val rig = LandingRig.read(input).retarget.evaluate(recording.viewerPoseAt(time).avatar)
        val fixed = assertNotNull(planner.correctionAt(time)).apply(rig)
        for ((name,m) in rig.transforms) {
            val after = fixed.transforms.getValue(name)
            when (name) {
                "Hips" -> assertContentEquals(m.sliceArray(0..11),after.sliceArray(0..11))
                "LeftThigh","LeftShin","LeftFoot" -> assertContentEquals(m.sliceArray(12..15),after.sliceArray(12..15))
                else -> assertContentEquals(m,after)
            }
        }
        assertContentEquals(rig.correctives,fixed.correctives)
        assertNull(planner.correctionAt(frames[10].timestampUs))
        val seek = assertNotNull(planner.correctionAt(time)).apply(rig)
        for ((name,m) in fixed.transforms) assertContentEquals(m,seek.transforms.getValue(name))
        assertEquals(raw,recording.frameAt(time))
    }

    @Test fun appliedCorrectionStartsOnMeasuredContactAndDoesNotAffectTheLastFlightFrame() {
        val bytes = File("src/main/assets/athlete.glb").readBytes()
        val planner = AthleteLandingPlanner.fromGlb(bytes,recording)
        val contactUs = frames[27].timestampUs
        assertNull(planner.correctionAt(contactUs - 1))
        val entry = assertNotNull(planner.correctionAt(contactUs))
        val original = planner.stable.sampleAt(contactUs).result
        val corrected = entry.apply(original)
        assertTrue(original.transforms.any { (bone, matrix) -> !matrix.contentEquals(corrected.transforms.getValue(bone)) })
        assertEquals(frames[27],recording.frameAt(contactUs))
    }

    @Test fun aDescendingLeadShoeCanLandWhileTheRearShoeNeverConfirmsFlight() {
        val native = (0..38).map { i ->
            val frame = frames[0]
            val image = frame.imageLandmarks!!.mapIndexed { joint, p ->
                val shift = when {
                    joint in 11..24 && i in 16..18 -> -.048
                    joint in 11..24 && i == 19 -> -.012
                    joint in setOf(27,29,31) && i in 16..18 -> -.033
                    joint in setOf(27,29,31) && i == 19 -> -.015
                    else -> 0.0
                }
                p.copy(y = p.y + shift)
            }
            frame.copy(timestampUs = i * 40_000L, imageLandmarks = image)
        }
        val clip = MotionTimeline(MotionPreview(captureId = "7911d026-2942-48cd-bf8b-f28b17b42d1e",
            sourceSha256 = "a".repeat(64), modelId = "fixture", modelSha256 = "b".repeat(64),
            durationUs = native.last().timestampUs + 1, frames = native))
        val planner = AthleteLandingPlanner.fromGlb(File("src/main/assets/athlete.glb").readBytes(), clip)
        assertNull(planner.correctionAt(799_999L))
        assertEquals("Left", assertNotNull(planner.correctionAt(800_000L)).side)
        assertNull(planner.correctionAt(1_200_000L))
    }

    @Test fun aBrakingSoleAndAnElevatedRearToeSupportOneFrameOfLanding() {
        fun observation(i: Int, hidesToe: Boolean = false): LandingObservation {
            val us = i*40_000L
            val original = frames[0]
            val image = original.imageLandmarks!!.mapIndexed { j,p ->
                val shift = if (i <= 2 && (j in 11..24 || j in setOf(27,29,31))) -.05 else
                    if (i == 3 && j in setOf(27,29,31)) -.022 else .0
                p.copy(y=p.y+shift,visibility=if (j==30 || hidesToe && j==32) .2 else p.visibility)
            }
            return LandingObservation(us, original.copy(timestampUs=us,imageLandmarks=image))
        }
        val samples = (0..5).map { observation(it) }
        assertEquals(listOf(MeasuredShoeContact(160_000,200_000,0,brief=true)),measuredShoeContacts(samples))
        assertTrue(measuredShoeContacts(samples.dropLast(1)).isEmpty())
        assertTrue(measuredShoeContacts(samples.dropLast(1) + observation(5,hidesToe=true)).isEmpty())
    }

    @Test fun reassignedLeadHeelCanConfirmContactWhileTheToePivots() {
        val original = frames[0]
        val observations = (0..10).map { i ->
            val us = i*33_333L
            val image = original.imageLandmarks!!.mapIndexed { j,p ->
                if (j in setOf(27,29,31) && i<5) p.copy(y=p.y-(5-i)*.009) else
                    if (j==31) p.copy(x=p.x+.035*(i%2)) else p
            }
            LandingObservation(us,original.copy(timestampUs=us,imageLandmarks=image),reassigned=i in 5..8)
        }
        assertEquals(166_665L,measuredShoeContacts(observations).single().onsetUs)
    }

    @Test fun resumedShoeSupportAfterAnInvertedEstimateRequiresTwoMeasuredGroundWitnesses() {
        fun sequence(inverted: Boolean) = (0..12).map { i ->
            val us = i*33_333L
            val original = frames[0]
            val image = original.imageLandmarks!!.mapIndexed { j,p ->
                val y = when {
                    j==0 -> .35
                    j in setOf(28,30,32) && i<5 -> p.y+.09
                    else -> p.y
                }
                p.copy(y=if (i in 5..8) 1-y else y)
            }
            LandingObservation(us,if (i in 5..8 && !inverted) null else original.copy(timestampUs=us,imageLandmarks=image))
        }
        assertEquals(listOf(MeasuredShoeContact(299_997L,333_330L,0,brief=true)),measuredShoeContacts(sequence(true)))
        assertTrue(measuredShoeContacts(sequence(false)).isEmpty())
    }

    @Test fun aReturningHeelCanPlantBeforeTheToeStopsPivoting() {
        val original = frames[0]
        val observations = (0..12).map { i ->
            val us = i*33_333L
            val image = original.imageLandmarks!!.mapIndexed { joint,p ->
                val y = when {
                    joint==0 -> .35
                    joint in setOf(28,30,32) && i<5 -> p.y+.09
                    else -> p.y
                }
                p.copy(x=p.x+if (joint in setOf(29,31) && i>=10) .036 else 0.0,
                    y=if (i in 5..8) 1-y else y)
            }
            LandingObservation(us,original.copy(timestampUs=us,imageLandmarks=image))
        }
        assertEquals(299_997L,measuredShoeContacts(observations).single().onsetUs)
        assertTrue(measuredShoeContacts(observations.take(10)).isEmpty())
    }
}
