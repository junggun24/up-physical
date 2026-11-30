package com.upphysical.app.motionviewer

import com.upphysical.motion.MotionFrame
import com.upphysical.motion.MotionLandmark
import com.upphysical.motion.MotionPreview
import com.upphysical.motion.MotionTimeline
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ViewerPoseTest {
    @Test fun gapsUseALabeledMeasuredStillOnlyInNormalDisplay() {
        val points = List(33) { i -> MotionLandmark(i / 100.0, i / 110.0, i / 120.0, .99) }
        val preview = MotionPreview(captureId = "7911d026-2942-48cd-bf8b-f28b17b42d1e",
            sourceSha256 = "a".repeat(64), modelId = "test", modelSha256 = "b".repeat(64),
            durationUs = 5_000_000, frames = listOf(MotionFrame(0, null),
                MotionFrame(2_000_000, points), MotionFrame(3_000_000, null)))
        val source = MotionTimeline(preview)
        for (t in listOf(1_880_000L, 2_120_000L)) {
            val held = source.viewerPoseAt(t)
            assertEquals(2_000_000L, held.referenceUs)
            assertTrue(held.avatar.joints.isNotEmpty())
            assertNull(held.sample)
            val strict = source.viewerPoseAt(t, observedOnly = true)
            assertNull(strict.referenceUs)
            assertTrue(strict.avatar.joints.isEmpty())
        }
        val observed = source.viewerPoseAt(2_000_000)
        assertNull(observed.referenceUs)
        assertEquals(2_000_000L, observed.sample?.frame?.timestampUs)
        assertNull(source.viewerPoseAt(3_200_000L).referenceUs)
        assertTrue(!source.viewerPoseAt(3_200_000L).avatar.hasBody)
    }
}
