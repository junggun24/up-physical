package com.upphysical.app.pose

import java.nio.ByteBuffer
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

/** Samples actual decoded PTS; an irregular stream keeps its real irregular timing. */
internal class DecodedPtsSampler(maxFps: Int) {
    private val fps = maxFps
    private var sampler: ClipPtsSampler? = null
    fun sample(presentationTimeUs: Long): Long? {
        val timeline = sampler ?: ClipPtsSampler(fps, presentationTimeUs, 0, null, null).also { sampler = it }
        return timeline.sample(presentationTimeUs)
    }
}

/** The origin is the first decoded frame of the entire source, even after a keyframe seek. */
internal class ClipPtsSampler(maxFps: Int, private val originUs: Long, private val startUs: Long,
    private val endUs: Long?, resumeAfterUs: Long?) {
    private val minimumStepUs = 1_000_000L / maxFps
    private var previousDecoded: Long? = null
    private var lastSample: Long? = resumeAfterUs
    var pastEnd = false
        private set

    fun sample(presentationTimeUs: Long): Long? {
        previousDecoded?.let { require(presentationTimeUs >= it) { "영상 프레임 시각이 역순입니다" } }
        previousDecoded = presentationTimeUs
        if (presentationTimeUs < originUs) return null
        val sourceTime = try { Math.subtractExact(presentationTimeUs, originUs) } catch (_: ArithmeticException) {
            throw IllegalArgumentException("영상 프레임 시각 범위를 올바르게 읽을 수 없습니다")
        }
        pastEnd = endUs != null && sourceTime >= endUs
        if (pastEnd || sourceTime < startUs) return null
        val clipTime = sourceTime - startUs
        lastSample?.let { if (clipTime - it < minimumStepUs) return null }
        lastSample = clipTime
        return clipTime
    }
}

/** Bound CPU conversion while preserving detail available in the original decoded pixels. */
internal fun primaryPoseSide(sourceLongSide: Int): Int = when {
    sourceLongSide >= 2560 -> 1280
    sourceLongSide >= 1280 -> 960
    sourceLongSide >= 960 -> 800
    else -> 640
}

internal fun detailPoseSide(sourceLongSide: Int): Int = if (sourceLongSide >= 1920) 1920 else 1280

internal data class CropBox(val left: Int, val top: Int, val right: Int, val bottom: Int)
internal class PlaneSamples(private val buffer: ByteBuffer, private val rowStride: Int, private val pixelStride: Int, val bitDepth: Int = 8) {
    init { require(bitDepth in setOf(8, 10) && rowStride > 0 && pixelStride >= if (bitDepth == 10) 2 else 1) }
    private val base = buffer.position()
    fun get(x: Int, y: Int): Int {
        val index = base.toLong() + y.toLong() * rowStride + x.toLong() * pixelStride
        require(x >= 0 && y >= 0 && index >= base && index < buffer.limit().toLong() - (if (bitDepth == 10) 1 else 0)) { "지원하지 않는 YUV 평면 배열입니다" }
        val low = buffer.get(index.toInt()).toInt() and 0xff
        if (bitDepth == 8) return low
        val high = buffer.get(index.toInt() + 1).toInt() and 0xff
        return ((high shl 8) or low) ushr 6
    }
}
internal data class ArgbImage(val width: Int, val height: Int, val pixels: IntArray)

/** Crop in the original image coordinate system, then rotate and downsample without stretching. */
internal fun yuv420ToArgb(
    yPlane: PlaneSamples, uPlane: PlaneSamples, vPlane: PlaneSamples, crop: CropBox,
    rotation: Int, maxSide: Int, fullRange: Boolean, bt709: Boolean,
    bt2020: Boolean = false, transfer: FrameTransfer = FrameTransfer.SDR,
): ArgbImage {
    val width = crop.right - crop.left
    val height = crop.bottom - crop.top
    require(width > 0 && height > 0 && rotation in setOf(0, 90, 180, 270))
    val displayW = if (rotation % 180 == 0) width else height
    val displayH = if (rotation % 180 == 0) height else width
    val scale = minOf(1.0, maxSide.toDouble() / max(displayW, displayH))
    val outW = max(1, (displayW * scale).roundToInt())
    val outH = max(1, (displayH * scale).roundToInt())
    val pixels = IntArray(outW * outH)
    require(yPlane.bitDepth == uPlane.bitDepth && yPlane.bitDepth == vPlane.bitDepth)
    val color = FrameColor(yPlane.bitDepth, fullRange, bt709, bt2020, transfer)
    for (oy in 0 until outH) for (ox in 0 until outW) {
        val dx = minOf(displayW - 1, floor((ox + 0.5) * displayW / outW).toInt())
        val dy = minOf(displayH - 1, floor((oy + 0.5) * displayH / outH).toInt())
        val cx: Int
        val cy: Int
        when (rotation) {
            90 -> { cx = dy; cy = height - 1 - dx }
            180 -> { cx = width - 1 - dx; cy = height - 1 - dy }
            270 -> { cx = width - 1 - dy; cy = dx }
            else -> { cx = dx; cy = dy }
        }
        val sx = crop.left + cx
        val sy = crop.top + cy
        pixels[oy * outW + ox] = color.argb(yPlane.get(sx, sy), uPlane.get(sx / 2, sy / 2), vPlane.get(sx / 2, sy / 2))
    }
    return ArgbImage(outW, outH, pixels)
}

/** Preserve long recording durations without wrapping the millisecond-to-microsecond conversion. */
internal fun checkedDurationUs(durationMs: Long): Long {
    require(durationMs > 0 && durationMs <= Long.MAX_VALUE / 1000) { "영상 재생 시간을 올바르게 읽을 수 없습니다" }
    return durationMs * 1000
}
