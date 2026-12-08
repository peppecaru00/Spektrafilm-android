/*
 * Spektrafilm for Android — rescale a DNG's levels after a burst merge. GPLv3.
 *
 * DngCreator writes the sensor's own BlackLevel/WhiteLevel (e.g. 64/1023 on a 10-bit sensor)
 * and the single-frame NoiseProfile. A merged burst is stored with more bits (scaled by
 * 2^k) and less noise, so those tags are rewritten in place: black and white times the
 * scale, the noise model divided by the frames merged. Only the CFA image's IFD is touched,
 * except BaselineExposure (IFD0), raised by the EV a highlight-protected burst was darkened.
 */
package com.spectrafilm.app

import android.os.Build
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A DNG NoiseProfile averaged over channels (variance = [s]·x + [o], x in 0..1) and its BaselineExposure. */
internal data class DngNoise(val s: Double, val o: Double, val baselineEv: Double)

/** Divisors of a NoiseProfile's shot ([s]) and read ([o]) variance terms. */
internal data class NoiseCalibration(val s: Double, val o: Double) {
    companion object {
        val NONE = NoiseCalibration(1.0, 1.0)

        // shortcut: measured on the Find X9 Ultra only (2026-12-08, single frames, ISO 2500-12800:
        // flat-block noise fitted to S*x + O). The camera overstates its noise, the read term most,
        // and Lightroom and Capture One scale their noise reduction from it. Main: S 2.1x, O 5.6-12x
        // (varies with ISO, the lowest kept). 3x and ultra-wide from dim scenes, the periscope from
        // its overall ratio (~1.3x sigma): rounded down, the side that leaves noise reduction
        // slightly strong. Add other phones as measured.
        internal val x9Ultra = mapOf(
            "2" to NoiseCalibration(2.1, 5.0),   // main
            "3" to NoiseCalibration(1.1, 1.1),   // ultra-wide
            "4" to NoiseCalibration(1.75, 1.8),  // 3x
            "5" to NoiseCalibration(1.5, 1.5),   // periscope
        )

        private fun table(): Map<String, NoiseCalibration> =
            if (Build.MANUFACTURER.equals("OPPO", ignoreCase = true) && Build.MODEL in setOf("CPH2841")) x9Ultra else emptyMap()

        /** A lens's calibration: its own id, or the physical sensor behind a logical camera of the same focal length. */
        fun forLens(lensId: String, physicalIds: Set<String>, focal: (String) -> Float?): NoiseCalibration {
            val t = table()
            t[lensId]?.let { return it }
            val f = focal(lensId) ?: return NONE
            return physicalIds.firstOrNull { id -> t[id] != null && focal(id)?.let { kotlin.math.abs(it - f) < 0.05f } == true }
                ?.let { t[it] } ?: NONE
        }
    }
}

internal object DngLevels {
    private const val TAG_SUB_IFDS = 330
    private const val TAG_PHOTOMETRIC = 262
    private const val TAG_BLACK_LEVEL = 50714
    private const val TAG_WHITE_LEVEL = 50717
    private const val TAG_NOISE_PROFILE = 51041
    private const val TAG_BASELINE_EXPOSURE = 50730
    private const val PHOTOMETRIC_CFA = 32803

    /** Patch [buf] (the whole file, writable). False when no CFA IFD was found. */
    fun scale(
        buf: ByteBuffer, factor: Int, noiseDivisor: Double, baselineEv: Double = 0.0,
        /** Divisor of the noise model's read (O) term; a bracket's long frames lower it more. */
        readNoiseDivisor: Double = noiseDivisor,
    ): Boolean = Patcher(buf).scale(factor, noiseDivisor, baselineEv, readNoiseDivisor)

    /** The noise model and BaselineExposure of the DNG in [buf] (read only), or null without a NoiseProfile. */
    fun noise(buf: ByteBuffer): DngNoise? = Patcher(buf).noise()

    private class Patcher(private val buf: ByteBuffer) {
        fun scale(factor: Int, noiseDivisor: Double, baselineEv: Double, readNoiseDivisor: Double): Boolean {
            var patched = false
            walk { entries, cfa ->
                entries.filter { tag(it) == TAG_BASELINE_EXPOSURE && type(it) == 10 }.forEach { e ->
                    val at = values(e).first()
                    val den = buf.getInt(at + 4).takeIf { it != 0 } ?: 1
                    buf.putInt(at, Math.round((buf.getInt(at).toDouble() / den + baselineEv) * 100).toInt())
                    buf.putInt(at + 4, 100)
                }
                if (!cfa) return@walk
                for (e in entries) when (tag(e)) {
                    TAG_BLACK_LEVEL, TAG_WHITE_LEVEL -> values(e).forEach { scaleNumber(e, it, factor) }
                    // (S, O) pairs per channel: S is the shot term, O the read term.
                    TAG_NOISE_PROFILE -> if (type(e) == 12) values(e).forEachIndexed { k, at ->
                        buf.putDouble(at, buf.getDouble(at) / if (k % 2 == 0) noiseDivisor else readNoiseDivisor)
                    }
                }
                patched = true
            }
            return patched
        }

        fun noise(): DngNoise? {
            var s = Double.NaN
            var o = Double.NaN
            var baseline = 0.0
            walk { entries, _ ->
                for (e in entries) when {
                    tag(e) == TAG_BASELINE_EXPOSURE && type(e) == 10 -> values(e).first().let { at ->
                        baseline = buf.getInt(at).toDouble() / (buf.getInt(at + 4).takeIf { it != 0 } ?: 1)
                    }
                    tag(e) == TAG_NOISE_PROFILE && type(e) == 12 -> {
                        val v = values(e).map { buf.getDouble(it) }
                        s = v.filterIndexed { k, _ -> k % 2 == 0 }.average()
                        o = v.filterIndexed { k, _ -> k % 2 == 1 }.average()
                    }
                }
            }
            return if (s.isFinite() && o.isFinite()) DngNoise(s, o, baseline) else null
        }

        /** Visit every IFD (IFD0, its chain and SubIFDs) once, with whether it holds the CFA image. */
        private fun walk(visit: (entries: List<Int>, cfa: Boolean) -> Unit) {
            buf.order(if (buf.get(0) == 'I'.code.toByte()) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
            val pending = ArrayDeque<Long>()
            pending.add(buf.getInt(4).toLong() and 0xFFFFFFFFL)
            val seen = HashSet<Long>()
            while (pending.isNotEmpty()) {
                val ifd = pending.removeFirst()
                if (ifd <= 0 || ifd + 2 > buf.limit() || !seen.add(ifd)) continue
                val n = buf.getShort(ifd.toInt()).toInt() and 0xFFFF
                val entries = (0 until n).map { (ifd + 2 + 12L * it).toInt() }
                entries.filter { tag(it) == TAG_SUB_IFDS }.forEach { e -> values(e).forEach { pending.add(readUInt(e, it)) } }
                pending.add(buf.getInt(ifd.toInt() + 2 + 12 * n).toLong() and 0xFFFFFFFFL)
                visit(entries, entries.any { tag(it) == TAG_PHOTOMETRIC && readUInt(it, values(it).first()) == PHOTOMETRIC_CFA.toLong() })
            }
        }

        private fun tag(e: Int) = buf.getShort(e).toInt() and 0xFFFF

        private fun type(e: Int) = buf.getShort(e + 2).toInt() and 0xFFFF

        private fun size(type: Int) = when (type) { 3 -> 2; 4, 9, 11, 13 -> 4; 5, 10, 12 -> 8; else -> 1 }

        /** Byte positions of each value of entry [e]. */
        private fun values(e: Int): List<Int> {
            val count = buf.getInt(e + 4)
            val sz = size(type(e))
            val base = if (count * sz <= 4) e + 8 else buf.getInt(e + 8)
            return (0 until count).map { base + it * sz }
        }

        private fun readUInt(e: Int, at: Int): Long = when (type(e)) {
            3 -> (buf.getShort(at).toInt() and 0xFFFF).toLong()
            else -> buf.getInt(at).toLong() and 0xFFFFFFFFL
        }

        private fun scaleNumber(e: Int, at: Int, f: Int) {
            when (type(e)) {
                3 -> buf.putShort(at, ((buf.getShort(at).toInt() and 0xFFFF) * f).coerceAtMost(0xFFFF).toShort())
                4 -> buf.putInt(at, ((buf.getInt(at).toLong() and 0xFFFFFFFFL) * f).toInt())
                5 -> buf.putInt(at, ((buf.getInt(at).toLong() and 0xFFFFFFFFL) * f).toInt())  // numerator
                11 -> buf.putFloat(at, buf.getFloat(at) * f)
                12 -> buf.putDouble(at, buf.getDouble(at) * f)
            }
        }
    }
}
