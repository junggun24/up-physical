package com.upphysical.app.pose

import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HdrEncodedFixtureTest {
    @Test fun `encoded HEVC PQ strip converts dark bright and primary bars in rotated crop`() {
        val bytes = checkNotNull(javaClass.getResourceAsStream("/hdr-pq-first-strip.p010")).use { it.readBytes() }
        assertEquals(960, bytes.size)
        fun plane(base: Int, stride: Int) = PlaneSamples(
            ByteBuffer.wrap(bytes).apply { position(base) }, rowStride = 320, pixelStride = stride, bitDepth = 10,
        )
        val argb = yuv420ToArgb(
            plane(0, 2), plane(640, 4), plane(642, 4), CropBox(4, 0, 156, 2),
            rotation = 90, maxSide = 640, fullRange = false, bt709 = false,
            bt2020 = true, transfer = FrameTransfer.PQ,
        )
        assertEquals(2, argb.width)
        assertEquals(152, argb.height)
        // Rotation maps a source column x to row (x - 4); sample each bar away from boundaries.
        fun rgb(sourceX: Int): List<Int> {
            val pixel = argb.pixels[(sourceX - 4) * argb.width]
            return listOf((pixel ushr 16) and 255, (pixel ushr 8) and 255, pixel and 255)
        }
        val greys = (0..4).map { rgb(it * 16 + 8) }
        assertTrue(greys.zipWithNext().all { (a, b) -> b[0] > a[0] }, "Expected increasing luminance: $greys")
        assertTrue(greys.all { it.max() - it.min() < 15 }, "Expected neutral grey: $greys")
        for (channel in 0..2) {
            val color = rgb((5 + channel) * 16 + 8)
            assertTrue(color.indices.filter { it != channel }.all { color[channel] > color[it] + 20 },
                "Expected channel $channel to dominate: $color")
        }
    }
}
