package com.upphysical.app.tennis.match

import java.nio.file.Files
import kotlin.test.*

class MatchReviewTest {
    private val id = "00000000-0000-0000-0000-000000000001"
    private val sha = "a".repeat(64)
    private val corners = listOf(ImagePoint(.1,.9), ImagePoint(.9,.9), ImagePoint(.8,.1), ImagePoint(.2,.1))
    private fun review(mode: MatchMode = MatchMode.SINGLES) = MatchReview(captureId=id, sourceSha256=sha,
        durationMs=10_000, mode=mode, courtCorners=corners)

    @Test fun perspectiveMapsFourOuterDoublesCornersAndCentreToMetres() {
        val map = CourtCalibration(corners)
        val expected = listOf(CourtPoint(0.0,0.0),CourtPoint(10.97,0.0),CourtPoint(10.97,23.77),CourtPoint(0.0,23.77))
        corners.zip(expected).forEach { (image, court) ->
            val actual = assertNotNull(map.project(image))
            assertEquals(court.x,actual.x,1e-7); assertEquals(court.y,actual.y,1e-7)
        }
        val centre = assertNotNull(map.project(ImagePoint(.5, .9 - .8*4.0/7)))
        assertEquals(5.485,centre.x,1e-7); assertEquals(11.885,centre.y,1e-7)
    }

    @Test fun invalidGeometryCoordinatesAndPerspectiveHorizonAreRejected() {
        assertFailsWith<IllegalArgumentException> { ImagePoint(Double.NaN,.2) }
        assertFailsWith<IllegalArgumentException> { ImagePoint(1.1,.2) }
        assertFailsWith<IllegalArgumentException> { CourtCalibration(corners.take(3)) }
        assertFailsWith<IllegalArgumentException> { CourtCalibration(listOf(corners[0],corners[2],corners[1],corners[3])) }
        assertFailsWith<IllegalArgumentException> { CourtCalibration(List(4) { ImagePoint(.5,.5) }) }
        assertFailsWith<IllegalArgumentException> { CourtCalibration(corners.reversed()) }
        // Near/far x ordering must follow the labelled physical corners.
        assertFailsWith<IllegalArgumentException> { CourtCalibration(listOf(corners[1],corners[0],corners[3],corners[2])) }
        // A perfectly valid trapezoid can have the image origin on its vanishing line.
        // Fit around the polygon centre instead of assuming the source origin is finite.
        val horizon=CourtCalibration(listOf(ImagePoint(.4,.8),ImagePoint(.6,.8),ImagePoint(.55,.4),ImagePoint(.45,.4)))
        assertNull(horizon.project(ImagePoint(.5,0.0)))
        assertNotNull(horizon.project(ImagePoint(.5,.6)))
    }

    @Test fun groundOnlyProjectionAndManualClockAreExplicit() {
        val r = review().copy(events=listOf(MatchEvent(1_000,EventKind.BALL,ImagePoint(.5,.5)),
            MatchEvent(1_000,EventKind.BOUNCE,ImagePoint(.5,.5)),MatchEvent(1_000,EventKind.SHOT,ImagePoint(.5,.5))))
        r.validate()
        assertNull(r.projectEvent(r.events[0])); assertNotNull(r.projectEvent(r.events[1])); assertNull(r.projectEvent(r.events[2]))
        assertEquals("PLAYER_MEDIA_POSITION_MS",r.clockBasis); assertFalse(r.frameExact)
    }

    @Test fun onlySamePlayerShortObservationsContributeDistanceAndGapsRemainMissing() {
        val r=review().copy(players=listOf(PlayerMark(0,"A1",ImagePoint(.2,.7)),
            PlayerMark(1_000,"A1",ImagePoint(.3,.7)),PlayerMark(4_000,"A1",ImagePoint(.4,.7)),
            PlayerMark(1_000,"B1",ImagePoint(.8,.2))))
        r.validate()
        val stats=r.statistics().players.first { it.playerId=="A1" }
        val a=assertNotNull(CourtCalibration(corners).project(r.players[0].point))
        val b=assertNotNull(CourtCalibration(corners).project(r.players[1].point))
        assertEquals(kotlin.math.hypot(a.x-b.x,a.y-b.y),assertNotNull(stats.observedDistanceM),1e-7)
        assertEquals(1_000L,stats.observedDurationMs); assertEquals(1,stats.connectedPairs)
        assertEquals(1,stats.unconnectedPairs)
    }

    @Test fun modeTeamsDuplicatesAndTimeBoundsAreValidated() {
        assertFailsWith<IllegalArgumentException> { review().copy(players=listOf(PlayerMark(0,"A2",ImagePoint(.2,.7)))).validate() }
        val mark=PlayerMark(1_000,"A1",ImagePoint(.2,.7))
        assertFailsWith<IllegalArgumentException> { review().copy(players=listOf(mark,mark)).validate() }
        assertFailsWith<IllegalArgumentException> { review().copy(players=listOf(mark.copy(positionMs=10_000))).validate() }
        assertFailsWith<IllegalArgumentException> { review().copy(players=listOf(mark.copy(positionMs=-1))).validate() }
        assertFailsWith<IllegalArgumentException> { review().copy(clockBasis="RAW_PTS").validate() }
        assertFailsWith<IllegalArgumentException> { review().copy(frameExact=true).validate() }
        assertFailsWith<IllegalArgumentException> { review().copy(schemaVersion=2).validate() }
        assertFailsWith<IllegalArgumentException> { review().copy(events=listOf(MatchEvent(0,EventKind.SHOT,ImagePoint(.5,.5)),MatchEvent(0,EventKind.SHOT,ImagePoint(.4,.5)))).validate() }
    }

    @Test fun doublesPairDistancesRequireExactlySameManualTimeAndTeam() {
        val r=review(MatchMode.DOUBLES).copy(players=listOf(PlayerMark(1_000,"A1",ImagePoint(.2,.7)),
            PlayerMark(1_000,"A2",ImagePoint(.3,.7)),PlayerMark(1_001,"A2",ImagePoint(.4,.7)),
            PlayerMark(1_000,"B1",ImagePoint(.7,.2))))
        r.validate(); val s=r.statistics()
        assertEquals(1,s.partnerDistances.size); assertEquals("A",s.partnerDistances.single().team)
        assertEquals(1_000L,s.partnerDistances.single().positionMs)
    }

    @Test fun persistentReviewRoundTripBindsSourceAndRejectsCorruptionOrOversize() {
        val root=Files.createTempDirectory("match-review-test").toFile()
        try {
            val store=MatchReviewStore(root); val r=review().copy(events=listOf(MatchEvent(100,EventKind.BOUNCE,ImagePoint(.5,.5))))
            store.save(r); assertEquals(r,store.load(id,sha,10_000))
            assertFailsWith<IllegalArgumentException> { store.load(id,"b".repeat(64),10_000) }
            assertFailsWith<IllegalArgumentException> { store.load(id,sha,20_000) }
            assertFailsWith<IllegalArgumentException> { store.load("../bad",sha,10_000) }
            assertFailsWith<IllegalArgumentException> { store.save(r.copy(players=List(5_001) { PlayerMark(it.toLong(),"A1",ImagePoint(.5,.5)) })) }
            assertEquals(r,store.load(id,sha,10_000)) // Failed write must not corrupt prior data.
            root.resolve("$id.json").writeText(" ".repeat(2_000_001))
            assertFailsWith<IllegalArgumentException> { store.load(id,sha,10_000) }
            root.resolve("$id.json").writeText("{broken")
            assertFails { store.load(id,sha,10_000) }
        } finally { root.deleteRecursively() }
    }

    @Test fun annotationUpdatesReplaceSameTimestampAndUndoRestoresPreviousEntry() {
        var r=review()
        r=r.withPlayer(PlayerMark(100,"A1",ImagePoint(.2,.7))).withPlayer(PlayerMark(100,"A1",ImagePoint(.3,.7)))
        assertEquals(1,r.players.size); assertEquals(.3,r.players.single().point.x)
        r=r.withEvent(MatchEvent(100,EventKind.BOUNCE,ImagePoint(.5,.5))).withEvent(MatchEvent(100,EventKind.BOUNCE,ImagePoint(.6,.5)))
        assertEquals(1,r.events.size); assertEquals(.6,r.events.single().point.x)
    }
}
