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

    /** The camera's manual WB (Kelvin/tint -> gains) reads back as the same Kelvin/tint. */
    @Test fun cameraNeutralRoundTrips() {
        val camXyz = doubleArrayOf(0.70, -0.15, -0.05, -0.45, 1.25, 0.20, -0.08, 0.20, 0.60)
        for ((k, tint) in listOf(3000f to 1f, 5500f to 1f, 8000f to 1f, 5000f to 1.1f, 4000f to 0.9f)) {
            val n = RawWhiteBalance.cameraNeutral(k, tint, camXyz)
            assertEquals("editor K at $k/$tint", k, RawWhiteBalance.asShot(doubleArrayOf(1 / n[0], 1.0, 1 / n[2]), camXyz)!!.first, k * 0.01f)
            val (k2, t2) = RawWhiteBalance.cameraKelvinTint(n, camXyz)!!
            assertEquals(k, k2, k * 0.01f)
            assertEquals(tint, t2, 0.005f)
        }
    }

    /** A small tint is a small colour change (it once blew up into a strong cast). */
    @Test fun smallTintIsASmallChange() {
        val camXyz = doubleArrayOf(0.70, -0.15, -0.05, -0.45, 1.25, 0.20, -0.08, 0.20, 0.60)
        val a = RawWhiteBalance.cameraNeutral(4400f, 1f, camXyz)
        val b = RawWhiteBalance.cameraNeutral(4400f, 1.03f, camXyz)
        assertTrue(kotlin.math.abs(b[0] / a[0] - 1) < 0.06 && kotlin.math.abs(b[2] / a[2] - 1) < 0.06)
    }
}
