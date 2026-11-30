package com.upphysical.app.pose

import java.util.concurrent.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class CodecBufferFailureTest {
    @Test fun cancelledDequeueGoesToLocalFormatFallback() {
        val reported = IllegalStateException("Pending dequeue input buffer request cancelled")
        val failure = assertFailsWith<FrameAccessException> {
            codecBufferCall("dequeueInputBuffer") { throw reported }
        }
        assertSame(reported, failure.cause)
    }

    @Test fun userCancellationPropagatesThroughCodecBoundary() {
        val cancelled = CancellationException("cancelled")
        assertSame(cancelled, assertFailsWith<CancellationException> {
            codecBufferCall("dequeueInputBuffer") { throw cancelled }
        })
    }

    @Test fun releaseOnAbortedDecoderPreservesOriginalContentFailure() {
        val invalid = IllegalArgumentException("multiple people")
        val releaseFailure = IllegalStateException("codec stopped")
        val actual = assertFailsWith<IllegalArgumentException> {
            withOutputBuffer(release = { throw releaseFailure }) { throw invalid }
        }
        assertSame(invalid, actual)
        assertEquals(listOf(releaseFailure), actual.suppressed.toList())
    }
}
