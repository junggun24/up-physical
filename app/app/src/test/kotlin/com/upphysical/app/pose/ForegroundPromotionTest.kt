package com.upphysical.app.pose

import android.content.pm.ServiceInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

class ForegroundPromotionTest {
    @Test fun android15AndLaterForwardMediaProcessingToNativePromotion() {
        for (sdk in listOf(35, 36)) {
            var type = -1
            startAnalysisForeground(sdk, platform = { type = it },
                compat = { fail("Core 1.17.0 strips the Android 15 mediaProcessing bit") })
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING, type)
        }
    }

    @Test fun olderDevicesKeepTheirExistingServiceTypes() {
        for ((sdk, expected) in listOf(26 to 0, 28 to 0, 29 to 1, 34 to 1)) {
            var type = -1
            startAnalysisForeground(sdk, platform = { fail("Use compatibility promotion on API $sdk") }, compat = { type = it })
            assertEquals(expected, type)
        }
    }
}
