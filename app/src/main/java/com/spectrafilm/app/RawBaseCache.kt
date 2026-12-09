/*
 * Spektrafilm for Android — the LibRaw output kept in memory for the RAW exposure and noise
 * sliders. GPLv3.
 *
 * The decoder runs LibRaw (seconds), then two cheap steps: the RAW exposure gain and the
 * wavelet noise reduction. Those two sliders used to re-run all of it. Preview and zoom
 * decodes now keep the LibRaw output (exposure 0, no noise reduction) and redo only the two
 * steps on a copy (RawUnpack.developBase). Exports still decode fresh.
 */
package com.spectrafilm.app

import com.spectrafilm.engine.LinearImage
import com.spectrafilm.engine.NativeBufferOwner
import com.spectrafilm.libraw.RawUnpack
import com.spectrafilm.libraw.WhiteBalance
import kotlin.math.pow

internal object RawBaseCache {
    /** Every decode input except exposure and noise reduction. */
    data class Key(
        val uri: String,
        val whiteBalance: WhiteBalance,
        val temperature: Float,
        val tint: Float,
        val hotPixels: Boolean,
        val highlightRecovery: Float,
        val maxEdge: Int,
    )

    // shortcut: two entries (the preview and the zoom proxy, ~10 + 37 MB); an LRU by memory if
    // more decode sizes ever come through here.
    private const val MAX_ENTRIES = 2
    private val entries = LinkedHashMap<Key, LinearImage>(4, 0.75f, true)

    /** A developed copy of the kept base for [key], or null if there is none. */
    fun developed(key: Key, exposureEv: Float, luma: Float, chroma: Float): LinearImage? {
        val copy = synchronized(this) { entries[key]?.let(::copyOf) } ?: return null
        return develop(copy, exposureEv, luma, chroma)
    }

    /** Keeps a copy of [base] (exposure 0, no noise reduction) and returns it developed. */
    fun store(key: Key, base: LinearImage, exposureEv: Float, luma: Float, chroma: Float): LinearImage {
        val kept = try { copyOf(base) } catch (failure: Throwable) { base.close(); throw failure }
        synchronized(this) {
            entries.remove(key)?.close()
            entries[key] = kept
            while (entries.size > MAX_ENTRIES) {
                val eldest = entries.entries.iterator().next()
                entries.remove(eldest.key)
                eldest.value.close()
            }
        }
        return develop(base, exposureEv, luma, chroma)
    }

    /** [base] developed without keeping it (a memory-degraded decode is smaller than its key). */
    fun developedUncached(base: LinearImage, exposureEv: Float, luma: Float, chroma: Float): LinearImage =
        develop(base, exposureEv, luma, chroma)

    @Synchronized
    fun clear() {
        entries.values.forEach { it.close() }
        entries.clear()
    }

    private fun develop(image: LinearImage, exposureEv: Float, luma: Float, chroma: Float): LinearImage {
        if (exposureEv == 0f && luma <= 0f && chroma <= 0f) return image
        try {
            image.acquireDataLease().use { lease ->
                check(RawUnpack.developBase(lease.data, image.width, image.height, 2f.pow(exposureEv), luma, chroma)) {
                    "RAW exposure / noise reduction failed on ${image.width}x${image.height}"
                }
            }
        } catch (failure: Throwable) {
            image.close()
            throw failure
        }
        return image
    }

    // Native memory, never the 256 MB Java heap: two of these stay resident.
    private fun copyOf(src: LinearImage): LinearImage {
        val bytes = checkedRotationBytes(src.width, src.height)
        val out = NativeBufferOwner.allocate(bytes.toLong()).transferToLinearImage(src.width, src.height, src.colorSpace)
        try {
            out.acquireDataLease().use { dst ->
                src.acquireDataLease().use { l ->
                    dst.data.duplicate().put(l.data.duplicate().apply { rewind(); limit(bytes) })
                }
            }
        } catch (failure: Throwable) {
            out.close()
            throw failure
        }
        return out
    }
}
