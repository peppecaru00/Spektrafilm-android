/*
 * Spektrafilm for Android — multi-frame RAW merge (native, burst_merge.h). GPLv3.
 */
package com.spectrafilm.libraw

import java.nio.ByteBuffer

/** Merges a burst of Bayer frames (equal or bracketed exposures) into one Bayer frame, still a RAW. */
object BurstMerge {
    init {
        System.loadLibrary("sfraw")
    }

    /** The reference frame (its metadata belongs to the result) and the mean frames merged. */
    data class Result(val reference: Int, val meanFrames: Float)

    /**
     * Merge [frames] (16-bit Bayer, native order, [rowStrides] bytes per row) into [out]
     * (direct, dense width*height*2 bytes), scaled by 2^[outShift] with the black level.
     * [black] is per CFA position (x&1)+2*(y&1); [noiseS]/[noiseO] the Camera2 noise model
     * averaged over the channels. A bracket adds per frame [gains] (output exposure / frame
     * exposure, in (0, 1]: the output is at the shortest frame's exposure), each frame's own
     * noise model, and the frames the reference may be picked from. [frameBlack] (4 per frame,
     * CFA order as [black]) gives each frame its own black; the output then carries the
     * reference's. Null when rejected.
     */
    fun merge(
        frames: List<ByteBuffer>, rowStrides: IntArray, width: Int, height: Int,
        black: FloatArray, white: Float, noiseS: Float, noiseO: Float, outShift: Int, out: ByteBuffer,
        gains: FloatArray? = null, frameNoiseS: FloatArray? = null, frameNoiseO: FloatArray? = null,
        refCandidates: IntArray? = null, frameBlack: FloatArray? = null,
    ): Result? {
        val r = FloatArray(2)
        val ok = nativeMerge(
            frames.toTypedArray(), rowStrides, width, height, black, white, noiseS, noiseO, outShift, out, r,
            gains, frameNoiseS, frameNoiseO, refCandidates, frameBlack,
        )
        return if (ok) Result(r[0].toInt(), r[1]) else null
    }

    private external fun nativeMerge(
        frames: Array<ByteBuffer>, rowStrides: IntArray, width: Int, height: Int, black: FloatArray,
        white: Float, noiseS: Float, noiseO: Float, outShift: Int, out: ByteBuffer, result: FloatArray,
        gains: FloatArray?, frameNoiseS: FloatArray?, frameNoiseO: FloatArray?, refCandidates: IntArray?,
        frameBlack: FloatArray?,
    ): Boolean
}
