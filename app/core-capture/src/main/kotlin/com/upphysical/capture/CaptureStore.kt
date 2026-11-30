package com.upphysical.capture

import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.encodeToString

data class CaptureHandle(val draft: CaptureDraft, val directory: File) {
    val video: File get() = File(directory, draft.fileName)
}
sealed interface CaptureEntry {
    val id: String
    data class Ready(val manifest: CaptureManifest, val uploaded: Boolean) : CaptureEntry {
        override val id: String get() = manifest.captureId
    }
    data class Pending(override val id: String, val reason: String, val recoverable: Boolean) : CaptureEntry
}

/** A recording is ready only after a verified manifest is atomically published. */
class CaptureStore(val root: File, private val openDocument: (String) -> InputStream = { error("문서 원본을 열 수 없습니다") }) {
    init { check(root.isDirectory || root.mkdirs()) { "영상 저장 폴더를 만들 수 없습니다" } }

    @Synchronized fun begin(draft: CaptureDraft): CaptureHandle {
        requireUuid(draft.captureId)
        requireUuid(draft.sessionId)
        validateDraft(draft.captureId, draft)
        val dir = directory(draft.captureId)
        require(!dir.exists() && !deletionDirectory(draft.captureId).exists()) { "이미 존재하는 촬영 ID입니다" }
        check(dir.mkdir()) { "촬영 폴더를 만들 수 없습니다" }
        atomicWrite(File(dir, "pending.json"), CaptureJson.encodeToString(draft))
        return CaptureHandle(draft, dir)
    }

    @Synchronized fun updateDraft(draft: CaptureDraft) {
        val dir = directory(draft.captureId)
        check(!File(dir, "manifest.json").exists()) { "완료된 촬영 정보를 변경할 수 없습니다" }
        val old = readDraft(draft.captureId)
        require(old.copy(timing = draft.timing) == draft) { "촬영 중 원본 정보를 변경할 수 없습니다" }
        atomicWrite(File(dir, "pending.json"), CaptureJson.encodeToString(draft))
    }

    @Synchronized fun readDraft(id: String): CaptureDraft =
        CaptureJson.decodeFromString<CaptureDraft>(File(directory(id), "pending.json").readText())
            .also { validateDraft(id, it) }

    private fun validateDraft(id: String, draft: CaptureDraft) {
        require(draft.captureId == id && draft.fileName in videoNamesByMime.values) { "잘못된 촬영 원본 경로입니다" }
        require(!draft.temporaryImport || draft.source == "import")
        draft.documentUri?.let { value ->
            val uri = java.net.URI(value)
            require(draft.source == "import" && uri.scheme == "content" && !uri.rawAuthority.isNullOrBlank() &&
                uri.rawUserInfo == null && uri.rawFragment == null) { "잘못된 갤러리 원본 주소입니다" }
        }
    }

    fun localSource(draft: CaptureDraft): File {
        validateDraft(draft.captureId, draft)
        check(draft.documentUri == null)
        return File(directory(draft.captureId), draft.fileName).also {
            check(!Files.isSymbolicLink(it.toPath())) { "잘못된 촬영 원본 경로입니다" }
        }
    }

    /** Called once at process start, before the first new import. New staging is always reproducible
     * from the selected document. Never remove an old capture, recording, or published result. */
    @Synchronized fun discardAbandonedImports(): Set<String> {
        val lost = mutableSetOf<String>()
        for (dir in root.listFiles().orEmpty()) {
            if (File(dir, "manifest.json").exists()) continue
            val draft = runCatching { readDraft(dir.name) }.getOrNull() ?: continue
            if (!draft.temporaryImport) continue
            if (discardUnpublishedImport(draft.captureId)) draft.documentUri?.let(lost::add)
        }
        return lost
    }

    @Synchronized fun discardUnpublishedImport(id: String): Boolean {
        val dir = directory(id)
        if (!readDraft(id).temporaryImport || File(dir, "manifest.json").exists()) return false
        // Staging contains direct files only. Never traverse any untrusted child links.
        val children = dir.listFiles() ?: return false
        if (children.any { it.isDirectory && !Files.isSymbolicLink(it.toPath()) }) return false
        for (child in children.sortedBy { it.name == "pending.json" }) {
            if (!child.delete()) return false
        }
        return dir.delete()
    }

    private fun deletionDirectory(id: String): File {
        requireUuid(id)
        return File(root, ".deleting-$id").also { require(!Files.isSymbolicLink(it.toPath())) }
    }

    @Synchronized fun pendingDeletions(): List<String> = root.listFiles().orEmpty().mapNotNull { file ->
        file.name.removePrefix(".deleting-").takeIf { id ->
            file.name.startsWith(".deleting-") && runCatching { deletionDirectory(id).isDirectory }.getOrDefault(false)
        }
    }

    /** Hide the entry atomically and retain its document grant information until cleanup succeeds. */
    @Synchronized fun stageDeletion(id: String) {
        val target = deletionDirectory(id)
        if (!target.isDirectory) Files.move(directory(id).toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    @Synchronized fun unreferencedDeletedDocument(id: String): String? {
        val file = File(deletionDirectory(id), "pending.json")
        if (!file.exists()) return null
        val uri = CaptureJson.decodeFromString<CaptureDraft>(file.readText()).also { validateDraft(id, it) }.documentUri ?: return null
        val others = checkNotNull(root.listFiles()).filter { runCatching { requireUuid(it.name) }.isSuccess }
        // An unreadable draft could still reference this grant. Preserve access in that case.
        return uri.takeUnless { others.any { runCatching { readDraft(it.name).documentUri == uri }.getOrDefault(true) } }
    }

    @Synchronized fun finishDeletion(id: String) = deletePrivateTree(deletionDirectory(id))

    @Synchronized fun markSourceComplete(id: String) {
        val dir = directory(id)
        check(File(dir, "pending.json").exists())
        atomicWrite(File(dir, "source-complete"), "complete")
    }

    @Synchronized fun markInterrupted(id: String, reason: String) {
        val dir = directory(id)
        if (!File(dir, "manifest.json").exists()) atomicWrite(File(dir, "problem.txt"), reason.take(500))
    }

    @Synchronized fun canRecover(id: String): Boolean = File(directory(id), "source-complete").exists()

    private fun sourceStream(draft: CaptureDraft): InputStream = draft.documentUri?.let(openDocument)
        ?: localSource(draft).inputStream()

    // Do not hold the catalog lock while hashing a multi-gigabyte original.
    fun publish(manifest: CaptureManifest) {
        val content = fingerprint(sourceStream(readDraft(manifest.captureId)))
        require(content.sha256 == manifest.video.sha256 && content.size == manifest.video.sizeBytes) { "원본 크기 또는 체크섬이 일치하지 않습니다" }
        publishChecked(manifest)
    }

    fun complete(
        draft: CaptureDraft, onBytes: (Long) -> Unit = {},
        reusable: (SourceFingerprint) -> CaptureManifest? = { null },
        inspect: (SourceFingerprint) -> VideoInfo,
    ): CaptureManifest {
        val content = fingerprint(sourceStream(draft), onBytes = onBytes)
        reusable(content)?.let { existing ->
            require(existing.video.sizeBytes == content.size && existing.video.sha256 == content.sha256)
            require(draft.temporaryImport && draft.captureId != existing.captureId && read(existing.captureId) == existing)
            check(discardUnpublishedImport(draft.captureId)) { "중복 가져오기 사본을 정리하지 못했습니다" }
            return existing
        }
        val info = inspect(content)
        require(info.sizeBytes == content.size && info.sha256 == content.sha256)
        return draft.complete(info).also(::publishChecked)
    }

    @Synchronized private fun publishChecked(manifest: CaptureManifest) {
        manifest.validate()
        val dir = directory(manifest.captureId)
        val published = File(dir, "manifest.json")
        if (published.exists()) {
            require(read(manifest.captureId) == manifest) { "완료된 촬영 정보를 변경할 수 없습니다" }
            return
        }
        check(canRecover(manifest.captureId)) { "원본 저장 완료가 확인되지 않았습니다" }
        val draft = readDraft(manifest.captureId)
        require(draft.fileName == manifest.video.fileName && draft.complete(manifest.video).copy(schemaVersion = manifest.schemaVersion) == manifest) { "초기 촬영 정보와 일치하지 않습니다" }
        atomicWrite(published, CaptureJson.encodeToString(manifest))
        // Preserve the draft and completion marker as recovery evidence; ready is manifest only.
    }

    @Synchronized fun read(id: String): CaptureManifest {
        val manifest = File(directory(id), "manifest.json")
        check(manifest.exists()) { "완료되지 않은 촬영입니다" }
        return CaptureJson.decodeFromString<CaptureManifest>(manifest.readText()).also {
            it.validate()
            require(it.captureId == id && readDraft(id).fileName == it.video.fileName) { "촬영 원본과 저장 정보가 일치하지 않습니다" }
        }
    }

    @Synchronized fun video(id: String): File {
        read(id)
        return localSource(readDraft(id))
    }

    @Synchronized fun markUploaded(id: String, server: String) {
        read(id)
        atomicWrite(File(directory(id), "uploaded.txt"), server)
    }

    @Synchronized fun list(): List<CaptureEntry> = root.listFiles().orEmpty()
        .filter { it.isDirectory && runCatching { requireUuid(it.name) }.isSuccess }
        .sortedByDescending { it.lastModified() }
        .map { dir ->
            runCatching {
                val manifest = read(dir.name)
                val video = File(dir, manifest.video.fileName)
                check(readDraft(dir.name).documentUri != null || (video.isFile && video.length() == manifest.video.sizeBytes)) { "원본 영상이 없거나 크기가 변경됐습니다" }
                CaptureEntry.Ready(manifest, File(dir, "uploaded.txt").exists())
            }.getOrElse {
                val reason = if (File(dir, "problem.txt").exists()) File(dir, "problem.txt").readText()
                else if (File(dir, "manifest.json").exists()) "저장 정보 또는 원본을 읽을 수 없습니다. 원본은 보존됩니다."
                else "촬영 또는 가져오기가 완료되지 않았습니다. 원본은 보존됩니다."
                CaptureEntry.Pending(dir.name, reason, canRecover(dir.name))
            }
        }

    fun export(id: String, output: OutputStream) {
        val manifest = read(id)
        val draft = readDraft(id)
        val expected = SourceFingerprint(manifest.video.sizeBytes, manifest.video.sha256)
        require(fingerprint(sourceStream(draft)) == expected) { "원본이 변경되어 내보내기를 중단했습니다" }
        ZipOutputStream(output).use { zip ->
            zip.setLevel(Deflater.NO_COMPRESSION)
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(CaptureJson.encodeToString(manifest).toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry(manifest.video.fileName))
            require(fingerprint(sourceStream(draft), copyTo = zip) == expected) { "내보내는 중 원본이 변경됐습니다" }
            zip.closeEntry()
        }
    }

    private fun directory(id: String): File {
        requireUuid(id)
        return File(root, id).also { require(!Files.isSymbolicLink(it.toPath())) { "잘못된 촬영 폴더입니다" } }
    }

    private fun atomicWrite(file: File, text: String) {
        val temp = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(temp).use { stream ->
            stream.write(text.toByteArray(Charsets.UTF_8)); stream.fd.sync()
        }
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }
}


// Delete the link itself if one is encountered, including dangling links.
fun deletePrivateTree(file: File) {
    if (!Files.isSymbolicLink(file.toPath()) && file.isDirectory) {
        checkNotNull(file.listFiles()) { "저장 폴더를 읽을 수 없습니다" }.forEach(::deletePrivateTree)
    }
    Files.deleteIfExists(file.toPath())
}
