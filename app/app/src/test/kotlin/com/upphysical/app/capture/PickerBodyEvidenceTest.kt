package com.upphysical.app.capture

import com.upphysical.app.pose.PersonTarget
import com.upphysical.app.pose.PersonTorso
import com.upphysical.motion.MotionLandmark
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PickerBodyEvidenceTest {
    private val full = PersonTarget(17_255_000, .29966724f, .4653359f, .43886122f, .701826f, 0x242225, 0x262326,
        PersonTorso(.35979977f, .5248616f, .10621865f, .059913956f))
    private val partial = PersonTarget(17_255_000, .30533051f, .5107157f, .444637f, .69780916f, 0x222224, 0x222428,
        PersonTorso(.38293758f, .52051914f, .08325797f, .0469627f))

    // Normalized observations from the one-body picker failure and an independent still crop.
    private val fullPose = pose(
        0.38785, 0.47863, 0.96985,
        0.36407, 0.49896, 0.99922,
        0.40775, 0.50282, 0.99989,
        0.32110, 0.54640, 0.99990,
        0.34629, 0.55127, 0.99994,
        0.35007, 0.60727, 0.35361,
        0.37381, 0.62125, 0.91855,
        0.34817, 0.66831, 0.80159,
        0.31335, 0.68030, 0.98139,
    )

    private val partialPose = pose(
        0.44290, 0.52470, 0.76684,
        0.41143, 0.51231, 0.98132,
        0.42968, 0.51072, 0.99925,
        0.33892, 0.52922, 0.99995,
        0.35173, 0.52983, 0.99999,
        0.37716, 0.59969, 0.64513,
        0.37304, 0.60782, 0.98910,
        0.37705, 0.66596, 0.79603,
        0.33363, 0.67623, 0.98014,
    )

    private val focusedPose = pose(
        0.37376, 0.46164, 0.99979,
        0.31889, 0.49243, 0.99985,
        0.39396, 0.48698, 0.99995,
        0.34231, 0.57002, 0.99945,
        0.38166, 0.56637, 0.99916,
        0.37187, 0.62399, 0.80234,
        0.37219, 0.62690, 0.99266,
        0.40169, 0.67614, 0.93214,
        0.30809, 0.68035, 0.99194,
    )

    private fun pose(vararg points: Double): List<MotionLandmark> {
        val indices = listOf(0, 11, 12, 23, 24, 25, 26, 27, 28)
        return List(33) { i ->
            val offset = indices.indexOf(i) * 3
            if (offset < 0) MotionLandmark(0.0, 0.0, 0.0, 0.0)
            else MotionLandmark(points[offset], points[offset+1], 0.0, points[offset+2])
        }
    }

    @Test fun pickerCollapsesThePartialDuplicateOnlyAfterASingleFocusedBodyCorroboratesIt() {
        assertNull(verifiedPickerDuplicate(listOf(full, partial), listOf(fullPose, partialPose)) { null })
        assertEquals(full, verifiedPickerDuplicate(listOf(partial, full), listOf(partialPose, fullPose)) { anchor ->
            assertEquals(full, anchor)
            focusedPose
        })
    }

    @Test fun separatelyPlacedPeopleAndOverlappingBodiesWithDifferentLegsStillNeedSelection() {
        val separate = partial.copy(left = .57f, right = .71f, torso = partial.torso?.copy(x = .64f))
        assertNull(verifiedPickerDuplicate(listOf(full, separate), listOf(fullPose, partialPose)) {
            error("Separate people must not use the focused duplicate path")
        })
        val differentFeet = partialPose.mapIndexed { i, point -> if (i in 25..28) point.copy(x = point.x + .08) else point }
        assertNull(verifiedPickerDuplicate(listOf(full, partial), listOf(fullPose, differentFeet)) { focusedPose })
    }
}
