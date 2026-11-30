package com.upphysical.app.capture

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AvatarImportRequestTest {
    @Test fun pickerResumeAndPublishedCaptureCanArriveInEitherOrder() {
        val request = AvatarImportRequest()
        assertNull(request.onForeground(true)) // resume after a cancelled picker starts nothing
        assertEquals("first-id", request.onPublished("first-id"))
        assertNull(request.onForeground(false))
        assertNull(request.onPublished("next-id")) // publication while picker or app is still stopped
        assertEquals("next-id", request.onForeground(true))
        assertNull(request.onForeground(true)) // recreation/resume never repeats a completed handoff
    }
}
