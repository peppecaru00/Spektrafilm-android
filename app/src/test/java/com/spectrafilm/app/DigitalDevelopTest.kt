package com.spectrafilm.app

import com.spectrafilm.engine.SpektraEngine
import com.spectrafilm.engine.SpektraParams
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DigitalDevelopTest {
    @Test fun isNeutralLinearToSrgb() {
        // No tone curve: mid-grey is plain sRGB-encoded 0.18, white is white, over-white clips.
        assertEquals(0.461f, DigitalDevelop.developSrgb(0.18f, 0.18f, 0.18f)[1], 0.005f)
        assertEquals(1f, DigitalDevelop.developSrgb(1f, 1f, 1f)[1], 0.002f)
        assertEquals(1f, DigitalDevelop.developSrgb(4f, 4f, 4f)[1], 1e-6f)
    }

    @Test fun contrastCurveMatchesTheEnginesMonotoneCubic() {
        // An S-curve: through its points, monotone, steeper than identity in the middle.
        val lut = DigitalDevelop.Curves.lut(listOf(0f to 0f, 0.25f to 0.18f, 0.75f to 0.82f, 1f to 1f))!!
        assertEquals(0.18f, lut[256], 1e-3f)
        assertEquals(0.82f, lut[768], 1e-3f)
        for (i in 1 until lut.size) assertTrue(lut[i] >= lut[i - 1])
        assertTrue(lut[640] - lut[384] > 0.25f)
        // On y = x it is no curve at all.
        assertEquals(null, DigitalDevelop.Curves.lut(listOf(0f to 0f, 1f to 1f)))
    }

    @Test fun bakeIsACompleteNeutralCube() {
        val n = 5
        val text = DigitalDevelop.bake(SpektraParams("f", "p", digital = true), n, SpektraEngine.SHAPER_SRGB).text
        val rows = text.lines().filter { it.isNotBlank() && it[0].isDigit() }.map { l -> l.split(' ').map(String::toFloat) }
        assertEquals(n * n * n, rows.size)
        assertEquals(listOf(0f, 0f, 0f), rows.first())
        // A grey lattice point (r = g = b) stays grey: ProPhoto white is the same white out.
        val grey = rows[2 * n * n + 2 * n + 2]
        assertEquals(grey[0], grey[1], 2e-3f); assertEquals(grey[1], grey[2], 2e-3f)
    }
}
