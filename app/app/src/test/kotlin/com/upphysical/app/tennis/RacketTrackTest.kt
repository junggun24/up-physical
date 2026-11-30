package com.upphysical.app.tennis

import com.upphysical.motion.MotionLandmark
import java.nio.file.Files
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RacketTrackTest {
    private fun point(time: Long, hand: Int = 16, x: Float = .6f) =
        RacketObservation(time, hand, .5f, .5f, x, .3f, .75f)

    @Test fun reliableHandAnchorsTheRacketAtTheGripInTheSourceFrame() {
        // Source PTS 15.996200 s, annotated grip (325.4, 786.2) in the 810x1440 review frame.
        val points = MutableList(33) { MotionLandmark(.5, .5, 0.0, 0.0) }.apply {
            this[16] = MotionLandmark(.42080477, .53335571, 0.0, .99057)
            this[18] = MotionLandmark(.40148765, .54381257, 0.0, .95959)
            this[20] = MotionLandmark(.40098998, .54313529, 0.0, .96384)
        }
        val equipment = TennisEquipment(EquipmentBox(.25833333f, .54303384f, .41249758f, .6087565f, .50f), null, null)
        val head = RacketHeadEstimate(16, 235.4f / 810, 836.2f / 1440)
        fun measured() = checkNotNull(measuredRacket(15_996_200, equipment, points, 810, 1440, head))
        val recovered = measured()
        assertTrue(hypot(recovered.gripX * 810 - 325.4, recovered.gripY * 1440 - 786.2) < 11.0)
        assertEquals(head.x, recovered.headX)
        assertEquals(head.y, recovered.headY)

        val finger = points[18]
        points[18] = finger.copy(visibility = .4)
        assertEquals(points[16].x.toFloat(), measured().gripX)
        assertEquals(points[16].y.toFloat(), measured().gripY)
        points[18] = finger.copy(x = .9, y = .9)
        assertEquals(points[16].x.toFloat(), measured().gripX)
        assertEquals(points[16].y.toFloat(), measured().gripY)
    }

    @Test fun reopenedTrackUsesClipPtsAndNeverBridgesLongGapsOrOtherHands() {
        val directory = Files.createTempDirectory("racket-run").toFile()
        try {
            val identity = RacketTrackIdentity(directory.name, "a".repeat(64), 1_500_000, 2_000_000)
            val points = listOf(point(0), point(40_000, x = .7f), point(80_000, 15), point(320_000, 15))
            writeRacketTrack(directory, identity, 984, 660) { emit -> points.forEach(emit) }
            val saved = checkNotNull(openRacketTrack(directory, identity))
            assertEquals(points.size, saved.count)
            assertEquals(points[1], saved.observationAtIndex(1))
            assertFalse(saved.at(0)!!.interpolated)
            assertTrue(saved.at(20_000)!!.interpolated)
            assertEquals(.65f, saved.at(20_000)!!.headX, .0001f)
            assertNull(saved.at(60_000))
            assertNull(saved.at(200_000))
            assertNull(saved.at(2_000_000))
            assertNull(openRacketTrack(directory, identity.copy(offsetUs = 0)))
            assertNull(openRacketTrack(directory, identity.copy(sourceSha256 = "b".repeat(64))))
        } finally { directory.deleteRecursively() }
    }

    @Test fun handlesPageBoundaryAndAtomicRetryPreservesPreviousCompleteTrack() {
        val directory = Files.createTempDirectory("racket-pages").toFile()
        try {
            val identity = RacketTrackIdentity(directory.name, "c".repeat(64), 0, 6_000_000)
            writeRacketTrack(directory, identity, 1280, 720) { emit ->
                repeat(300) { i -> emit(point(i * 20_000L)) }
            }
            assertFailsWith<IllegalStateException> {
                writeRacketTrack(directory, identity, 1280, 720) { emit ->
                    emit(point(0))
                    error("Interrupted decode")
                }
            }
            val track = checkNotNull(openRacketTrack(directory, identity))
            assertEquals(300, track.count)
            assertEquals(5_120_000L, track.observationAtIndex(256).positionUs)
            assertTrue(track.at(5_110_000L)!!.interpolated)
            assertEquals(5_100_000L, track.at(5_100_000L)!!.positionUs)
            writeRacketTrack(directory, identity, 1280, 720) { }
            val empty = checkNotNull(openRacketTrack(directory, identity))
            assertEquals(0, empty.count)
            assertNull(empty.at(20_000L))
        } finally { directory.deleteRecursively() }
    }

    @Test fun oneDetectionNeverMakesASportsTrackAndConsistentNeighbourCanConfirmBothEnds() {
        val kept = ArrayList<RacketObservation>()
        val filter = RacketEvidenceFilter(984, 660, kept::add)
        listOf(point(0), point(500_000), point(533_333), point(900_000, 15)).forEach(filter::accept)
        filter.finish()
        assertEquals(listOf(500_000L, 533_333L), kept.map { it.positionUs })
    }

    @Test fun legacySidecarStaysReadableUntilCurrentDetectorPublishes() {
        val directory = Files.createTempDirectory("racket-cache-versions").toFile()
        try {
            val identity = RacketTrackIdentity(directory.name, "d".repeat(64), 0, 2_000_000)
            writeRacketTrack(directory, identity, 984, 660) { emit -> emit(point(0)) }
            val current = directory.resolve(RACKET_TRACK_FILE)
            val legacy = directory.resolve("racket-motion-v2.bin")
            Files.move(current.toPath(), legacy.toPath())
            val original = legacy.readBytes().toList()
            val old = checkNotNull(openRacketTrack(directory, identity))
            assertFalse(old.usesCurrentDetector)
            assertEquals(point(0), old.at(0))
            assertNull(openRacketTrack(directory, identity, includeLegacy = false))
            assertFailsWith<IllegalStateException> {
                writeRacketTrack(directory, identity, 984, 660) { error("Interrupted decode") }
            }
            assertFalse(current.exists())
            writeRacketTrack(directory, identity, 984, 660) { emit -> emit(point(40_000)) }
            val updated = checkNotNull(openRacketTrack(directory, identity, includeLegacy = false))
            assertTrue(updated.usesCurrentDetector)
            assertEquals(point(40_000), updated.at(40_000))
            assertEquals(original, legacy.readBytes().toList())
        } finally { directory.deleteRecursively() }
    }
}
