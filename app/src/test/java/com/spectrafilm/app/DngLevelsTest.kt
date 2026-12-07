package com.spectrafilm.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DngLevelsTest {
    /** The tag layout DngCreator writes (seen on an OPPO X9U DNG): one CFA IFD. */
    private fun tiff(): ByteBuffer {
        val b = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN)
        b.put('I'.code.toByte()).put('I'.code.toByte()).putShort(42).putInt(8)
        b.position(8)
        b.putShort(5)
        fun entry(tag: Int, type: Int, count: Int, value: Int) { b.putShort(tag.toShort()).putShort(type.toShort()).putInt(count).putInt(value) }
        entry(262, 3, 1, 32803)        // Photometric = CFA (inline SHORT)
        entry(50714, 5, 4, 100)        // BlackLevel RATIONAL x4 at 100
        entry(50717, 4, 1, 1023)       // WhiteLevel LONG inline
        entry(51041, 12, 2, 140)       // NoiseProfile DOUBLE x2 at 140
        entry(50730, 10, 1, 180)       // BaselineExposure SRATIONAL at 180
        b.putInt(0)                    // no next IFD
        b.position(100)
        repeat(4) { b.putInt(6400).putInt(100) }  // 64.00
        b.position(140)
        b.putDouble(6.4e-5).putDouble(1.2e-7)
        b.position(180)
        b.putInt(0).putInt(100)        // 0/100, as DngCreator writes
        return b
    }

    @Test
    fun scalesLevelsAndNoise() {
        val b = tiff()
        assertTrue(DngLevels.scale(b, 64, 8.0))
        repeat(4) { assertEquals(6400 * 64, b.getInt(100 + 8 * it)); assertEquals(100, b.getInt(104 + 8 * it)) }
        assertEquals(1023 * 64, b.getInt(8 + 2 + 12 * 2 + 8))
        assertEquals(8e-6, b.getDouble(140), 1e-12)
        assertEquals(1.5e-8, b.getDouble(148), 1e-15)
        assertEquals(0, b.getInt(180))  // no baseline change by default
    }

    @Test
    fun readsNoiseModelAfterAMerge() {
        val b = tiff()
        assertTrue(DngLevels.scale(b, 64, 8.0, baselineEv = 1.5))
        val n = DngLevels.noise(b)!!
        assertEquals(8e-6, n.s, 1e-12)
        assertEquals(1.5e-8, n.o, 1e-15)
        assertEquals(1.5, n.baselineEv, 1e-9)
    }

    @Test
    fun jpegChromaNoiseFollowsTheNoise() {
        val base = jpegChromaNoise(DngNoise(1e-4, 1e-7, 0.0))   // ISO ~50
        val high = jpegChromaNoise(DngNoise(6.4e-3, 4e-5, 0.0))  // ISO ~3200
        val merged = jpegChromaNoise(DngNoise(6.4e-3 / 8, 4e-5 / 8, 0.0))  // 8 frames merged
        assertTrue("base $base", base in 10f..35f)
        assertTrue("merged $merged < high $high", merged < high && base < merged)
        assertEquals(80f, jpegChromaNoise(DngNoise(1.0, 1.0, 0.0)), 0f)
        // Highlight protection darkened the shot: its shadows are pushed, more noise to clean.
        assertTrue(jpegChromaNoise(DngNoise(1e-4, 1e-7, 2.0)) > base)
    }

    @Test
    fun raisesBaselineExposure() {
        val b = tiff()
        assertTrue(DngLevels.scale(b, 64, 8.0, baselineEv = 5.0 / 3))
        assertEquals(167, b.getInt(180))
        assertEquals(100, b.getInt(184))
    }

    @Test
    fun highlightProtectionStaysWithinTheBurstBudget() {
        assertEquals(0.0, highlightProtectionEv(0.0005f, 8), 1e-9)   // nothing clipping
        assertEquals(1.0, highlightProtectionEv(0.001f, 8), 1e-9)    // just clipping: 1 EV
        assertEquals(2.0, highlightProtectionEv(0.05f, 8), 1e-9)     // heavy: capped at 8 frames' 2 EV
        assertEquals(1.0, highlightProtectionEv(0.05f, 2), 1e-9)     // 2 frames pay back 1 EV
        assertEquals(0.0, highlightProtectionEv(0.05f, 1), 1e-9)     // single shots are never darkened
    }

    @Test
    fun ignoresNonCfaIfd() {
        val b = tiff()
        b.putShort(8 + 2 + 8, 2)  // Photometric = RGB
        assertTrue(!DngLevels.scale(b, 64, 8.0))
        assertEquals(1023, b.getInt(8 + 2 + 12 * 2 + 8))
    }

    @Test
    fun bracketPlanSpansHighlightsAndShadows() {
        // Nothing clipping, bright scene (1/500): no short darkening, long frames +2 EV.
        BracketPlan(0.0, 2.0, 2).let { assertEquals(it, bracketPlan(0.0001f, 8, true, 2_000_000L, BRACKET_LONG_CAP_NS)) }
        // A blown lamp: short frames darker (1.5 EV at 0.1%), long ones capped at 1/20 s.
        val p = bracketPlan(0.001f, 9, true, 25_000_000L, BRACKET_LONG_CAP_NS)
        assertEquals(1.33, p.shortEv, 0.01)
        assertEquals(1.0, p.longEv, 1e-9)
        assertEquals(3, p.shortFrames)
        // Heavy clipping caps at 4 EV; already at the cap no long boost; protection off = no darkening.
        assertEquals(4.0, bracketPlan(0.5f, 6, true, 60_000_000L, BRACKET_LONG_CAP_NS).shortEv, 1e-9)
        assertEquals(0.0, bracketPlan(0.5f, 6, true, 60_000_000L, BRACKET_LONG_CAP_NS).longEv, 1e-9)
        assertEquals(0.0, bracketPlan(0.5f, 6, false, 1_000_000L, BRACKET_LONG_CAP_NS).shortEv, 1e-9)
    }

    @Test
    fun splitsShotAndReadNoiseDivisors() {
        val b = tiff()
        assertTrue(DngLevels.scale(b, 64, 2.0, readNoiseDivisor = 8.0))
        assertEquals(3.2e-5, b.getDouble(140), 1e-12)
        assertEquals(1.5e-8, b.getDouble(148), 1e-15)
    }
}
