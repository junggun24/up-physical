package com.upphysical.app.pose

import java.nio.ByteBuffer
import kotlin.test.*

class HdrFrameTest {
    private fun packed(vararg codes: Int): ByteBuffer {
        val bytes = ByteBuffer.allocate(2 * codes.size)
        for (code in codes) { bytes.put((code shl 6).toByte()); bytes.put((code ushr 2).toByte()) }
        return bytes.flip() as ByteBuffer
    }

    @Test fun `applied tone map is never applied twice and contradictory output requires another decoder`() {
        assertEquals(FrameTransfer.SDR, resolveFrameTransfer(FrameTransfer.PQ, null, true))
        assertFailsWith<FrameAccessException> { resolveFrameTransfer(FrameTransfer.PQ, FrameTransfer.PQ, true) }
        assertEquals(FrameTransfer.HLG, resolveFrameTransfer(FrameTransfer.HLG, null, false))
        assertEquals(FrameTransfer.SDR, resolveFrameTransfer(FrameTransfer.PQ, FrameTransfer.SDR, false))
    }

    @Test fun `P010 uses high ten bits and respects base stride and truncated final sample`() {
        val bytes = packed(444, 64, 940, 17, 512)
        bytes.position(2)
        val plane = PlaneSamples(bytes, 6, 2, bitDepth = 10)
        assertEquals(64, plane.get(0, 0))
        assertEquals(940, plane.get(1, 0))
        assertEquals(512, plane.get(0, 1))
        assertFailsWith<IllegalArgumentException> { plane.get(1, 1) }
    }

    @Test fun `HDR algorithms map PQ and HLG neutral code values into distinct SDR middle grey`() {
        val y = PlaneSamples(packed(64, 502, 940), 6, 2, bitDepth = 10)
        val uv = PlaneSamples(packed(512, 0, 512), 8, 4, bitDepth = 10)
        fun rgb(transfer: FrameTransfer) = yuv420ToArgb(y, uv, uv, CropBox(0, 0, 3, 1),
            0, 640, fullRange = false, bt709 = false, bt2020 = true, transfer = transfer).pixels
        val pq = rgb(FrameTransfer.PQ)
        val hlg = rgb(FrameTransfer.HLG)
        assertEquals(0xff000000.toInt(), pq[0])
        assertEquals(0xff000000.toInt(), hlg[0])
        assertTrue((pq[1] and 255) in 150..154)
        assertTrue((hlg[1] and 255) in 121..125)
        assertTrue((pq[2] and 255) > (pq[1] and 255))
        assertTrue((hlg[2] and 255) > (hlg[1] and 255))
    }
}
