package com.upphysical.capture

import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.time.Instant
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CaptureStoreTest {
    private fun draft() = CaptureDraft(
        sessionId = UUID.randomUUID().toString(), captureId = UUID.randomUUID().toString(),
        activity = Activity("strength", "squat"), cameraView = "front", source = "import",
        device = CaptureDevice(UUID.randomUUID().toString(), "test", "test"),
        createdAt = Instant.now().toString(), timing = CaptureTiming(),
    )
    private fun store() = CaptureStore(Files.createTempDirectory("capture-test").toFile())
    private fun manifest(draft: CaptureDraft, bytes: ByteArray) = draft.complete(
        VideoInfo("video.mp4", "video/mp4", bytes.size.toLong(), sha256(bytes.inputStream()),
            1500, 1920, 1080, 0, 120.0),
    )

    @Test fun `deletion survives restart and never follows links or releases a shared document`() {
        val store = store()
        val first = draft().copy(documentUri = "content://gallery/shared")
        val second = draft().copy(documentUri = first.documentUri)
        val firstHandle = store.begin(first)
        val secondHandle = store.begin(second)
        secondHandle.video.writeText("keep")
        Files.createSymbolicLink(firstHandle.directory.resolve("outside").toPath(), secondHandle.directory.toPath())
        store.stageDeletion(first.captureId)
        val restarted = CaptureStore(store.root)
        assertEquals(listOf(first.captureId), restarted.pendingDeletions())
        assertEquals(null, restarted.unreferencedDeletedDocument(first.captureId))
        assertFailsWith<IllegalArgumentException> { restarted.begin(first) }
        restarted.finishDeletion(first.captureId)
        assertEquals("keep", secondHandle.video.readText())
        restarted.stageDeletion(second.captureId)
        assertEquals(first.documentUri, restarted.unreferencedDeletedDocument(second.captureId))
        restarted.finishDeletion(second.captureId)
        assertTrue(restarted.pendingDeletions().isEmpty())
    }

    @Test fun `restart preserves interrupted original without publishing success`() {
        val store = store()
        val d = draft()
        val handle = store.begin(d)
        handle.video.writeBytes(byteArrayOf(1, 2, 3))
        val entry = CaptureStore(store.root).list().single()
        assertIs<CaptureEntry.Pending>(entry)
        assertTrue(handle.video.exists())
        assertEquals(false, store.canRecover(d.captureId))
        assertFailsWith<IllegalStateException> { store.export(d.captureId, ByteArrayOutputStream()) }
    }

    @Test fun `completed source can be recovered after restart without inventing capture time`() {
        val store = store()
        val d = draft()
        val h = store.begin(d)
        val original = byteArrayOf(4, 5, 6, 7)
        h.video.writeBytes(original)
        store.markSourceComplete(d.captureId)
        val restarted = CaptureStore(store.root)
        assertTrue(restarted.canRecover(d.captureId))
        restarted.publish(manifest(d, original))
        val entry = assertIs<CaptureEntry.Ready>(restarted.list().single())
        assertEquals(null, entry.manifest.timing.recordingStartedAtUtc)
        assertEquals(null, entry.manifest.timing.recordingStartedAtMonotonicNs)
        assertTrue(h.video.readBytes().contentEquals(original))
    }

    @Test fun `wrong hash prevents publication and retains original`() {
        val store = store()
        val d = draft()
        val h = store.begin(d)
        h.video.writeBytes(byteArrayOf(1, 2, 3))
        store.markSourceComplete(d.captureId)
        assertFailsWith<IllegalArgumentException> { store.publish(manifest(d, byteArrayOf(9, 9, 9))) }
        assertIs<CaptureEntry.Pending>(store.list().single())
        assertTrue(h.video.exists())
    }

    @Test fun `duplicate IDs cannot replace an existing original or change metadata`() {
        val store = store()
        val d = draft()
        val h = store.begin(d)
        val bytes = byteArrayOf(1, 2, 3)
        h.video.writeBytes(bytes)
        store.markSourceComplete(d.captureId)
        val m = manifest(d, bytes)
        store.publish(m)
        assertFailsWith<IllegalArgumentException> { store.begin(d) }
        assertFailsWith<IllegalArgumentException> { store.publish(m.copy(cameraView = "side")) }
        assertTrue(h.video.readBytes().contentEquals(bytes))
    }

    @Test fun `export includes exact original bytes and immutable wire manifest`() {
        val store = store()
        val d = draft()
        val h = store.begin(d)
        val bytes = ByteArray(4096) { (it % 251).toByte() }
        h.video.writeBytes(bytes)
        store.markSourceComplete(d.captureId)
        val m = manifest(d, bytes)
        store.publish(m)
        val out = ByteArrayOutputStream()
        store.export(d.captureId, out)
        val entries = mutableMapOf<String, ByteArray>()
        ZipInputStream(out.toByteArray().inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries[entry.name] = zip.readBytes()
            }
        }
        assertEquals(setOf("manifest.json", "video.mp4"), entries.keys)
        assertTrue(entries.getValue("video.mp4").contentEquals(bytes))
        assertEquals(m, CaptureJson.decodeFromString<CaptureManifest>(entries.getValue("manifest.json").decodeToString()))
    }

    @Test fun `linked document survives restart without copying or leaking its URI in exports`() {
        val root = Files.createTempDirectory("capture-link").toFile()
        val locator = "content://provider/document/personal-file-name"
        var content = byteArrayOf(3, 2, 1)
        val open = { uri: String -> assertEquals(locator, uri); content.inputStream() }
        val d = draft().copy(documentUri = locator, fileName = "video.mkv")
        val store = CaptureStore(root, open)
        val handle = store.begin(d)
        store.markSourceComplete(d.captureId)
        val ready = store.complete(d) { digest ->
            VideoInfo(d.fileName, "video/x-matroska", digest.size, digest.sha256, 1000, 640, 480, 0)
        }
        assertEquals(false, handle.video.exists())
        val restarted = CaptureStore(root, open)
        assertIs<CaptureEntry.Ready>(restarted.list().single())
        assertEquals(locator, restarted.readDraft(d.captureId).documentUri)
        val out = ByteArrayOutputStream()
        restarted.export(d.captureId, out)
        ZipInputStream(out.toByteArray().inputStream()).use { zip ->
            assertEquals("manifest.json", zip.nextEntry.name)
            val json = zip.readBytes().decodeToString()
            assertEquals(false, json.contains("content://"))
            assertEquals(ready, CaptureJson.decodeFromString<CaptureManifest>(json))
            assertEquals("video.mkv", zip.nextEntry.name)
            assertTrue(zip.readBytes().contentEquals(content))
        }
        content = byteArrayOf(1, 2, 3)
        assertFailsWith<IllegalArgumentException> { restarted.export(d.captureId, ByteArrayOutputStream()) }
    }

    @Test fun `verified duplicate discards only its own unpublished import`() {
        val store = store()
        val bytes = byteArrayOf(3, 2, 1)
        val original = draft()
        store.begin(original).video.writeBytes(bytes)
        store.markSourceComplete(original.captureId)
        val existing = manifest(original, bytes)
        store.publish(existing)
        val fresh = draft().copy(temporaryImport = true)
        val copy = store.begin(fresh).video
        copy.writeBytes(bytes)
        store.markSourceComplete(fresh.captureId)
        val result = store.complete(fresh, reusable = { existing }) { error("duplicate was published") }
        assertEquals(existing, result)
        assertEquals(false, copy.exists())
        assertEquals(original.captureId, store.list().single().id)
    }

    @Test fun `legacy manifests are still read with their original version`() {
        val store = store()
        val d = draft()
        val h = store.begin(d)
        val bytes = byteArrayOf(1, 2)
        h.video.writeBytes(bytes)
        val legacy = manifest(d, bytes).copy(schemaVersion = "1.0")
        store.markSourceComplete(d.captureId)
        store.publish(legacy)
        assertEquals(legacy, store.read(d.captureId))
    }

    @Test fun `disk budget follows free space with room for finalization`() {
        assertFailsWith<IllegalArgumentException> { writableVideoBytes(VIDEO_SPACE_RESERVE) }
        assertEquals(4L shl 30, writableVideoBytes((4L shl 30) + VIDEO_SPACE_RESERVE))
    }

    @Test fun `startup cleans unpublished gallery copies only`() {
        val store = store()
        val abandoned = store.begin(draft().copy(temporaryImport = true))
        abandoned.video.writeBytes(byteArrayOf(1, 2))
        val camera = store.begin(draft().copy(source = "camera"))
        camera.video.writeBytes(byteArrayOf(3))
        val complete = store.begin(draft().copy(temporaryImport = true))
        complete.video.writeBytes(byteArrayOf(4))
        store.markSourceComplete(complete.draft.captureId)
        store.publish(manifest(complete.draft, byteArrayOf(4)))
        val legacy = store.begin(draft())
        legacy.video.writeBytes(byteArrayOf(5))
        val restarted = CaptureStore(store.root)
        restarted.discardAbandonedImports()
        assertEquals(false, abandoned.directory.exists())
        assertTrue(camera.video.exists() && legacy.video.exists() && complete.video.exists())
        assertIs<CaptureEntry.Ready>(restarted.list().first { it.id == complete.draft.captureId })
    }

    @Test fun `forged source path id or external URI is rejected on every read`() {
        val store = store()
        val initial = draft()
        val handle = store.begin(initial)
        val record = java.io.File(handle.directory, "pending.json")
        listOf(initial.copy(fileName = "../video.mp4"), initial.copy(captureId = UUID.randomUUID().toString()),
            initial.copy(documentUri = "https://example.org/video"), initial.copy(documentUri = "file:///etc/hosts"),
            initial.copy(documentUri = "content:invalid")).forEach { forged ->
            record.writeText(CaptureJson.encodeToString(CaptureDraft.serializer(), forged))
            assertFailsWith<IllegalArgumentException> { store.readDraft(initial.captureId) }
        }
        val elsewhere = Files.createTempFile("wrong-source", ".mp4")
        Files.createSymbolicLink(handle.video.toPath(), elsewhere)
        assertFailsWith<IllegalStateException> { store.localSource(initial) }
    }

    @Test fun `wire validation rejects fake import capture clocks and noncanonical ids`() {
        val d = draft()
        val m = manifest(d, byteArrayOf(1))
        assertFailsWith<IllegalArgumentException> { m.copy(timing = CaptureTiming(recordingStartedAtUtc = Instant.now().toString())).validate() }
        assertFailsWith<IllegalArgumentException> { m.copy(sessionId = d.sessionId.uppercase()).validate() }
        assertFailsWith<IllegalArgumentException> { m.copy(captureId = "00000000-0000-0000-0000-000000000000").validate() }
        assertFailsWith<IllegalArgumentException> { m.copy(activity = Activity("가".repeat(86), "squat")).validate() }
        assertFailsWith<IllegalArgumentException> { m.copy(cameraView = "side\u0085view").validate() }
    }

    @Test fun `cleartext development exception accepts private literals but never lookalike domains`() {
        listOf("10.0.2.2", "192.168.0.34", "172.16.1.2", "127.0.0.1", "localhost").forEach { assertTrue(isPrivateUploadHost(it)) }
        listOf("10.evil.example", "192.168.example.com", "10.999.0.1", "172.32.0.1", "8.8.8.8").forEach { assertEquals(false, isPrivateUploadHost(it)) }
    }
}
