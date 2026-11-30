package com.upphysical.app.tennis

import android.content.Context
import android.graphics.Bitmap
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import com.upphysical.motion.MotionLandmark

/** Inspect the selected athlete's hands, retaining only observations in original image coordinates. */
internal class TennisEquipmentDetector(context: Context, scoreThreshold: Float = .28f) : AutoCloseable {
    private val detector = ObjectDetector.createFromOptions(context.applicationContext,
        ObjectDetector.ObjectDetectorOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath("models/efficientdet_lite0_int8.tflite").build())
            .setCategoryAllowlist(listOf("tennis racket","sports ball"))
            .setScoreThreshold(scoreThreshold)
            .build())

    fun detect(bitmap: Bitmap, imageLandmarks: List<MotionLandmark>?): TennisEquipment {
        val search = TennisSearch.from(bitmap.width, bitmap.height, imageLandmarks)
            ?: return TennisEquipment(null, null, null)
        val crop = Bitmap.createBitmap(bitmap, search.x, search.y, search.side, search.side)
        // MPImage takes ownership of its bitmap. Never release an input owned by the caller.
        val owned = if (crop === bitmap) bitmap.copy(Bitmap.Config.ARGB_8888, false) else crop
        return detectRegion(owned, search, bitmap.width, bitmap.height)
    }

    /** Takes ownership of a display-oriented crop whose geometry is in full source pixels. */
    fun detectRegion(owned: Bitmap, search: TennisSearch, width: Int, height: Int): TennisEquipment {
        val candidates = readRegionCandidates(owned, search, width, height)
        return search.select(candidates.rackets, candidates.balls)
    }

    /** Model results before identity, size and grip geometry gates. Consumes [owned]. */
    fun readRegionCandidates(owned: Bitmap, search: TennisSearch, width: Int, height: Int): EquipmentCandidates {
        val scale = search.side.toFloat() / owned.width
        val image = BitmapImageBuilder(owned).build()
        try {
            val rackets = mutableListOf<EquipmentBox>()
            val balls = mutableListOf<EquipmentBox>()
            for (detection in detector.detect(image).detections()) {
                val category = detection.categories().firstOrNull() ?: continue
                val rect = detection.boundingBox()
                fun x(px: Float) = (search.x + (px*scale).coerceIn(0f, search.side.toFloat())) / width
                fun y(px: Float) = (search.y + (px*scale).coerceIn(0f, search.side.toFloat())) / height
                val box = EquipmentBox(x(rect.left), y(rect.top), x(rect.right), y(rect.bottom), category.score())
                if (!(box.left < box.right && box.top < box.bottom)) continue
                when (category.categoryName()) {
                    "tennis racket" -> rackets.add(box)
                    "sports ball" -> balls.add(box)
                }
            }
            return EquipmentCandidates(rackets, balls)
        } finally {
            image.close()
        }
    }

    override fun close() = detector.close()
}

internal data class EquipmentCandidates(val rackets: List<EquipmentBox>, val balls: List<EquipmentBox>)
