package com.upphysical.app.pose

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

internal enum class FrameTransfer { SDR, LINEAR, PQ, HLG }

/** Decode Y'CbCr in its signaled range and primaries before producing sRGB analysis pixels. */
internal class FrameColor(bits: Int, fullRange: Boolean, bt709: Boolean,
    private val bt2020: Boolean, private val transfer: FrameTransfer) {
    private val factor = 1 shl (bits - 8)
    private val yOffset = if (fullRange) 0 else 16 * factor
    private val uvOffset = 128 * factor
    private val yScale = 1.0 / if (fullRange) (1 shl bits) - 1 else 219 * factor
    private val uvScale = 1.0 / if (fullRange) (1 shl bits) - 1 else 224 * factor
    private val kr = when { bt2020 -> .2627; bt709 -> .2126; else -> .299 }
    private val kb = when { bt2020 -> .0593; bt709 -> .0722; else -> .114 }
    private val rv = 2 * (1 - kr)
    private val bu = 2 * (1 - kb)
    private val gu = -kb * bu / (1 - kr - kb)
    private val gv = -kr * rv / (1 - kr - kb)

    fun argb(yCode: Int, uCode: Int, vCode: Int): Int {
        val y = (yCode - yOffset) * yScale
        val u = (uCode - uvOffset) * uvScale
        val v = (vCode - uvOffset) * uvScale
        val r = y + rv * v
        val g = y + gu * u + gv * v
        val b = y + bu * u
        if (!bt2020 && transfer == FrameTransfer.SDR) return pack(byte(r), byte(g), byte(b))

        val lut = when (transfer) {
            FrameTransfer.PQ -> TransferLut.pq
            FrameTransfer.HLG -> TransferLut.hlg
            FrameTransfer.SDR -> TransferLut.bt709
            FrameTransfer.LINEAR -> TransferLut.linear
        }
        val red = lut[index(r)]
        val green = lut[index(g)]
        val blue = lut[index(b)]
        // PQ LUT is in nits; HLG uses a 1000-nit reference display with system gamma 1.2.
        val sourceLuma = kr * red + (1 - kr - kb) * green + kb * blue
        val gain = when (transfer) {
            FrameTransfer.PQ -> 1.0 / (203 + sourceLuma)
            FrameTransfer.HLG -> {
                val nits = TransferLut.hlgGain[index(sourceLuma)]
                nits / (203 + nits * sourceLuma)
            }
            FrameTransfer.SDR, FrameTransfer.LINEAR -> 1.0
        }
        // BT.2020 to BT.709/sRGB linear primaries (D65).
        val r709 = if (bt2020) 1.66049 * red - .58764 * green - .07285 * blue else red
        val g709 = if (bt2020) -.12455 * red + 1.13290 * green - .00835 * blue else green
        val b709 = if (bt2020) -.01815 * red - .10058 * green + 1.11873 * blue else blue
        return pack(TransferLut.srgb[index(gain * r709)], TransferLut.srgb[index(gain * g709)],
            TransferLut.srgb[index(gain * b709)])
    }

    private fun pack(r: Int, g: Int, b: Int) = (0xff shl 24) or (r shl 16) or (g shl 8) or b
    private fun byte(signal: Double) = (signal.coerceIn(0.0, 1.0) * 255).roundToInt()
    private fun index(signal: Double) = (signal.coerceIn(0.0, 1.0) * 4095).roundToInt()
}

// BT.2100 inverse transfer functions sampled once at higher resolution than the source.
private object TransferLut {
    private fun table(fn: (Double) -> Double) = DoubleArray(4096) { fn(it / 4095.0) }
    val pq = table { code ->
        val p = code.pow(32.0 / 2523)
        (max(p - 3424.0 / 4096, 0.0) / (2413.0 / 128 - 2392.0 / 128 * p)).pow(16384.0 / 2610) * 10000
    }
    val hlg = table { code ->
        if (code <= .5) code * code / 3 else (exp((code - .55991073) / .17883277) + .28466892) / 12
    }
    val hlgGain = table { 1000 * it.pow(.2) }
    val linear = table { it }
    val bt709 = table { if (it < .081) it / 4.5 else ((it + .099) / 1.099).pow(1 / .45) }
    val srgb = IntArray(4096) {
        val linear = it / 4095.0
        (255 * if (linear <= .0031308) linear * 12.92 else 1.055 * linear.pow(1 / 2.4) - .055).roundToInt()
    }
}
