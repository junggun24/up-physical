package com.upphysical.app.pose

import android.graphics.ImageFormat
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build

/** A candidate may configure successfully but still expose opaque output at its first frame. */
internal open class FrameAccessException(message: String, cause: Throwable? = null) : Exception(message, cause)
internal class ContainerAccessException(cause: Throwable? = null) : FrameAccessException("영상 트랙을 열 수 없습니다", cause)
internal data class DecoderOption(val name: String, val packing: Int, val toneMap: Boolean)

private const val FLEXIBLE = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
private const val P010 = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010

internal fun decoderOptions(format: MediaFormat): List<DecoderOption> {
    val mime = requireNotNull(format.getString(MediaFormat.KEY_MIME))
    val registry = MediaCodecList(MediaCodecList.REGULAR_CODECS)
    val hdr = format.transfer() in setOf(FrameTransfer.PQ, FrameTransfer.HLG)
    val tenBit = hdr || when (mime) {
        "video/hevc" -> format.integerOrNull(MediaFormat.KEY_PROFILE) in setOf(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus)
        "video/x-vnd.on2.vp9" -> format.integerOrNull(MediaFormat.KEY_PROFILE) in setOf(MediaCodecInfo.CodecProfileLevel.VP9Profile2, MediaCodecInfo.CodecProfileLevel.VP9Profile3, MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR, MediaCodecInfo.CodecProfileLevel.VP9Profile3HDR)
        "video/av01" -> format.integerOrNull(MediaFormat.KEY_PROFILE) in setOf(MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10, MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10, MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10HDR10Plus)
        else -> false
    }
    val preferred = registry.findDecoderForFormat(format)
    val codecs = registry.codecInfos.filter { codec -> !codec.isEncoder && codec.supportedTypes.any { it.equals(mime, true) } }
        .sortedBy { it.name != preferred }.distinctBy { if (Build.VERSION.SDK_INT >= 29) it.canonicalName else it.name }
    return buildList {
        for (codec in codecs) {
            if (hdr && Build.VERSION.SDK_INT >= 31) add(DecoderOption(codec.name, FLEXIBLE, true))
            if (tenBit && Build.VERSION.SDK_INT >= 31) add(DecoderOption(codec.name, P010, false))
            add(DecoderOption(codec.name, FLEXIBLE, false))
            if (!tenBit && Build.VERSION.SDK_INT >= 31) add(DecoderOption(codec.name, P010, false))
        }
    }
}

internal fun DecoderOption.open(format: MediaFormat): MediaCodec {
    var codec: MediaCodec? = null
    try {
        val decoder = MediaCodec.createByCodecName(name)
        codec = decoder
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, packing)
        if (toneMap) format.setInteger(MediaFormat.KEY_COLOR_TRANSFER_REQUEST, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        decoder.configure(format, null, null, 0)
        if (toneMap && decoder.inputFormat.integerOrNull(MediaFormat.KEY_COLOR_TRANSFER_REQUEST) != MediaFormat.COLOR_TRANSFER_SDR_VIDEO) {
            throw FrameAccessException("디코더가 SDR 변환 요청을 지원하지 않습니다")
        }
        decoder.start()
        return decoder
    } catch (error: Exception) {
        runCatching { codec?.release() }
        throw FrameAccessException("영상 디코더의 관절 분석용 출력 설정에 실패했습니다", error)
    }
}

internal fun DecoderOption.toAnalysisRgb(image: Image, output: MediaFormat, input: MediaFormat, rotation: Int, maxSide: Int = 640, displayCrop: CropBox? = null): ArgbImage {
    val bits = when (image.format) {
        ImageFormat.YUV_420_888 -> 8
        ImageFormat.YCBCR_P010 -> 10
        else -> throw FrameAccessException("지원하지 않는 디코더 출력 형식입니다")
    }
    if (image.planes.size != 3) throw FrameAccessException("Y·U·V 프레임 데이터를 읽을 수 없습니다")
    val transfer = resolveFrameTransfer(input.transfer(), output.transfer(), toneMap)
    val standard = output.integerOrNull(MediaFormat.KEY_COLOR_STANDARD)?.takeIf { it > 0 }
        ?: if (toneMap) MediaFormat.COLOR_STANDARD_BT709 else input.integerOrNull(MediaFormat.KEY_COLOR_STANDARD)
    val range = output.integerOrNull(MediaFormat.KEY_COLOR_RANGE)?.takeIf { it > 0 } ?: input.integerOrNull(MediaFormat.KEY_COLOR_RANGE)
    val crop = image.cropRect
    val region = displayCrop?.let { codedRegion(it, crop.width(), crop.height(), rotation) }
    val box = if (region == null) CropBox(crop.left, crop.top, crop.right, crop.bottom)
        else CropBox(crop.left+region.left, crop.top+region.top, crop.left+region.right, crop.top+region.bottom)
    val planes = image.planes.map { PlaneSamples(it.buffer.duplicate(), it.rowStride, it.pixelStride, bits) }
    return yuv420ToArgb(planes[0], planes[1], planes[2], box,
        rotation, maxSide, range == MediaFormat.COLOR_RANGE_FULL, standard == MediaFormat.COLOR_STANDARD_BT709,
        standard == MediaFormat.COLOR_STANDARD_BT2020 || (standard == null && (transfer == FrameTransfer.HLG || transfer == FrameTransfer.PQ)), transfer)
}

private fun MediaFormat.transfer(): FrameTransfer? = when (integerOrNull(MediaFormat.KEY_COLOR_TRANSFER)) {
    MediaFormat.COLOR_TRANSFER_ST2084 -> FrameTransfer.PQ
    MediaFormat.COLOR_TRANSFER_HLG -> FrameTransfer.HLG
    MediaFormat.COLOR_TRANSFER_SDR_VIDEO -> FrameTransfer.SDR
    MediaFormat.COLOR_TRANSFER_LINEAR -> FrameTransfer.LINEAR
    null, 0 -> null
    else -> FrameTransfer.SDR // Other SDR curve tags use the existing display-referred analysis path.
}

internal fun resolveFrameTransfer(input: FrameTransfer?, output: FrameTransfer?, toneMap: Boolean): FrameTransfer {
    if (!toneMap) return output ?: input ?: FrameTransfer.SDR
    if (output != null && output != FrameTransfer.SDR) throw FrameAccessException("SDR 요청과 실제 디코더 출력의 색상 정보가 다릅니다")
    return FrameTransfer.SDR
}

internal fun codedRegion(c: CropBox, w: Int, h: Int, rotation: Int): CropBox {
    val box = when (rotation) {
        0 -> c
        90 -> CropBox(c.top, h-c.right, c.bottom, h-c.left)
        180 -> CropBox(w-c.right, h-c.bottom, w-c.left, h-c.top)
        270 -> CropBox(w-c.bottom, c.left, w-c.top, c.right)
        else -> error("지원하지 않는 영상 회전입니다")
    }
    require(box.left >= 0 && box.right <= w && box.top >= 0 && box.bottom <= h && box.left < box.right && box.top < box.bottom)
    return box
}

internal fun MediaFormat.integerOrNull(key: String): Int? = if (containsKey(key)) getInteger(key) else null

/** MediaCodec can throw a plain IllegalStateException after losing its graphic buffer pool. */
internal class DecoderStateException(val operation: String, cause: IllegalStateException) :
    FrameAccessException("영상 디코더가 분석용 버퍼를 제공하지 못했습니다", cause)

internal inline fun <T> codecBufferCall(operation: String, call: () -> T): T = try {
    call()
} catch (cancelled: java.util.concurrent.CancellationException) {
    throw cancelled
} catch (error: IllegalStateException) {
    throw DecoderStateException(operation, error)
}

/** A broken codec can also fail to release the buffer. Keep the original processing failure. */
internal inline fun <T> withOutputBuffer(release: () -> Unit, read: () -> T): T {
    var primary: Throwable? = null
    try {
        return read()
    } catch (error: Throwable) {
        primary = error
        throw error
    } finally {
        if (primary == null) release() else runCatching(release).exceptionOrNull()?.let(primary::addSuppressed)
    }
}
