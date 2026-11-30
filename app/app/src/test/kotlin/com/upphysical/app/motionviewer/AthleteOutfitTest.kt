package com.upphysical.app.motionviewer

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.*

class AthleteOutfitTest {
    private fun asset() = File("src/main/assets/athlete.glb").readBytes()
    // Independently recorded from the existing pinned GLB, not computed by the recolouring implementation.
    private val colorStart = 564_928
    private val colorEnd = 845_008
    private val shirt = setOf(
        listOf(.022173885256052017f, .2541520893573761f, .23839756846427917f),
        listOf(.008568125776946545f, .1384316086769104f, .14995978772640228f),
        listOf(.009134058840572834f, .07227185368537903f, .08228270709514618f),
    )

    @Test fun `default keeps every original byte and never mutates the input`() {
        val raw = asset()
        val before = raw.copyOf()
        val result = recolourAthlete(raw, AthleteOutfit.Original)
        assertContentEquals(before, result)
        assertContentEquals(before, raw)
    }

    @Test fun `free outfit colours alter only actual shirt vertices while skin and geometry remain exact`() {
        for (preset in listOf(AthleteOutfit.Navy, AthleteOutfit.Coral)) {
            val raw = asset()
            val before = raw.copyOf()
            val result = recolourAthlete(raw, preset)
            assertContentEquals(before, raw)
            assertEquals(raw.size, result.size)
            assertContentEquals(raw.copyOfRange(0, colorStart), result.copyOfRange(0, colorStart))
            assertContentEquals(raw.copyOfRange(colorEnd, raw.size), result.copyOfRange(colorEnd, result.size))
            val input = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            val output = ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN)
            var changed = 0
            var unchanged = 0
            for (offset in colorStart until colorEnd step 12) {
                val rgb = (0..2).map { input.getFloat(offset + it * 4) }
                if (rgb in shirt) {
                    changed++
                    assertFalse(raw.copyOfRange(offset, offset + 12).contentEquals(result.copyOfRange(offset, offset + 12)))
                    for (channel in 0..2) assertTrue(output.getFloat(offset + channel * 4) in 0f..1f)
                } else {
                    unchanged++
                    assertContentEquals(raw.copyOfRange(offset, offset + 12), result.copyOfRange(offset, offset + 12))
                }
            }
            assertEquals(1_427, changed)
            assertEquals(21_913, unchanged) // Includes all 9,397 skin-coloured vertices.
        }
    }

    @Test fun `unknown or modified assets are rejected instead of colouring arbitrary geometry`() {
        val corrupt = asset().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
        assertFailsWith<IllegalArgumentException> { recolourAthlete(corrupt, AthleteOutfit.Navy) }
        assertFailsWith<IllegalArgumentException> { recolourAthlete(byteArrayOf(1, 2, 3), AthleteOutfit.Coral) }
    }

    @Test fun `unknown saved preferences safely select the free original outfit`() {
        assertEquals(AthleteOutfit.Original, AthleteOutfit.fromKey("unknown-premium"))
        assertEquals(AthleteOutfit.Original, AthleteOutfit.fromKey(null))
        assertEquals(AthleteOutfit.Navy, AthleteOutfit.fromKey(AthleteOutfit.Navy.key))
    }
}
