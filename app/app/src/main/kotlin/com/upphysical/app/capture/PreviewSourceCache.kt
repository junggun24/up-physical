package com.upphysical.app.capture

import com.upphysical.app.pose.FrameAccessException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Owns at most one converted video for the lifetime of the picker, across cancelled seeks. */
internal class PreviewSourceCache<S>(
    private val original: S,
    private val convert: suspend (Boolean, suspend (String) -> Unit, suspend (S) -> Unit) -> Unit,
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val seek = Mutex()
    private var direct = true
    private var sdr = false
    private var converted: Conversion? = null

    suspend fun <T> read(onStage: suspend (String) -> Unit, readFrame: suspend (S) -> T): T = seek.withLock {
        scope.ensureActive()
        if (direct) {
            try { return@withLock readFrame(original) }
            catch (_: FrameAccessException) { direct = false }
        }
        val current = converted ?: Conversion(sdr).also { converted = it }
        try {
            current.read(onStage, readFrame)
        } catch (e: FrameAccessException) {
            if (sdr) throw e
            // The container copy could not be decoded. Reclaim its disk space before transcoding.
            converted = null
            sdr = true
            withContext(NonCancellable) { current.job.cancelAndJoin() }
            currentCoroutineContext().ensureActive()
            val fallback = Conversion(true).also { converted = it }
            fallback.read(onStage, readFrame)
        }
    }

    override fun close() = scope.cancel()

    private inner class Conversion(transcode: Boolean) {
        val ready = CompletableDeferred<S>()
        private val status = MutableStateFlow<String?>(null)
        private val reading = Mutex()
        val job = scope.async {
            convert(transcode, { status.value = it }) { output ->
                ready.complete(output)
                try { awaitCancellation() } finally {
                    // withConvertedVideo deletes the file as soon as this callback exits.
                    // Let a native reader finish using it even when close races a seek.
                    withContext(NonCancellable) { reading.withLock { } }
                }
            }
        }.also { worker ->
            worker.invokeOnCompletion { failure ->
                if (!ready.isCompleted) ready.completeExceptionally(failure ?: IllegalStateException("변환 파일을 열 수 없습니다"))
            }
        }

        suspend fun <T> read(onStage: suspend (String) -> Unit, frame: suspend (S) -> T): T {
            val source = coroutineScope {
                val progress = launch { status.filterNotNull().collect { onStage(it) } }
                try { ready.await() } finally { progress.cancel() }
            }
            return reading.withLock {
                job.ensureActive()
                frame(source)
            }
        }
    }
}
