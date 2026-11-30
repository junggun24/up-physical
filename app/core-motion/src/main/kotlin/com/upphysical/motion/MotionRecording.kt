package com.upphysical.motion

import java.util.Locale
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

const val MAX_MOTION_CHUNK_FRAMES = 600

@Serializable
data class MotionChunkInfo(
    @SerialName("file_name") val fileName: String,
    @SerialName("start_us") val startUs: Long,
    @SerialName("end_us") val endUs: Long,
    @SerialName("frame_count") val frameCount: Int,
)

/** Frame arrays remain in bounded disk chunks; this index retains only their ranges and identity. */
@Serializable
data class MotionRecordingIndex(
    @SerialName("schema_version") val schemaVersion: String = "1.1",
    @SerialName("capture_id") val captureId: String,
    @SerialName("source_sha256") val sourceSha256: String,
    @SerialName("model_id") val modelId: String,
    @SerialName("model_sha256") val modelSha256: String,
    @SerialName("duration_us") val durationUs: Long,
    val chunks: List<MotionChunkInfo>,
    @SerialName("coordinate_space") val coordinateSpace: String = "mediapipe_world_hip_relative_estimated",
    @SerialName("timing_source") val timingSource: String = "decoded_presentation_time_us",
    @SerialName("max_analysis_fps") val maxAnalysisFps: Int = 60,
)

fun MotionRecordingIndex.validate() {
    require(schemaVersion == "1.1") { "지원하지 않는 3D 기록 버전입니다" }
    validateMotionMetadata(captureId, sourceSha256, modelId, modelSha256, durationUs, coordinateSpace, timingSource, maxAnalysisFps)
    require(chunks.isNotEmpty()) { "분석된 영상 구간이 없습니다" }
    var previousEndUs = -1L
    chunks.forEachIndexed { ordinal, chunk ->
        require(ordinal <= 99_999_999 && chunk.fileName == String.format(Locale.ROOT, "chunk-%08d.json", ordinal)) { "3D 구간 파일명이 올바르지 않습니다" }
        require(chunk.frameCount in 1..MAX_MOTION_CHUNK_FRAMES) { "3D 구간의 프레임 수가 올바르지 않습니다" }
        require(chunk.startUs >= 0 && chunk.endUs >= chunk.startUs && chunk.endUs <= durationUs && chunk.startUs > previousEndUs) { "3D 구간의 시간이 올바르지 않습니다" }
        previousEndUs = chunk.endUs
    }
}

/**
 * Random-access source with at most two decoded frame chunks retained. The disk loader runs on the
 * caller's thread (Android uses an IO dispatcher), and failures are propagated instead of inventing
 * a measured pose. Synchronization also protects cache ownership during concurrent seek requests.
 */
class ChunkedMotionTimeline(
    index: MotionRecordingIndex,
    private val loadChunk: (MotionChunkInfo) -> MotionPreview,
    private val maxGapUs: Long = 100_000L,
) : MotionFrameSource {
    private val index = index.copy(chunks = index.chunks.toList())
    private val cache = LinkedHashMap<Int, MotionPreview>(2, .75f, true)
    private val lowerReference by lazy { neutralLowerReference(this.index.chunks.sumOf { it.frameCount.toLong() },
        this.index.chunks.first().startUs,this.index.chunks.last().endUs,::frameAt) }
    // Built once under withWindow's lock. Keep calibration reads bounded even for multi-hour clips.
    private val skeleton by lazy {
        val last = this.index.chunks.lastIndex
        val samples = listOf(0, last / 2, last).distinct().asSequence().flatMap { ordinal ->
            val frames = try { chunk(ordinal).frames }
            catch (_: java.io.IOException) { emptyList() }
            catch (_: IllegalArgumentException) { emptyList() }
            calibrationSamples(frames)
        }
        PlaybackSkeleton(samples)
    }
    init { this.index.validate(); require(maxGapUs > 0) }
    override val durationUs: Long get() = index.durationUs
    override val neutralLowerBody: Boolean get() = lowerReference

    override fun frameAt(positionUs: Long) = withWindow(positionUs) { at -> sampleFrames(positionUs, maxGapUs, false, at) }
    override fun playbackFrameAt(positionUs: Long) = withWindow(positionUs) { at -> sampleFrames(positionUs, maxGapUs, true, at) }
    override fun displaySampleAt(positionUs: Long) = withWindow(positionUs) { at -> displaySample(positionUs, maxGapUs, skeleton, at) }

    override fun nextRecordedUs(afterUs: Long, throughUs: Long): Long? =
        findNext(afterUs, throughUs, List<MotionFrame>::nextRecordingTime)

    override fun nextObservedUs(afterUs: Long, throughUs: Long): Long? =
        findNext(afterUs, throughUs, List<MotionFrame>::nextVisibleObservation)

    private var referenceRange = LongRange.EMPTY
    private var reference: MotionFrame? = null

    @Synchronized
    override fun referenceFrameAt(positionUs: Long): MotionFrame? {
        if (positionUs !in 0..durationUs) return null
        if (positionUs in referenceRange) return reference

        val start = index.chunks.binarySearchBy(positionUs) { it.startUs }
        val ordinal = if (start >= 0) start else -start - 2
        val through = index.chunks.getOrNull(ordinal + 1)?.startUs?.minus(1) ?: durationUs
        val current = if (ordinal < 0) emptyList() else chunk(ordinal).frames
        var previous = current.previousPlaybackReference(positionUs)
        var i = ordinal - 1
        while (previous == null && i >= 0) {
            // Sequential playback can extend a known gap by examining only the next chunk.
            if (index.chunks[i].endUs in referenceRange) {
                previous = reference?.takeIf { it.timestampUs <= positionUs }
                break
            }
            previous = chunk(i--).frames.previousPlaybackReference(positionUs)
        }
        if (previous != null) {
            val next = current.nextPlaybackReference(positionUs, through)
            referenceRange = previous.timestampUs..(next?.minus(1) ?: through)
            reference = previous
        } else {
            val first = findNext(positionUs, durationUs, List<MotionFrame>::nextPlaybackReference)
            reference = first?.let(::frameAt)
            referenceRange = 0L..(first ?: durationUs)
        }
        return reference
    }

    @Synchronized
    private fun findNext(afterUs: Long, throughUs: Long,
        find: List<MotionFrame>.(Long, Long) -> Long?): Long? {
        if (throughUs <= afterUs) return null
        val endIndex = index.chunks.binarySearchBy(afterUs) { it.endUs }
        val first = if (endIndex >= 0) endIndex + 1 else -endIndex - 1
        for (ordinal in first until index.chunks.size) {
            if (index.chunks[ordinal].startUs > throughUs) break
            chunk(ordinal).frames.find(afterUs, throughUs)?.let { return it }
        }
        return null
    }

    @Synchronized
    private fun <T> withWindow(positionUs: Long, read: ((Int) -> MotionFrame?) -> T?): T? {
        if (positionUs < index.chunks.first().startUs || positionUs > index.chunks.last().endUs) return null
        var low = 0
        var high = index.chunks.lastIndex
        while (low <= high) {
            val middle = (low + high).ushr(1)
            if (index.chunks[middle].startUs <= positionUs) low = middle + 1 else high = middle - 1
        }
        val ordinal = high
        val frames = chunk(ordinal).frames
        val left = frames.floorFrameIndex(positionUs)
        return read { offset ->
            var part = ordinal
            var i = left + offset
            // Only neighboring chunks inside the caller's bounded sample window are opened.
            while (i < 0 && part > 0) {
                part--
                i += index.chunks[part].frameCount
            }
            while (part < index.chunks.lastIndex && i >= index.chunks[part].frameCount) {
                i -= index.chunks[part].frameCount
                part++
            }
            if (part == ordinal) frames.getOrNull(i) else chunk(part).frames.getOrNull(i)
        }
    }

    private fun chunk(ordinal: Int): MotionPreview = cache[ordinal] ?: run {
        val info = index.chunks[ordinal]
        val loaded = loadChunk(info)
        loaded.validate(requireDetectedPose = false)
        require(loaded.captureId == index.captureId && loaded.sourceSha256 == index.sourceSha256 && loaded.modelId == index.modelId && loaded.modelSha256 == index.modelSha256 && loaded.coordinateSpace == index.coordinateSpace && loaded.timingSource == index.timingSource && loaded.maxAnalysisFps == index.maxAnalysisFps) { "3D 구간의 원본·모델 정보가 일치하지 않습니다" }
        require(loaded.durationUs <= index.durationUs && loaded.frames.size == info.frameCount && loaded.frames.size <= MAX_MOTION_CHUNK_FRAMES && loaded.frames.first().timestampUs == info.startUs && loaded.frames.last().timestampUs == info.endUs) { "3D 구간의 시간·프레임 정보가 일치하지 않습니다" }
        cache[ordinal] = loaded
        if (cache.size > 2) cache.remove(cache.keys.first())
        loaded
    }
}
