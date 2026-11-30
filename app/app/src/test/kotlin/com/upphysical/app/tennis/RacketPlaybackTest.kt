package com.upphysical.app.tennis

import com.upphysical.motion.MotionFrame
import com.upphysical.motion.MotionFrameSource
import com.upphysical.motion.MotionLandmark
import java.nio.file.Files
import kotlin.math.*
import kotlin.test.*

class RacketPlaybackTest {
    private val size = 1000
    private val end = 1_200_000L
    // The hand follows a curved path with a forearm turn between two equal endpoint orientations.
    private fun pose(us: Long, jump: Double = 0.0, visible: Double = .95): MotionFrame {
        val phase = sin(PI * (us / 200_000.0).coerceIn(0.0, 1.0))
        val palmX = .42 + phase * .055 + jump
        val palmY = .43 - phase * .035
        val arm = .52 * phase
        val points = MutableList(33) { MotionLandmark(.4 + jump, .6, 0.0, .95) }
        points[11] = MotionLandmark(.38+jump,.40,0.0,.95)
        points[12] = MotionLandmark(.54+jump,.40,0.0,.95)
        points[23] = MotionLandmark(.39+jump,.64,0.0,.95)
        points[24] = MotionLandmark(.52+jump,.64,0.0,.95)
        points[14] = MotionLandmark(palmX-.10*cos(arm),palmY-.10*sin(arm),0.0,visible)
        for (i in listOf(16,18,20)) points[i] = MotionLandmark(palmX,palmY,0.0,visible)
        return MotionFrame(us, points, points)
    }

    private fun source(frames: (Long) -> MotionFrame = { pose(it) }) = object : MotionFrameSource {
        override val durationUs = end
        override fun frameAt(positionUs: Long) = frames(positionUs / 20_000 * 20_000)
        override fun nextRecordedUs(afterUs: Long, throughUs: Long): Long? =
            (if (afterUs < 0) 0L else (afterUs / 20_000 + 1) * 20_000).takeIf { it <= minOf(end, throughUs) }
    }

    private fun observed(us: Long, side: Int = 16, degrees: Double = -55.0, confidence: Float = .85f): RacketObservation {
        val grip = pose(us).imageLandmarks!![16]
        val a = Math.toRadians(degrees)
        return RacketObservation(us, side, grip.x.toFloat(), grip.y.toFloat(), (grip.x+.15*cos(a)).toFloat(),
            (grip.y+.15*sin(a)).toFloat(), confidence)
    }

    private fun withTrack(vararg anchors: RacketObservation, block: (RacketTrack) -> Unit) {
        val dir = Files.createTempDirectory("playback-racket").toFile()
        try {
            val identity = RacketTrackIdentity(dir.name, "d".repeat(64), 0, end)
            writeRacketTrack(dir, identity, size, size) { emit -> anchors.forEach(emit) }
            block(checkNotNull(openRacketTrack(dir,identity)))
        } finally { dir.deleteRecursively() }
    }

    @Test fun missingRacketFollowsCurvedPalmAndRotatingForearmWithoutChangingRecordedAnchors() {
        val a = observed(0)
        val b = observed(200_000)
        withTrack(a, b) { track ->
            val playback = RacketPlayback(track,source())
            assertNull(track.at(100_000))
            assertEquals(a,playback.at(0))
            assertEquals(b,playback.at(200_000))
            val fill = assertNotNull(playback.sample(100_000))
            assertEquals(RacketPlaybackMode.HandCoupled,fill.mode)
            val p = fill.observation
            assertTrue(p.interpolated)
            assertEquals(.475f,p.gripX,.004f)
            assertEquals(.395f,p.gripY,.004f)
            val motion = atan2((p.headY-p.gripY).toDouble(),(p.headX-p.gripX).toDouble()) - Math.toRadians(-55.0)
            assertTrue(motion in .26.. .62)
            assertEquals(.15,hypot((p.headX-p.gripX).toDouble(),(p.headY-p.gripY).toDouble()),.003)
            assertEquals(1.0,playback.width.toDouble()/playback.height)
        }
    }

    @Test fun lowSpeedCarryNeedsStableRacketAtBothEndsAndAContinuousObservedArm() {
        val times = listOf(0L, 20_000L, 820_000L, 840_000L)
        fun steady() = source { t -> pose(200_000).copy(timestampUs = t) }
        val stationary = observed(200_000)
        val anchors = times.map { stationary.copy(positionUs=it) }.toTypedArray()
        withTrack(*anchors) { assertNotNull(RacketPlayback(it,steady()).at(420_000)) }
        val changed = anchors.map { if (it.positionUs>=820_000) observed(200_000,degrees=85.0).copy(positionUs=it.positionUs) else it }
        withTrack(*changed.toTypedArray()) { assertNull(RacketPlayback(it,steady()).at(420_000)) }
    }

    @Test fun shortExplicitMissingHandRequiresIndependentStrongBodyObservationsOnBothSides() {
        withTrack(observed(0), observed(40_000)) { track ->
            val missing = source { t -> if (t == 20_000L) MotionFrame(t,null) else pose(t) }
            assertEquals(RacketPlaybackMode.HandCoupled, RacketPlayback(track,missing).sample(20_000)?.mode)
        }
    }

    private fun movingPose(t: Long): MotionFrame {
        val original = pose(0)
        val points = original.imageLandmarks!!.map { p -> p.copy(x = p.x + t * .00000012) }
        return MotionFrame(t, points, points)
    }

    @Test fun reconstructsBriefBlackFramesAndInvisibleHandsFromTwoMeasuredSides() {
        val start = 40_000L
        val finish = 160_000L
        fun anchor(t: Long) = observed(0).let {
            val dx = (t * .00000012).toFloat()
            it.copy(positionUs=t, gripX=it.gripX+dx, headX=it.headX+dx)
        }
        withTrack(anchor(start),anchor(finish)) { track ->
            for (loss in listOf("black", "all-invisible", "hands-only")) {
                val movie = source { t ->
                    val f = movingPose(t)
                    when {
                        t <= start || t >= finish -> f
                        loss == "black" -> MotionFrame(t,null)
                        else -> f.imageLandmarks!!.mapIndexed { i,p ->
                            if (loss == "all-invisible" || i in 15..22) MotionLandmark(0.0,0.0,0.0,0.0) else p
                        }.let { MotionFrame(t,it,it) }
                    }
                }
                val play = RacketPlayback(track,movie)
                for (t in 60_000L..140_000L step 20_000L) {
                    val estimated = assertNotNull(play.sample(t))
                    assertEquals(RacketPlaybackMode.HandCoupled,estimated.mode)
                    assertEquals(anchor(t).gripX,estimated.observation.gripX,.003f)
                    assertEquals(anchor(t).headY,estimated.observation.headY,.003f)
                }
                assertNull(track.at(100_000))
                assertEquals(anchor(finish),play.at(finish))
            }
        }
    }

    @Test fun blackFramesAcrossAnIdentityCutStayHidden() {
        withTrack(observed(40_000),observed(160_000)) { track ->
            val movie = source { t -> when {
                t <= 40_000 -> pose(t)
                t < 160_000 -> MotionFrame(t,null)
                else -> pose(t,jump=.30)
            } }
            assertNull(RacketPlayback(track,movie).at(100_000))
        }
    }

    @Test fun ambiguousOwnershipWeakHandsAndUnrelatedDistantEndpointsStayHidden() {
        withTrack(observed(0),observed(200_000,15)) {
            assertNull(RacketPlayback(it,source()).at(100_000))
        }
        withTrack(observed(0),observed(200_000)) {
            assertNull(RacketPlayback(it,source { t -> pose(t,jump=if(t>=100_000) .32 else 0.0) }).at(100_000))
            assertNull(RacketPlayback(it,source { t -> pose(t,visible=if(t in 20_000..180_000) .10 else .95) }).at(100_000))
        }
        withTrack(observed(0),observed(1_000_000)) { assertNull(RacketPlayback(it,source()).at(500_000)) }
    }
}
