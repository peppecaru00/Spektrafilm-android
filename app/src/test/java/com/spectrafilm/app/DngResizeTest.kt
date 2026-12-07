package com.spectrafilm.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DngResizeTest {
    /** A DngCreator-shaped DNG: 4x2 image, one strip per row at 400 and 408, a gain map. */
    private fun dng(): ByteBuffer {
        val b = ByteBuffer.allocate(416).order(ByteOrder.LITTLE_ENDIAN)
        b.put('I'.code.toByte()).put('I'.code.toByte()).putShort(42).putInt(8)
        b.position(8)
        b.putShort(9)
        fun entry(tag: Int, type: Int, count: Int, value: Int) { b.putShort(tag.toShort()).putShort(type.toShort()).putInt(count).putInt(value) }
        entry(256, 4, 1, 4)              // width
        entry(257, 4, 1, 2)              // length
        entry(273, 4, 2, 200)            // strip offsets at 200
        entry(278, 4, 1, 1)              // a strip per row
        entry(279, 4, 2, 208)            // strip byte counts at 208
        entry(50719, 4, 2, 216)          // DefaultCropOrigin
        entry(50720, 4, 2, 224)          // DefaultCropSize
        entry(50829, 4, 4, 232)          // ActiveArea
        entry(51009, 7, 44, 260)         // OpcodeList2: one GainMap, 16 bytes of its params
        b.putInt(0)
        b.position(200); b.putInt(400).putInt(408)
        b.position(208); b.putInt(8).putInt(8)
        b.position(216); b.putInt(1).putInt(1)
        b.position(224); b.putInt(2).putInt(1)
        b.position(232); b.putInt(0).putInt(0).putInt(2).putInt(4)
        val be = b.duplicate().order(ByteOrder.BIG_ENDIAN)
        be.position(260); be.putInt(1).putInt(9).putInt(0x01030000).putInt(0).putInt(16)
        be.putInt(1).putInt(0).putInt(2).putInt(4)  // top, left, bottom, right: the map of CFA row 1
        return b
    }

    @Test
    fun scalesGeometryAndPointsOneStripAtTheEnd() {
        val h = DngResize.header(dng(), 8, 4)
        assertNotNull(h); h!!
        assertEquals(400, h.limit())
        fun value(entry: Int) = h.getInt(8 + 2 + 12 * entry + 8)
        fun count(entry: Int) = h.getInt(8 + 2 + 12 * entry + 4)
        assertEquals(8, value(0)); assertEquals(4, value(1))
        assertEquals(1, count(2)); assertEquals(400, value(2))
        assertEquals(4, value(3))
        assertEquals(1, count(4)); assertEquals(8 * 4 * 2, value(4))
        assertEquals(listOf(2, 2), listOf(h.getInt(216), h.getInt(220)))
        assertEquals(listOf(4, 2), listOf(h.getInt(224), h.getInt(228)))
        assertEquals(listOf(0, 0, 4, 8), (0 until 4).map { h.getInt(232 + 4 * it) })
        val be = h.duplicate().order(ByteOrder.BIG_ENDIAN)
        assertEquals(listOf(1, 0, 4, 8), (0 until 4).map { be.getInt(280 + 4 * it) })
    }
}
