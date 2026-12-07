/*
 * Spektrafilm for Android — "No look": a plain digital RAW develop in place of the film. GPLv3.
 *
 * With [SpektraParams.digital] set, every render the app asks of the engine (preview, zoom, GPU
 * LUT, export, camera JPEG) goes through here instead: the engine's camera exposure (EV
 * compensation and, if on, its own auto-exposure meter), its crop, then a neutral filmic tone
 * curve and the output colour space. No film, print, grain or halation; the film simulation
 * itself is untouched and runs exactly as before whenever a look is picked.
 */
package com.spectrafilm.app

import com.spectrafilm.engine.ColorSpace
import com.spectrafilm.engine.LinearImage
import com.spectrafilm.engine.LutBakeResult
import com.spectrafilm.engine.RenderCancellation
import com.spectrafilm.engine.RenderKind
import com.spectrafilm.engine.SimResult
import com.spectrafilm.engine.SpektraEngine
import com.spectrafilm.engine.SpektraParams
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import kotlin.math.max
import kotlin.math.pow

/** [SpektraEngine.simulate], or the digital develop under "No look". */
internal fun SpektraEngine.simulateLook(
    image: LinearImage, params: SpektraParams, kind: RenderKind = RenderKind.EXACT_RENDER,
    cancellation: RenderCancellation? = null,
): SimResult = if (params.digital) DigitalDevelop.render(this, image, params, false, cancellation)
else simulate(image, params, kind, cancellation)

/** [SpektraEngine.simulatePreview], or the digital develop under "No look". */
internal fun SpektraEngine.simulatePreviewLook(
    image: LinearImage, params: SpektraParams, kind: RenderKind = RenderKind.PREVIEW,
    cancellation: RenderCancellation? = null,
): SimResult = if (params.digital) DigitalDevelop.render(this, image, params, true, cancellation)
else simulatePreview(image, params, kind, cancellation)

/** [SpektraEngine.bakeCubeLut], or the digital develop's LUT under "No look". */
internal fun SpektraEngine.bakeLookLut(
    params: SpektraParams, size: Int = 33, shaper: Int = SpektraEngine.SHAPER_NONE,
    cancellation: RenderCancellation? = null,
): LutBakeResult = if (params.digital) DigitalDevelop.bake(params, size, shaper)
else bakeCubeLut(params, size, shaper, cancellation)

internal object DigitalDevelop {
    /**
     * Scene-linear → display-linear, per channel: the Narkowicz ACES fit, pre-scaled so scene
     * mid-grey 0.18 lands near sRGB 0.5 (a bright, phone-like exposure), true black at 0 and a
     * soft shoulder that reaches white about six stops over mid-grey.
     */
    internal fun tone(x: Float): Float {
        val v = max(0f, x) * PRE_SCALE
        return (v * (2.51f * v + 0.03f) / (v * (2.43f * v + 0.59f) + 0.14f)).coerceIn(0f, 1f)
    }

    private const val PRE_SCALE = 0.833f
    private const val DESAT_FROM = 0.8f

    fun render(
        engine: SpektraEngine, image: LinearImage, params: SpektraParams, preview: Boolean,
        cancellation: RenderCancellation?,
    ): SimResult {
        val gain = 2f.pow(params.camera.exposureCompensationEv) *
            (if (params.camera.autoExposure) engine.exposureGain(image, params, cancellation) else 1f)
        val io = params.io
        val box = if (io.crop) engineCropBox(image.width, image.height, io.cropCenter, io.cropSize)
        else CropBox(0, 0, image.width, image.height)
        // shortcut: io.upscaleFactor is not applied here (the engine's input resampling); add it if
        // "No look" exports with an upscale are wanted.
        val longEdge = max(box.width, box.height)
        val limit = params.settings.previewMaxSize
        val scale = if (preview && limit in 1 until longEdge) limit.toFloat() / longEdge else 1f
        val ow = max(1, (box.width * scale).toInt())
        val oh = max(1, (box.height * scale).toInt())
        val toWork = matrix(PROPHOTO_TO_XYZ_D50, gain)
        val toOut = outputMatrix(io.outputColorSpace)
        val encode = encoder(io.outputColorSpace, io.outputCctfEncoding)
        val curve = Curves.of(params)
        val out = ByteBuffer.allocateDirect(ow * oh * 12).order(ByteOrder.nativeOrder())
        val of = out.asFloatBuffer()
        image.acquireDataLease().use { lease ->
            val f = lease.data.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
            val px = FloatArray(3)
            for (y in 0 until oh) {
                if ((y and 63) == 0 && cancellation?.isCancellationRequested == true) {
                    throw CancellationException("digital develop cancelled")
                }
                val sy0 = box.y0 + y * box.height / oh
                val sy1 = max(sy0 + 1, box.y0 + (y + 1) * box.height / oh)
                for (x in 0 until ow) {
                    val sx0 = box.x0 + x * box.width / ow
                    val sx1 = max(sx0 + 1, box.x0 + (x + 1) * box.width / ow)
                    var r = 0f; var g = 0f; var b = 0f
                    for (sy in sy0 until sy1) {
                        var i = (sy * image.width + sx0) * 3
                        for (sx in sx0 until sx1) {
                            r += f.get(i); g += f.get(i + 1); b += f.get(i + 2); i += 3
                        }
                    }
                    val n = ((sy1 - sy0) * (sx1 - sx0)).toFloat()
                    develop(r / n, g / n, b / n, toWork, toOut, encode, px, curve)
                    val o = (y * ow + x) * 3
                    of.put(o, px[0]); of.put(o + 1, px[1]); of.put(o + 2, px[2])
                }
            }
        }
        return SimResult.fromExternalBuffer(out, ow, oh, io.outputColorSpace) { }
    }

    /** The same develop as a .cube over linear ProPhoto (blue fastest, like the engine's bake). */
    fun bake(params: SpektraParams, size: Int, shaper: Int): LutBakeResult {
        val gain = 2f.pow(params.camera.exposureCompensationEv)
        val toWork = matrix(PROPHOTO_TO_XYZ_D50, gain)
        val toOut = outputMatrix(params.io.outputColorSpace)
        val encode = encoder(params.io.outputColorSpace, params.io.outputCctfEncoding)
        val curve = Curves.of(params)
        val n = size.coerceAtLeast(2)
        fun axis(i: Int): Float {
            val e = i / (n - 1f)
            if (shaper == SpektraEngine.SHAPER_NONE) return e
            return if (e <= 0.04045f) e / 12.92f else ((e + 0.055f) / 1.055f).pow(2.4f)
        }
        val sb = StringBuilder(n * n * n * 30 + 256)
        sb.append("# Spektrafilm for Android — No look (digital develop) 3D LUT\n")
        sb.append("TITLE \"Spektrafilm No look\"\nLUT_3D_SIZE ").append(n).append('\n')
        sb.append("DOMAIN_MIN 0.0 0.0 0.0\nDOMAIN_MAX 1.0 1.0 1.0\n")
        val px = FloatArray(3)
        for (r in 0 until n) for (g in 0 until n) for (b in 0 until n) {
            develop(axis(r), axis(g), axis(b), toWork, toOut, encode, px, curve)
            sb.append(String.format(java.util.Locale.US, "%.6f %.6f %.6f\n", px[0], px[1], px[2]))
        }
        return LutBakeResult(sb.toString(), 0L)
    }

    /** One linear ProPhoto colour through the develop to encoded sRGB (tests). */
    internal fun developSrgb(r: Float, g: Float, b: Float): FloatArray = FloatArray(3).also {
        develop(r, g, b, matrix(PROPHOTO_TO_XYZ_D50, 1f), outputMatrix(ColorSpace.SRGB), encoder(ColorSpace.SRGB, true), it)
    }

    private fun develop(
        r: Float, g: Float, b: Float, toWork: FloatArray, toOut: FloatArray, encode: (Float) -> Float,
        out: FloatArray, curve: Curves? = null,
    ) {
        // Tone per channel in linear Rec.2020: wide enough to keep colour, narrow enough that the
        // per-channel curve does not over-saturate the way it would in ProPhoto's primaries.
        var wr = tone(toWork[0] * r + toWork[1] * g + toWork[2] * b)
        var wg = tone(toWork[3] * r + toWork[4] * g + toWork[5] * b)
        var wb = tone(toWork[6] * r + toWork[7] * g + toWork[8] * b)
        // Toward white the colour fades to neutral: per channel, a bright sky-blue window would
        // clip G and B before R and leave a cyan rim where it meets its frame.
        val m = max(wr, max(wg, wb))
        if (m > DESAT_FROM) {
            val t = ((m - DESAT_FROM) / (1f - DESAT_FROM)).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }
            wr += (m - wr) * t; wg += (m - wg) * t; wb += (m - wb) * t
        }
        out[0] = encode((toOut[0] * wr + toOut[1] * wg + toOut[2] * wb).coerceIn(0f, 1f))
        out[1] = encode((toOut[3] * wr + toOut[4] * wg + toOut[5] * wb).coerceIn(0f, 1f))
        out[2] = encode((toOut[6] * wr + toOut[7] * wg + toOut[8] * wb).coerceIn(0f, 1f))
        curve?.applyTo(out)
    }

    /**
     * The Curve tool (and its Contrast slider, composed into master) as the engine applies it: per
     * channel on the encoded, clipped output, the channel's curve then master; monotone cubic
     * (Fritsch–Carlson) through the points, as kernels/tonecurve.cpp.
     */
    internal class Curves private constructor(private val master: FloatArray?, private val rgb: Array<FloatArray?>) {
        fun applyTo(px: FloatArray) {
            for (c in 0..2) px[c] = eval(master, eval(rgb[c], px[c].coerceIn(0f, 1f)))
        }

        companion object {
            private const val N = 1025

            fun of(params: SpektraParams): Curves? {
                val t = params.toneCurve
                if (!t.active) return null
                val c = Curves(lut(t.master.points), arrayOf(lut(t.red.points), lut(t.green.points), lut(t.blue.points)))
                return if (c.master == null && c.rgb.all { it == null }) null else c
            }

            private fun eval(lut: FloatArray?, x: Float): Float {
                if (lut == null) return x
                val pos = x.coerceIn(0f, 1f) * (N - 1)
                val i = pos.toInt()
                if (i >= N - 1) return lut[N - 1]
                return lut[i] + (lut[i + 1] - lut[i]) * (pos - i)
            }

            /** Null for the identity (fewer than two points, or all on y = x). */
            internal fun lut(points: List<Pair<Float, Float>>): FloatArray? {
                val pts = points.take(TONE_POINTS)
                val n = pts.size
                if (n < 2 || pts.all { it.first == it.second }) return null
                val xs = FloatArray(n) { pts[it].first }; val ys = FloatArray(n) { pts[it].second }
                val segs = n - 1
                val d = FloatArray(segs) { i -> val dx = xs[i + 1] - xs[i]; if (dx > 0f) (ys[i + 1] - ys[i]) / dx else 0f }
                val m = FloatArray(n)
                m[0] = d[0]; m[n - 1] = d[segs - 1]
                for (i in 1 until n - 1) m[i] = 0.5f * (d[i - 1] + d[i])
                for (i in 0 until segs) {
                    if (d[i] == 0f) { m[i] = 0f; m[i + 1] = 0f } else {
                        val a = m[i] / d[i]; val b = m[i + 1] / d[i]; val q = a * a + b * b
                        if (q > 9f) { val tt = 3f / kotlin.math.sqrt(q); m[i] = tt * a * d[i]; m[i + 1] = tt * b * d[i] }
                    }
                }
                var seg = 0
                return FloatArray(N) { k ->
                    val x = k / (N - 1f)
                    when {
                        x <= xs[0] -> ys[0].coerceIn(0f, 1f)
                        x >= xs[n - 1] -> ys[n - 1].coerceIn(0f, 1f)
                        else -> {
                            while (seg < segs - 1 && x > xs[seg + 1]) seg++
                            val h = xs[seg + 1] - xs[seg]; val t = (x - xs[seg]) / h
                            val t2 = t * t; val t3 = t2 * t
                            ((2 * t3 - 3 * t2 + 1) * ys[seg] + (t3 - 2 * t2 + t) * h * m[seg] +
                                (-2 * t3 + 3 * t2) * ys[seg + 1] + (t3 - t2) * h * m[seg + 1]).coerceIn(0f, 1f)
                        }
                    }
                }
            }

            private const val TONE_POINTS = com.spectrafilm.engine.TONE_CURVE_MAX_POINTS
        }
    }

    // ---- colour: ProPhoto (D50) → Rec.2020 working → output, all via XYZ D65 (Bradford) ----

    private val PROPHOTO_TO_XYZ_D50 = floatArrayOf(
        0.7976749f, 0.1351917f, 0.0313534f,
        0.2880402f, 0.7118741f, 0.0000857f,
        0.0f, 0.0f, 0.8252100f,
    )
    private val BRADFORD_D50_TO_D65 = floatArrayOf(
        0.9555766f, -0.0230393f, 0.0631636f,
        -0.0282895f, 1.0099416f, 0.0210077f,
        0.0122982f, -0.0204830f, 1.3299098f,
    )
    private val XYZ_TO_REC2020 = floatArrayOf(
        1.7166512f, -0.3556708f, -0.2533663f,
        -0.6666844f, 1.6164812f, 0.0157685f,
        0.0176399f, -0.0427706f, 0.9421031f,
    )
    private val REC2020_TO_XYZ = floatArrayOf(
        0.6369580f, 0.1446169f, 0.1688810f,
        0.2627002f, 0.6779981f, 0.0593017f,
        0.0f, 0.0280727f, 1.0609851f,
    )
    private val XYZ_TO_SRGB = floatArrayOf(
        3.2404542f, -1.5371385f, -0.4985314f,
        -0.9692660f, 1.8760108f, 0.0415560f,
        0.0556434f, -0.2040259f, 1.0572252f,
    )
    private val XYZ_TO_ADOBE = floatArrayOf(
        2.0413690f, -0.5649464f, -0.3446944f,
        -0.9692660f, 1.8760108f, 0.0415560f,
        0.0134474f, -0.1183897f, 1.0154096f,
    )
    private val XYZ_D50_TO_PROPHOTO = floatArrayOf(
        1.3459433f, -0.2556075f, -0.0511118f,
        -0.5445989f, 1.5081673f, 0.0205351f,
        0.0f, 0.0f, 1.2118128f,
    )
    private val BRADFORD_D65_TO_D50 = floatArrayOf(
        1.0478112f, 0.0228866f, -0.0501270f,
        0.0295424f, 0.9904844f, -0.0170491f,
        -0.0092345f, 0.0150436f, 0.7521316f,
    )
    // shortcut: AP0 from XYZ D65 without the D65→D60 adaptation (a slight warm shift); exact
    // adaptation if ACES "No look" output ever matters.
    private val XYZ_TO_AP0 = floatArrayOf(
        1.0498110f, 0.0f, -0.0000975f,
        -0.4959030f, 1.3733130f, 0.0982400f,
        0.0f, 0.0f, 0.9912520f,
    )

    private fun mul(a: FloatArray, b: FloatArray) = FloatArray(9) { k ->
        val i = k / 3; val j = k % 3
        a[i * 3] * b[j] + a[i * 3 + 1] * b[3 + j] + a[i * 3 + 2] * b[6 + j]
    }

    /** ProPhoto linear → Rec.2020 linear, times [gain]. */
    private fun matrix(prophotoToXyz: FloatArray, gain: Float): FloatArray =
        mul(XYZ_TO_REC2020, mul(BRADFORD_D50_TO_D65, prophotoToXyz)).map { it * gain }.toFloatArray()

    /** Rec.2020 linear → [cs] linear. */
    private fun outputMatrix(cs: ColorSpace): FloatArray = when (cs) {
        ColorSpace.SRGB, ColorSpace.LINEAR_SRGB -> mul(XYZ_TO_SRGB, REC2020_TO_XYZ)
        ColorSpace.ADOBE_RGB -> mul(XYZ_TO_ADOBE, REC2020_TO_XYZ)
        ColorSpace.PROPHOTO -> mul(XYZ_D50_TO_PROPHOTO, mul(BRADFORD_D65_TO_D50, REC2020_TO_XYZ))
        ColorSpace.REC2020 -> floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        ColorSpace.ACES2065_1 -> mul(XYZ_TO_AP0, REC2020_TO_XYZ)
    }

    private fun encoder(cs: ColorSpace, encode: Boolean): (Float) -> Float = if (!encode) { v -> v } else when (cs) {
        ColorSpace.SRGB -> { v -> if (v <= 0.0031308f) v * 12.92f else 1.055f * v.pow(1f / 2.4f) - 0.055f }
        ColorSpace.ADOBE_RGB -> { v -> v.pow(256f / 563f) }
        ColorSpace.PROPHOTO -> { v -> if (v < 1f / 512f) v * 16f else v.pow(1f / 1.8f) }
        ColorSpace.REC2020 -> { v -> if (v < 0.018053968f) v * 4.5f else 1.0993f * v.pow(0.45f) - 0.0993f }
        ColorSpace.LINEAR_SRGB, ColorSpace.ACES2065_1 -> { v -> v }
    }
}
