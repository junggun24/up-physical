package com.upphysical.app.capture

import android.content.Context
import android.os.SystemClock
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.upphysical.capture.CaptureDraft
import com.upphysical.capture.CaptureHandle
import com.upphysical.capture.CaptureTiming
import com.upphysical.capture.writableVideoBytes
import java.time.Instant

class VideoRecorderController(private val context: Context, private val preferredQuality: String = "UHD") {
    private var provider: ProcessCameraProvider? = null
    private var capture: VideoCapture<Recorder>? = null
    private var preview: Preview? = null
    private var previewView: PreviewView? = null
    private var active: Recording? = null
    private var closed = false
    private var supportedQualities: List<String> = emptyList()

    fun bind(owner: LifecycleOwner, previewView: PreviewView, onResult: (String?, List<String>) -> Unit) {
        this.previewView = previewView
        if (capture != null && !closed) {
            preview?.setSurfaceProvider(previewView.surfaceProvider)
            onResult(null, supportedQualities)
            return
        }
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (closed) return@addListener
            runCatching {
                val cameras = future.get()
                require(cameras.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) { "후면 카메라를 사용할 수 없습니다. 영상 가져오기를 사용해 주세요" }
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                val preferred = when (preferredQuality) { "FHD" -> Quality.FHD; "HD" -> Quality.HD; else -> Quality.UHD }
                val ordered = when (preferredQuality) {
                    "FHD" -> listOf(Quality.FHD, Quality.HD, Quality.SD)
                    "HD" -> listOf(Quality.HD, Quality.SD)
                    else -> listOf(Quality.UHD, Quality.FHD, Quality.HD, Quality.SD)
                }
                val recorder = Recorder.Builder().setQualitySelector(
                    QualitySelector.fromOrderedList(ordered, FallbackStrategy.lowerQualityOrHigherThan(preferred)),
                ).build()
                val video = VideoCapture.withOutput(recorder)
                video.targetRotation = previewView.display?.rotation ?: 0
                cameras.unbindAll()
                val camera = cameras.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, video)
                val supported = QualitySelector.getSupportedQualities(camera.cameraInfo)
                supportedQualities = listOf("UHD" to Quality.UHD, "FHD" to Quality.FHD, "HD" to Quality.HD).filter { it.second in supported }.map { it.first }
                provider = cameras
                this.preview = preview
                capture = video
            }.onSuccess { onResult(null, supportedQualities) }.onFailure { onResult(it.message ?: "카메라 연결 실패", emptyList()) }
        }, ContextCompat.getMainExecutor(context))
    }

    fun start(handle: CaptureHandle, onFinalized: (CaptureDraft, String?, Boolean) -> Unit) {
        check(active == null && !closed) { "이미 촬영 중이거나 카메라가 닫혔습니다" }
        val video = checkNotNull(capture) { "카메라 준비가 끝나지 않았습니다" }
        video.targetRotation = previewView?.display?.rotation ?: video.targetRotation
        var draft = handle.draft
        // Leave room on the capture volume for finalization and motion data.
        val output = FileOutputOptions.Builder(handle.video).setFileSizeLimit(writableVideoBytes(handle.directory.usableSpace)).build()
        // No microphone permission and no withAudioEnabled(): new recordings are silent.
        active = video.output.prepareRecording(context, output).start(ContextCompat.getMainExecutor(context)) { event ->
            when (event) {
                is VideoRecordEvent.Start -> draft = draft.copy(timing = CaptureTiming(
                    recordingStartedAtUtc = Instant.now().toString(),
                    recordingStartedAtMonotonicNs = SystemClock.elapsedRealtimeNanos(),
                ))
                is VideoRecordEvent.Finalize -> {
                    active?.close()
                    active = null
                    val limitReached = event.error == VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED
                    val error = if (event.hasError() && !limitReached) "촬영이 정상 완료되지 않았습니다 (오류 ${event.error})" else null
                    // A documented size-limit finalize can contain a valid clip; inspection still
                    // must pass before the source is published as ready.
                    onFinalized(draft, error, limitReached)
                }
            }
        }
    }

    fun stop() { active?.stop() }
    fun close() { closed = true; active?.stop(); provider?.unbindAll(); capture = null }
}
