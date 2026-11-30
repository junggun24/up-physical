package com.upphysical.app.pose

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Clock
import androidx.media3.effect.Presentation
import androidx.media3.exoplayer.source.ProgressiveMediaSource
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
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Converts the video track in private cache; the original stays with its provider. */
internal class LocalVideoConversion(private val context: Context) {
    companion object {
        // Every allocator sweeps first. Later service starts must preserve live picker and analysis files.
        private var swept = false

        @Synchronized fun cleanInterrupted(context: Context) {
            if (swept) return
            // Private dedicated directory. A killed process cannot execute its finally block.
            File(context.cacheDir, "motion-conversion").listFiles()?.filter { it.isFile }?.forEach { it.delete() }
            swept = true
        }

        private fun temporaryOutput(context: Context): File {
            cleanInterrupted(context)
            val dir = File(context.cacheDir, "motion-conversion")
            check(dir.isDirectory || dir.mkdirs() || dir.isDirectory) { "변환용 저장공간을 열 수 없습니다" }
            checkAvailable(dir)
            return File.createTempFile("track-", ".mp4", dir)
        }

        private fun checkAvailable(dir: File) {
            if (dir.usableSpace < 64L * 1024 * 1024) {
                throw IOException("기기의 변환용 여유 공간이 부족합니다. 공간을 확보하고 다시 시도해 주세요")
            }
        }
    }

    suspend fun <T> withConvertedVideo(source: Uri, transcode: Boolean, height: Int, rotationHint: Int = 0,
        onStage: suspend (String) -> Unit, read: suspend (Uri) -> T): T {
        require(source.scheme == "file" || source.scheme == "content")
        val label = if (transcode) "폰에서 분석용 SDR 영상 변환 중" else "폰에서 영상 트랙을 MP4로 옮기는 중"
        onStage(label)
        val file = temporaryOutput(context)
        try {
            if (!transcode) {
                remux(source, file, rotationHint)
                return read(Uri.fromFile(file))
            }
            withContext(Dispatchers.Main.immediate) {
                val item = EditedMediaItem.Builder(MediaItem.fromUri(source)).setRemoveAudio(true)
                val progressive = ProgressiveMediaSource.Factory(localMediaDataSource(context, source))
                val decoder = DefaultDecoderFactory.Builder(context).setEnableDecoderFallback(true).build()
                val loader = ExoPlayerAssetLoader.Factory(context, decoder, Clock.DEFAULT, progressive)
                val builder = Transformer.Builder(context).setUsePlatformDiagnostics(false)
                    .setAssetLoaderFactory(loader).setVideoMimeType(MimeTypes.VIDEO_H264)
                // Leave timestamps and frame rate alone. Reduce encoder load on 4K/8K inputs.
                if (height > 720) {
                    item.setEffects(Effects(emptyList(), listOf(Presentation.createForHeight(720))))
                }
                val sequence = EditedMediaItemSequence.Builder(item.build()).build()
                val composition = Composition.Builder(sequence)
                    .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL).build()
                val done = CompletableDeferred<Unit>()
                val transformer = builder.addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        done.complete(Unit)
                    }
                    override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                        done.completeExceptionally(FrameAccessException("기기가 영상 호환 변환을 완료하지 못했습니다", exportException))
                    }
                }).build()
                try {
                    transformer.start(composition, file.absolutePath)
                    val progress = ProgressHolder()
                    while (withTimeoutOrNull(1_000) { done.await(); true } != true) {
                        checkAvailable(file.parentFile!!)
                        if (transformer.getProgress(progress) == Transformer.PROGRESS_STATE_AVAILABLE) {
                            onStage("$label ${progress.progress}%")
                        }
                    }
                } finally {
                    transformer.cancel()
                }
            }
            return read(Uri.fromFile(file))
        } finally {
            file.delete()
        }
    }

    /** Copies compressed video packets and original PTS. No decoder or encoder runs here. */
    private suspend fun remux(source: Uri, output: File, rotationHint: Int) {
        val extractor = try { openLocalCompatExtractor(context, source) }
            catch (e: IOException) { throw ContainerAccessException(e) }
        try {
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: throw ContainerAccessException()
            val format = extractor.getTrackFormat(track)
            extractor.selectTrack(track)
            val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                val rotation = format.integerOrNull(MediaFormat.KEY_ROTATION) ?: rotationHint
                muxer.setOrientationHint(rotation)
                val target = muxer.addTrack(format)
                muxer.start()
                var buffer = ByteBuffer.allocateDirect(64 * 1024)
                val info = MediaCodec.BufferInfo()
                var packets = 0L
                while (extractor.sampleTrackIndex >= 0) {
                    currentCoroutineContext().ensureActive()
                    if (packets % 32 == 0L) checkAvailable(output.parentFile!!)
                    val size = extractor.sampleSize
                    if (size !in 1L..(64L * 1024 * 1024)) throw FrameAccessException("압축 프레임을 옮길 수 없습니다")
                    if (buffer.capacity() < size) buffer = ByteBuffer.allocateDirect(size.toInt())
                    buffer.clear()
                    val bytes = extractor.readSampleData(buffer, 0)
                    if (bytes.toLong() != size) throw FrameAccessException("압축 프레임이 불완전합니다")
                    val flags = extractor.sampleFlags
                    if ((flags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0) throw FrameAccessException("보호된 영상입니다")
                    val key = (flags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                    info.set(0, bytes, extractor.sampleTime, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                    muxer.writeSampleData(target, buffer, info)
                    packets++
                    extractor.advance()
                }
                if (packets == 0L) throw FrameAccessException("압축 프레임을 읽을 수 없습니다")
                muxer.stop()
            } finally { muxer.release() }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: IllegalStateException) {
            throw ContainerAccessException(e)
        } catch (e: IllegalArgumentException) {
            throw ContainerAccessException(e)
        } finally { extractor.release() }
    }
}
