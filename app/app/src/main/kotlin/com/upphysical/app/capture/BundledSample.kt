package com.upphysical.app.capture

import com.upphysical.capture.CaptureDraft
import com.upphysical.capture.CaptureManifest
import com.upphysical.capture.CaptureStore
import com.upphysical.capture.SourceFingerprint
import com.upphysical.capture.VideoInfo
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Called under the shared import mutex. Readers see the sample only after its manifest and video are ready. */
internal fun installBundledSample(
    store: CaptureStore,
    draft: CaptureDraft,
    byteLimit: Long,
    openAsset: () -> InputStream,
    inspect: (File, SourceFingerprint) -> VideoInfo,
): CaptureManifest {
    val destination = store.root.resolve(draft.captureId)
    if (destination.exists()) {
        val existing = store.read(draft.captureId)
        check(existing.sessionId == draft.sessionId && store.video(draft.captureId).length() == existing.video.sizeBytes) {
            "기기에 저장된 샘플을 읽을 수 없어요."
        }
        return existing
    }
    // A crash can leave a partial asset copy. Its private staging name is never a library capture ID.
    val stagingRoot = store.root.resolve(".bundled-sample-staging")
    fun clearStaging() {
        val path = stagingRoot.toPath()
        if (Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            // Files.walk does not follow links. Never clean a destination reached through a stale link.
            Files.walk(path).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) } }
        }
    }
    clearStaging()
    val staging = CaptureStore(stagingRoot)
    try {
        val handle = staging.begin(draft)
        openAsset().use { input ->
            handle.video.outputStream().use { output ->
                val block = ByteArray(64 * 1024)
                var written = 0L
                while (true) {
                    val size = input.read(block)
                    if (size < 0) break
                    written += size
                    require(written <= byteLimit) { "샘플을 저장할 공간이 부족해요." }
                    output.write(block, 0, size)
                }
                output.fd.sync()
            }
        }
        staging.markSourceComplete(draft.captureId)
        val manifest = staging.complete(draft) { inspect(handle.video, it) }
        Files.move(handle.directory.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
        return manifest
    } finally { clearStaging() }
}
