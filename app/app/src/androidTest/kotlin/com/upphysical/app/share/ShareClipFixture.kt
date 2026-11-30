package com.upphysical.app.share

import android.content.Context
import android.app.Instrumentation
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException

/** Real Android codec fixture. Compilation does not establish a device pass. */
internal suspend fun verifyShareClipFixture(test: Instrumentation): String {
    val testContext = test.context
    val context = test.targetContext
    val source = File.createTempFile("sns-original-", ".mp4", context.cacheDir)
    val outputs = mutableListOf<File>()
    try {
        testContext.assets.open("share-clip-rgb-audio.mp4").use { input -> source.outputStream().use(input::copyTo) }
        val original = hash(source)
        val range = ClipRange(1_000, 2_000) // Only the green second; first second is red, third is blue.
        val exporter = LocalClipExporter(context)
        val silent = exporter.export(Uri.fromFile(source), range, false)
        outputs += silent.file
        check(!silent.hasAudio && silent.durationMs in 900..1_100)
        val silentFrames = videoSamples(silent.file)
        check(silentFrames.size == 30 && silentFrames.min() in 0L..1_000L && silentFrames.max() in 965_000L..968_000L) {
            "Selected one-second clip must contain exactly 30 source frames, observed=${silentFrames.size} minPTS=${silentFrames.minOrNull()} maxPTS=${silentFrames.maxOrNull()}"
        }
        val reader = MediaMetadataRetriever()
        try {
            reader.setDataSource(silent.file.absolutePath)
            val bitmap = checkNotNull(reader.getFrameAtTime(200_000, MediaMetadataRetriever.OPTION_CLOSEST))
            try {
                val pixel = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
                check(Color.green(pixel) > Color.red(pixel) + 50 && Color.green(pixel) > Color.blue(pixel) + 50) {
                    "Export did not start in the selected green source second"
                }
            } finally { bitmap.recycle() }
        } finally { reader.release() }
        val audible = exporter.export(Uri.fromFile(source), range, true)
        outputs += audible.file
        check(audible.hasAudio && audible.durationMs in 900..1_100)
        val audibleFrames = videoSamples(audible.file)
        check(audibleFrames.size == 30 && audibleFrames.min() in 0L..1_000L && audibleFrames.max() in 965_000L..968_000L)
        val audioSamples = mediaSamples(audible.file, "audio/")
        check(audioSamples.size > 1 && audioSamples.max() - audioSamples.min() in 900_000L..1_100_000L) { "Retained audio does not cover the selected second" }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.share-clips", silent.file)
        check(uri.scheme == "content")
        context.contentResolver.openInputStream(uri)!!.use { check(it.read() >= 0) }
        check(runCatching { FileProvider.getUriForFile(context, "${context.packageName}.share-clips", source) }.isFailure) {
            "FileProvider must not expose originals or the general cache directory"
        }
        val before = ClipFiles.directory(context).listFiles().orEmpty().map { it.name }.toSet()
        var cancelled = false
        try {
            exporter.export(Uri.fromFile(source), range, false) { throw CancellationException("fixture cancellation after allocation") }
        } catch (_: CancellationException) { cancelled = true }
        check(cancelled)
        check(ClipFiles.directory(context).listFiles().orEmpty().map { it.name }.toSet() == before) {
            "Cancelled export retained an unfinished MP4"
        }
        check(hash(source) == original) { "Original video bytes changed" }
        val preview = verifyShareClipPreviewReplacement(test, Uri.fromFile(source), Uri.fromFile(silent.file))
        return "PASS silent=${silent.durationMs}ms/${silentFrames.size}frames audio=${audible.durationMs}ms/${audibleFrames.size}frames audioSamples=${audioSamples.size} videoPTS=${silentFrames.min()}..${silentFrames.max()}us green-frame=verified originalSHA=$original cancelled-output=deleted provider=clip-only preview=[$preview]"
    } finally {
        outputs.forEach { it.delete() }
        source.delete()
    }
}

private fun hash(file: File): String = MessageDigest.getInstance("SHA-256")
    .digest(file.readBytes()).joinToString("") { "%02x".format(it.toInt() and 255) }

private fun videoSamples(file: File) = mediaSamples(file, "video/")

private fun mediaSamples(file: File, kind: String): List<Long> {
    val extractor = MediaExtractor()
    try {
        extractor.setDataSource(file.absolutePath)
        val track = (0 until extractor.trackCount).single { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith(kind) == true }
        extractor.selectTrack(track)
        return buildList {
            while (extractor.sampleTrackIndex >= 0) {
                check(size < 10_000)
                add(extractor.sampleTime)
                if (!extractor.advance()) break
            }
        }
    } finally { extractor.release() }
}
