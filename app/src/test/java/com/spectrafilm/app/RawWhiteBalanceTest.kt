package com.spectrafilm.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RawWhiteBalanceTest {
    @Test fun cctOfD65IsAbout6500() {
        assertEquals(6504.0, RawWhiteBalance.cctFromXy(0.3127, 0.3290)!!, 60.0)
        assertEquals(2856.0, RawWhiteBalance.cctFromXy(0.4476, 0.4074)!!, 100.0)
    }

    @Test fun eyedropperReadsWarmAndCoolGreys() {
        val warm = RawWhiteBalance.solveNeutral(0.30f, 0.20f, 0.10f, 6504f, 1f)!!
        val cool = RawWhiteBalance.solveNeutral(0.12f, 0.18f, 0.28f, 6504f, 1f)!!
        assertTrue("warm grey -> low Kelvin, got ${warm.first}", warm.first < 5000f)
        assertTrue("cool grey -> high Kelvin, got ${cool.first}", cool.first > 7000f)
    }
}
