package com.upphysical.app.pose

import com.upphysical.capture.requireUuid
import com.upphysical.motion.ChunkedMotionTimeline
import com.upphysical.motion.MAX_MOTION_CHUNK_FRAMES
import com.upphysical.motion.MotionChunkInfo
import com.upphysical.motion.MotionFrameSource
import com.upphysical.motion.MotionJson
import com.upphysical.motion.MotionPreview
import com.upphysical.motion.MotionRecordingIndex
import com.upphysical.motion.validate
import java.io.File
import com.upphysical.capture.deletePrivateTree
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.channels.OverlappingFileLockException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

private const val MAX_MOTION_JSON_BYTES = 32L * 1024 * 1024
private const val DISK_HEADROOM_BYTES = 16L * 1024 * 1024
/** Original decoded timeline, in microseconds. Output frames start on the selected clip's clock. */
@Serializable data class MotionRange(val startUs: Long = 0, val endUs: Long? = null) {
    init { require(startUs >= 0 && (endUs == null || endUs > startUs)) { "분석 구간의 시작·종료 시각을 확인해 주세요" } }
    fun validateFor(durationUs: Long) {
        require(startUs < durationUs && (endUs == null || endUs <= durationUs)) { "분석 구간이 영상 길이를 벗어났습니다" }
    }
}

@Serializable internal data class MotionWork(val sourceSha256: String, val modelId: String, val modelSha256: String, val range: MotionRange, val target: PersonTarget? = null)
@Serializable data class TrackingCoverage(val observed: Long, val total: Long) {
    init { require(total > 0 && observed in 0..total) }
}
@Serializable private data class MotionPointer(
    val generation: String, val range: MotionRange = MotionRange(), val target: PersonTarget? = null,
    val coverage: TrackingCoverage? = null,
)
@Serializable private data class PendingMotion(val generation: String, val work: MotionWork)

internal data class PreparedMotionArtifact(val captureId: String, val directory: File, val pointer: File, val index: MotionRecordingIndex, val lease: FileChannel? = null)
internal class OpenedMotionArtifact(val generationDirectory: File, val index: MotionRecordingIndex, private val source: MotionFrameSource, val track: TransferTrack) : MotionFrameSource by source

/** Fixed-size chunk files plus an immutable generation. Only the small pointer is replaced. */
internal class MotionArtifactStore(private val root: File) {
    private val runs get() = File(root, "runs")
    fun hasFile(captureId: String): Boolean = pointerFile(captureId).isFile
    fun completedRange(captureId: String): MotionRange = publishedPointer(captureId)?.range ?: MotionRange()
    fun pendingRange(captureId: String): MotionRange? = runCatching { pending(captureId)?.work?.range }.getOrNull()

    fun completedTarget(captureId: String): PersonTarget? = publishedPointer(captureId)?.target
    fun completedCoverage(captureId: String): TrackingCoverage? = publishedPointer(captureId)?.coverage
    fun pendingTarget(captureId: String): PersonTarget? = pending(captureId)?.work?.target

    private fun pendingFile(id: String): File { requireUuid(id); return File(root, "$id.pending.json") }

    private fun pending(id: String): PendingMotion? {
        val file = pendingFile(id)
        if (!file.isFile) return null
        if (file.canonicalFile.parentFile != root.canonicalFile || file.length() !in 1..4096) return null
        val state = try {
            MotionJson.decodeFromString<PendingMotion>(file.readText())
        } catch (_: IllegalArgumentException) { return null }
        catch (_: java.io.FileNotFoundException) { return null } // publication removed the marker
        if (!validGeneration(state.generation) || !state.generation.startsWith("$id-")) return null
        if (publishedPointer(id)?.generation == state.generation) return null
        return state
    }

    /** A kernel-held lock excludes overlapping processes and is automatically released on process death. */
    fun resumeWriter(captureId: String, work: MotionWork, checkActive: () -> Unit = {}): Writer {
        requireUuid(captureId)
        check(root.isDirectory || root.mkdirs())
        val lockFile = RandomAccessFile(File(root, "$captureId.lock"), "rw")
        try {
            val lock = try { lockFile.channel.tryLock() } catch (_: OverlappingFileLockException) { null }
            checkNotNull(lock) { "이 영상의 다른 3D 작업이 진행 중입니다" }
            val old = pending(captureId)
            if (old != null && old.work == work) {
                val existing = File(runs, old.generation)
                require(existing.canonicalFile.parentFile == runs.canonicalFile)
                if (existing.isDirectory) {
                    val writer = Writer(captureId, existing, work, lockFile.channel)
                    try {
                        writer.restoreChunks(checkActive)
                        return writer
                    } catch (_: IllegalArgumentException) {
                        // A malformed checkpoint is never joined to fresh output. Rebuild in a new generation.
                    }
                }
            }
            val writer = newWriter(captureId, work, lockFile.channel)
            val state = PendingMotion(writer.directory.name, work)
            writeMotionJson(pendingFile(captureId), MotionJson.encodeToString(state))
            if (old != null) {
                val directory = File(runs, old.generation)
                if (directory.canonicalFile.parentFile == runs.canonicalFile) {
                    File(root, ".${old.generation}.tmp").delete()
                    directory.deleteRecursively()
                }
            }
            return writer
        } catch (failure: Throwable) {
            lockFile.close()
            throw failure
        }
    }

    fun writer(captureId: String): Writer = newWriter(captureId, null, null)

    private fun newWriter(captureId: String, work: MotionWork?, lease: FileChannel?): Writer {
        requireUuid(captureId)
        check(runs.isDirectory || runs.mkdirs()) { "3D 결과 저장 폴더를 만들 수 없습니다" }
        val directory = File(runs, "$captureId-${UUID.randomUUID()}")
        check(directory.mkdir()) { "3D 작업 폴더를 만들 수 없습니다" }
        return Writer(captureId, directory, work, lease)
    }

    private fun publishedPointer(captureId: String): MotionPointer? {
        val pointerFile = pointerFile(captureId)
        if (!pointerFile.isFile) return null
        require(pointerFile.canonicalFile.parentFile == root.canonicalFile) { "3D 저장 위치 경로가 올바르지 않습니다" }
        require(pointerFile.length() in 1..4096) { "3D 저장 위치 정보가 손상되었습니다" }
        val pointer = MotionJson.decodeFromString<MotionPointer>(pointerFile.readText())
        require(pointer.generation.startsWith("$captureId-") && validGeneration(pointer.generation)) { "3D 저장 위치가 올바르지 않습니다" }
        return pointer
    }

    fun open(captureId: String): OpenedMotionArtifact? {
        val pointer = publishedPointer(captureId) ?: return null
        val directory = File(runs, pointer.generation)
        require(directory.canonicalFile.parentFile == runs.canonicalFile) { "3D 저장 경로가 올바르지 않습니다" }
        val indexFile = File(directory, "index.json")
        require(indexFile.canonicalFile.parentFile == directory.canonicalFile) { "3D 색인 경로가 올바르지 않습니다" }
        val index = MotionJson.decodeFromString<MotionRecordingIndex>(boundedJson(indexFile)).also { it.validate() }
        require(index.captureId == captureId) { "3D 촬영 ID가 일치하지 않습니다" }
        val loadChunk: (MotionChunkInfo) -> MotionPreview = { info ->
            val chunkFile = File(directory, info.fileName)
            require(chunkFile.canonicalFile.parentFile == directory.canonicalFile) { "3D 조각 경로가 올바르지 않습니다" }
            MotionJson.decodeFromString<MotionPreview>(boundedJson(chunkFile))
        }
        val track = TransferTrack(index) { ordinal -> loadChunk(index.chunks[ordinal]) }
        return OpenedMotionArtifact(directory, index, ChunkedMotionTimeline(index, loadChunk), track)
    }

    /** Called only after UI job ownership/cancellation check. No whole-result read or rewrite. */
    fun publish(prepared: PreparedMotionArtifact) {
        requireOwned(prepared)
        check(prepared.lease?.isOpen != false) { "이미 종료된 3D 작업입니다" }
        require(prepared.pointer.isFile && File(prepared.directory, "index.json").isFile)
        Files.move(prepared.pointer.toPath(), pointerFile(prepared.captureId).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        if (prepared.lease != null) {
            // Pointer is already durable. A crash before removing the pending marker is harmless.
            pendingFile(prepared.captureId).delete()
            prepared.lease.close()
        }
    }

    fun discard(prepared: PreparedMotionArtifact) {
        requireOwned(prepared)
        // A missing temporary pointer may already have been atomically published. Never remove its generation.
        if (prepared.lease != null) {
            if (!prepared.lease.isOpen) return
            // Cancellation returning to Main. Keep immutable chunks and release their ownership.
            try { prepared.pointer.delete() } finally { prepared.lease.close() }
        } else if (prepared.pointer.isFile) {
            prepared.pointer.delete()
            prepared.directory.deleteRecursively()
        }
    }

    /** Keep the active generation and one previous completed generation; unfinished work is owned by its job. */
    fun prune(captureId: String) {
        val pointer = pointerFile(captureId)
        if (!pointer.isFile || pointer.length() !in 1..4096) return
        val active = MotionJson.decodeFromString<MotionPointer>(pointer.readText()).generation
        if (!active.startsWith("$captureId-") || !validGeneration(active)) return
        val pendingGeneration = pending(captureId)?.generation
        val previous = runs.listFiles().orEmpty().filter {
            it.name != active && it.name != pendingGeneration && it.name.startsWith("$captureId-") && validGeneration(it.name) && File(it, "index.json").isFile
        }.sortedByDescending { File(it, "index.json").lastModified() }
        previous.drop(1).forEach { if (it.canonicalFile.parentFile == runs.canonicalFile) it.deleteRecursively() }
    }

    /** Delete only this capture's immutable generations; keep the lock inode stable across retries. */
    fun delete(captureId: String, beforeDelete: () -> Unit = {}) {
        requireUuid(captureId)
        check(root.isDirectory || root.mkdirs())
        RandomAccessFile(File(root, "$captureId.lock"), "rw").use { file ->
            val lock = try { file.channel.tryLock() } catch (_: OverlappingFileLockException) { null }
            checkNotNull(lock) { "이 영상의 3D 작업이 진행 중입니다" }
            beforeDelete()
            check(!Files.isSymbolicLink(runs.toPath()))
            if (runs.exists()) checkNotNull(runs.listFiles()).filter {
                it.name.startsWith("$captureId-") && validGeneration(it.name)
            }.forEach(::deletePrivateTree)
            val pointers = setOf("$captureId.json", "$captureId.pending.json", "$captureId.motion.json")
            checkNotNull(root.listFiles()).forEach { candidate ->
                // A killed atomic write can leave an extra staging layer, e.g. ..<generation>.tmp.writing.
                val name = if (candidate.name.startsWith(".") && candidate.name.endsWith(".writing"))
                    candidate.name.removePrefix(".").removeSuffix(".writing") else candidate.name
                val generation = name.removePrefix(".").removeSuffix(".tmp")
                if (name in pointers || (name == ".$generation.tmp" && generation.startsWith("$captureId-") && validGeneration(generation))) {
                    deletePrivateTree(candidate)
                }
            }
        }
    }

    private fun pointerFile(captureId: String): File { requireUuid(captureId); return File(root, "$captureId.motion.json") }
    private fun validGeneration(name: String): Boolean = name.matches(Regex("[0-9a-f-]{36}-[0-9a-f-]{36}")) &&
        runCatching { requireUuid(name.take(36)); requireUuid(name.takeLast(36)) }.isSuccess
    private fun requireOwned(prepared: PreparedMotionArtifact) {
        requireUuid(prepared.captureId)
        require(prepared.directory.canonicalFile.parentFile == runs.canonicalFile && prepared.directory.name.startsWith("${prepared.captureId}-") && validGeneration(prepared.directory.name))
        require(prepared.pointer.canonicalFile.parentFile == root.canonicalFile && prepared.pointer.name == ".${prepared.directory.name}.tmp")
    }

    inner class Writer internal constructor(private val captureId: String, internal val directory: File, private val work: MotionWork?, private val lease: FileChannel?) {
        private val chunks = mutableListOf<MotionChunkInfo>()
        private var first: MotionPreview? = null
        private var observedFrames = 0L
        private var totalFrames = 0L
        private var longestChunkDurationUs = 0L
        private var finished = false
        var trackerCheckpoint: TrackerCheckpoint? = null
            private set
        val resumeAfterUs: Long? get() = chunks.lastOrNull()?.endUs

        internal fun restoreChunks(checkActive: () -> Unit) {
            // Each atomic rename commits one bounded chunk. Ignore a scratch file left by a killed process.
            val count = directory.listFiles()?.count { it.name.matches(CHUNK_NAME) }
                ?: error("저장된 3D 작업을 열 수 없습니다")
            repeat(count) {
                checkActive()
                val name = chunkName()
                val file = File(directory, name)
                require(file.canonicalFile.parentFile == directory.canonicalFile)
                val preview = MotionJson.decodeFromString<MotionPreview>(boundedJson(file))
                validateNext(preview)
                if (work?.target != null) {
                    val checkpointFile = trackingFile(name)
                    require(checkpointFile.canonicalFile.parentFile == directory.canonicalFile && checkpointFile.length() in 1..16_384)
                    trackerCheckpoint = MotionJson.decodeFromString<TrackerCheckpoint>(checkpointFile.readText())
                    validateTracking(preview, trackerCheckpoint)
                }
                remember(preview, name)
            }
        }
        private fun chunkName() = "chunk-%08d.json".format(java.util.Locale.ROOT, chunks.size)
        private fun validateNext(preview: MotionPreview) {
            check(!finished)
            work?.let { require(preview.sourceSha256 == it.sourceSha256 && preview.modelId == it.modelId && preview.modelSha256 == it.modelSha256) }
            preview.validate(requireDetectedPose = false)
            require(preview.captureId == captureId && preview.frames.size in 1..MAX_MOTION_CHUNK_FRAMES)
            first?.let { original ->
                require(preview.sourceSha256 == original.sourceSha256 && preview.modelId == original.modelId && preview.modelSha256 == original.modelSha256 &&
                    preview.coordinateSpace == original.coordinateSpace && preview.timingSource == original.timingSource && preview.maxAnalysisFps == original.maxAnalysisFps)
            }
            require(chunks.lastOrNull()?.endUs?.let { preview.frames.first().timestampUs > it } != false) { "3D 조각 시간이 겹칩니다" }
        }
        private fun trackingFile(chunk: String) = File(directory, "tracking-" + chunk.removePrefix("chunk-"))

        private fun validateTracking(preview: MotionPreview, checkpoint: TrackerCheckpoint?) {
            val target = work?.target
            require((target == null) == (checkpoint == null))
            if (target != null && checkpoint != null) {
                val observed = checkpoint.lastSeen.anchorUs
                val lastSourceUs = Math.addExact(work.range.startUs, preview.frames.last().timestampUs)
                if (lastSourceUs < target.anchorUs) {
                    // A prefix commits in forward order, but the forward tracker still starts at the anchor.
                    require(checkpoint == TrackerCheckpoint(target))
                } else require(observed in target.anchorUs..lastSourceUs)
            }
        }

        fun append(preview: MotionPreview, checkpoint: TrackerCheckpoint? = null) {
            validateNext(preview)
            validateTracking(preview, checkpoint)
            val name = chunkName()
            // The chunk rename commits the pair. A crash before it leaves only an ignored sidecar.
            if (checkpoint != null) writeMotionJson(trackingFile(name), MotionJson.encodeToString(checkpoint))
            writeMotionJson(File(directory, name), MotionJson.encodeToString(preview))
            trackerCheckpoint = checkpoint
            remember(preview, name)
        }
        private fun remember(preview: MotionPreview, name: String) {
            if (first == null) first = preview.copy(frames = emptyList())
            longestChunkDurationUs = maxOf(longestChunkDurationUs, preview.durationUs)
            observedFrames += preview.frames.count { it.landmarks != null }
            totalFrames += preview.frames.size
            chunks += MotionChunkInfo(name, preview.frames.first().timestampUs, preview.frames.last().timestampUs, preview.frames.size)
        }
        val reversePrefix get() = ReversePrefix(directory)
        fun finish(durationUs: Long): PreparedMotionArtifact {
            check(!finished)
            require(observedFrames > 0L) {
                if (work?.target != null) "선택한 인물을 추적할 수 없습니다. 인물이 잘 보이는 다른 시점에서 다시 선택해 주세요"
                else "영상에서 한 사람의 자세를 확인하지 못했습니다"
            }
            val original = checkNotNull(first)
            val index = MotionRecordingIndex(captureId = captureId, sourceSha256 = original.sourceSha256,
                modelId = original.modelId, modelSha256 = original.modelSha256, durationUs = maxOf(durationUs, longestChunkDurationUs),
                coordinateSpace = original.coordinateSpace, timingSource = original.timingSource,
                maxAnalysisFps = original.maxAnalysisFps, chunks = chunks.toList()).also { it.validate() }
            writeMotionJson(File(directory, "index.json"), MotionJson.encodeToString(index))
            val pointer = File(root, ".${directory.name}.tmp")
            val coverage = work?.target?.let { TrackingCoverage(observedFrames, totalFrames) }
            writeMotionJson(pointer, MotionJson.encodeToString(MotionPointer(directory.name, work?.range ?: MotionRange(), work?.target, coverage)))
            // The complete chronological chunks now own all selected pre-anchor poses.
            directory.listFiles()?.filter { it.name.matches(PREFIX_NAME) }?.forEach { it.delete() }
            finished = true
            return PreparedMotionArtifact(captureId, directory, pointer, index, lease)
        }
        fun pause() {
            check(!finished)
            finished = true
            lease?.close()
        }
        fun discard() {
            if (lease?.isOpen == false) return
            try {
                if (lease != null) pendingFile(captureId).delete()
                File(root, ".${directory.name}.tmp").delete()
                directory.deleteRecursively()
            } finally { lease?.close() }
        }
    }
}

private val PREFIX_NAME = Regex("prefix-[0-9]+\\.json")
private val CHUNK_NAME = Regex("chunk-[0-9]{8}\\.json")

private fun boundedJson(file: File): String {
    require(file.isFile && file.length() in 1..MAX_MOTION_JSON_BYTES) { "3D 결과 조각이 없거나 크기가 올바르지 않습니다" }
    return file.readText(Charsets.UTF_8)
}
internal fun writeMotionJson(file: File, json: String) {
    val bytes = json.toByteArray(Charsets.UTF_8)
    require(bytes.size.toLong() in 1..MAX_MOTION_JSON_BYTES) { "3D 결과 조각의 저장 크기를 초과했습니다" }
    check(file.parentFile!!.usableSpace >= bytes.size + DISK_HEADROOM_BYTES) { "3D 결과를 저장할 공간이 부족합니다" }
    val staging = File(file.parentFile, ".${file.name}.writing")
    try {
        FileOutputStream(staging).use { output -> output.write(bytes); output.fd.sync() }
        Files.move(staging.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally { staging.delete() }
}
