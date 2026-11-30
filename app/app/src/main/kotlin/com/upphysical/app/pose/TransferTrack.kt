package com.upphysical.app.pose

import com.upphysical.motion.*
import java.util.Locale

/** Only a typed motion projection can cross the server boundary. */
internal class TransferTrack(val index: MotionRecordingIndex, private val read: (Int) -> MotionPreview) {
    init { index.validate() }

    fun chunk(ordinal: Int): MotionPreview {
        val part = read(ordinal)
        checkChunk(index, ordinal, part)
        return part.copy(frames = part.frames.map { it.copy(imageLandmarks = null) })
    }

    companion object {
        fun fromLegacy(legacy: MotionPreview): TransferTrack {
            legacy.validate()
            val groups = legacy.frames.chunked(MAX_MOTION_CHUNK_FRAMES)
            val chunks = groups.mapIndexed { n, frames ->
                MotionChunkInfo(String.format(Locale.ROOT, "chunk-%08d.json", n),
                    frames.first().timestampUs, frames.last().timestampUs, frames.size)
            }
            val index = MotionRecordingIndex(captureId = legacy.captureId, sourceSha256 = legacy.sourceSha256,
                modelId = legacy.modelId, modelSha256 = legacy.modelSha256, durationUs = legacy.durationUs,
                chunks = chunks, coordinateSpace = legacy.coordinateSpace, timingSource = legacy.timingSource,
                maxAnalysisFps = legacy.maxAnalysisFps)
            return TransferTrack(index) { legacy.copy(frames = groups[it]) }
        }
    }
}

internal fun checkChunk(index: MotionRecordingIndex, ordinal: Int, part: MotionPreview) {
    val info = index.chunks[ordinal]
    part.validate(requireDetectedPose = false)
    require(part.captureId == index.captureId && part.sourceSha256 == index.sourceSha256 &&
        part.modelId == index.modelId && part.modelSha256 == index.modelSha256 &&
        part.coordinateSpace == index.coordinateSpace && part.timingSource == index.timingSource &&
        part.maxAnalysisFps == index.maxAnalysisFps && part.durationUs <= index.durationUs &&
        part.frames.size == info.frameCount && part.frames.first().timestampUs == info.startUs &&
        part.frames.last().timestampUs == info.endUs) { "동작 데이터가 목록의 기록과 일치하지 않습니다" }
}
