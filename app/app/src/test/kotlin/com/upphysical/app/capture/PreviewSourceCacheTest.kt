package com.upphysical.app.capture

import com.upphysical.app.pose.FrameAccessException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class PreviewSourceCacheTest {
    @Test fun seeksShareAnInFlightConversionAndCloseRemovesOutput() = runBlocking {
        withTimeout(5_000) {
            val started = CompletableDeferred<Unit>()
            val finishConversion = CompletableDeferred<Unit>()
            val removed = CompletableDeferred<Unit>()
            var conversions = 0
            val cache = PreviewSourceCache("original") { sdr, _, hold ->
                check(!sdr)
                conversions++
                started.complete(Unit)
                try {
                    finishConversion.await()
                    hold("remux")
                } finally { removed.complete(Unit) }
            }
            suspend fun read(time: Int) = cache.read({}) { source ->
                if (source == "original") throw FrameAccessException("unsupported")
                "$source/$time"
            }
            val first = async { read(1) }
            try {
                started.await()
                first.cancelAndJoin()
                val second = async { read(2) }
                finishConversion.complete(Unit)
                assertEquals("remux/2", second.await())
                assertEquals("remux/3", read(3))
                assertEquals(1, conversions)
                assertFalse(removed.isCompleted)
            } finally { cache.close() }
            removed.await()
        }
    }

    @Test fun cancellingSeekWhileSwitchingFormatsDoesNotLeaveACancelledSource() = runBlocking {
        withTimeout(5_000) {
            val releasing = CompletableDeferred<Unit>()
            val finishRelease = CompletableDeferred<Unit>()
            val cache = PreviewSourceCache("original") { sdr, _, hold ->
                if (sdr) hold("sdr") else try { hold("remux") } finally {
                    releasing.complete(Unit)
                    withContext(NonCancellable) { finishRelease.await() }
                }
            }
            suspend fun read() = cache.read({}) { source ->
                if (source != "sdr") throw FrameAccessException("unsupported")
                source
            }
            try {
                val first = async { read() }
                releasing.await()
                first.cancel()
                val second = async { read() }
                finishRelease.complete(Unit)
                assertEquals("sdr", second.await())
            } finally {
                finishRelease.complete(Unit)
                cache.close()
            }
        }
    }

    @Test fun closingDuringReadKeepsTemporaryVideoUntilReaderReleasesIt() = runBlocking {
        withTimeout(5_000) {
            val reading = CompletableDeferred<Unit>()
            val finishRead = CompletableDeferred<Unit>()
            val removed = CompletableDeferred<Unit>()
            val cache = PreviewSourceCache("original") { _, _, hold ->
                try { hold("converted") } finally { removed.complete(Unit) }
            }
            val result = async {
                cache.read({}) { source ->
                    if (source == "original") throw FrameAccessException("unsupported")
                    reading.complete(Unit)
                    finishRead.await()
                    source
                }
            }
            reading.await()
            cache.close()
            assertFalse(removed.isCompleted)
            finishRead.complete(Unit)
            assertEquals("converted", result.await())
            removed.await()
        }
    }

    @Test fun unusableRemuxIsReleasedBeforeOneSdrConversionForAllSeeks() = runBlocking {
        withTimeout(5_000) {
            val events = mutableListOf<String>()
            val sdrRemoved = CompletableDeferred<Unit>()
            val cache = PreviewSourceCache("original") { sdr, _, hold ->
                val type = if (sdr) "sdr" else "remux"
                events.add("start $type")
                try { hold(type) } finally {
                    events.add("delete $type")
                    if (sdr) sdrRemoved.complete(Unit)
                }
            }
            try {
                repeat(3) {
                    assertEquals("sdr", cache.read({}) { source ->
                        if (source != "sdr") throw FrameAccessException("unsupported")
                        source
                    })
                }
            } finally { cache.close() }
            sdrRemoved.await()
            assertEquals(listOf("start remux", "delete remux", "start sdr", "delete sdr"), events)
        }
    }
}
