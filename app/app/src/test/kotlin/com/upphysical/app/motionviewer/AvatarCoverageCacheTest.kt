package com.upphysical.app.motionviewer

import com.upphysical.app.pose.MotionArtifactStore
import com.upphysical.app.pose.OpenedMotionArtifact
import com.upphysical.app.pose.POSE_MODEL_ID
import com.upphysical.app.pose.POSE_MODEL_SHA256
import com.upphysical.motion.MotionFrame
import com.upphysical.motion.MotionFrameSource
import com.upphysical.motion.MotionLandmark
import com.upphysical.motion.MotionPreview
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class AvatarCoverageCacheTest {
    @Test fun reopenedGenerationReadsCountersWithoutScanningFramesAndRebuildsCorruptCache() = runBlocking {
        val root = Files.createTempDirectory("avatar-coverage-test").toFile()
        try {
            val id = UUID.randomUUID().toString()
            val store = MotionArtifactStore(root)
            val points = List(33) { MotionLandmark(0.1, 0.1, 0.1, 0.9) }
            val data = MotionPreview(captureId = id, sourceSha256 = "a".repeat(64), modelId = POSE_MODEL_ID,
                modelSha256 = POSE_MODEL_SHA256, durationUs = 1000, frames = listOf(MotionFrame(0, points)))
            store.publish(store.writer(id).also { it.append(data) }.finish(data.durationUs))
            val opened = checkNotNull(store.open(id))
            val expected = loadAvatarCoverage(opened)
            val noScan = object : MotionFrameSource by opened {
                override fun nextRecordedUs(afterUs: Long, throughUs: Long): Long? = error("Cache hit scanned frames")
            }
            val reopened = OpenedMotionArtifact(opened.generationDirectory, opened.index, noScan, opened.track)
            assertEquals(expected, loadAvatarCoverage(reopened))
            val sidecar = opened.generationDirectory.listFiles()!!.single { it.name.startsWith("avatar-coverage-") }
            sidecar.writeText("{}")
            assertEquals(expected, loadAvatarCoverage(opened))
        } finally { root.deleteRecursively() }
    }
}
