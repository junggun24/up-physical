package com.upphysical.app.capture

import com.upphysical.capture.Activity
import com.upphysical.capture.CaptureDevice
import com.upphysical.capture.CaptureDraft
import com.upphysical.capture.CaptureEntry
import com.upphysical.capture.CaptureStore
import com.upphysical.capture.VideoInfo
import java.nio.file.Files
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BundledSampleTest {
    @Test fun failedCopyIsRetryableAndPublishedSampleIsReusedWithoutReopeningAsset() {
        val root = Files.createTempDirectory("bundled-sample").toFile()
        try {
            val store = CaptureStore(root.resolve("captures"))
            val draft = CaptureDraft(UUID.randomUUID().toString(), UUID.randomUUID().toString(), Activity("샘플", "전신 동작"),
                "미지정", "import", CaptureDevice(UUID.randomUUID().toString(), "test", "test"), Instant.EPOCH.toString())
            val bytes = byteArrayOf(1, 2, 3)
            val unrelated = root.resolve("other-video").apply { mkdir() }
            val otherBytes = unrelated.resolve("video.mp4").apply { writeBytes(bytes) }
            val interrupted = store.root.resolve(".bundled-sample-staging").apply { mkdir() }
            Files.createSymbolicLink(interrupted.resolve("link").toPath(), unrelated.toPath())
            var opened = 0
            fun install(limit: Long) = installBundledSample(store, draft, limit, { opened++; bytes.inputStream() }) { _, fingerprint ->
                VideoInfo("video.mp4", "video/mp4", fingerprint.size, fingerprint.sha256, 10_000, 480, 640, 0)
            }
            assertFailsWith<IllegalArgumentException> { install(1) }
            assertTrue(store.list().isEmpty())
            assertTrue(otherBytes.exists(), "Cleaning staging must never follow links to other videos")
            val published = install(10)
            assertEquals(published, install(10))
            assertEquals(2, opened)
            assertEquals(listOf(draft.captureId), store.list().filterIsInstance<CaptureEntry.Ready>().map { it.id })
            assertTrue(store.video(draft.captureId).readBytes().contentEquals(bytes))
        } finally { root.deleteRecursively() }
    }
}
