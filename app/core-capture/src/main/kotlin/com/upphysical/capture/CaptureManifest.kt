package com.upphysical.capture

import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

val CaptureJson = Json { encodeDefaults = true; explicitNulls = false; ignoreUnknownKeys = true }
// These names are generated locally, never derived from untrusted document names.
val videoNamesByMime = mapOf(
    "video/mp4" to "video.mp4", "video/quicktime" to "video.mov",
    "video/x-matroska" to "video.mkv", "video/webm" to "video.webm",
    "video/3gpp" to "video.3gp", "video/3gpp2" to "video.3g2",
    "video/mp2t" to "video.ts", "video/mpeg" to "video.mpg",
    "video/x-msvideo" to "video.avi", "application/octet-stream" to "video.bin",
)
const val VIDEO_SPACE_RESERVE = 64L * 1024 * 1024

fun writableVideoBytes(usableBytes: Long): Long {
    require(usableBytes > VIDEO_SPACE_RESERVE) { "휴대폰 저장 공간을 확보한 후 다시 시도해 주세요" }
    return usableBytes - VIDEO_SPACE_RESERVE
}

@Serializable data class Activity(val sport: String, val movement: String)
@Serializable data class CaptureDevice(val id: String, val manufacturer: String, val model: String)
@Serializable data class CaptureTiming(
    @SerialName("recording_started_at_utc") val recordingStartedAtUtc: String? = null,
    @SerialName("recording_started_at_monotonic_ns") val recordingStartedAtMonotonicNs: Long? = null,
    val synchronization: String = "unsynchronized",
)
@Serializable data class VideoInfo(
    @SerialName("file_name") val fileName: String,
    @SerialName("mime_type") val mimeType: String,
    @SerialName("size_bytes") val sizeBytes: Long,
    val sha256: String,
    @SerialName("duration_ms") val durationMs: Long,
    val width: Int,
    val height: Int,
    @SerialName("rotation_degrees") val rotationDegrees: Int,
    @SerialName("nominal_fps") val nominalFps: Double? = null,
    @SerialName("frame_timing") val frameTiming: String = "container_only",
    @SerialName("audio_recorded") val audioRecorded: Boolean? = null,
)
@Serializable data class CaptureManifest(
    @SerialName("schema_version") val schemaVersion: String = "1.1",
    @SerialName("session_id") val sessionId: String,
    @SerialName("capture_id") val captureId: String,
    val activity: Activity,
    @SerialName("camera_view") val cameraView: String,
    val source: String,
    val device: CaptureDevice,
    @SerialName("created_at") val createdAt: String,
    val timing: CaptureTiming,
    val video: VideoInfo,
) {
    fun validate() {
        require(schemaVersion in setOf("1.0", "1.1")) { "지원하지 않는 수집 형식" }
        listOf(sessionId, captureId, device.id).forEach(::requireUuid)
        requireLabel(activity.sport, "운동")
        requireLabel(activity.movement, "동작")
        requireLabel(cameraView, "촬영 방향")
        requireLabel(device.manufacturer, "기기 제조사")
        requireLabel(device.model, "기기 모델")
        require(source in setOf("camera", "import"))
        Instant.parse(createdAt)
        require(timing.synchronization == "unsynchronized")
        timing.recordingStartedAtUtc?.let { Instant.parse(it) }
        require(timing.recordingStartedAtMonotonicNs == null || timing.recordingStartedAtMonotonicNs >= 0)
        if (source == "import") require(timing.recordingStartedAtUtc == null && timing.recordingStartedAtMonotonicNs == null) { "가져온 영상의 실제 촬영 시각은 알 수 없습니다" }
        require(videoNamesByMime[video.mimeType] == video.fileName) { "허용되지 않은 영상 파일명 또는 형식" }
        require(video.sizeBytes > 0) { "영상이 비어 있습니다" }
        if (schemaVersion == "1.0") {
            require(video.mimeType in setOf("video/mp4", "video/quicktime") && video.sizeBytes <= (2L shl 30))
        }
        require(video.sha256.matches(Regex("[0-9a-f]{64}")))
        require(video.durationMs > 0 && video.width in 1..16384 && video.height in 1..16384) { "영상 길이와 크기를 확인할 수 없습니다" }
        require(video.rotationDegrees in setOf(0, 90, 180, 270))
        require(video.nominalFps == null || (video.nominalFps.isFinite() && video.nominalFps > 0 && video.nominalFps <= 1000))
        require(video.frameTiming == "container_only")
    }
}

@Serializable data class CaptureDraft(
    @SerialName("session_id") val sessionId: String,
    @SerialName("capture_id") val captureId: String,
    val activity: Activity,
    @SerialName("camera_view") val cameraView: String,
    val source: String,
    val device: CaptureDevice,
    @SerialName("created_at") val createdAt: String,
    val timing: CaptureTiming = CaptureTiming(),
    @SerialName("file_name") val fileName: String = "video.mp4",
    // Storage locator only. Never include this value in an exported manifest or avatar data.
    val documentUri: String? = null,
    val temporaryImport: Boolean = false,
) {
    fun complete(video: VideoInfo) = CaptureManifest(
        sessionId = sessionId, captureId = captureId, activity = activity, cameraView = cameraView,
        source = source, device = device, createdAt = createdAt, timing = timing, video = video,
    )
}

fun requireUuid(value: String) {
    require(runCatching { UUID.fromString(value).toString() == value && value != "00000000-0000-0000-0000-000000000000" }.getOrDefault(false)) { "세션 ID는 소문자 UUID 형식이어야 합니다" }
}

fun requireLabel(value: String) {
    requireLabel(value, "이름")
}

fun labelError(value: String, field: String): String? = when {
    value.isBlank() -> "$field: 입력해 주세요"
    value.any { Character.isISOControl(it) } -> "$field: 줄바꿈·탭 없이 한 줄로 입력해 주세요"
    value.toByteArray(Charsets.UTF_8).size > 256 -> "$field: 더 짧게 입력해 주세요 (UTF-8 최대 256바이트)"
    else -> null
}

fun requireLabel(value: String, field: String) {
    val error = labelError(value, field)
    require(error == null) { checkNotNull(error) }
}

/** DNS names resembling private addresses must not become a cleartext exception. */
fun isPrivateUploadHost(host: String): Boolean {
    if (host == "localhost" || host == "::1") return true
    val octets = host.split('.')
    if (octets.size != 4 || octets.any { it.isEmpty() || it.any { c -> c !in '0'..'9' } }) return false
    val values = octets.map { it.toIntOrNull() ?: return false }
    if (values.any { it !in 0..255 }) return false
    return values[0] == 10 || values[0] == 127 ||
        (values[0] == 192 && values[1] == 168) || (values[0] == 172 && values[1] in 16..31)
}

data class SourceFingerprint(val size: Long, val sha256: String)

/** Hash the exact bytes read, including from providers that cannot advertise a length. */
fun fingerprint(input: InputStream, copyTo: OutputStream? = null, onBytes: (Long) -> Unit = {}): SourceFingerprint {
    val digest = MessageDigest.getInstance("SHA-256")
    var total = 0L
    input.use { stream ->
        val buffer = ByteArray(256 * 1024)
        while (true) {
            val size = stream.read(buffer)
            if (size < 0) break
            if (size == 0) continue
            total = Math.addExact(total, size.toLong())
            onBytes(total)
            digest.update(buffer, 0, size)
            copyTo?.write(buffer, 0, size)
        }
    }
    return SourceFingerprint(total, digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) })
}

fun sha256(input: InputStream): String = fingerprint(input).sha256
