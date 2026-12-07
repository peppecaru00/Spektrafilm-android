package com.spectrafilm.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DngWarpTest {
    /** A little-endian DNG whose OpcodeList3 holds a GainMap-like opcode, then DngCreator's identity WarpRectilinear. */
    private fun dng(withWarp: Boolean = true): ByteBuffer {
        val b = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN)
        b.put('I'.code.toByte()).put('I'.code.toByte()).putShort(42).putInt(8)
        b.position(8)
        b.putShort(1)
        val size = 4 + 16 + 8 + 16 + 4 + 48 + 16
        b.putShort(51022.toShort()).putShort(7).putInt(size).putInt(64)
        b.putInt(0)
        val be = b.duplicate().order(ByteOrder.BIG_ENDIAN)
        be.position(64)
        be.putInt(2)
        be.putInt(9).putInt(0x01030000).putInt(0).putInt(8).putInt(0).putInt(0)
        be.putInt(if (withWarp) 1 else 7).putInt(0x01030000).putInt(1).putInt(4 + 48 + 16)
        be.putInt(1).putDouble(1.0).putDouble(0.0).putDouble(0.0).putDouble(0.0).putDouble(0.0).putDouble(0.0)
        be.putDouble(0.5).putDouble(0.5)
        return b
    }

    @Test
    fun writesTheModelIntoTheWarp() {
        val d = LensDistortion(0.49155, 0.48371, doubleArrayOf(1.00511, -0.11178, 0.38439, -0.38175))
        val b = dng()
        assertTrue(DngWarp.patch(b, d))
        val be = b.duplicate().order(ByteOrder.BIG_ENDIAN)
        val q = 64 + 4 + 24 + 16  // the warp's params
        assertEquals(1, be.getInt(q))
        for (i in 0 until 4) assertEquals(d.k[i], be.getDouble(q + 4 + 8 * i), 0.0)
        assertEquals(0.0, be.getDouble(q + 4 + 32), 0.0)
        assertEquals(d.cx, be.getDouble(q + 52), 0.0)
        assertEquals(d.cy, be.getDouble(q + 60), 0.0)
        // The opcode before it is untouched.
        assertEquals(9, be.getInt(68))
    }

    @Test
    fun leavesADngWithoutAWarpAlone() {
        val b = dng(withWarp = false)
        val before = b.array().copyOf()
        assertFalse(DngWarp.patch(b, LensDistortion(0.5, 0.5, doubleArrayOf(1.0, 0.1, 0.0, 0.0))))
        assertTrue(before.contentEquals(b.array()))
    }

    @Test
    fun everyModelKeepsRisingToTheCorner() {
        for ((id, d) in LensDistortion.x9Ultra) {
            for (i in 0..200) {
                val r = i / 200.0
                val slope = d.k[0] + 3 * d.k[1] * r * r + 5 * d.k[2] * Math.pow(r, 4.0) + 7 * d.k[3] * Math.pow(r, 6.0)
                assertTrue("lens $id folds back at r=$r", slope > 0.05)
            }
        }
    }
}
