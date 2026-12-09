/*
 * Spektrafilm for Android — full-resolution RAW helpers (native, raw_unpack.h). GPLv3.
 */
package com.spectrafilm.libraw

import java.nio.ByteBuffer

/** RAW10 unpacking and quad-Bayer remosaic for the full-resolution sensor modes. */
object RawUnpack {
    init {
        System.loadLibrary("sfraw")
    }

    /** Android RAW10 [src] into dense native-order 16-bit [dst] (direct, w*h*2 bytes). */
    fun unpackRaw10(src: ByteBuffer, rowStride: Int, width: Int, height: Int, dst: ByteBuffer): Boolean =
        nativeUnpackRaw10(src, rowStride, width, height, dst)

    /**
     * Quad-Bayer [src] (each colour a 2x2 block) to Bayer [dst], both dense 16-bit. [cfa] is the
     * colour (0 R, 1 G, 2 B) at (y&1)*2+(x&1); [gain] the white balance per colour; [black] per position;
     * [white] the clip level (pixels next to a clipped one get no invented colour).
     */
    fun remosaicQuad(src: ByteBuffer, width: Int, height: Int, cfa: IntArray, gain: FloatArray, black: FloatArray, white: Float, dst: ByteBuffer): Boolean =
        nativeRemosaicQuad(src, width, height, cfa, gain, black, white, dst)

    /** A zeroed native-order direct buffer of [bytes] outside the Java heap; null when out of memory. Free it with [free]. */
    fun alloc(bytes: Long): ByteBuffer? = nativeAlloc(bytes)?.order(java.nio.ByteOrder.nativeOrder())

    /** Release a buffer from [alloc]; it must not be used afterwards. */
    fun free(buf: ByteBuffer) = nativeFree(buf)

    /**
     * In place on a decoded linear RGB float image ([rgb] direct, w*h*3 floats): multiply by
     * [gain], then the decoder's wavelet noise reduction ([luma], [chroma] 0..100).
     */
    fun developBase(rgb: ByteBuffer, width: Int, height: Int, gain: Float, luma: Float, chroma: Float): Boolean =
        nativeDevelopBase(rgb, width, height, gain, luma, chroma)

    private external fun nativeDevelopBase(rgb: ByteBuffer, width: Int, height: Int, gain: Float, luma: Float, chroma: Float): Boolean
    private external fun nativeAlloc(bytes: Long): ByteBuffer?
    private external fun nativeFree(buf: ByteBuffer)
    private external fun nativeUnpackRaw10(src: ByteBuffer, rowStride: Int, width: Int, height: Int, dst: ByteBuffer): Boolean
    private external fun nativeRemosaicQuad(src: ByteBuffer, width: Int, height: Int, cfa: IntArray, gain: FloatArray, black: FloatArray, white: Float, dst: ByteBuffer): Boolean
}
