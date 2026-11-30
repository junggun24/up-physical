package com.upphysical.app.motionviewer

import kotlin.test.Test
import kotlin.test.assertEquals

class CoveragePercentageTest {
    @Test fun reportsPerfectOnlyWhenEverySampleQualifies() {
        assertEquals("100%", coveragePercent(561, 561))
        assertEquals("96.3%", coveragePercent(540, 561))
        assertEquals(">99.9%", coveragePercent(9999, 10000))
        assertEquals("0%", coveragePercent(0, 561))
        assertEquals("—", coveragePercent(0, 0))
    }
}
