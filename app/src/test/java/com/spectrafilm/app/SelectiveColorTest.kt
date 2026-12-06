package com.spectrafilm.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SelectiveColorTest {

    @Test
    fun bandWeightsSumToOneAllAroundTheCircle() {
        var h = 0f
        while (h < 360f) {
            var sum = 0f
            SelectiveColor.forEachWeight(h) { _, w -> sum += w }
            assertEquals("hue $h", 1f, sum, 1e-5f)
            h += 0.5f
        }
    }

    @Test
    fun greysAreUntouchedAndOnlyTheEditedBandMoves() {
        val noReds = SelectiveColor.NONE.withBand(0, s = -100f)
        val grey = floatArrayOf(0.18f, 0.18f, 0.18f)
        noReds.applyLinear(grey)
        assertArrayEquals(floatArrayOf(0.18f, 0.18f, 0.18f), grey, 1e-4f)

        val red = floatArrayOf(0.6f, 0.05f, 0.04f)
        noReds.applyLinear(red)
        assertTrue("red lost its chroma: ${red.toList()}", abs(red[0] - red[1]) < 0.05f)

        val blue = floatArrayOf(0.03f, 0.08f, 0.6f)
        noReds.applyLinear(blue)
        assertArrayEquals(floatArrayOf(0.03f, 0.08f, 0.6f), blue, 1e-3f)
    }

    @Test
    fun recipeFormRoundTrips() {
        val sc = SelectiveColor.NONE.withBand(2, h = 10f, s = -20f, l = 30f)
        assertEquals(sc, SelectiveColor.fromList(sc.toList()))
        assertEquals(null, SelectiveColor.fromList(listOf(1f)))
    }
}
