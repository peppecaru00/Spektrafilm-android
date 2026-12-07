/*
 * Spektrafilm for Android — give a DngCreator DNG a larger image. GPLv3.
 *
 * DngCreator only writes images of the size the camera characteristics describe (the binned
 * 12 MP array), but the full-resolution sensor modes deliver 2x that in each direction. So
 * the DNG is written at the normal size with a blank image, and [header] returns its bytes up
 * to the image, re-pointed at one strip of the new size: width, length, strips, the default
 * crop, the active area and the lens-shading gain maps' pixel rectangles scale with the image
 * (the gain maps' spacing and origin are relative, so they already fit). Append the
 * width*height*2 image bytes to it.
 */
package com.spectrafilm.app

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object DngResize {
    private const val TAG_WIDTH = 256
    private const val TAG_LENGTH = 257
    private const val TAG_STRIP_OFFSETS = 273
    private const val TAG_ROWS_PER_STRIP = 278
    private const val TAG_STRIP_BYTE_COUNTS = 279
    private const val TAG_CROP_ORIGIN = 50719
    private const val TAG_CROP_SIZE = 50720
    private const val TAG_ACTIVE_AREA = 50829
    private val TAG_OPCODE_LISTS = setOf(51008, 51009, 51022)
    private const val OPCODE_GAIN_MAP = 9

    /** [dng]: a whole one-IFD, strip-per-row DNG, image last. Null when it is not one. */
    fun header(dng: ByteBuffer, width: Int, height: Int): ByteBuffer? {
        val src = dng.duplicate().order(if (dng.get(0) == 'I'.code.toByte()) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
        val ifd = src.getInt(4)
        val n = src.getShort(ifd).toInt() and 0xFFFF
        val entries = (0 until n).associateBy({ src.getShort(ifd + 2 + 12 * it).toInt() and 0xFFFF }, { ifd + 2 + 12 * it })
        val strips = entries[TAG_STRIP_OFFSETS] ?: return null
        val w0 = entries[TAG_WIDTH]?.let { uint(src, it, 0) } ?: return null
        val h0 = entries[TAG_LENGTH]?.let { uint(src, it, 0) } ?: return null
        val firstStrip = (0 until src.getInt(strips + 4)).minOf { uint(src, strips, it) }
        val end = ((firstStrip + 1) / 2 * 2).toInt()  // image starts word-aligned
        val out = ByteBuffer.allocate(end).order(src.order())
        out.put(src.duplicate().apply { position(0); limit(end) })
        val sx = width.toDouble() / w0
        val sy = height.toDouble() / h0
        fun setLong(e: Int, v: Long) { out.putShort(e + 2, 4); out.putInt(e + 4, 1); out.putInt(e + 8, v.toInt()) }
        entries[TAG_WIDTH]?.let { setLong(it, width.toLong()) }
        entries[TAG_LENGTH]?.let { setLong(it, height.toLong()) }
        entries[TAG_ROWS_PER_STRIP]?.let { setLong(it, height.toLong()) }
        setLong(strips, end.toLong())
        entries[TAG_STRIP_BYTE_COUNTS]?.let { setLong(it, width.toLong() * height * 2) }
        // (horizontal, vertical) pairs; ActiveArea is (top, left, bottom, right).
        entries[TAG_CROP_ORIGIN]?.let { scaleEach(out, it) { i -> if (i % 2 == 0) sx else sy } }
        entries[TAG_CROP_SIZE]?.let { scaleEach(out, it) { i -> if (i % 2 == 0) sx else sy } }
        entries[TAG_ACTIVE_AREA]?.let { scaleEach(out, it) { i -> if (i % 2 == 0) sy else sx } }
        for (tag in TAG_OPCODE_LISTS) entries[tag]?.let { scaleGainMaps(out, at(out, it), sx, sy) }
        out.position(0)
        return out
    }

    /** Where entry [e]'s values are: inline in the entry, or at its offset. */
    private fun at(b: ByteBuffer, e: Int): Int {
        val bytes = b.getInt(e + 4) * size(b.getShort(e + 2).toInt())
        return if (bytes <= 4) e + 8 else b.getInt(e + 8)
    }

    private fun size(type: Int) = when (type) { 3 -> 2; 4, 9, 11, 13 -> 4; 5, 10, 12 -> 8; else -> 1 }

    private fun uint(b: ByteBuffer, e: Int, i: Int): Long {
        val type = b.getShort(e + 2).toInt()
        val p = at(b, e) + i * size(type)
        return if (type == 3) (b.getShort(p).toLong() and 0xFFFF) else (b.getInt(p).toLong() and 0xFFFFFFFFL)
    }

    /** Multiply each SHORT, LONG or RATIONAL (numerator) value of entry [e] by [factor](index). */
    private fun scaleEach(b: ByteBuffer, e: Int, factor: (Int) -> Double) {
        val type = b.getShort(e + 2).toInt()
        val base = at(b, e)
        for (i in 0 until b.getInt(e + 4)) {
            val p = base + i * size(type)
            when (type) {
                3 -> b.putShort(p, Math.round((b.getShort(p).toInt() and 0xFFFF) * factor(i)).toInt().toShort())
                4, 5 -> b.putInt(p, Math.round((b.getInt(p).toLong() and 0xFFFFFFFFL) * factor(i)).toInt())
            }
        }
    }

    /** An opcode list (always big-endian): each GainMap's Top, Left, Bottom, Right scale. */
    private fun scaleGainMaps(b: ByteBuffer, start: Int, sx: Double, sy: Double) {
        val be = b.duplicate().order(ByteOrder.BIG_ENDIAN)
        var p = start + 4
        repeat(be.getInt(start)) {
            val id = be.getInt(p)
            val params = be.getInt(p + 12)
            val q = p + 16
            if (id == OPCODE_GAIN_MAP) {
                // Top and left are each map's CFA position (0 or 1) and keep it; bottom and right scale.
                for (k in 0 until 4) {
                    val v = be.getInt(q + 4 * k).toLong() and 0xFFFFFFFFL
                    val f = if (k % 2 == 0) sy else sx
                    be.putInt(q + 4 * k, if (k < 2) (Math.round((v - v % 2) * f) + v % 2).toInt() else Math.round(v * f).toInt())
                }
            }
            p = q + params
        }
    }
}
