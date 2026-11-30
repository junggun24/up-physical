package com.upphysical.motion

import java.util.UUID
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Versioned derived asset. Source video and its capture manifest stay immutable. */
const val MAX_POSE_ANALYSIS_FPS = 240

@Serializable
data class MotionLandmark(val x: Double, val y: Double, val z: Double, val visibility: Double)

@Serializable
data class MotionFrame(
    @SerialName("timestamp_us") val timestampUs: Long,
    val landmarks: List<MotionLandmark>?,
    @SerialName("image_landmarks") val imageLandmarks: List<MotionLandmark>? = null,
)

/** A measured source joint must pass the confidence threshold and lie inside the image. */
fun MotionFrame.visibleInSource(id: Int): Boolean {
    val world = landmarks?.get(id) ?: return false
    val image = imageLandmarks?.get(id) ?: return false
    return minOf(world.visibility, image.visibility) >= AvatarGeometry.MIN_VISIBILITY &&
        image.x in 0.0..1.0 && image.y in 0.0..1.0
}

@Serializable
data class MotionPreview(
    @SerialName("schema_version") val schemaVersion: String = "1.0",
    @SerialName("capture_id") val captureId: String,
    @SerialName("source_sha256") val sourceSha256: String,
    @SerialName("model_id") val modelId: String,
    @SerialName("model_sha256") val modelSha256: String,
    @SerialName("duration_us") val durationUs: Long,
    val frames: List<MotionFrame>,
    @SerialName("coordinate_space") val coordinateSpace: String = "mediapipe_world_hip_relative_estimated",
    @SerialName("timing_source") val timingSource: String = "decoded_presentation_time_us",
    @SerialName("max_analysis_fps") val maxAnalysisFps: Int = 60,
)

val MotionJson = Json {
    encodeDefaults = true
    explicitNulls = true // Missing detections are an explicit part of the derived timeline.
    ignoreUnknownKeys = false
}

fun MotionPreview.validate(requireDetectedPose: Boolean = true) {
    require(schemaVersion == "1.0") { "지원하지 않는 3D 미리보기 버전입니다" }
    validateMotionMetadata(captureId, sourceSha256, modelId, modelSha256, durationUs, coordinateSpace, timingSource, maxAnalysisFps)
    require(frames.isNotEmpty() && frames.size <= 1801) { "분석 프레임 수가 허용 범위를 벗어났습니다" }
    if (requireDetectedPose) require(frames.any { it.landmarks != null }) { "검출된 자세가 없습니다" }
    var previous = -1L
    frames.forEach { frame ->
        require(frame.timestampUs >= 0 && frame.timestampUs > previous && frame.timestampUs <= durationUs) {
            "영상 프레임 시간이 올바르지 않습니다"
        }
        previous = frame.timestampUs
        listOfNotNull(frame.landmarks, frame.imageLandmarks).forEach { points ->
            require(points.size == 33) { "33개 관절이 필요합니다" }
            points.forEach { point ->
                require(point.x.isFinite() && point.y.isFinite() && point.z.isFinite()) { "관절 좌표에 유효하지 않은 값이 있습니다" }
                require(point.visibility.isFinite() && point.visibility in 0.0..1.0) { "관절 신뢰도가 올바르지 않습니다" }
            }
        }
    }
}

internal fun validateMotionMetadata(
    captureId: String, sourceSha256: String, modelId: String, modelSha256: String,
    durationUs: Long, coordinateSpace: String, timingSource: String, maxAnalysisFps: Int,
) {
    val id = runCatching { UUID.fromString(captureId) }.getOrNull()
    require(id != null && id.toString() == captureId && id != UUID(0, 0)) { "촬영 ID가 올바르지 않습니다" }
    val sha = Regex("[0-9a-f]{64}")
    require(sha.matches(sourceSha256) && sha.matches(modelSha256)) { "원본/모델 해시가 올바르지 않습니다" }
    require(modelId.isNotBlank() && modelId.length <= 256) { "모델 정보가 없습니다" }
    require(coordinateSpace == "mediapipe_world_hip_relative_estimated") { "추정 관절의 좌표계가 다릅니다" }
    require(timingSource == "decoded_presentation_time_us") { "영상 시간 기준이 다릅니다" }
    require(durationUs > 0 && maxAnalysisFps in 1..MAX_POSE_ANALYSIS_FPS) { "영상 길이와 분석 프레임 설정을 확인해 주세요" }
}

interface MotionFrameSource {
    val durationUs: Long
    /** Clip-stable display convention only when lower-body geometry is unobserved. */
    val neutralLowerBody: Boolean get() = false
    fun frameAt(positionUs: Long): MotionFrame?

    /** Next stored timestamp, including explicit misses. Used to inspect the matching source frame. */
    fun nextRecordedUs(afterUs: Long, throughUs: Long): Long? = null

    /** First displayable raw measurement strictly after afterUs, up to throughUs inclusive. */
    fun nextObservedUs(afterUs: Long, throughUs: Long): Long? = null

    /** A measured still for gaps in the viewer. Its timestamp belongs to the reference, not the playhead. */
    fun referenceFrameAt(positionUs: Long): MotionFrame? = null

    /** Display-only estimate. Raw measurements, exports and coverage use frameAt. */
    fun playbackFrameAt(positionUs: Long): MotionFrame? = frameAt(positionUs)

    /** Playback with explicitly identified short-gap estimates; never used for analysis or transfer. */
    fun displaySampleAt(positionUs: Long): DisplayPoseSample? =
        playbackFrameAt(positionUs)?.takeIf { it.landmarks != null }?.let { DisplayPoseSample(it, inferred = false) }
}

/** Holds a sampled pose only within normal coverage. Explicit misses and long gaps stay missing. */
class MotionTimeline(private val preview: MotionPreview, private val maxGapUs: Long = 100_000L) : MotionFrameSource {
    private val skeleton by lazy { PlaybackSkeleton(calibrationSamples(preview.frames)) }
    private val lowerReference by lazy { neutralLowerReference(preview.frames.size.toLong(),preview.frames.first().timestampUs,preview.frames.last().timestampUs,::frameAt) }
    init { preview.validate(); require(maxGapUs > 0) }
    override val durationUs: Long get() = preview.durationUs
    override val neutralLowerBody: Boolean get() = lowerReference

    override fun frameAt(positionUs: Long) = withWindow(positionUs) { at -> sampleFrames(positionUs, maxGapUs, false, at) }
    override fun playbackFrameAt(positionUs: Long) = withWindow(positionUs) { at -> sampleFrames(positionUs, maxGapUs, true, at) }
    override fun displaySampleAt(positionUs: Long) = withWindow(positionUs) { at -> displaySample(positionUs, maxGapUs, skeleton, at) }

    override fun nextRecordedUs(afterUs: Long, throughUs: Long): Long? =
        preview.frames.nextRecordingTime(afterUs, throughUs)

    override fun nextObservedUs(afterUs: Long, throughUs: Long): Long? =
        preview.frames.nextVisibleObservation(afterUs, throughUs)

    override fun referenceFrameAt(positionUs: Long): MotionFrame? {
        if (positionUs !in 0..durationUs) return null
        return preview.frames.previousPlaybackReference(positionUs) ?: preview.frames.firstOrNull { it.canUsePlaybackReference() }
    }

    private fun <T> withWindow(positionUs: Long, read: ((Int) -> MotionFrame?) -> T?): T? {
        val frames = preview.frames
        if (positionUs < frames.first().timestampUs || positionUs > frames.last().timestampUs) return null
        val left = frames.floorFrameIndex(positionUs)
        return read { offset -> frames.getOrNull(left + offset) }
    }
}

internal fun List<MotionFrame>.nextVisibleObservation(afterUs: Long, throughUs: Long): Long? {
    val start = floorFrameIndex(afterUs) + 1
    for (i in start until size) {
        val frame = get(i)
        if (frame.timestampUs > throughUs) break
        if (frame.canDrawObserved()) return frame.timestampUs
    }
    return null
}

internal fun List<MotionFrame>.nextRecordingTime(afterUs: Long, throughUs: Long): Long? =
    getOrNull(floorFrameIndex(afterUs) + 1)?.timestampUs?.takeIf { it <= throughUs }

internal fun MotionFrame.canDrawObserved(): Boolean {
    val points = landmarks ?: return false
    fun visible(id: Int) = points[id].visibility >= AvatarGeometry.MIN_VISIBILITY
    return (11..32).any(::visible) || (visible(7) && visible(8))
}

internal fun MotionFrame.canUsePlaybackReference() = canDrawObserved() && !croppedPoseInversion()

internal fun List<MotionFrame>.nextPlaybackReference(afterUs: Long, throughUs: Long): Long? {
    for (i in floorFrameIndex(afterUs)+1 until size) {
        val frame = this[i]
        if (frame.timestampUs > throughUs) break
        if (frame.canUsePlaybackReference()) return frame.timestampUs
    }
    return null
}

internal fun List<MotionFrame>.previousPlaybackReference(atUs: Long): MotionFrame? {
    for (i in floorFrameIndex(atUs) downTo 0) {
        if (this[i].canUsePlaybackReference()) return this[i]
    }
    return null
}
