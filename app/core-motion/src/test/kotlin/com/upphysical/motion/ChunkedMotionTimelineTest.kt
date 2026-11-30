package com.upphysical.motion

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

class ChunkedMotionTimelineTest {
    private val points = List(33) { MotionLandmark(.1, -.2, .3, .9) }
    private fun frame(time: Long, detected: Boolean = true) = MotionFrame(time, if (detected) points else null)
    private fun preview(vararg frames: MotionFrame) = MotionPreview(
        captureId = "7911d026-2942-48cd-bf8b-f28b17b42d1e", sourceSha256 = "a".repeat(64),
        modelId = "pose_landmarker_full", modelSha256 = "b".repeat(64),
        durationUs = 3_600_000_000L, frames = frames.toList(),
    )
    private fun index(vararg chunks: MotionPreview): MotionRecordingIndex {
        val p = chunks.first()
        return MotionRecordingIndex(
            captureId = p.captureId, sourceSha256 = p.sourceSha256, modelId = p.modelId,
            modelSha256 = p.modelSha256, durationUs = p.durationUs,
            chunks = chunks.mapIndexed { i, part -> MotionChunkInfo("chunk-%08d.json".format(i), part.frames.first().timestampUs, part.frames.last().timestampUs, part.frames.size) },
        )
    }
    private fun source(vararg chunks: MotionPreview): MotionFrameSource {
        val index = index(*chunks)
        return ChunkedMotionTimeline(index, { info -> chunks[index.chunks.indexOf(info)] })
    }

    @Test fun `reference before during and after missing intervals preserves measured source timing`() {
        val weak = MotionFrame(2_000_000L, points.map { it.copy(visibility = .2) })
        val chunks = listOf(preview(frame(0, false)), preview(frame(1_000_000)), preview(weak),
            preview(frame(3_000_000)), preview(frame(4_000_000, false)))
        val old = MotionTimeline(preview(*chunks.flatMap { it.frames }.toTypedArray()))
        for (timeline in listOf(old, source(*chunks.toTypedArray()))) {
            for ((t, reference) in listOf(0L to 1_000_000L, 3_900_000L to 3_000_000L,
                2_900_000L to 1_000_000L, 3_000_000L to 3_000_000L, 1_500_000L to 1_000_000L,
                2_000_000L to 1_000_000L, timeline.durationUs to 3_000_000L)) {
                assertEquals(reference, timeline.referenceFrameAt(t)?.timestampUs)
            }
            assertNull(timeline.referenceFrameAt(-1))
            assertNull(timeline.referenceFrameAt(timeline.durationUs + 1))
            assertNull(timeline.displaySampleAt(2_900_000))
            assertNull(timeline.frameAt(0)?.landmarks)
        }
        assertNull(source(preview(weak)).referenceFrameAt(0))
    }

    @Test fun `holding across empty chunks avoids loading the same range on every tick`() {
        val pieces = (0..10).map { i -> preview(frame(i*1_000_000L, i == 0)) }
        val idx = index(*pieces.toTypedArray())
        val reads = mutableListOf<Int>()
        val timeline = ChunkedMotionTimeline(idx, { info -> idx.chunks.indexOf(info).let { reads += it; pieces[it] } })
        for (t in 0..8_500_000 step 250_000) assertEquals(0L, timeline.referenceFrameAt(t.toLong())?.timestampUs)
        assertEquals(reads.distinct(), reads)
        assertEquals((0..8).toList(), reads)
    }

    @Test fun `index roundtrips a long recording without a duration ceiling`() {
        val p = preview(frame(0), frame(3_599_999_999L))
        val i = index(p)
        i.validate()
        assertEquals(i, MotionJson.decodeFromString<MotionRecordingIndex>(MotionJson.encodeToString(i)))
        assertEquals(i.durationUs, source(p).durationUs)
        assertNotNull(source(p).frameAt(3_599_999_999L))
        assertNull(source(p).frameAt(Long.MAX_VALUE))
        assertNull(source(p).frameAt(-1))
    }

    @Test fun `chunk boundaries preserve previous observation and explicit missing frames`() {
        val a = preview(frame(10_000), frame(30_000))
        val b = preview(frame(60_000, false), frame(90_000))
        val timeline = source(a, b)
        assertNotNull(timeline.frameAt(45_000)?.landmarks)
        assertNull(timeline.frameAt(60_000)?.landmarks)
        assertNull(timeline.frameAt(75_000)?.landmarks)
        assertNotNull(timeline.frameAt(90_000)?.landmarks)
        assertNull(timeline.frameAt(90_001))
        assertNull(timeline.frameAt(9_999))
    }

    @Test fun `next observation uses exact raw timestamps and reads only overlapping future chunks`() {
        val low = MotionFrame(825, List(33) { MotionLandmark(.1, .1, .1, .2) })
        val parts = listOf(preview(frame(0), frame(100)), preview(frame(810, false), low),
            preview(frame(831), frame(839, false)), preview(frame(900)))
        val i = index(*parts.toTypedArray())
        val opened = mutableListOf<Int>()
        val chunked = ChunkedMotionTimeline(i, { info ->
            val ordinal = i.chunks.indexOf(info)
            opened += ordinal
            parts[ordinal]
        })
        val single = MotionTimeline(preview(*parts.flatMap { it.frames }.toTypedArray()))
        for (source in listOf(chunked, single)) {
            assertEquals(810L, source.nextRecordedUs(100, 829))
            assertEquals(825L, source.nextRecordedUs(810, 829))
            assertEquals(839L, source.nextRecordedUs(831, 839))
            assertNull(source.nextRecordedUs(839, 899))
            assertNull(source.nextObservedUs(100, 829))
            assertEquals(831L, source.nextObservedUs(100, 831))
            assertNull(source.nextObservedUs(831, 839))
            assertNull(source.nextObservedUs(900, Long.MAX_VALUE))
        }
        assertEquals(listOf(1, 2), opened)
    }

    @Test fun `long gaps remain missing both inside and between chunks`() {
        val a = preview(frame(0), frame(200_000))
        val b = preview(frame(400_000), frame(450_000))
        val timeline = source(a, b)
        assertNull(timeline.frameAt(50_000))
        assertNull(timeline.frameAt(300_000))
        assertNotNull(timeline.frameAt(425_000)?.landmarks)
    }

    @Test fun `all missing chunk is permitted without pretending a detected pose`() {
        val a = preview(frame(0), frame(50_000))
        val b = preview(frame(100_000, false), frame(150_000, false))
        assertFailsWith<IllegalArgumentException> { b.validate() }
        b.validate(requireDetectedPose = false)
        assertNull(source(a, b).frameAt(125_000)?.landmarks)
    }

    @Test fun `reject unsafe names invalid ranges and oversized chunk declarations`() {
        val good = index(preview(frame(0), frame(50_000)))
        val original = good.chunks.single()
        listOf(
            good.copy(schemaVersion = "1.0"), good.copy(durationUs = 0), good.copy(chunks = emptyList()),
            good.copy(chunks = listOf(original.copy(fileName = "../chunk-00000000.json"))),
            good.copy(chunks = listOf(original.copy(fileName = "chunk-00000001.json"))),
            good.copy(chunks = listOf(original.copy(startUs = -1))),
            good.copy(chunks = listOf(original.copy(endUs = good.durationUs + 1))),
            good.copy(chunks = listOf(original.copy(frameCount = 0))),
            good.copy(chunks = listOf(original.copy(frameCount = MAX_MOTION_CHUNK_FRAMES + 1))),
            good.copy(chunks = listOf(original, original.copy(fileName = "chunk-00000001.json"))),
        ).forEach { bad -> assertFailsWith<IllegalArgumentException> { bad.validate() } }
    }

    @Test fun `validate loaded chunk identity bounds and timestamp count instead of trusting index`() {
        val p = preview(frame(0), frame(50_000))
        val i = index(p)
        listOf(
            p.copy(captureId = "a911d026-2942-48cd-bf8b-f28b17b42d1e"),
            p.copy(sourceSha256 = "c".repeat(64)), p.copy(modelId = "different"),
            p.copy(modelSha256 = "d".repeat(64)), p.copy(maxAnalysisFps = 30),
            p.copy(durationUs = i.durationUs + 1),
            p.copy(frames = listOf(frame(0))),
            p.copy(frames = listOf(frame(1), frame(50_000))),
            p.copy(frames = listOf(frame(0), frame(49_999))),
        ).forEach { bad -> assertFailsWith<IllegalArgumentException> { ChunkedMotionTimeline(i, { bad }).frameAt(0) } }
        // Duration measured later may be longer than a chunk's then-known container duration.
        assertNotNull(ChunkedMotionTimeline(i, { p.copy(durationUs = 50_000) }).frameAt(0))
    }

    @Test fun `decoded frame cache retains at most the two most recently used chunks`() {
        val chunks = (0..3).map { preview(frame(it * 50_000L)) }
        val i = index(*chunks.toTypedArray())
        val loads = mutableMapOf<String, Int>()
        val timeline = ChunkedMotionTimeline(i, { info ->
            loads[info.fileName] = (loads[info.fileName] ?: 0) + 1
            chunks[i.chunks.indexOf(info)]
        })
        listOf(0L, 50_000L, 0L).forEach { timeline.frameAt(it) }
        assertEquals(1, loads["chunk-00000000.json"])
        timeline.frameAt(100_000)
        timeline.frameAt(150_000)
        timeline.frameAt(0)
        assertEquals(2, loads["chunk-00000000.json"])
        assertEquals(5, loads.values.sum())
    }
}
