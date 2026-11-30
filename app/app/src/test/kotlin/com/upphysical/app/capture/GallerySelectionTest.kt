package com.upphysical.app.capture

import kotlin.test.Test
import kotlin.test.assertEquals

class GallerySelectionTest {
    @Test fun blankGalleryLabelsDoNotBlockCreatingAnAvatar() {
        val form = CaptureForm("session", "", " ", "")
        assertEquals(CaptureForm("session", "미지정", "미지정", "미지정"), form.forGallery())
        assertEquals("서브", form.copy(movement = "서브").forGallery().movement)
    }
}
