package com.upphysical.app.pose

import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class DecodedFrameMathTest {
    @Test fun `clip resumes after checkpoint on the original irregular timeline without duplicates`() {
        val sampling = ClipPtsSampler(60, originUs = 8_000_000L, startUs = 400_000L,
            endUs = 500_000L, resumeAfterUs = 30_000L)
        assertNull(sampling.sample(8_250_000))
        assertNull(sampling.sample(8_430_000))
        assertNull(sampling.sample(8_445_000))
        assertEquals(47_000L, sampling.sample(8_447_000))
        assertNull(sampling.sample(8_500_000))
    }

    @Test fun `clip keeps true first sample offset and skips pre-roll before origin`() {
        val sampling = ClipPtsSampler(60, originUs = 1_000L, startUs = 300_000L,
            endUs = null, resumeAfterUs = null)
        assertNull(sampling.sample(0))
        assertEquals(9_000L, sampling.sample(310_000))
        assertEquals(26_000L, sampling.sample(327_000))
    }

    @Test fun `reverse prefix spacing carries into the forward clip without losing high rate frames`() {
        val selectionUs = 1_000_000L
        val sampling = ClipPtsSampler(com.upphysical.motion.MAX_POSE_ANALYSIS_FPS, 0, selectionUs, null,
            resumeAfterUs = -4_167L)
        assertNull(sampling.sample(selectionUs - 4_167))
        assertEquals(0L, sampling.sample(selectionUs))
        assertEquals(4_166L, sampling.sample(selectionUs + 4_166))
    }

    @Test fun `keeps exact 120 and 240 cadence including microsecond rounding`() {
        for (sourceFps in listOf(120, 240)) {
            val sampling = DecodedPtsSampler(com.upphysical.motion.MAX_POSE_ANALYSIS_FPS)
            for (n in 0L until sourceFps) {
                val pts = n * 1_000_000 / sourceFps
                assertEquals(pts, sampling.sample(pts))
                assertNull(sampling.sample(pts))
            }
        }
    }

    @Test fun `higher source resolution increases the bounded pose raster`() {
        assertEquals(listOf(640, 800, 960, 1280), listOf(640, 960, 1920, 3840).map(::primaryPoseSide))
        assertEquals(listOf(1280, 1280, 1920, 1920), listOf(640, 960, 1920, 3840).map(::detailPoseSide))
    }

    @Test fun `microsecond rounding preserves every exact60fps sample`() {
        val sampling = DecodedPtsSampler(60)
        listOf(0L, 16666L, 33333L, 50000L, 66666L, 83333L).forEach { assertEquals(it, sampling.sample(it)) }
    }

    @Test fun `sampling retains actual VFR timestamps and never fabricates requested times`() {
        val sampling = DecodedPtsSampler(60)
        assertEquals(0L, sampling.sample(8_000_000))
        assertNull(sampling.sample(8_008_000))
        assertEquals(21_000L, sampling.sample(8_021_000))
        assertEquals(76_000L, sampling.sample(8_076_000))
        assertNull(sampling.sample(8_076_000))
        assertFailsWith<IllegalArgumentException> { sampling.sample(8_070_000) }
    }

    @Test fun `cropped strided planes do not read nonexistent last row padding and rotate once`() {
        // Full4x2 image: last row has four pixels and no trailing padding; UV pixelstride2.
        val y = PlaneSamples(ByteBuffer.wrap(byteArrayOf(16, 60, 100, -21, 0, 0, 16, 60, 100, -21)), 6, 1)
        val uv = PlaneSamples(ByteBuffer.wrap(byteArrayOf(-128, 0, -128)), 4, 2)
        val image = yuv420ToArgb(y, uv, uv, CropBox(1, 0, 4, 2), 90, 640, false, false)
        assertEquals(2, image.width)
        assertEquals(3, image.height)
        // Original crop has identical rows: rotated first row is60-gray and last is235-white.
        assertEquals(image.pixels[0], image.pixels[1])
        assertEquals(0xff333333.toInt(), image.pixels[0])
        assertEquals(0xffffffff.toInt(), image.pixels[4])
    }
    @Test fun `decoded timestamps reject signed overflow instead of fabricating a negative relative time`() {
        val sampling = DecodedPtsSampler(60)
        assertEquals(0L, sampling.sample(Long.MIN_VALUE))
        assertFailsWith<IllegalArgumentException> { sampling.sample(Long.MAX_VALUE) }
    }

}
