package com.upphysical.app.share

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Clock
import androidx.media3.effect.Presentation
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultDecoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExoPlayerAssetLoader
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import com.upphysical.app.pose.localMediaDataSource
import com.upphysical.app.pose.cancellableSha256
import com.upphysical.app.motionviewer.verifiedOriginal
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

internal data class ClipSourceInfo(val durationMs: Long, val hasAudio: Boolean, val displayHeight: Int)
internal data class ExportedClip(val file: File, val range: ClipRange, val durationMs: Long, val hasAudio: Boolean,
    val sourceSha256: String = "")

internal fun readClipSource(context: Context, source: Uri): ClipSourceInfo {
    require(source.scheme == "file" || source.scheme == "content") { "기기에 있는 원본 영상을 선택해 주세요." }
    val reader = MediaMetadataRetriever()
    try {
        reader.setDataSource(context, source)
        val duration = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        require(duration != null && duration > 0) { "원본 영상의 길이를 확인할 수 없어요." }
        require(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes") { "영상 트랙이 없어요." }
        val width = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
        val height = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
        require(width in 1..16_384 && height in 1..16_384) { "영상 크기를 확인할 수 없어요." }
        val rotation = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        val displayHeight = if (rotation % 180 == 0) height else width
        return ClipSourceInfo(duration, reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes", displayHeight)
    } finally { reader.release() }
}

/** Exported originals stay on the device. Only this dedicated cache directory is shareable. */
internal class LocalClipExporter(private val context: Context) {
    suspend fun export(source: Uri, range: ClipRange, includeAudio: Boolean, expectedSourceSha256: String? = null,
        onProgress: (Int?) -> Unit = {}): ExportedClip {
        val info = withContext(Dispatchers.IO) { readClipSource(context, source) }
        range.validateFor(info.durationMs)
        val sourceHash = expectedSourceSha256?.also {
            require(it.matches(Regex("[0-9a-f]{64}")) && verifiedOriginal(context, source, it)) { "원본 영상이 저장할 때와 달라졌어요. 다시 가져와 주세요." }
        } ?: withContext(Dispatchers.IO) { cancellableSha256(context, source) }
        val file = ClipFiles.allocate(context)
        var succeeded = false
        try {
            withContext(Dispatchers.Main.immediate) {
                onProgress(null)
                val clipping = MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(range.startMs).setEndPositionMs(range.endMs).build()
                val media = MediaItem.Builder().setUri(source).setClippingConfiguration(clipping).build()
                val presentation = Presentation.createForHeight(minOf(720, info.displayHeight))
                val edited = EditedMediaItem.Builder(media).setRemoveAudio(!includeAudio || !info.hasAudio)
                    .setEffects(Effects(emptyList(), listOf(presentation))).build()
                val sequence = EditedMediaItemSequence.Builder(edited).build()
                val composition = Composition.Builder(sequence)
                    .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL).build()
                // DefaultMediaSourceFactory applies MediaItem's ClippingMediaSource wrapper.
                // A raw ProgressiveMediaSource.Factory ignores that configuration and exports the full source.
                val mediaSourceFactory = DefaultMediaSourceFactory(localMediaDataSource(context, source))
                val decoder = DefaultDecoderFactory.Builder(context).setEnableDecoderFallback(true).build()
                val loader = ExoPlayerAssetLoader.Factory(context, decoder, Clock.DEFAULT, mediaSourceFactory)
                val done = CompletableDeferred<Unit>()
                val transformer = Transformer.Builder(context).setUsePlatformDiagnostics(false)
                    .setAssetLoaderFactory(loader).setVideoMimeType(MimeTypes.VIDEO_H264)
                    .setAudioMimeType(MimeTypes.AUDIO_AAC)
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) { done.complete(Unit) }
                        override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                            done.completeExceptionally(IOException("이 기기에서 짧은 영상을 만들지 못했어요.", exportException))
                        }
                    }).build()
                try {
                    transformer.start(composition, file.absolutePath)
                    withTimeout(10 * 60_000L) {
                        val progress = ProgressHolder()
                        while (withTimeoutOrNull(500) { done.await(); true } != true) {
                            ClipFiles.checkSpace(file)
                            onProgress(if (transformer.getProgress(progress) == Transformer.PROGRESS_STATE_AVAILABLE) progress.progress else null)
                        }
                    }
                } finally { transformer.cancel() }
            }
            check(verifiedOriginal(context, source, sourceHash)) { "영상을 만드는 동안 원본이 변경됐어요. 다시 가져와 주세요." }
            val result = withContext(Dispatchers.IO) { verifyExport(file, range, includeAudio && info.hasAudio).copy(sourceSha256 = sourceHash) }
            succeeded = true
            return result
        } finally { if (!succeeded) file.delete() }
    }
}

/** Do not report completion based only on a callback: inspect the actual completed MP4 tracks. */
private fun verifyExport(file: File, range: ClipRange, expectedAudio: Boolean): ExportedClip {
    check(file.length() in 1..ClipFiles.MAX_OUTPUT_BYTES) { "완성된 영상 파일이 없거나 크기 한도를 넘었어요." }
    val extractor = MediaExtractor()
    try {
        extractor.setDataSource(file.absolutePath)
        val formats = (0 until extractor.trackCount).map(extractor::getTrackFormat)
        val video = formats.singleOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
        checkNotNull(video) { "완성된 파일의 영상 트랙을 확인할 수 없어요." }
        check(video.getString(MediaFormat.KEY_MIME) == MimeTypes.VIDEO_H264) { "공유용 H.264 영상으로 만들지 못했어요." }
        val durationMs = video.getLong(MediaFormat.KEY_DURATION) / 1_000L
        check(kotlin.math.abs(durationMs - range.durationMs) <= 1_000L) {
            // Diagnostic evidence from the actual encoded file; never alter metadata or widen the gate.
            extractor.selectTrack(formats.indexOf(video))
            var firstUs: Long? = null
            var lastUs: Long? = null
            var samples = 0
            while (extractor.sampleTrackIndex >= 0 && samples < 100_000) {
                val us = extractor.sampleTime
                if (firstUs == null) firstUs = us
                lastUs = us
                samples++
                if (!extractor.advance()) break
            }
            "완성된 영상의 구간 길이가 선택과 달라요. requested=${range.startMs}..${range.endMs}ms actualTrack=${durationMs}ms samples=$samples firstPTS=${firstUs}us lastPTS=${lastUs}us formats=$formats"
        }
        val hasAudio = formats.any { it.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
        check(hasAudio == expectedAudio) { "선택한 소리 설정과 완성된 파일이 달라요." }
        return ExportedClip(file, range, durationMs, hasAudio)
    } finally { extractor.release() }
}

internal object ClipFiles {
    const val MAX_OUTPUT_BYTES = 256L * 1024 * 1024
    private const val SPACE_RESERVE = 64L * 1024 * 1024
    private const val RETAIN_MS = 24L * 60 * 60 * 1_000
    fun directory(context: Context) = File(context.cacheDir, "share-clips")
    fun allocate(context: Context): File {
        val directory = directory(context)
        check(directory.isDirectory || directory.mkdirs()) { "공유용 저장 공간을 열 수 없어요." }
        val cutoff = System.currentTimeMillis() - RETAIN_MS
        directory.listFiles()?.filter { it.isFile && it.lastModified() < cutoff }?.forEach { it.delete() }
        check(directory.usableSpace >= SPACE_RESERVE) { "기기의 여유 공간을 확보해 주세요." }
        return File.createTempFile("clip-", ".mp4", directory)
    }
    fun checkSpace(file: File) {
        check(file.length() <= MAX_OUTPUT_BYTES && file.parentFile!!.usableSpace >= SPACE_RESERVE) {
            "기기 저장 공간 또는 256MB 출력 한도를 넘었어요. 더 짧은 구간을 선택해 주세요."
        }
    }
}
