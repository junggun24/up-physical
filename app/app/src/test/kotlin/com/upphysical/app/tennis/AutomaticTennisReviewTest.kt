package com.upphysical.app.tennis

import com.upphysical.app.pose.MotionArtifactStore
import com.upphysical.app.pose.POSE_MODEL_ID
import com.upphysical.app.pose.POSE_MODEL_SHA256
import com.upphysical.motion.MotionFrame
import com.upphysical.motion.MotionJson
import com.upphysical.motion.MotionPreview
import java.io.File
import java.nio.file.Files
import com.upphysical.motion.MotionFrameSource
import com.upphysical.motion.MotionLandmark
import kotlin.test.*

class AutomaticTennisReviewTest {
    // A single measured forehand away from the start of the clip; camera/body translation is irrelevant.
    private fun source(stroke: Boolean): MotionFrameSource = object : MotionFrameSource {
        override val durationUs = 4_000_000L
        override fun nextRecordedUs(afterUs: Long, throughUs: Long): Long? {
            val next = if (afterUs < 0) 0L else (afterUs / 20_000 + 1) * 20_000
            return next.takeIf { it <= throughUs && it <= durationUs }
        }
        override fun frameAt(positionUs: Long): MotionFrame {
            val x = if (stroke) ((positionUs-2_000_000)/200_000.0).coerceIn(-.6,.6) else 0.0
            val body = List(33) { i -> MotionLandmark(if (i==16) x else 0.0,
                if (i==16) -.5 else 0.0, 0.0, .99) }
            return MotionFrame(positionUs, body, body)
        }
    }

    @Test fun ranksMeasuredSwingWithoutPresetTimeAndSkipsStillClip() {
        val peaks = automaticSwingCenters(source(true))
        assertTrue(peaks.first() in 1_850_000..2_150_000)
        assertTrue(peaks.size <= 4)
        assertTrue(automaticSwingCenters(source(false)).isEmpty())
    }

    @Test fun persistsNegativeReviewAndRejectsMismatchedOrCorruptScene() {
        val directory = Files.createTempDirectory("tennis-cache").toFile()
        try {
            val id = "11111111-1111-4111-8111-111111111111"
            val motion = MotionArtifactStore(directory)
            val frames = listOf(source(true).frameAt(0)!!)
            val preview = MotionPreview(captureId = id, sourceSha256 = "a".repeat(64), modelId = POSE_MODEL_ID,
                modelSha256 = POSE_MODEL_SHA256, durationUs = 4_000_000L, frames = frames)
            motion.publish(motion.writer(id).also { it.append(preview) }.finish(preview.durationUs))
            val artifact = motion.open(id)!!
            val sidecar = File(artifact.generationDirectory, "tennis-review-v1.json")
            val review = SavedTennisReview(artifact.generationDirectory.name, preview.sourceSha256, 0L, 1, null)
            fun write(value: SavedTennisReview) {
                sidecar.writeText(MotionJson.encodeToString(SavedTennisReview.serializer(), value))
            }
            write(review)
            assertEquals(review, cachedTennisReview(MotionArtifactStore(directory).open(id)!!))
            write(review.copy(sourceSha256 = "b".repeat(64)))
            assertNull(cachedTennisReview(artifact))
            write(review.copy(generation = "old-run"))
            assertNull(cachedTennisReview(artifact))
            val corrupt = SavedEquipmentFrame(0, TennisEquipment(null, null, 110))
            write(review.copy(scene = SavedTennisScene(0, listOf(corrupt), null)))
            assertNull(cachedTennisReview(artifact))
            sidecar.writeText("partial")
            assertNull(cachedTennisReview(artifact))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun explicitlyUnrelatedSportsSkipEquipment() {
        assertTrue(isTennisActivity("테니스"))
        assertTrue(isTennisActivity("Tennis"))
        assertTrue(isTennisActivity("일반운동"))
        assertTrue(isTennisActivity("미지정"))
        assertFalse(isTennisActivity("스쿼트"))
        assertFalse(isTennisActivity("table tennis"))
    }
}
