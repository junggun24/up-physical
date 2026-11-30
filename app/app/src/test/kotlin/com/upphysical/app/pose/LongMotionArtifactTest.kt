package com.upphysical.app.pose

import com.upphysical.motion.MotionFrame
import com.upphysical.motion.MotionLandmark
import com.upphysical.motion.MotionPreview
import java.nio.file.Files
import java.io.File
import java.io.RandomAccessFile
import com.upphysical.motion.MotionJson
import kotlinx.serialization.encodeToString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LongMotionArtifactTest {
    private val captureId = "11111111-1111-4111-8111-111111111111"
    private fun preview(start: Long, detected: Boolean = true) = MotionPreview(
        captureId = captureId, sourceSha256 = "a".repeat(64), modelId = POSE_MODEL_ID,
        modelSha256 = POSE_MODEL_SHA256, durationUs = 90_000_000,
        frames = listOf(MotionFrame(start, if (detected) List(33) { MotionLandmark(0.0, 0.0, 0.0, 1.0) } else null)),
    )
    @Test fun `delete excludes active writers and clears all owned generations and legacy coordinates`() {
        val root = Files.createTempDirectory("motion-delete").toFile()
        val store = MotionArtifactStore(root)
        repeat(2) { store.publish(store.writer(captureId).also { it.append(preview(0)) }.finish(90_000_000)) }
        val other = java.util.UUID.randomUUID().toString()
        val keep = store.writer(other).also { it.append(preview(0).copy(captureId = other)) }.finish(90_000_000)
        store.publish(keep)
        File(root, "$captureId.json").writeText("legacy")
        val job = store.resumeWriter(captureId, MotionWork("a".repeat(64), POSE_MODEL_ID, POSE_MODEL_SHA256, MotionRange()))
        assertFailsWith<IllegalStateException> { store.delete(captureId) }
        assertTrue(store.hasFile(captureId))
        job.pause()
        store.delete(captureId)
        store.delete(captureId)
        assertFalse(store.hasFile(captureId))
        assertFalse(File(root, "$captureId.json").exists())
        assertEquals(null, store.pendingRange(captureId))
        assertEquals(listOf(keep.directory.name), File(root, "runs").list()!!.toList())
        assertTrue(store.hasFile(other))
    }

    @Test fun `long duration conversion has no thirty second cap and rejects overflow`() {
        assertEquals(90_000_000L, checkedDurationUs(90_000))
        assertEquals(3_600_000_000L, checkedDurationUs(3_600_000))
        assertFailsWith<IllegalArgumentException> { checkedDurationUs(0) }
        assertFailsWith<IllegalArgumentException> { checkedDurationUs(Long.MAX_VALUE) }
    }
    @Test fun `target checkpoint and publication survive restart but never cross a reselection`() {
        val root = Files.createTempDirectory("person-checkpoint").toFile()
        val a = PersonTarget(0, .1f, .1f, .3f, .9f, 0x990000, 0x777777)
        val b = a.copy(left = .6f, right = .8f)
        val work = MotionWork("a".repeat(64), SELECTED_POSE_MODEL_ID, POSE_MODEL_SHA256, MotionRange(), a)
        val first = MotionArtifactStore(root)
        val writer = first.resumeWriter(captureId, work)
        val sample = preview(1_000_000).copy(modelId = SELECTED_POSE_MODEL_ID)
        val lastPose = List(33) { i ->
            MotionLandmark(.2456789 + i * .00000031, .359771 + i * .00000001,
                -.05766153 + i * .00000027, .998651 + i * .000002)
        }
        val checkpoint = TrackerCheckpoint(a.copy(anchorUs = 1_000_000), ambiguous = true, lastImagePose = lastPose)
        writer.append(sample, checkpoint)
        writer.pause()
        val reopened = MotionArtifactStore(root)
        assertEquals(a, reopened.pendingTarget(captureId))
        val resumed = reopened.resumeWriter(captureId, work)
        assertEquals(checkpoint, resumed.trackerCheckpoint)
        resumed.append(preview(2_000_000, detected = false).copy(modelId = SELECTED_POSE_MODEL_ID), checkpoint)
        reopened.publish(resumed.finish(90_000_000))
        assertEquals(TrackingCoverage(1, 2), reopened.completedCoverage(captureId))
        val second = reopened.resumeWriter(captureId, work.copy(target = b))
        assertEquals(b, reopened.pendingTarget(captureId))
        assertEquals(null, second.trackerCheckpoint)
        assertEquals(null, second.resumeAfterUs)
        assertEquals(a, reopened.completedTarget(captureId))
        second.discard()
        assertEquals(a, reopened.completedTarget(captureId))
    }
    @Test fun `publication switches pointer only after a completed generation and failed work preserves previous`() {
        val store = MotionArtifactStore(Files.createTempDirectory("motion-artifact").toFile())
        val first = store.writer(captureId)
        first.append(preview(0))
        val prepared = first.finish(90_000_000)
        assertFalse(store.hasFile(captureId))
        store.publish(prepared)
        val original = store.open(captureId)!!
        assertEquals(0L, original.frameAt(0)?.timestampUs)
        val failed = store.writer(captureId)
        failed.append(preview(40_000_000, false))
        assertFailsWith<IllegalArgumentException> { failed.finish(90_000_000) }
        failed.discard()
        assertEquals(0L, store.open(captureId)!!.frameAt(0)?.timestampUs)
        assertTrue(store.hasFile(captureId))
        val next = store.writer(captureId)
        next.append(preview(40_000_000))
        val completed = next.finish(90_000_000)
        store.publish(completed)
        assertEquals(40_000_000L, store.open(captureId)!!.frameAt(40_000_000)?.timestampUs)
        assertEquals(0L, original.frameAt(0)?.timestampUs) // an already-open reader retains its generation
    }
    @Test fun `discarded unpublished generation never appears as ready`() {
        val store = MotionArtifactStore(Files.createTempDirectory("motion-discard").toFile())
        val writer = store.writer(captureId)
        writer.append(preview(0))
        val pending = writer.finish(90_000_000)
        store.discard(pending)
        assertFalse(store.hasFile(captureId))
        assertFalse(pending.directory.exists())
    }
    @Test fun `published generation cannot be removed by late discard and failed replacement preserves active`() {
        val root = Files.createTempDirectory("motion-late-discard").toFile()
        val store = MotionArtifactStore(root)
        val first = store.writer(captureId).also { it.append(preview(0)) }.finish(90_000_000)
        store.publish(first)
        store.discard(first)
        assertTrue(first.directory.isDirectory)
        val nextWriter = store.writer(captureId).also { it.append(preview(40_000_000)) }
        val next = nextWriter.finish(90_000_000)
        next.pointer.delete() // publication was interrupted before the pointer rename
        assertFailsWith<IllegalArgumentException> { store.publish(next) }
        assertEquals(0L, store.open(captureId)!!.frameAt(0)?.timestampUs)
        nextWriter.discard()
    }
    @Test fun `unsafe pointers chunk names and oversized disk indexes fail before loading`() {
        val root = Files.createTempDirectory("motion-paths").toFile()
        val store = MotionArtifactStore(root)
        val completed = store.writer(captureId).also { it.append(preview(0)) }.finish(90_000_000)
        store.publish(completed)
        val pointer = File(root, "$captureId.motion.json")
        val originalPointer = pointer.readText()
        pointer.writeText("""{"generation":"../../outside"}""")
        assertFailsWith<IllegalArgumentException> { store.open(captureId) }
        pointer.writeText(originalPointer)
        val badIndex = completed.index.copy(chunks = completed.index.chunks.map { it.copy(fileName = "../outside.json") })
        val indexFile = File(completed.directory, "index.json")
        indexFile.writeText(MotionJson.encodeToString(badIndex))
        assertFailsWith<IllegalArgumentException> { store.open(captureId) }
        RandomAccessFile(indexFile, "rw").use { it.setLength(32L * 1024 * 1024 + 1) }
        assertFailsWith<IllegalArgumentException> { store.open(captureId) }
    }
    @Test fun `writer rejects oversized chunk but accepts an observed pose beyond thirty seconds`() {
        val store = MotionArtifactStore(Files.createTempDirectory("motion-chunk-size").toFile())
        val writer = store.writer(captureId)
        val frame = preview(0).frames.single()
        val tooMany = preview(0).copy(frames = List(601) { frame.copy(timestampUs = it.toLong() * 16_667) })
        assertFailsWith<IllegalArgumentException> { writer.append(tooMany) }
        writer.append(preview(70_000_000))
        val ready = writer.finish(90_000_000)
        store.publish(ready)
        assertEquals(70_000_000L, store.open(captureId)!!.frameAt(70_000_000)?.timestampUs)
    }
    @Test fun `pruning retains current and previous completed generations`() {
        val root = Files.createTempDirectory("motion-prune").toFile()
        val store = MotionArtifactStore(root)
        repeat(3) { n ->
            val ready = store.writer(captureId).also { it.append(preview(n * 20_000_000L)) }.finish(90_000_000)
            store.publish(ready)
        }
        store.prune(captureId)
        assertEquals(2, File(root, "runs").listFiles()!!.size)
        assertEquals(40_000_000L, store.open(captureId)!!.frameAt(40_000_000)?.timestampUs)
    }


    @Test fun `a new store resumes only committed chunks of the same source model and range`() {
        val root = Files.createTempDirectory("motion-checkpoint").toFile()
        val identity = MotionWork("a".repeat(64), POSE_MODEL_ID, POSE_MODEL_SHA256, MotionRange(4_000_000, 8_000_000))
        val store = MotionArtifactStore(root)
        val original = store.writer(captureId).apply { append(preview(0)) }.finish(90_000_000)
        store.publish(original)
        val paused = store.resumeWriter(captureId, identity)
        val firstChunk = preview(0).copy(durationUs = 4_000_000)
        paused.append(firstChunk)
        assertFailsWith<IllegalStateException> { MotionArtifactStore(root).resumeWriter(captureId, identity) }
        paused.pause()
        val restarted = MotionArtifactStore(root)
        assertEquals(identity.range, restarted.pendingRange(captureId))
        assertEquals(MotionRange(), restarted.completedRange(captureId))
        val continued = restarted.resumeWriter(captureId, identity)
        assertEquals(0L, continued.resumeAfterUs)
        continued.append(firstChunk.copy(frames = listOf(MotionFrame(50_000, null))))
        val artifact = continued.finish(4_000_000)
        restarted.publish(artifact)
        assertEquals(null, restarted.pendingRange(captureId))
        assertEquals(identity.range, restarted.completedRange(captureId))
        assertEquals(2, restarted.open(captureId)!!.index.chunks.size)
    }
    @Test fun `changing the requested range or model never combines incompatible checkpoints`() {
        val root = Files.createTempDirectory("motion-restart").toFile()
        val store = MotionArtifactStore(root)
        val identity = MotionWork("a".repeat(64), POSE_MODEL_ID, POSE_MODEL_SHA256, MotionRange())
        store.resumeWriter(captureId, identity).apply { append(preview(0)); pause() }
        val otherRange = identity.copy(range = MotionRange(1_000_000, 10_000_000))
        store.resumeWriter(captureId, otherRange).apply {
            assertEquals(null, resumeAfterUs)
            append(preview(20_000))
            pause()
        }
        store.resumeWriter(captureId, otherRange.copy(sourceSha256 = "b".repeat(64))).apply {
            assertEquals(null, resumeAfterUs)
            assertFailsWith<IllegalArgumentException> { append(preview(0)) }
            discard()
        }
        assertEquals(null, store.pendingRange(captureId))
    }
    @Test fun `clip ranges reject empty bounds and starts beyond the video`() {
        assertFailsWith<IllegalArgumentException> { MotionRange(10, 10) }
        assertFailsWith<IllegalArgumentException> { MotionRange(-1) }
        assertFailsWith<IllegalArgumentException> { MotionRange(5, 15).validateFor(12) }
        assertFailsWith<IllegalArgumentException> { MotionRange(12).validateFor(12) }
        MotionRange().validateFor(12)
    }

    @Test fun `truncated pending pointer cannot block library discovery or replace published data`() {
        val root = Files.createTempDirectory("motion-corrupt-pending").toFile()
        val store = MotionArtifactStore(root)
        val completed = store.writer(captureId).apply { append(preview(0)) }.finish(90_000_000)
        store.publish(completed)
        File(root, "$captureId.pending.json").writeText("{")
        assertEquals(null, store.pendingRange(captureId))
        val work = MotionWork("a".repeat(64), POSE_MODEL_ID, POSE_MODEL_SHA256, MotionRange())
        store.resumeWriter(captureId, work).apply { assertEquals(null, resumeAfterUs); discard() }
        assertEquals(0L, store.open(captureId)!!.frameAt(0)?.timestampUs)
    }

    @Test fun `process interruption while writing never includes a partial chunk`() {
        val root = Files.createTempDirectory("motion-atomic-chunk").toFile()
        val store = MotionArtifactStore(root)
        val identity = MotionWork("a".repeat(64), POSE_MODEL_ID, POSE_MODEL_SHA256, MotionRange())
        val writer = store.resumeWriter(captureId, identity)
        writer.append(preview(1_000_000))
        File(writer.directory, ".chunk-00000001.json.writing").writeText("{")
        writer.pause()
        val next = MotionArtifactStore(root).resumeWriter(captureId, identity)
        assertEquals(1_000_000L, next.resumeAfterUs)
        next.append(preview(2_000_000))
        val pending = next.finish(90_000_000)
        // Mimic cancellation between finish on the worker and publication on Main.
        store.discard(pending)
        val finalWriter = store.resumeWriter(captureId, identity)
        assertEquals(2_000_000L, finalWriter.resumeAfterUs)
        val completed = finalWriter.finish(90_000_000)
        store.discard(pending) // delayed cleanup from the older owner is harmless
        store.publish(completed)
        assertEquals(2, store.open(captureId)!!.index.chunks.size)
    }

    @Test fun `resuming with a shorter container duration keeps earlier chunks playable`() {
        val root = Files.createTempDirectory("motion-rounded-duration").toFile()
        val store = MotionArtifactStore(root)
        val work = MotionWork("a".repeat(64), POSE_MODEL_ID, POSE_MODEL_SHA256, MotionRange())
        store.resumeWriter(captureId, work).apply { append(preview(0)); pause() }
        val resumed = store.resumeWriter(captureId, work)
        val ready = resumed.finish(89_999_998)
        store.publish(ready)
        assertEquals(0L, store.open(captureId)!!.frameAt(0)!!.timestampUs)
    }

    @Test fun `write failure does not advance durable progress or destroy earlier chunks`() {
        val root = Files.createTempDirectory("motion-write-failure").toFile()
        val store = MotionArtifactStore(root)
        val work = MotionWork("a".repeat(64), POSE_MODEL_ID, POSE_MODEL_SHA256, MotionRange())
        val writer = store.resumeWriter(captureId, work)
        writer.append(preview(0))
        val blocked = File(writer.directory, ".chunk-00000001.json.writing")
        check(blocked.mkdir())
        File(blocked, "occupied").writeText("occupied")
        assertFailsWith<java.io.IOException> { writer.append(preview(1_000_000)) }
        writer.pause()
        val resumed = store.resumeWriter(captureId, work)
        assertEquals(0L, resumed.resumeAfterUs)
        blocked.deleteRecursively()
        resumed.append(preview(1_000_000))
        store.publish(resumed.finish(90_000_000))
        assertEquals(2, store.open(captureId)!!.index.chunks.size)
    }
}
