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

    @Test fun shadowsLeaveDeepBlacksAlone() {
        assertTrue(LocalTone.evAt(-3f, 100f, 0f) > 1.4f)        // shadows: lifted
        assertTrue(LocalTone.evAt(-7f, 100f, 0f) < 0.1f)        // blacks: kept
        assertEquals(0f, LocalTone.evAt(-7f, 0f, -100f), 0.01f) // and Highlights never reaches them
    }

    @Test fun highlightsRecoverTheBrightAreaOnly() {
        val before = scene(); val after = scene()
        LocalTone.applyInPlace(after, w, h, shadows = 0f, highlights = -100f)
        assertTrue(stops(px(after, 350, 100), px(before, 350, 100)) < -0.8f)
        assertEquals(0f, stops(px(after, 50, 100), px(before, 50, 100)), 0.1f)
    }

    @Test fun hdrSqueezesAWideSceneTowardTheTarget() {
        val grey = kotlin.math.log2(0.18f)
        // Already a well exposed, fitting photo: untouched.
        assertEquals(LocalTone.Hdr(1f, 1f, 0f), LocalTone.hdrPlan(grey, -3f, 2.5f, 100f))
        // A window shot metered for the window, 5 stops under: the key comes up 5, the window
        // (7 stops over the key) is squeezed into the ~3 stops left under white.
        val dark = LocalTone.hdrPlan(grey - 5f, -4f, 7f, 100f)
        assertEquals(5f, dark.lift, 1e-5f)
        assertEquals((0.5f - grey) / 7f, dark.up, 1e-5f)
        assertEquals(1f, dark.down, 0f)
        // Half the amount goes half the way; the lift never passes the noise cap.
        val half = LocalTone.hdrPlan(grey - 5f, -4f, 7f, 50f)
        assertEquals(2.5f, half.lift, 1e-5f)
        assertEquals(1f - 0.5f * (1f - (0.5f - grey) / 7f), half.up, 1e-5f)
        assertEquals(5f, LocalTone.hdrPlan(grey - 9f, -2f, 2f, 100f).lift, 0f)
        // The scene: 0.01 vs 0.6 is ~5.9 stops; make it wider and check the gap closes.
        val before = scene(); val after = scene()
        val f = before.asFloatBuffer(); val g = after.asFloatBuffer()
        for (i in 0 until w * h * 3) if ((i / 3) % w < w / 2) { f.put(i, f.get(i) * 0.02f); g.put(i, g.get(i) * 0.02f) }
        LocalTone.applyInPlace(after, w, h, 0f, 0f, hdr = 100f)
        val gapBefore = stops(px(before, 350, 100), px(before, 50, 100))
        val gapAfter = stops(px(after, 350, 100), px(after, 50, 100))
        assertTrue("gap $gapBefore -> $gapAfter", gapBefore > 10f && gapAfter < 8f)
        // Texture inside the dark area keeps its ratio.
        assertEquals(px(before, 50, 100) / px(before, 51, 100), px(after, 50, 100) / px(after, 51, 100), 0.1f)
    }

    @Test fun shadowsStillWorkUnderHdr() {
        // A camera shot (HDR on) with a very dark half: Shadows must still lift it well past HDR alone.
        fun dim(buf: ByteBuffer) = buf.apply {
            val f = asFloatBuffer()
            for (i in 0 until w * h * 3) if ((i / 3) % w < w / 2) f.put(i, f.get(i) * 0.02f)
        }
        val hdrOnly = dim(scene()); val withShadows = dim(scene())
        LocalTone.applyInPlace(hdrOnly, w, h, 0f, 0f, hdr = 80f)
        LocalTone.applyInPlace(withShadows, w, h, 100f, 0f, hdr = 80f)
        val extra = stops(px(withShadows, 50, 100), px(hdrOnly, 50, 100))
        assertTrue("shadows adds $extra stops under HDR", extra > 0.8f)
    }

    @Test fun neutralIsANoOp() {
        val before = scene(); val after = scene()
        LocalTone.applyInPlace(after, w, h, 0f, 0f)
        assertEquals(before, after)
    }
}
