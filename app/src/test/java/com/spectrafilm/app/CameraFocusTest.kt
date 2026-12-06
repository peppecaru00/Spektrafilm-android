package com.spectrafilm.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class CameraFocusTest {
    @Test fun rotationsRoundTrip() {
        for (rot in listOf(0, 90, 180, 270)) {
            val (bx, by) = uprightToBuffer(0.2f, 0.7f, rot)
            val (x, y) = bufferToUpright(bx, by, rot)
            assertEquals(0.2f, x, 1e-6f)
            assertEquals(0.7f, y, 1e-6f)
        }
        // A 90° sensor: the buffer's top-left corner shows at the upright frame's top-right.
        assertEquals(1f to 0f, bufferToUpright(0f, 0f, 90))
    }

    private fun frame(w: Int, h: Int, sx: Int, sy: Int): ByteBuffer {
        val b = ByteArray(w * h) { 40 }
        // A bright 20px square with a dark cross, so the match has one clear best place.
        for (y in sy until sy + 20) for (x in sx until sx + 20) {
            b[y * w + x] = if (x == sx + 10 || y == sy + 10) 10 else 220.toByte()
        }
        return ByteBuffer.wrap(b)
    }

    @Test fun followsAMovingSquare() {
        val w = 160; val h = 120
        val t = PatchTracker((50f + 10) / w, (40f + 10) / h)
        assertTrue(t.update(frame(w, h, 50, 40), w, w, h))
        for (step in 1..5) assertTrue(t.update(frame(w, h, 50 + step * 6, 40 + step * 3), w, w, h))
        assertEquals((80f + 10) / w, t.cx, 1.5f / w)
        assertEquals((55f + 10) / h, t.cy, 1.5f / h)
    }

    @Test fun losesASubjectThatVanishes() {
        val w = 160; val h = 120
        val t = PatchTracker(60f / w, 50f / h)
        t.update(frame(w, h, 50, 40), w, w, h)
        val empty = ByteBuffer.wrap(ByteArray(w * h) { (it * 37 % 251).toByte() })
        var alive = true
        repeat(12) { alive = t.update(empty, w, w, h) }
        assertFalse(alive)
    }
}
