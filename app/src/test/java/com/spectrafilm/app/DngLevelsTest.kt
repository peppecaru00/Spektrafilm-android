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
        b.putShort(4)
        fun entry(tag: Int, type: Int, count: Int, value: Int) { b.putShort(tag.toShort()).putShort(type.toShort()).putInt(count).putInt(value) }
        entry(262, 3, 1, 32803)        // Photometric = CFA (inline SHORT)
        entry(50714, 5, 4, 100)        // BlackLevel RATIONAL x4 at 100
        entry(50717, 4, 1, 1023)       // WhiteLevel LONG inline
        entry(51041, 12, 2, 140)       // NoiseProfile DOUBLE x2 at 140
        b.putInt(0)                    // no next IFD
        b.position(100)
        repeat(4) { b.putInt(6400).putInt(100) }  // 64.00
        b.position(140)
        b.putDouble(6.4e-5).putDouble(1.2e-7)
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
    }

    @Test
    fun ignoresNonCfaIfd() {
        val b = tiff()
        b.putShort(8 + 2 + 8, 2)  // Photometric = RGB
        assertTrue(!DngLevels.scale(b, 64, 8.0))
        assertEquals(1023, b.getInt(8 + 2 + 12 * 2 + 8))
    }
}
