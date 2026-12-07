/*
 * Spektrafilm for Android — full-resolution ("HR") sensor modes, per measured device. GPLv3.
 *
 * Camera2 lists only the binned 12 MP RAW on these phones. The vendor HAL still streams the
 * sensor's full-resolution mode when a RAW10 reader of that size (usage with the RENDERSCRIPT
 * bit, which skips cameraserver's size rounding) is configured with OPPO's photo operating
 * mode and the engineering "mode select" session key naming the sensor mode. Each mode here
 * was captured and checked on the device (whole frame filled, colour order, brightness).
 */
package com.spectrafilm.app

import android.os.Build

/**
 * [physicalId]'s full-resolution mode [sensorMode]: a [width] x [height] RAW10, Bayer in the
 * binned mode's colour order, or quad-Bayer ([quad]) that needs a remosaic. At the same ISO
 * and shutter it reads [ev] stops darker than the binned mode; the DNG's BaselineExposure
 * gives that back.
 */
data class HiResMode(
    val physicalId: String, val width: Int, val height: Int, val sensorMode: Int, val quad: Boolean, val ev: Double,
) {
    val megapixels: Int get() = Math.round(width.toDouble() * height / 1e6).toInt()
}

object HiResModes {
    /** OPPO's photo operating mode, under which the HAL honours the mode select. */
    const val OPERATING_MODE = 0x8009
    const val MODE_SELECT_KEY = "com.oplus.engineercamera.agingtest.mode.select"
    /** CPU read + RENDERSCRIPT: cameraserver then passes the unlisted size on to the HAL. */
    const val READER_USAGE = 0x100003L

    // shortcut: measured on the Find X9 Ultra only (2026-12-07); the 200 MP readouts (main and
    // 3x, mode 0) stall the HAL, so 50 MP is the ceiling there. Add other phones as measured.
    private val x9Ultra = mapOf(
        "2" to HiResMode("2", 8160, 6128, 12, quad = false, ev = 0.0),   // main 1x, 200 MP sensor, binned 2x2
        "3" to HiResMode("3", 8192, 6144, 0, quad = false, ev = 0.98),   // ultra-wide
        "4" to HiResMode("4", 8192, 6144, 8, quad = true, ev = 0.19),    // 3x, 200 MP sensor: no hardware remosaic
        "5" to HiResMode("5", 8192, 6144, 0, quad = false, ev = 0.67),   // periscope
    )

    private fun table(): Map<String, HiResMode> =
        if (Build.MANUFACTURER.equals("OPPO", ignoreCase = true) && Build.MODEL in setOf("CPH2841")) x9Ultra else emptyMap()

    /** The HR mode of a lens: its own id, or the physical sensor behind a logical camera of the same focal length. */
    fun forLens(lensId: String, physicalIds: Set<String>, focal: (String) -> Float?): HiResMode? {
        if (Build.VERSION.SDK_INT < 29) return null  // ImageReader usage and SessionConfiguration
        val t = table()
        t[lensId]?.let { return it }
        val f = focal(lensId) ?: return null
        return physicalIds.mapNotNull { t[it] }.firstOrNull { m -> focal(m.physicalId)?.let { kotlin.math.abs(it - f) < 0.05f } == true }
    }
}
