/*
 * Spektrafilm for Android — lens distortion the camera corrects in its viewfinder but not in
 * the RAW, measured per device and written into each DNG. GPLv3.
 *
 * Camera2 reports no distortion on these phones (android.lens.distortion is all zero; the
 * vendor keeps its calibration in a private blob), yet the HAL warps every processed stream.
 * Each model here was fitted by matching a RAW frame to the corrected YUV frame of the same
 * capture (the debug SensorProbeActivity's calib mode). It is written into the DNG's
 * OpcodeList3 WarpRectilinear, which DngCreator emits with identity terms, so the editor (and
 * any DNG reader that applies opcodes) frames the photo as the viewfinder did.
 */
package com.spectrafilm.app

import android.os.Build
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The DNG WarpRectilinear model: for a corrected pixel at distance r from the optical centre
 * ([cx], [cy], 0..1 of the image; r = 1 at the farthest corner), the uncorrected image is
 * sampled at centre + offset * (k0 + k1 r^2 + k2 r^4 + k3 r^6).
 */
data class LensDistortion(val cx: Double, val cy: Double, val k: DoubleArray) {
    override fun equals(other: Any?) = other is LensDistortion && cx == other.cx && cy == other.cy && k.contentEquals(other.k)
    override fun hashCode() = (cx.hashCode() * 31 + cy.hashCode()) * 31 + k.contentHashCode()

    companion object {
        // shortcut: measured on the Find X9 Ultra only (2026-12-07). Only its ultra-wide is
        // corrected by the camera (up to ~230 px at the corners); the 1x, 3x and periscope
        // streams match their RAW within 2 px. Add other phones as measured.
        // The fit keeps r*f(r) rising out to the corner (slope >= 0.1): the measured correction
        // flattens there, and a curve that folds back makes Lightroom and Android's DNG decoder
        // reject the file. That costs ~10 px in the outermost corners (measured to r = 0.85).
        internal val x9Ultra = mapOf(
            "3" to LensDistortion(0.49335, 0.48725, doubleArrayOf(1.00372, -0.09318, 0.31744, -0.31606)),
        )

        private fun table(): Map<String, LensDistortion> =
            if (Build.MANUFACTURER.equals("OPPO", ignoreCase = true) && Build.MODEL in setOf("CPH2841")) x9Ultra else emptyMap()

        /** The correction for a lens: its own id, or the physical sensor behind a logical camera of the same focal length. */
        fun forLens(lensId: String, physicalIds: Set<String>, focal: (String) -> Float?): LensDistortion? {
            val t = table()
            t[lensId]?.let { return it }
            val f = focal(lensId) ?: return null
            return physicalIds.firstOrNull { id -> t[id] != null && focal(id)?.let { kotlin.math.abs(it - f) < 0.05f } == true }?.let { t[it] }
        }
    }
}

internal object DngWarp {
    private const val TAG_OPCODE_LIST3 = 51022
    private const val OPCODE_WARP_RECTILINEAR = 1

    /**
     * Write [d] into every plane of the WarpRectilinear in [dng]'s IFD0 OpcodeList3 ([dng]:
     * the whole file, writable). False when it has none (then nothing changes).
     */
    fun patch(dng: ByteBuffer, d: LensDistortion): Boolean {
        val b = dng.duplicate().order(if (dng.get(0) == 'I'.code.toByte()) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
        val ifd = b.getInt(4)
        val n = b.getShort(ifd).toInt() and 0xFFFF
        val entry = (0 until n).map { ifd + 2 + 12 * it }.firstOrNull { (b.getShort(it).toInt() and 0xFFFF) == TAG_OPCODE_LIST3 } ?: return false
        val count = b.getInt(entry + 4)
        val start = if (count <= 4) entry + 8 else b.getInt(entry + 8)
        val end = start.toLong() + count
        if (start < 0 || end > b.limit()) return false
        val be = dng.duplicate().order(ByteOrder.BIG_ENDIAN)  // opcode lists are always big-endian
        var p = start + 4
        repeat(be.getInt(start)) {
            if (p + 16 > end) return false
            val id = be.getInt(p)
            val size = be.getInt(p + 12)
            val q = p + 16
            if (size < 0 || q + size > end) return false
            if (id == OPCODE_WARP_RECTILINEAR) {
                val planes = be.getInt(q)
                if (planes !in 1..4 || size < 4 + planes * 48 + 16) return false
                for (pl in 0 until planes) {
                    val o = q + 4 + pl * 48
                    for (i in 0 until 4) be.putDouble(o + 8 * i, d.k[i])
                    be.putDouble(o + 32, 0.0)
                    be.putDouble(o + 40, 0.0)
                }
                be.putDouble(q + 4 + planes * 48, d.cx)
                be.putDouble(q + 4 + planes * 48 + 8, d.cy)
                return true
            }
            p = q + size
        }
        return false
    }
}
