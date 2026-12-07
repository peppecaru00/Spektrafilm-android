/*
 * Spektrafilm for Android — RAW white balance in Kelvin. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Kotlin side of the RAW-decode white balance (lib/libraw raw_decoder.cpp), as in the desktop's
 * raw_file_processor.py: [asShot] estimates the camera's as-shot Kelvin/tint from its WB
 * multipliers (_cct_tint_from_wb_multipliers), so the Kelvin slider starts where the shot is;
 * [solveNeutral] finds the Kelvin/tint that makes a tapped pixel neutral (solve_wb_for_aces_rgb).
 * Custom WB in the decoder is a CAT02 adaptation in ACES2065-1 from the scene white T to 6504 K on
 * LibRaw's daylight-balanced output, then a green gain of `tint`; the solve inverts exactly that.
 */
package com.spectrafilm.app

import android.content.Context
import android.net.Uri
import com.spectrafilm.libraw.RawDecoder
import com.spectrafilm.libraw.WhiteBalance
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.exp

object RawWhiteBalance {
    const val MIN_K = 1500f
    const val MAX_K = 12000f
    const val MIN_TINT = 0.5f
    const val MAX_TINT = 1.5f
    private const val REFERENCE_K = 6504.0
    private const val TUNGSTEN_K = 2850f

    private val ACES_XYZ_TO_RGB = doubleArrayOf(
        1.0498110175, 0.0, -0.0000974845,
        -0.4959030231, 1.3733130458, 0.0982400361,
        0.0, 0.0, 0.9912520182,
    )
    private val ACES_RGB_TO_XYZ = inv(ACES_XYZ_TO_RGB)
    private val CAT02 = doubleArrayOf(
        0.7328, 0.4296, -0.1624,
        -0.7036, 1.6975, 0.0061,
        0.0030, 0.0136, 0.9834,
    )
    private val CAT02_INV = inv(CAT02)
    private val PROPHOTO_TO_XYZ = doubleArrayOf(
        0.7976749, 0.1351917, 0.0313534,
        0.2880402, 0.7118741, 0.0000857,
        0.0, 0.0, 0.8252100,
    )
    private val D50 = doubleArrayOf(0.9642, 1.0, 0.8251)
    private val ACES_WHITE = doubleArrayOf(0.32168 / 0.33767, 1.0, (1 - 0.32168 - 0.33767) / 0.33767)
    private val PROPHOTO_TO_ACES = mul(ACES_XYZ_TO_RGB, mul(cat02(D50, ACES_WHITE), PROPHOTO_TO_XYZ))

    private val asShotCache = ConcurrentHashMap<String, Pair<Float, Float>>()

    /** As-shot Kelvin/tint of a RAW, read from its metadata once per file. Blocking (I/O). */
    fun asShotFor(ctx: Context, uri: Uri): Pair<Float, Float>? {
        asShotCache[uri.toString()]?.let { return it }
        val est = runCatching {
            ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                RawDecoder.cameraWhiteBalance(pfd.fd)?.let { (mul, xyz) -> asShot(mul, xyz) }
            }
        }.getOrNull() ?: return null
        asShotCache[uri.toString()] = est
        return est
    }

    /** The Kelvin/tint a mode stands for, with [asShot] filling in the camera's own. */
    fun shown(mode: WhiteBalance, customK: Float, customTint: Float, asShot: Pair<Float, Float>?): Pair<Float, Float> =
        when (mode) {
            WhiteBalance.CUSTOM -> customK to customTint
            WhiteBalance.DAYLIGHT -> REFERENCE_K.toFloat() to 1f
            WhiteBalance.TUNGSTEN -> TUNGSTEN_K to 1f
            else -> asShot ?: (5500f to 1f)
        }

    /**
     * As-shot Kelvin/tint from the camera WB multipliers [camMul] (R,G,B) and LibRaw's XYZ->camera
     * matrix [camXyz] (row-major 3x3). Null when the metadata cannot give one.
     */
    fun asShot(camMul: DoubleArray, camXyz: DoubleArray): Pair<Float, Float>? {
        val (r, g, b) = Triple(camMul[0], camMul[1], camMul[2])
        if (r <= 0 || g <= 0 || b <= 0) return null
        val sensor = doubleArrayOf(g / r, 1.0, g / b)
        if (abs(det(camXyz)) <= 1e-5) return null
        val xyz = mulVec(inv(camXyz), sensor).map { maxOf(it, 1e-6) }
        val norm = doubleArrayOf(xyz[0] / xyz[1], 1.0, xyz[2] / xyz[1])
        val sum = norm.sum()
        val cct = cctFromXy(norm[0] / sum, norm[1] / sum) ?: return null
        val locus = CreativeWhiteBalance.whitepointXyz(cct)
        val sceneG = mulVec(ACES_XYZ_TO_RGB, norm)[1]
        val locusG = mulVec(ACES_XYZ_TO_RGB, locus)[1]
        val tint = if (sceneG > 0 && locusG > 0) sceneG / locusG else 1.0
        return cct.toFloat().coerceIn(MIN_K, MAX_K) to
            (if (tint in 0.2..5.0) tint.toFloat() else 1f).coerceIn(MIN_TINT, MAX_TINT)
    }

    /**
     * The camera's response (R, G, B with G = 1) to a white lit at [kelvin] with its green scaled
     * by [tint] (the decoder's custom-WB tint: a plain green factor), through the XYZ->camera
     * matrix [camXyz]. Its reciprocal is the WB gains. Kelvin is nudged so [asShot] reads it back.
     */
    fun cameraNeutral(kelvin: Float, tint: Float, camXyz: DoubleArray): DoubleArray {
        fun neutral(k: Double): DoubleArray {
            val aces = mulVec(ACES_XYZ_TO_RGB, CreativeWhiteBalance.whitepointXyz(k))
            aces[1] *= tint.toDouble()
            val cam = mulVec(camXyz, mulVec(ACES_RGB_TO_XYZ, aces))
            return doubleArrayOf(cam[0] / cam[1], 1.0, cam[2] / cam[1])
        }
        // Only Kelvin: asShot's own tint estimate is far flatter than this factor, so chasing
        // it too would blow a 0.03 tint up into a strong colour cast.
        var k = kelvin.toDouble()
        repeat(20) {
            val n = neutral(k)
            val k2 = asShot(doubleArrayOf(1 / n[0], 1.0, 1 / n[2]), camXyz)?.first ?: return n
            k = (k * kelvin / k2).coerceIn(1000.0, 30000.0)
        }
        return neutral(k)
    }

    /** Kelvin/tint on [cameraNeutral]'s scale for a camera [neutral] (e.g. auto WB's), or null. */
    fun cameraKelvinTint(neutral: DoubleArray, camXyz: DoubleArray): Pair<Float, Float>? {
        val k = asShot(doubleArrayOf(1 / neutral[0], 1.0, 1 / neutral[2]), camXyz)?.first ?: return null
        // More green tint lowers both R/G and B/G: bisect on their product.
        val target = ln(neutral[0] * neutral[2])
        var lo = MIN_TINT
        var hi = MAX_TINT
        repeat(24) {
            val mid = (lo + hi) / 2
            val n = cameraNeutral(k, mid, camXyz)
            if (ln(n[0] * n[2]) > target) lo = mid else hi = mid
        }
        return k to (lo + hi) / 2
    }

    /** Hernandez 1999, falling back to McCamy 1992; null outside 1500..25000 K. */
    internal fun cctFromXy(x: Double, y: Double): Double? {
        val n = (x - 0.3366) / (y - 0.1735)
        val h = -949.86315 + 6253.80338 * exp(-n / 0.92159) + 28.70599 * exp(-n / 0.20039) +
            0.00004 * exp(-n / 0.07125)
        if (h.isFinite() && h in 1500.0..25000.0) return h
        val m = (x - 0.3320) / (0.1858 - y)
        val mc = 449 * m * m * m + 3525 * m * m + 6823.3 * m + 5520.33
        return mc.takeIf { it.isFinite() && it in 1500.0..25000.0 }
    }

    /**
     * Kelvin/tint that make a tapped pixel neutral. [r],[g],[b] are linear ProPhoto as decoded
     * with the WB [curK]/[curTint] (see [shown]); that WB is undone first so the answer is absolute.
     */
    fun solveNeutral(r: Float, g: Float, b: Float, curK: Float, curTint: Float): Pair<Float, Float>? {
        var a = mulVec(PROPHOTO_TO_ACES, doubleArrayOf(r.toDouble(), g.toDouble(), b.toDouble()))
        if (a.all { it <= 1e-6 }) return null
        a = doubleArrayOf(a[0], a[1] / curTint, a[2])
        a = mulVec(adaptAces(REFERENCE_K, curK.toDouble()), a)
        fun redMinusBlue(kelvin: Double): Double {
            val ad = mulVec(adaptAces(kelvin, REFERENCE_K), a)
            return (ad[0] - ad[2]) / (ad[0] + ad[1] + ad[2])
        }
        // Red minus blue rises with the assumed scene Kelvin: bisect for zero.
        var lo = MIN_K.toDouble(); var hi = MAX_K.toDouble()
        val kelvin = when {
            redMinusBlue(lo) >= 0 -> lo
            redMinusBlue(hi) <= 0 -> hi
            else -> { repeat(50) { val mid = (lo + hi) / 2; if (redMinusBlue(mid) < 0) lo = mid else hi = mid }; (lo + hi) / 2 }
        }
        val ad = mulVec(adaptAces(kelvin, REFERENCE_K), a)
        val tint = if (ad[1] > 1e-9) ad[0] / ad[1] else 1.0
        return kelvin.toFloat() to tint.toFloat().coerceIn(MIN_TINT, MAX_TINT)
    }

    /** ACES2065-1 RGB matrix adapting a scene lit at [fromK] to [toK] (CAT02). */
    private fun adaptAces(fromK: Double, toK: Double): DoubleArray = mul(
        ACES_XYZ_TO_RGB,
        mul(cat02(CreativeWhiteBalance.whitepointXyz(fromK), CreativeWhiteBalance.whitepointXyz(toK)), ACES_RGB_TO_XYZ),
    )

    private fun cat02(src: DoubleArray, dst: DoubleArray): DoubleArray {
        val s = mulVec(CAT02, src)
        val d = mulVec(CAT02, dst)
        val diag = doubleArrayOf(d[0] / s[0], 0.0, 0.0, 0.0, d[1] / s[1], 0.0, 0.0, 0.0, d[2] / s[2])
        return mul(CAT02_INV, mul(diag, CAT02))
    }

    private fun mul(a: DoubleArray, b: DoubleArray) = CreativeWhiteBalance.mul3(a, b)

    private fun mulVec(m: DoubleArray, v: DoubleArray) = doubleArrayOf(
        m[0] * v[0] + m[1] * v[1] + m[2] * v[2],
        m[3] * v[0] + m[4] * v[1] + m[5] * v[2],
        m[6] * v[0] + m[7] * v[1] + m[8] * v[2],
    )

    private fun det(m: DoubleArray) =
        m[0] * (m[4] * m[8] - m[5] * m[7]) - m[1] * (m[3] * m[8] - m[5] * m[6]) + m[2] * (m[3] * m[7] - m[4] * m[6])

    private fun inv(m: DoubleArray): DoubleArray {
        val id = 1.0 / det(m)
        return doubleArrayOf(
            (m[4] * m[8] - m[5] * m[7]) * id, (m[2] * m[7] - m[1] * m[8]) * id, (m[1] * m[5] - m[2] * m[4]) * id,
            (m[5] * m[6] - m[3] * m[8]) * id, (m[0] * m[8] - m[2] * m[6]) * id, (m[2] * m[3] - m[0] * m[5]) * id,
            (m[3] * m[7] - m[4] * m[6]) * id, (m[1] * m[6] - m[0] * m[7]) * id, (m[0] * m[4] - m[1] * m[3]) * id,
        )
    }
}
