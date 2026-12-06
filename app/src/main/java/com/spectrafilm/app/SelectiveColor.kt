/*
 * Spektrafilm for Android — selective color (8-band HSL post-engine grade). GPLv3.
 *
 * Lightroom-style hue / saturation / luminance per colour band, applied to the engine OUTPUT in
 * OkLCh, right after Saturation/Vibrance (ColorGrade). Bands blend linearly between neighbouring
 * centres around the hue circle, so every hue gets weights that sum to 1 and there are no seams.
 * Neutrals are left alone: every change is faded in by chroma. All-zero is a strict no-op.
 */
package com.spectrafilm.app

import androidx.compose.runtime.Immutable
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

@Immutable
data class SelectiveColor(
    /** Per band, [-100, 100]: hue shift (±[MAX_HUE_SHIFT_DEG]), saturation and luminance. */
    val hue: List<Float> = ZERO,
    val saturation: List<Float> = ZERO,
    val luminance: List<Float> = ZERO,
) {
    init {
        require(hue.size == BANDS && saturation.size == BANDS && luminance.size == BANDS) {
            "selective color needs $BANDS values per channel"
        }
    }

    val isActive: Boolean get() = (hue + saturation + luminance).any { it != 0f }

    fun withBand(band: Int, h: Float = hue[band], s: Float = saturation[band], l: Float = luminance[band]) = copy(
        hue = hue.toMutableList().also { it[band] = h },
        saturation = saturation.toMutableList().also { it[band] = s },
        luminance = luminance.toMutableList().also { it[band] = l },
    )

    /** Flat [hue x8, saturation x8, luminance x8], the recipe form. */
    fun toList(): List<Float> = hue + saturation + luminance

    /** Grade one linear RGB pixel in place. */
    fun applyLinear(rgb: FloatArray) {
        // linear RGB -> Oklab (Ottosson), same matrices as Oklab.kt
        val l = cbrt(0.4122214708f * rgb[0] + 0.5363325363f * rgb[1] + 0.0514459929f * rgb[2])
        val m = cbrt(0.2119034982f * rgb[0] + 0.6806995451f * rgb[1] + 0.1073969566f * rgb[2])
        val s = cbrt(0.0883024619f * rgb[0] + 0.2817188376f * rgb[1] + 0.6299787005f * rgb[2])
        var lum = 0.2104542553f * l + 0.7936177850f * m - 0.0040720468f * s
        val a = 1.9779984951f * l - 2.4285922050f * m + 0.4505937099f * s
        val b = 0.0259040371f * l + 0.7827717662f * m - 0.8086757660f * s
        var c = sqrt(a * a + b * b)
        if (c < 1e-5f) return
        var h = Math.toDegrees(atan2(b, a).toDouble()).toFloat().let { if (it < 0f) it + 360f else it }

        var dh = 0f; var ds = 0f; var dl = 0f
        forEachWeight(h) { band, w ->
            dh += w * hue[band]; ds += w * saturation[band]; dl += w * luminance[band]
        }
        // Fade every change in with chroma so greys and near-greys stay put.
        val fade = (c / NEUTRAL_CHROMA).coerceAtMost(1f)
        h += dh / 100f * MAX_HUE_SHIFT_DEG * fade
        c *= (1f + ds / 100f * fade).coerceAtLeast(0f)
        lum *= (1f + dl / 100f * MAX_LUM_GAIN * fade).coerceAtLeast(0f)

        val hr = Math.toRadians(h.toDouble())
        val a2 = c * cos(hr).toFloat()
        val b2 = c * sin(hr).toFloat()
        val l2 = lum + 0.3963377774f * a2 + 0.2158037573f * b2
        val m2 = lum - 0.1055613458f * a2 - 0.0638541728f * b2
        val s2 = lum - 0.0894841775f * a2 - 1.2914855480f * b2
        val l3 = l2 * l2 * l2; val m3 = m2 * m2 * m2; val s3 = s2 * s2 * s2
        rgb[0] = 4.0767416621f * l3 - 3.3077115913f * m3 + 0.2309699292f * s3
        rgb[1] = -1.2684380046f * l3 + 2.6097574011f * m3 - 0.3413193965f * s3
        rgb[2] = -0.0041960863f * l3 - 0.7034186147f * m3 + 1.7076147010f * s3
    }

    companion object {
        const val BANDS = 8
        private val ZERO = List(BANDS) { 0f }
        val NONE = SelectiveColor()

        /** OkLCh hue of each band's centre, degrees: red, orange, yellow, green, aqua, blue, purple, magenta. */
        val CENTERS_DEG = floatArrayOf(25f, 55f, 100f, 140f, 195f, 255f, 295f, 335f)
        const val MAX_HUE_SHIFT_DEG = 30f
        const val MAX_LUM_GAIN = 0.5f
        private const val NEUTRAL_CHROMA = 0.04f

        fun fromList(values: List<Float>): SelectiveColor? = if (values.size != BANDS * 3) null else SelectiveColor(
            values.subList(0, BANDS).map { it.coerceIn(-100f, 100f) },
            values.subList(BANDS, 2 * BANDS).map { it.coerceIn(-100f, 100f) },
            values.subList(2 * BANDS, 3 * BANDS).map { it.coerceIn(-100f, 100f) },
        )

        /** The (at most two) bands around hue [h] and their linear weights, which sum to 1. */
        inline fun forEachWeight(h: Float, f: (Int, Float) -> Unit) {
            for (i in 0 until BANDS) {
                val lo = CENTERS_DEG[i]
                val hi = if (i == BANDS - 1) CENTERS_DEG[0] + 360f else CENTERS_DEG[i + 1]
                val x = if (h < lo) h + 360f else h
                if (x in lo..hi) {
                    val t = (x - lo) / (hi - lo)
                    f(i, 1f - t)
                    f((i + 1) % BANDS, t)
                    return
                }
            }
        }

        private fun cbrt(x: Float): Float = Math.cbrt(x.toDouble()).toFloat()
    }
}
