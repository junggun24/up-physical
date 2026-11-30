package com.upphysical.app.capture

import android.content.Context
import android.content.Intent
import android.content.ContentResolver
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.system.Os
import android.system.OsConstants
import com.upphysical.app.pose.LocalMotionRepository
import com.upphysical.app.pose.MotionAnalysisService
import com.upphysical.app.pose.MotionRange
import com.upphysical.capture.CaptureEntry
import com.upphysical.app.pose.openLocalCompatExtractor
import com.upphysical.capture.VIDEO_SPACE_RESERVE
import com.upphysical.capture.SourceFingerprint
import com.upphysical.capture.videoNamesByMime
import com.upphysical.capture.writableVideoBytes
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.upphysical.capture.Activity
import com.upphysical.capture.CaptureDevice
import com.upphysical.capture.CaptureDraft
import com.upphysical.capture.CaptureHandle
import com.upphysical.capture.CaptureManifest
import com.upphysical.capture.CaptureStore
import com.upphysical.capture.VideoInfo
import com.upphysical.capture.requireUuid
import com.upphysical.capture.requireLabel
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.UUID

data class CaptureForm(val sessionId: String, val sport: String, val movement: String, val cameraView: String)

class CaptureRepository(private val context: Context) {
    companion object {
        // All activities use the same app directory and SAF grant pool in this single-process app.
        private val initializedRoots = mutableSetOf<String>()
        private val importMutex = Mutex()
    }

    private val resolver = context.contentResolver
    val store = CaptureStore(File(context.filesDir, "captures")) { value ->
        openOriginal(retainedUri(value))
    }

    private fun openOriginal(uri: Uri) = resolver.openInputStream(uri)
        ?: throw IOException("갤러리에서 원본을 열 수 없습니다. 영상의 위치와 읽기 권한을 확인해 주세요")

    fun sourceUri(id: String): Uri {
        val draft = store.readDraft(id)
        return draft.documentUri?.let(::retainedUri) ?: Uri.fromFile(store.localSource(draft))
    }

    private fun retainedUri(value: String): Uri {
        val uri = Uri.parse(value)
        require(uri.scheme == ContentResolver.SCHEME_CONTENT && !uri.authority.isNullOrBlank() &&
            resolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }) {
            "갤러리 원본 읽기 권한이 만료되었습니다. 원본 영상을 다시 선택해 주세요"
        }
        return uri
    }

    suspend fun recoverLibrary() = importMutex.withLock {
        recoverAbandonedImports()
        store.pendingDeletions().forEach { id ->
            runCatching { deleteCaptureLocked(id) }.onFailure {
                android.util.Log.w("UpPhysicalLibrary", "보류된 영상 삭제를 완료하지 못했습니다", it)
            }
        }
    }

    suspend fun deleteCapture(id: String) = importMutex.withLock { deleteCaptureLocked(id) }

    private fun deleteCaptureLocked(id: String) {
        LocalMotionRepository(context).deleteCaptureArtifacts(id) {
            MotionAnalysisService.stageRemoval(context, id) { store.stageDeletion(id) }
        }
        store.unreferencedDeletedDocument(id)?.let { value ->
            val uri = Uri.parse(value)
            if (resolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }) {
                resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        store.finishDeletion(id)
    }

    fun recoverAbandonedImports() {
        synchronized(initializedRoots) {
            val path = store.root.canonicalPath
            if (path in initializedRoots) return
            val abandoned = store.discardAbandonedImports()
            if (abandoned.isNotEmpty()) {
                val retained = store.list().mapNotNull { entry ->
                    runCatching { store.readDraft(entry.id).documentUri }.getOrNull()
                }.toSet()
                for (unused in abandoned - retained) {
                    runCatching { resolver.releasePersistableUriPermission(Uri.parse(unused), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                }
            }
            initializedRoots.add(path)
        }
    }
    private val preferences = context.getSharedPreferences("capture-settings", Context.MODE_PRIVATE)
    private val deviceId: String = preferences.getString("device-id", null) ?: UUID.randomUUID().toString().also {
        check(preferences.edit().putString("device-id", it).commit()) { "기기 식별자를 저장하지 못했습니다" }
    }

    // Per-install IDs keep sample jobs independent across devices and stable on repeated entry.
    private fun sampleId(kind: String): String =
        UUID.nameUUIDFromBytes("up-physical/$deviceId/full-body-motion-v1/$kind".toByteArray(Charsets.UTF_8)).toString()
    val builtInSampleId: String = sampleId("capture")

    internal suspend fun ensureBuiltInSample(): CaptureManifest = importMutex.withLock {
        val draft = CaptureDraft(sessionId = sampleId("session"), captureId = builtInSampleId,
            activity = Activity("전신 운동 샘플", "사이드 스쿼트"), cameraView = "정면 사선", source = "import",
            device = CaptureDevice(deviceId, Build.MANUFACTURER, Build.MODEL), createdAt = Instant.now().toString())
        val capacity = minOf(32L shl 20, store.root.usableSpace - VIDEO_SPACE_RESERVE)
        installBundledSample(store, draft, capacity, { context.assets.open("samples/full-body-motion.mp4") }) { file, fingerprint ->
            probeTracks(Uri.fromFile(file)).video(draft.fileName, "video/mp4", fingerprint)
        }
    }

    fun savedDarkMode(): Boolean = preferences.getBoolean("dark-mode", false)

    fun saveDarkMode(enabled: Boolean) {
        preferences.edit().putBoolean("dark-mode", enabled).apply()
    }

    fun savedForm(): CaptureForm = CaptureForm(
        preferences.getString("session-id", null) ?: UUID.randomUUID().toString(),
        preferences.getString("sport", "").orEmpty(), preferences.getString("movement", "").orEmpty(),
        preferences.getString("camera-view", "").orEmpty(),
    )

    fun saveForm(form: CaptureForm) {
        preferences.edit().putString("session-id", form.sessionId).putString("sport", form.sport)
            .putString("movement", form.movement).putString("camera-view", form.cameraView).apply()
    }

    fun sessionActivity(sessionId: String): Activity? {
        return store.list().firstNotNullOfOrNull { entry ->
            runCatching { store.readDraft(entry.id) }.getOrNull()?.takeIf { it.sessionId == sessionId }?.activity
        }
    }

    fun begin(form: CaptureForm, source: String, mime: String = "video/mp4", documentUri: String? = null, temporaryImport: Boolean = false): CaptureHandle {
        requireUuid(form.sessionId)
        val activity = Activity(form.sport.trim(), form.movement.trim())
        requireLabel(activity.sport, "운동")
        requireLabel(activity.movement, "동작")
        requireLabel(form.cameraView.trim(), "촬영 방향")
        sessionActivity(form.sessionId)?.let { require(it == activity) { "같은 세션에서는 운동·동작이 같아야 합니다. 새 세션을 만드세요" } }
        writableVideoBytes(store.root.usableSpace)
        saveForm(form)
        return store.begin(CaptureDraft(
            sessionId = form.sessionId, captureId = UUID.randomUUID().toString(), activity = activity,
            cameraView = form.cameraView.trim(), source = source,
            device = CaptureDevice(deviceId, Build.MANUFACTURER, Build.MODEL), createdAt = Instant.now().toString(),
            fileName = videoNamesByMime.getValue(mime), documentUri = documentUri, temporaryImport = temporaryImport,
        ))
    }

    suspend fun importVideo(form: CaptureForm, uri: Uri, reuseAnalyzed: Boolean = false, onProgress: (Long, Long?) -> Unit = { _, _ -> }): CaptureManifest =
        importMutex.withLock { importSelectedDocument(form, uri, reuseAnalyzed, onProgress) }

    private suspend fun importSelectedDocument(form: CaptureForm, uri: Uri, reuseAnalyzed: Boolean, onProgress: (Long, Long?) -> Unit): CaptureManifest {
        recoverAbandonedImports()
        require(uri.scheme == ContentResolver.SCHEME_CONTENT) { "기기의 파일 선택창에서 영상을 선택해 주세요" }
        val job = currentCoroutineContext()
        val wasPersisted = resolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
        val retained = wasPersisted || try {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            true
        } catch (_: SecurityException) { false }
        var handle: CaptureHandle? = null
        var keepGrant = false
        try {
            val direct = retained && isSeekable(uri)
            val mime = containerMime(uri)
            val staging = begin(form, "import", mime, if (direct) uri.toString() else null, temporaryImport = true)
            handle = staging
            val sizeHint = runCatching {
                resolver.openAssetFileDescriptor(uri, "r")?.use { it.length }?.takeIf { it > 0 }
            }.getOrNull()
            if (!direct) {
                // Some providers offer only an ephemeral grant or pipe. Preserve those bytes locally.
                if (sizeHint != null) require(sizeHint <= writableVideoBytes(store.root.usableSpace)) {
                    "이 파일의 로컬 사본을 위한 공간이 부족합니다. 갤러리에 저장한 뒤 다시 선택해 주세요"
                }
                openOriginal(uri).use { input ->
                    staging.video.outputStream().use { output ->
                        val buffer = ByteArray(256 * 1024)
                        var total = 0L
                        var checkSpaceAt = 0L
                        while (true) {
                            job.ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (total >= checkSpaceAt) {
                                writableVideoBytes(store.root.usableSpace)
                                checkSpaceAt = total + (4L shl 20)
                            }
                            output.write(buffer, 0, count)
                            total += count
                            onProgress(total, sizeHint)
                        }
                        output.fd.sync()
                    }
                }
            }
            val source = sourceUri(staging.draft.captureId)
            job.ensureActive()
            store.markSourceComplete(staging.draft.captureId)
            val result = store.complete(staging.draft, onBytes = { bytes ->
                job.ensureActive()
                onProgress(bytes, sizeHint)
            }, reusable = { fingerprint ->
                if (reuseAnalyzed) findAnalyzed(fingerprint, form) else null
            }) { fingerprint ->
                probeTracks(source).video(staging.draft.fileName, mime, fingerprint)
            }
            keepGrant = store.readDraft(result.captureId).documentUri == uri.toString()
            return result
        } catch (e: Exception) {
            // This directory belongs only to this unpublished import. Never touch the selected original.
            handle?.let { store.discardUnpublishedImport(it.draft.captureId) }
            throw e
        } finally {
            if (retained && !wasPersisted && !keepGrant) {
                runCatching { resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            }
        }
    }

    private fun findAnalyzed(source: SourceFingerprint, form: CaptureForm): CaptureManifest? {
        val motions = LocalMotionRepository(context)
        // When several people have saved full-video results, let the picker resolve the identity.
        return store.list().filterIsInstance<CaptureEntry.Ready>().asSequence()
            .map { it.manifest }
            .filter { it.video.sizeBytes == source.size && it.video.sha256 == source.sha256 }
            .filter { form.sport == "미지정" || form.sport.trim() == it.activity.sport }
            .filter { manifest ->
                val id = manifest.captureId
                motions.hasFile(id) && motions.pendingRange(id) == null && motions.completedRange(id) == MotionRange() &&
                    motions.openSaved(manifest) != null
            }
            .take(2).toList().singleOrNull()
    }

    private fun isSeekable(uri: Uri): Boolean = runCatching {
        resolver.openAssetFileDescriptor(uri, "r")?.use {
            Os.lseek(it.fileDescriptor, 0, OsConstants.SEEK_CUR)
            true
        } == true
    }.getOrDefault(false)

    // A provider's MIME is only an export naming hint. Acceptance is based on the media tracks.
    private fun containerMime(uri: Uri): String {
        val declared = runCatching { resolver.getType(uri)?.lowercase(java.util.Locale.ROOT) }.getOrNull()
        return when (declared) {
            in videoNamesByMime.keys -> declared!!
            "video/avi", "video/msvideo" -> "video/x-msvideo"
            else -> "application/octet-stream"
        }
    }

    fun finish(draft: CaptureDraft): CaptureManifest {
        val mime = videoNamesByMime.entries.single { it.value == draft.fileName }.key
        val tracks = probeTracks(sourceUri(draft.captureId))
        return store.complete(draft) { content -> tracks.video(draft.fileName, mime, content) }
    }

    fun recover(id: String): CaptureManifest {
        check(store.canRecover(id)) { "원본 저장 완료를 확인할 수 없어 자동 복구할 수 없습니다" }
        return finish(store.readDraft(id))
    }

    private data class Tracks(val durationMs: Long, val width: Int, val height: Int, val rotation: Int, val fps: Double?, val audio: Boolean) {
        fun video(name: String, mime: String, content: SourceFingerprint) = VideoInfo(
            name, mime, content.size, content.sha256, durationMs, width, height, rotation, fps, audioRecorded = audio,
        )
    }

    private fun probeTracks(uri: Uri): Tracks {
        return try {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(context, uri, null)
                readTracks(uri, (0 until extractor.trackCount).map(extractor::getTrackFormat))
            } finally { extractor.release() }
        } catch (platformError: Exception) {
            try {
                val extractor = openLocalCompatExtractor(context, uri)
                try {
                    readTracks(uri, (0 until extractor.trackCount).map(extractor::getTrackFormat))
                } finally { extractor.release() }
            } catch (error: Exception) {
                error.addSuppressed(platformError)
                throw IOException("영상 트랙이나 재생 시간을 읽을 수 없습니다. 원본이 기기에 저장되어 있는지 확인해 주세요", error)
            }
        }
    }

    private fun readTracks(uri: Uri, tracks: List<MediaFormat>): Tracks {
        fun MediaFormat.mime() = getString(MediaFormat.KEY_MIME).orEmpty()
        val track = tracks.first { it.mime().startsWith("video/") }
        var duration = if (track.containsKey(MediaFormat.KEY_DURATION)) track.getLong(MediaFormat.KEY_DURATION) / 1000L else 0L
        var rotation = if (track.containsKey(MediaFormat.KEY_ROTATION)) track.getInteger(MediaFormat.KEY_ROTATION) else null
        // Some portrait files expose the display matrix only through the retriever.
        if (duration <= 0 || rotation == null) {
            val metadata = MediaMetadataRetriever()
            try {
                metadata.setDataSource(context, uri)
                if (duration <= 0) duration = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                if (rotation == null) rotation = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull()
            } catch (_: RuntimeException) {
                // A Media3-only container can have valid track metadata even when the platform retriever fails.
            } finally { metadata.release() }
        }
        val width = track.getInteger(MediaFormat.KEY_WIDTH)
        val height = track.getInteger(MediaFormat.KEY_HEIGHT)
        require(duration > 0 && width > 0 && height > 0)
        val fps = runCatching { track.getInteger(MediaFormat.KEY_FRAME_RATE).toDouble() }
            .recoverCatching { track.getFloat(MediaFormat.KEY_FRAME_RATE).toDouble() }.getOrNull()?.takeIf { it.isFinite() && it in 0.001..1000.0 }
        return Tracks(duration, width, height, rotation ?: 0, fps, tracks.any { it.mime().startsWith("audio/") })
    }
}
