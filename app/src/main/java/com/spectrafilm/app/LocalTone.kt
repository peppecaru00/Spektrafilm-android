/*
 * Spektrafilm for Android — RAW Highlights / Shadows. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Capture One / Lightroom style local exposure, applied to the LINEAR ProPhoto decode before the
 * film sees it (alongside the RAW white balance), so the film's own curve and grain respond to a
 * real exposure change rather than to a flattened tone curve.
 *
 * 1. A low-resolution log2-luminance map of the photo (long edge [GRID]).
 * 2. A self-guided filter over it: a smooth "base" brightness that still follows strong edges,
 *    so a lifted shadow does not glow past a bright skyline. Its linear coefficients are
 *    upsampled and applied to full-resolution luminance (the fast guided filter), which keeps
 *    the edge awareness at full size.
 * 3. A per-pixel exposure gain from that base: Shadows lifts what sits well below the photo's
 *    log-average brightness but fades out again toward black (blacks keep their depth), Highlights moves what sits well above it (− recovers), up to ±[MAX_EV] stops.
 *    Fine texture keeps its contrast because the gain varies only with the smooth base.
 *
 * 4. HDR (optional, [hdrPlan]) lifts the key to mid-grey and scales the base's log range above
 *    and below it to fit under white (Durand & Dorsey's base/detail tone mapping): the room comes
 *    up, the window stays under white, the texture in both keeps its contrast.
 *
 * The gain multiplies R, G and B alike, so colours keep their ratios exactly as with exposure.
 * Everything is relative to the image size, so a preview proxy and the export agree.
 */
package com.spectrafilm.app

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

object LocalTone {
    private const val GRID = 160
    private const val RADIUS = 5              // cells; ~6% of the long edge
    private const val EPS = 0.35f             // log2 variance below which detail is smoothed away
    private const val MAX_EV = 2.0f
    private const val SHADOW_CENTER = -1.75f  // stops from the log-average where the lift is half on
    // Lightroom-style: Shadows fades back out toward black, so deep blacks stay black (and their
    // noise stays down) instead of getting the most lift; half off this far under the log-average.
    private const val BLACK_CENTER = -4.5f
    private const val BLACK_WIDTH = 0.8f
    private const val HIGHLIGHT_CENTER = 1.25f
    // HDR, the way a phone camera develops: the scene's key to mid-grey, what lies above it
    // squeezed under white, the shadows kept within a few stops below it.
    private val HDR_KEY = log2(0.18f)
    private const val HDR_WHITE = 0.5f        // log2: where the brightest region may land (renders roll off to it)
    private const val HDR_MAX_LIFT = 5f       // stops: past this a dark frame stays dark (noise)
    private const val HDR_SHADOW_STOPS = 4f   // how far below the key the darkest regions may stay
    private const val HDR_MIN_SCALE = 0.3f    // never flatter than this (detail stays, the base gets too flat)
    private const val WIDTH = 0.6f            // stops: softness of the transition
    private const val FLOOR = -20f            // log2 floor for black pixels
    private val INV_LN2 = (1.0 / ln(2.0)).toFloat()

    fun isNeutral(shadows: Float, highlights: Float, hdr: Float = 0f) = shadows == 0f && highlights == 0f && hdr == 0f

    /** HDR for one photo: base scale above and below the key, and the lift of the key, in EV. */
    internal data class Hdr(val up: Float, val down: Float, val lift: Float)

    /**
     * HDR [hdr] 0..100 for a photo of log2 key [key] whose darkest and brightest regions sit [lo]
     * and [hi] stops from it. At 100 the key goes to mid-grey (at most [HDR_MAX_LIFT] up), the
     * brightest region to [HDR_WHITE] and the darkest to [HDR_SHADOW_STOPS] under the key; a photo
     * that already fits is left alone. Lower amounts go part of the way.
     */
    internal fun hdrPlan(key: Float, lo: Float, hi: Float, hdr: Float): Hdr {
        val a = min(hdr, 100f) / 100f
        if (a <= 0f) return Hdr(1f, 1f, 0f)
        val lift = (HDR_KEY - key).coerceIn(0f, HDR_MAX_LIFT)
        val room = HDR_WHITE - (key + lift)  // stops between the lifted key and white
        val up = if (hi > room && hi > 0f) (room / hi).coerceIn(HDR_MIN_SCALE, 1f) else 1f
        val down = if (-lo > HDR_SHADOW_STOPS) (HDR_SHADOW_STOPS / -lo).coerceIn(HDR_MIN_SCALE, 1f) else 1f
        return Hdr(1f - a * (1f - up), 1f - a * (1f - down), a * lift)
    }

    /** Exposure change in EV for a base brightness [base] (log2, relative to the log-average 0). */
    internal fun evAt(base: Float, shadows: Float, highlights: Float): Float {
        val ws = 1f / (1f + exp((base - SHADOW_CENTER) / WIDTH)) / (1f + exp(-(base - BLACK_CENTER) / BLACK_WIDTH))
        val wh = 1f / (1f + exp(-(base - HIGHLIGHT_CENTER) / WIDTH))
        // Both brighten their range when positive (Lightroom); Highlights − recovers.
        return MAX_EV * (shadows / 100f * ws + highlights / 100f * wh)
    }

    private fun log2Lum(r: Float, g: Float, b: Float): Float {
        // ProPhoto (D50) luminance row.
        val y = 0.2880402f * r + 0.7118741f * g + 0.0000857f * b
        return if (y > 1e-6f) ln(y) * INV_LN2 else FLOOR
    }

    /** Apply in place to [width]x[height] interleaved float32 RGB (native order, linear ProPhoto). */
    fun applyInPlace(
        data: ByteBuffer,
        width: Int,
        height: Int,
        shadows: Float,
        highlights: Float,
        isCancelled: () -> Boolean = { false },
        /** 0..100: HDR range compression ([hdrScale]). */
        hdr: Float = 0f,
    ) {
        if (isNeutral(shadows, highlights, hdr) || width <= 0 || height <= 0) return
        require(data.isDirect) { "local tone requires a direct buffer" }
        val pixels = width.toLong() * height
        val needed = pixels * 3L * Float.SIZE_BYTES
        val logical = data.duplicate().order(ByteOrder.nativeOrder())
        require(needed <= Int.MAX_VALUE && logical.remaining().toLong() >= needed) { "local tone buffer is truncated" }
        logical.limit(logical.position() + needed.toInt())
        val f = logical.slice().order(ByteOrder.nativeOrder()).asFloatBuffer()

        // 1. Low-resolution log-luminance grid.
        val scale = GRID.toFloat() / max(width, height)
        val gw = max(1, (width * scale + 0.5f).toInt())
        val gh = max(1, (height * scale + 0.5f).toInt())
        val sum = FloatArray(gw * gh)
        val count = IntArray(gw * gh)
        val colCell = IntArray(width) { min(gw - 1, it * gw / width) }
        for (y in 0 until height) {
            if ((y and 31) == 0 && isCancelled()) throw CancellationException("local tone cancelled")
            val row = min(gh - 1, y * gh / height) * gw
            var i = y * width * 3
            for (x in 0 until width) {
                val c = row + colCell[x]
                sum[c] += log2Lum(f.get(i), f.get(i + 1), f.get(i + 2))
                count[c]++
                i += 3
            }
        }
        val grid = FloatArray(gw * gh) { if (count[it] > 0) sum[it] / count[it] else FLOOR }
        // The photo's key: its log-average brightness (black cells left out).
        val lit = grid.filter { it > FLOOR + 1f }
        val key = if (lit.isEmpty()) 0f else lit.sum() / lit.size
        for (k in grid.indices) grid[k] -= key
        // HDR: the scene's span from its darkest to brightest regions (a few cells either end
        // left out); bases outside it get the end's change, so the darkest blacks stay below the rest.
        val sorted = lit.map { it - key }.sorted()
        val lo = if (sorted.isEmpty()) 0f else sorted[(sorted.size * 0.02f).toInt()]
        val hi = if (sorted.isEmpty()) 0f else sorted[min(sorted.size - 1, (sorted.size * 0.995f).toInt())]
        val plan = hdrPlan(key, lo, hi, hdr)
        val upK = plan.up - 1f
        val downK = plan.down - 1f

        // 2. Self-guided filter on the grid: base = a * L + b with box-averaged a, b.
        val mean = boxMean(grid, gw, gh)
        val meanSq = boxMean(FloatArray(grid.size) { grid[it] * grid[it] }, gw, gh)
        val a = FloatArray(grid.size)
        val b = FloatArray(grid.size)
        for (k in grid.indices) {
            val variance = max(0f, meanSq[k] - mean[k] * mean[k])
            a[k] = variance / (variance + EPS)
            b[k] = mean[k] - a[k] * mean[k]
        }
        val ma = boxMean(a, gw, gh)
        val mb = boxMean(b, gw, gh)

        // 3. Full resolution: bilinear a, b at the pixel, base from its own luminance, gain.
        val gx0 = IntArray(width); val gx1 = IntArray(width); val tx = FloatArray(width)
        for (x in 0 until width) {
            val g = ((x + 0.5f) * gw / width - 0.5f).coerceIn(0f, (gw - 1).toFloat())
            gx0[x] = g.toInt(); gx1[x] = min(gw - 1, gx0[x] + 1); tx[x] = g - gx0[x]
        }
        for (y in 0 until height) {
            if ((y and 31) == 0 && isCancelled()) throw CancellationException("local tone cancelled")
            val g = ((y + 0.5f) * gh / height - 0.5f).coerceIn(0f, (gh - 1).toFloat())
            val r0 = g.toInt() * gw
            val r1 = min(gh - 1, g.toInt() + 1) * gw
            val ty = g - g.toInt()
            var i = y * width * 3
            for (x in 0 until width) {
                val c00 = r0 + gx0[x]; val c01 = r0 + gx1[x]; val c10 = r1 + gx0[x]; val c11 = r1 + gx1[x]
                val t = tx[x]
                val av = lerp(lerp(ma[c00], ma[c01], t), lerp(ma[c10], ma[c11], t), ty)
                val bv = lerp(lerp(mb[c00], mb[c01], t), lerp(mb[c10], mb[c11], t), ty)
                val r = f.get(i); val gr = f.get(i + 1); val bl = f.get(i + 2)
                val base = av * (log2Lum(r, gr, bl) - key) + bv
                val hdrEv = if (base > 0f) upK * min(base, hi) else downK * max(base, lo)
                // Shadows/Highlights pick their range where HDR has put the region, not where it was:
                // else HDR lifts the deep shadows past Shadows' black fade and the slider finds nothing.
                val ev = evAt(base + hdrEv, shadows, highlights) + hdrEv + plan.lift
                if (ev != 0f) {
                    val gain = 2f.pow(ev)
                    f.put(i, r * gain); f.put(i + 1, gr * gain); f.put(i + 2, bl * gain)
                }
                i += 3
            }
        }
        if (isCancelled()) throw CancellationException("local tone cancelled")
    }

    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t

    /** Mean over a (2*RADIUS+1)^2 window, clamped at the borders (separable). */
    private fun boxMean(src: FloatArray, w: Int, h: Int): FloatArray {
        val tmp = FloatArray(src.size)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f; var n = 0
            for (k in max(0, x - RADIUS)..min(w - 1, x + RADIUS)) { s += src[y * w + k]; n++ }
            tmp[y * w + x] = s / n
        }
        val out = FloatArray(src.size)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f; var n = 0
            for (k in max(0, y - RADIUS)..min(h - 1, y + RADIUS)) { s += tmp[k * w + x]; n++ }
            out[y * w + x] = s / n
        }
        return out
    }
}
