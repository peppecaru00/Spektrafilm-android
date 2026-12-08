package com.spectrafilm.app

import org.junit.Assert.assertEquals
import org.junit.Test

class AutoBurstTest {
    private val fast = 10_000_000L  // 1/100 s

    @Test
    fun moreFramesInLessLight() {
        assertEquals(3, autoBurstFrames(100, fast))
        assertEquals(4, autoBurstFrames(800, fast))
        assertEquals(6, autoBurstFrames(2500, fast))
        assertEquals(8, autoBurstFrames(5000, fast))
        assertEquals(12, autoBurstFrames(12800, fast))
    }

    @Test
    fun clippedHighlightsBuyMoreFrames() {
        assertEquals(3, framesForHighlights(0f, 3, 12))  // nothing blown: no extra frames
        assertEquals(4, framesForHighlights(0.002f, 3, 12))  // a little blown: 1.33 EV, 4 frames
        assertEquals(8, framesForHighlights(0.05f, 3, 12))  // lots blown: the 2 EV cap, 8 frames
        assertEquals(8, framesForHighlights(0.05f, 8, 8))  // manual count: unchanged
    }

    @Test
    fun longShuttersKeepTheBurstShort() {
        assertEquals(4, autoBurstFrames(12800, 500_000_000L))  // 1/2 s: ~2 s in all
        assertEquals(3, autoBurstFrames(12800, 2_000_000_000L))  // never fewer than 3
        assertEquals(12, autoBurstFrames(12800, 0L))  // no exposure reported yet
    }
}
