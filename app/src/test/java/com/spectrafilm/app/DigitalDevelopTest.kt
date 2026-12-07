package com.spectrafilm.app

import com.spectrafilm.engine.SpektraEngine
import com.spectrafilm.engine.SpektraParams
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DigitalDevelopTest {
    @Test fun toneKeepsBlackLandsMidGreyAndRollsOff() {
        assertEquals(0f, DigitalDevelop.tone(0f), 0f)
        assertEquals(0.214f, DigitalDevelop.tone(0.18f), 0.01f)     // ~ sRGB 0.5
        var last = -1f
        for (i in 0..400) { val v = DigitalDevelop.tone(i / 20f); assertTrue(v >= last); last = v }
        assertTrue(DigitalDevelop.tone(4f) in 0.9f..1f)              // soft shoulder, not a clip
    }

    @Test fun aBlownSkyFadesToWhiteNotCyan() {
        // A daylight window (blue-white) ramping from mid-grey to far over white: past the shoulder
        // the tint (how far red trails blue) only shrinks, so no cyan band before the clip.
        var last = Float.MAX_VALUE
        var k = 0.18f
        while (k < 64f) {
            val px = DigitalDevelop.developSrgb(0.8f * k, 0.9f * k, 1.0f * k)
            val tint = px[2] - px[0]
            if (px.max() > 0.85f) assertTrue("k=$k ${px.toList()}", tint <= last + 1e-4f)
            last = tint
            k *= 1.1f
        }
        assertTrue("blown is white: $last", last < 0.01f)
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
