package com.upphysical.app.capture

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import com.upphysical.app.pose.FrameAccessException
import com.upphysical.app.pose.FocusedPoseDetector
import com.upphysical.app.pose.LocalVideoConversion
import com.upphysical.app.pose.MAX_TRACKED_PEOPLE
import com.upphysical.app.pose.POSE_MODEL_ASSET
import com.upphysical.app.pose.PersonTarget
import com.upphysical.app.pose.indexedPersonTargets
import com.upphysical.app.pose.motionFrame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class PersonPreview(val bitmap: Bitmap, val people: List<PersonTarget>)

internal class PersonPreviewSession(context: Context, private val request: PersonPickerRequest) : AutoCloseable {
    private val context = context.applicationContext
    private val sources = PreviewSourceCache(request.sourceUri) { transcode, onStage, hold ->
        LocalVideoConversion(this.context).withConvertedVideo(
            request.sourceUri, transcode, request.sourceHeight, request.rotationDegrees, onStage, hold,
        )
    }

    override fun close() = sources.close()

    suspend fun load(timeUs: Long, onStage: suspend (String) -> Unit): PersonPreview {
        var ownedBitmap: Bitmap? = null
        try {
            return withContext(Dispatchers.Default) {
                val image = sources.read(onStage) { source ->
                    retrieveDisplayFrame(context, source, timeUs).also { ownedBitmap = it }
                }
                detect(image, timeUs, onStage)
            }.also { ownedBitmap = null }
        } finally {
            // Includes cancellation returning from the decoder/Default dispatcher to the UI.
            ownedBitmap?.recycle()
        }
    }

    private suspend fun detect(image: Bitmap, timeUs: Long, onStage: suspend (String) -> Unit): PersonPreview {
        currentCoroutineContext().ensureActive()
        onStage("이 장면에서 사람을 찾는 중")
        val options = PoseLandmarker.PoseLandmarkerOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath(POSE_MODEL_ASSET).setDelegate(Delegate.CPU).build())
            .setRunningMode(RunningMode.IMAGE)
            .setNumPoses(MAX_TRACKED_PEOPLE)
            .setOutputSegmentationMasks(false)
            .build()
        val people = PoseLandmarker.createFromOptions(context, options).use { detector ->
            // MPImage.close() recycles its backing bitmap. Keep the displayed frame separate.
            val mpImage = BitmapImageBuilder(image.copy(Bitmap.Config.ARGB_8888, false)).build()
            try {
                val result = detector.detect(mpImage)
                val indexed = indexedPersonTargets(result, image, timeUs).sortedBy { it.value.left }
                val candidates = indexed.map { it.value }
                val duplicate = if (candidates.size == 2) verifiedPickerDuplicate(candidates,
                    indexed.map { motionFrame(result, it.index, timeUs).imageLandmarks }) { target ->
                    FocusedPoseDetector(context).use { it.observeForPicker(image, target, timeUs)?.pose?.imageLandmarks }
                } else null
                duplicate?.let(::listOf) ?: candidates
            } finally {
                mpImage.close()
            }
        }
        currentCoroutineContext().ensureActive()
        return PersonPreview(image, people)
    }
}

private fun retrieveDisplayFrame(context: Context, uri: Uri, timeUs: Long): Bitmap {
    val reader = MediaMetadataRetriever()
    try {
        reader.attachLocalVideo(context, uri)
        return reader.readDisplayFrame(timeUs, 640)
    } catch (error: CancellationException) {
        throw error
    } catch (error: SecurityException) {
        throw error
    } catch (error: RuntimeException) {
        throw FrameAccessException("미리보기 장면을 읽을 수 없습니다", error)
    } finally {
        reader.release()
    }
}

internal fun MediaMetadataRetriever.attachLocalVideo(context: Context, uri: Uri) {
    require(uri.scheme == "content" || uri.scheme == "file")
    context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { asset ->
        if (asset.declaredLength >= 0) setDataSource(asset.fileDescriptor, asset.startOffset, asset.declaredLength)
        else {
            require(asset.startOffset == 0L)
            setDataSource(asset.fileDescriptor)
        }
    } ?: throw FrameAccessException("원본을 열 수 없습니다")
}

internal fun MediaMetadataRetriever.displaySideAtMost(limit: Int): Int {
    val width = extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
    val height = extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
    return if (width != null && width > 0 && height != null && height > 0) minOf(limit, maxOf(width, height)) else limit
}

internal fun MediaMetadataRetriever.readDisplayFrame(timeUs: Long, maxSide: Int): Bitmap {
    // The platform returns a display-oriented frame at the nearest presentation timestamp.
    val frame = if (Build.VERSION.SDK_INT >= 27) {
        getScaledFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST, maxSide, maxSide)
    } else {
        getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
    } ?: throw FrameAccessException("이 장면을 읽을 수 없습니다")
    val side = maxOf(frame.width, frame.height)
    val small = if (side > maxSide) {
        Bitmap.createScaledBitmap(frame, maxOf(1, frame.width * maxSide / side), maxOf(1, frame.height * maxSide / side), true)
            .also { if (it !== frame) frame.recycle() }
    } else frame
    if (small.config == Bitmap.Config.ARGB_8888) return small
    return small.copy(Bitmap.Config.ARGB_8888, false).also { small.recycle() }
}
