/*
 * Spektrafilm for Android — camera focus helpers. GPLv3.
 * Film modeling powered by spektrafilm.
 *
 * Coordinates for touch focus, faces and the tracked subject. Boxes are kept in the preview
 * buffer's own frame (sensor orientation, 0..1), which maps straight onto the sensor's crop
 * region for Camera2's AF/AE regions; the screen turns them upright only to draw and to read
 * taps. [PatchTracker] follows a tapped subject on the small YUV stream by matching a luma
 * patch from frame to frame.
 */
package com.spectrafilm.app

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.roundToInt

/** A box in the preview buffer, each edge 0..1. */
data class NRect(val l: Float, val t: Float, val r: Float, val b: Float) {
    val cx get() = (l + r) / 2
    val cy get() = (t + b) / 2
    val w get() = r - l
    val h get() = b - t
    operator fun contains(p: Pair<Float, Float>) = p.first in l..r && p.second in t..b

    companion object {
        /** A [w] x [h] box around a point, kept inside the frame. */
        fun around(x: Float, y: Float, w: Float, h: Float = w): NRect {
            val cx = x.coerceIn(w / 2, 1 - w / 2)
            val cy = y.coerceIn(h / 2, 1 - h / 2)
            return NRect(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2)
        }
    }
}

/**
 * Upright screen point (0..1 within the drawn frame) to buffer point, for a buffer that turns
 * [rotation] degrees clockwise to stand upright.
 */
internal fun uprightToBuffer(x: Float, y: Float, rotation: Int): Pair<Float, Float> = when ((rotation % 360 + 360) % 360) {
    90 -> y to 1 - x
    180 -> 1 - x to 1 - y
    270 -> 1 - y to x
    else -> x to y
}

/** Inverse of [uprightToBuffer]. */
internal fun bufferToUpright(x: Float, y: Float, rotation: Int): Pair<Float, Float> = when ((rotation % 360 + 360) % 360) {
    90 -> 1 - y to x
    180 -> 1 - x to 1 - y
    270 -> y to 1 - x
    else -> x to y
}

/** A buffer box turned upright (still 0..1). */
internal fun NRect.upright(rotation: Int): NRect {
    val (x1, y1) = bufferToUpright(l, t, rotation)
    val (x2, y2) = bufferToUpright(r, b, rotation)
    return NRect(minOf(x1, x2), minOf(y1, y2), maxOf(x1, x2), maxOf(y1, y2))
}

/**
 * Follows a subject in a luma plane by mean-removed SAD matching of a 32px patch (sampled
 * every 2px) within ±[RADIUS]px of where it was. The template drifts slowly toward the latest
 * match, so the subject can turn and change light; ten bad frames in a row and it is lost.
 */
internal class PatchTracker(cx: Float, cy: Float) {
    var cx = cx; private set
    var cy = cy; private set
    private var template: IntArray? = null
    private var misses = 0

    /** Track one frame; false once the subject is lost. */
    fun update(buf: ByteBuffer, stride: Int, w: Int, h: Int): Boolean {
        if (w < PATCH + 2 || h < PATCH + 2) return false
        val px = (cx * w).roundToInt().coerceIn(HALF, w - HALF - 1)
        val py = (cy * h).roundToInt().coerceIn(HALF, h - HALF - 1)
        val tpl = template ?: run { template = sample(buf, stride, px, py); return true }
        var best = Long.MAX_VALUE
        var bx = px
        var by = py
        fun test(x: Int, y: Int) {
            if (x < HALF || y < HALF || x > w - HALF - 1 || y > h - HALF - 1) return
            val d = sad(buf, stride, x, y, tpl, best)
            if (d < best) { best = d; bx = x; by = y }
        }
        for (dy in -RADIUS..RADIUS step 2) for (dx in -RADIUS..RADIUS step 2) test(px + dx, py + dy)
        val (cxi, cyi) = bx to by
        for (dy in -1..1) for (dx in -1..1) test(cxi + dx, cyi + dy)
        if (best / tpl.size > LOST_PER_SAMPLE) return ++misses < MAX_MISSES
        misses = 0
        cx = bx.toFloat() / w
        cy = by.toFloat() / h
        val now = sample(buf, stride, bx, by)
        for (i in tpl.indices) tpl[i] = (tpl[i] * 3 + now[i]) / 4
        return true
    }

    private fun sample(buf: ByteBuffer, stride: Int, x: Int, y: Int): IntArray {
        val out = IntArray(N * N)
        var sum = 0
        for (j in 0 until N) for (i in 0 until N) {
            val v = buf.get((y - HALF + j * 2) * stride + x - HALF + i * 2).toInt() and 0xFF
            out[j * N + i] = v
            sum += v
        }
        val mean = sum / out.size
        for (i in out.indices) out[i] -= mean
        return out
    }

    private fun sad(buf: ByteBuffer, stride: Int, x: Int, y: Int, tpl: IntArray, bail: Long): Long {
        var sum = 0
        for (j in 0 until N) for (i in 0 until N) {
            sum += buf.get((y - HALF + j * 2) * stride + x - HALF + i * 2).toInt() and 0xFF
        }
        val mean = sum / tpl.size
        var d = 0L
        for (j in 0 until N) {
            val row = (y - HALF + j * 2) * stride + x - HALF
            for (i in 0 until N) {
                d += abs((buf.get(row + i * 2).toInt() and 0xFF) - mean - tpl[j * N + i])
            }
            if (d >= bail) return d
        }
        return d
    }

    private companion object {
        const val PATCH = 32
        const val HALF = PATCH / 2
        const val N = PATCH / 2
        const val RADIUS = 24
        const val LOST_PER_SAMPLE = 28
        const val MAX_MISSES = 10
    }
}
