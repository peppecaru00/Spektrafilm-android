package com.spectrafilm.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ln

class LocalToneTest {
    private val w = 400
    private val h = 200

    /** Left half deep shadow, right half bright, each with a fine ±25% checker texture. */
    private fun scene(): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(w * h * 12).order(ByteOrder.nativeOrder())
        val f = buf.asFloatBuffer()
        for (y in 0 until h) for (x in 0 until w) {
            val base = if (x < w / 2) 0.01f else 0.6f
            val v = base * if ((x + y) % 2 == 0) 1.25f else 0.75f
            f.put(v); f.put(v * 0.8f); f.put(v * 0.6f)
        }
        return buf
    }

    private fun px(buf: ByteBuffer, x: Int, y: Int, c: Int = 0) = buf.asFloatBuffer().get((y * w + x) * 3 + c)
    private fun stops(a: Float, b: Float) = (ln((a / b).toDouble()) / ln(2.0)).toFloat()

    @Test fun shadowsLiftTheDarkAreaOnlyAndKeepItsTexture() {
        val before = scene(); val after = scene()
        LocalTone.applyInPlace(after, w, h, shadows = 100f, highlights = 0f)
        val darkLift = stops(px(after, 50, 100), px(before, 50, 100))
        val brightLift = stops(px(after, 350, 100), px(before, 350, 100))
        assertTrue("dark area lifted by $darkLift stops", darkLift > 1.2f)
        assertEquals(0f, brightLift, 0.1f)
        // Texture: neighbouring checker cells keep their ratio (no flattening).
        assertEquals(px(before, 50, 100) / px(before, 51, 100), px(after, 50, 100) / px(after, 51, 100), 0.1f)
        // Colour ratios untouched (a pure exposure gain).
        assertEquals(0.8f, px(after, 50, 100, 1) / px(after, 50, 100, 0), 1e-4f)
    }

    @Test fun highlightsRecoverTheBrightAreaOnly() {
        val before = scene(); val after = scene()
        LocalTone.applyInPlace(after, w, h, shadows = 0f, highlights = -100f)
        assertTrue(stops(px(after, 350, 100), px(before, 350, 100)) < -0.8f)
        assertEquals(0f, stops(px(after, 50, 100), px(before, 50, 100)), 0.1f)
    }

    @Test fun neutralIsANoOp() {
        val before = scene(); val after = scene()
        LocalTone.applyInPlace(after, w, h, 0f, 0f)
        assertEquals(before, after)
    }
}
