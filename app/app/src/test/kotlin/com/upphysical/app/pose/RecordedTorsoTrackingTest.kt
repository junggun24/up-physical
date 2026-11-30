package com.upphysical.app.pose

import com.upphysical.motion.MotionJson
import com.upphysical.motion.MotionLandmark
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RecordedTorsoTrackingTest {
    @Serializable private data class Observation(val target: PersonTarget, val image: List<MotionLandmark>) {
        fun checkpoint() = TrackerCheckpoint(target, lastImagePose = image)
    }

    @Serializable private data class Recording(val fixedAnchor: PersonTarget, val lateAnchor: PersonTarget,
        val reverse: Map<String, Observation>, val forward: Map<String, Observation>)

    private val fixture = checkNotNull(javaClass.getResourceAsStream("/parkour-torso-tracking.json"))
        .bufferedReader().use { MotionJson.decodeFromString<Recording>(it.readText()) }

    private fun PersonTracker.choose(vararg observations: Observation) =
        choose(observations.first().target.anchorUs, observations.map { it.target }, observations.map { it.image })

    @Test fun aReverseTrackFollowsTheMeasuredBodyThroughAFalsePelvisAndChangingColors() {
        val r = fixture.reverse
        val tracker = PersonTracker(fixture.fixedAnchor, r.getValue("116.last").checkpoint(), backwards = true)
        assertNull(tracker.choose(r.getValue("115.bad")))
        assertEquals(1, tracker.choose(r.getValue("114.bad"), r.getValue("114.good")))
        assertEquals(0, tracker.choose(r.getValue("113.good"), r.getValue("113.bad")))
        assertEquals(0, tracker.choose(r.getValue("112.good")))
        assertEquals(0, tracker.choose(r.getValue("111.good")))
    }

    @Test fun anIsolatedFlippedTorsoCannotResetARecentStableTrack() {
        val r = fixture.forward
        val tracker = PersonTracker(fixture.lateAnchor, r.getValue("153.last").checkpoint())
        assertNull(tracker.choose(r.getValue("154.bad")))
        assertEquals(r.getValue("153.last").target, tracker.state.lastSeen)
        assertEquals(0, tracker.choose(r.getValue("155.good")))
        val next = PersonTracker(fixture.lateAnchor, r.getValue("159.last").checkpoint())
        assertNull(next.choose(r.getValue("160.bad")))
        assertEquals(0, next.choose(r.getValue("162.good")))
        assertNull(next.choose(r.getValue("164.bad")))
        assertEquals(0, next.choose(r.getValue("165.good")))
    }
}
