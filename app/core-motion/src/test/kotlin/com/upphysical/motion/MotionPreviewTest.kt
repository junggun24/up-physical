package com.upphysical.motion

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString

class MotionPreviewTest {
    private fun points(visibility: Double = .95) = List(33) { i ->
        MotionLandmark(i * .01, -.5 + i * .02, -.1, visibility)
    }
    private fun preview(frames: List<MotionFrame> = listOf(MotionFrame(0, points()), MotionFrame(50_000, points()))) = MotionPreview(
        captureId = "7911d026-2942-48cd-bf8b-f28b17b42d1e", sourceSha256 = "a".repeat(64),
        modelId = "pose_landmarker_full", modelSha256 = "b".repeat(64), durationUs = 100_000, frames = frames,
    )

    @Test fun `high cadence round trips original microsecond timestamps`() {
        val frames = List(240) { MotionFrame(it * 1_000_000L / 240, points()) }
        val motion = preview(frames).copy(durationUs = 1_000_000, maxAnalysisFps = 240)
        motion.validate()
        val restored = MotionJson.decodeFromString<MotionPreview>(MotionJson.encodeToString(motion))
        assertEquals(240, restored.maxAnalysisFps)
        assertEquals(frames[119], MotionTimeline(restored).frameAt(frames[119].timestampUs))
        assertFailsWith<IllegalArgumentException> { motion.copy(maxAnalysisFps = 241).validate() }
    }

    @Test fun `wire preserves raw negative 3D coordinates and explicit missing poses`() {
        val p = preview(listOf(MotionFrame(0, points()), MotionFrame(20_000, null), MotionFrame(50_000, points())))
        p.validate()
        val raw = MotionJson.encodeToString(p)
        assertTrue(raw.contains("source_sha256"))
        assertTrue(raw.contains("timestamp_us"))
        val decoded = MotionJson.decodeFromString<MotionPreview>(raw)
        assertEquals(p, decoded)
        assertNull(decoded.frames[1].landmarks)
        assertTrue(decoded.frames[0].landmarks!![0].y < 0)
    }

    @Test fun `long source duration is not limited to thirty seconds`() {
        val long = preview().copy(durationUs = 3_600_000_000L)
        long.validate()
        assertEquals(3_600_000_000L, MotionJson.decodeFromString<MotionPreview>(MotionJson.encodeToString(long)).durationUs)
    }

    @Test fun `reject invalid provenance timing topology and confidence`() {
        val p = preview()
        val bad = listOf(
            p.copy(captureId = "not-a-uuid"), p.copy(sourceSha256 = "A".repeat(64)),
            p.copy(durationUs = 0), p.copy(coordinateSpace = "image_normalized"),
            p.copy(frames = emptyList()), p.copy(frames = listOf(MotionFrame(0, null))),
            p.copy(frames = listOf(MotionFrame(0, points().dropLast(1)))),
            p.copy(frames = listOf(MotionFrame(0, points()), MotionFrame(0, points()))),
            p.copy(frames = listOf(MotionFrame(-1, points()))),
            p.copy(frames = listOf(MotionFrame(101_000, points()))),
            p.copy(frames = listOf(MotionFrame(0, points(Double.NaN)))),
            p.copy(frames = listOf(MotionFrame(0, points(1.01)))),
            p.copy(frames = List(1802) { MotionFrame(it.toLong(), points()) }),
            p.copy(frames = listOf(MotionFrame(0, points().map { it.copy(x = Double.POSITIVE_INFINITY) }))),
        )
        bad.forEach { assertFailsWith<IllegalArgumentException> { it.validate() } }
    }

    @Test fun `timeline never fills missing poses long gaps or outside coverage`() {
        val p = preview(listOf(MotionFrame(10_000, points()), MotionFrame(30_000, null), MotionFrame(60_000, points()), MotionFrame(300_000, points()))).copy(durationUs = 400_000)
        val timeline = MotionTimeline(p)
        assertNull(timeline.frameAt(0))
        assertNotNull(timeline.frameAt(20_000)?.landmarks)
        assertNull(timeline.frameAt(35_000)?.landmarks)
        assertNotNull(timeline.frameAt(60_000)?.landmarks)
        assertNull(timeline.frameAt(100_000))
        assertNull(timeline.frameAt(300_001))
    }

    @Test fun `coordinate conversion retains depth and reverses graphics y z`() {
        assertEquals(Vec3(.1, -.2, -.3), MotionLandmark(.1, .2, .3, .9).graphicsPosition())
        val segment = segmentTransform(Vec3(0.0, 0.0, 0.0), Vec3(0.0, 2.0, 0.0), .1)!!
        assertEquals(Vec3(0.0, 1.0, 0.0), segment.center)
        assertEquals(2.0, segment.length, 1e-9)
        assertNull(segmentTransform(Vec3.ZERO, Vec3.ZERO, .1))
        assertTrue(segment.matrix.all { it.isFinite() })
    }

    @Test fun `low confidence segments are hidden instead of invented`() {
        val p = points().toMutableList()
        p[13] = p[13].copy(visibility = .1)
        val visible = AvatarGeometry.build(MotionFrame(0, p))
        assertFalse(visible.segments.any { it.fromId == 11 && it.toId == 13 })
        assertFalse(visible.segments.any { it.fromId == 13 && it.toId == 15 })
        assertTrue(AvatarGeometry.build(MotionFrame(0, null)).segments.isEmpty())
        assertTrue(AvatarGeometry.build(MotionFrame(0, points(.1))).joints.isEmpty())
    }

    @Test fun `observed hand and heel landmarks follow the source and disappear on occlusion`() {
        val observed = points().toMutableList()
        observed[17] = observed[17].copy(x = 0.61, z = -0.42)
        val pose = AvatarGeometry.build(MotionFrame(0, observed))
        assertEquals(Vec3(.61, -observed[17].y, .42), pose.joints.single { it.id == 17 }.position)
        assertTrue(pose.segments.any { it.fromId == 15 && it.toId == 17 })
        assertTrue(pose.segments.any { it.fromId == 30 && it.toId == 32 })
        observed[30] = observed[30].copy(visibility = .2)
        val hidden = AvatarGeometry.build(MotionFrame(0, observed))
        assertFalse(hidden.joints.any { it.id == 30 })
        assertFalse(hidden.segments.any { it.toId == 30 || it.fromId == 30 })
    }

    @Test fun `diagonal cylinder maps its local endpoints to the observed 3D points`() {
        val start = Vec3(.25, -.75, -.4)
        val end = Vec3(-.2, .5, .8)
        val matrix = segmentTransform(start, end, .035)!!.matrix
        fun transformY(y: Double) = Vec3(matrix[4] * y + matrix[12], matrix[5] * y + matrix[13], matrix[6] * y + matrix[14])
        val actualStart = transformY(-.5)
        val actualEnd = transformY(.5)
        assertEquals(start.x, actualStart.x, 1e-6); assertEquals(start.y, actualStart.y, 1e-6); assertEquals(start.z, actualStart.z, 1e-6)
        assertEquals(end.x, actualEnd.x, 1e-6); assertEquals(end.y, actualEnd.y, 1e-6); assertEquals(end.z, actualEnd.z, 1e-6)
    }

    @Test fun `torso lateral axis follows shoulders rather than a fixed camera plane`() {
        val points = points().toMutableList()
        // A quarter-turned torso has shoulders spread along depth, not graphics X.
        points[11] = MotionLandmark(0.0, -.5, -.2, .95)
        points[12] = MotionLandmark(0.0, -.5, .2, .95)
        points[23] = MotionLandmark(0.0, 0.0, -.15, .95)
        points[24] = MotionLandmark(0.0, 0.0, .15, .95)
        val torso = AvatarGeometry.build(MotionFrame(0, points)).torso!!
        assertEquals(0f, torso.matrix[0], 1e-6f)
        assertEquals(.2f, kotlin.math.abs(torso.matrix[2]), 1e-6f)
        assertEquals(.5, torso.length, 1e-6)
    }
}
