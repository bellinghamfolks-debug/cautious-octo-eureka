package com.abdullah.visionbridge.capture.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class FrameStackTest {
    private val w = 880
    private val h = 420

    /** Strokes of a made-up print, smooth enough to be sampled between pixels. */
    private val page = Random(4).let { r -> List(420) { floatArrayOf(r.nextInt(w - 80) + 40f, r.nextInt(h - 80) + 40f, 4f + r.nextInt(14), 2f + r.nextInt(3)) } }
    private val still = FloatArray(w * h) { 190f }.also { p ->
        for ((x, y, l, t) in page.map { listOf(it[0].toInt(), it[1].toInt(), it[2].toInt(), it[3].toInt()) })
            for (j in y until y + t) for (i in x until x + l) p[j * w + i] = 50f
    }.let { FrameStack.blurred(it, w, h) }

    private fun seen(dx: Double, dy: Double, degrees: Double, seed: Long, noise: Double = 14.0): FloatArray {
        val r = Random(seed); val c = cos(Math.toRadians(degrees)); val s = sin(Math.toRadians(degrees))
        val plane = ImagePlane(w, h, still, still, still)
        return FloatArray(w * h) { i ->
            val x = (i % w) - w / 2.0; val y = (i / w) - h / 2.0
            (plane.sampleLuma(c * x - s * y + w / 2.0 + dx, s * x + c * y + h / 2.0 + dy) + (r.nextGaussian() * noise).toFloat()).coerceIn(0f, 255f)
        }
    }

    private fun error(p: FloatArray): Double {
        var e = 0.0; var n = 0
        for (y in 60 until h - 60) for (x in 60 until w - 60) { e += abs(p[y * w + x] - still[y * w + x]); n++ }
        return e / n
    }

    @Test fun framesOfOneViewBecomeAClearerPictureOfTheFirst() {
        val stack = FrameStack()
        val first = seen(0.0, 0.0, 0.0, 1)
        stack.add(first, w, h, 0)
        assertNull("one frame is only itself", stack.picture())
        for (i in 1..6) assertTrue("frame $i", stack.add(seen(i * 1.7, -i * 1.1, i * .12, 1L + i), w, h, i * 130L))
        assertEquals(7, stack.frames)
        val before = error(first); val after = error(checkNotNull(stack.picture()))
        assertTrue("$before -> $after", after < before * .65)
    }

    @Test fun anotherViewStartsAgainAndAnOldPictureIsLetGo() {
        val stack = FrameStack()
        repeat(4) { stack.add(seen(it * 1.0, 0.0, 0.0, it.toLong()), w, h, it * 130L) }
        val other = FloatArray(w * h) { if ((it / w / 30 + it % w / 50) % 2 == 0) 220f else 40f }
        assertFalse(stack.add(other, w, h, 600))
        assertEquals(1, stack.frames)
        assertNull(stack.picture())
        assertFalse("too long ago to be the same moment", stack.add(other, w, h, 600 + FrameStack.MAX_AGE_MS + 1))
    }

    @Test fun whatMovedInFrontOfThePrintIsNotSmearedOverIt() {
        val stack = FrameStack()
        stack.add(seen(0.0, 0.0, 0.0, 1), w, h, 0)
        for (i in 1..4) {
            val f = seen(0.0, 0.0, 0.0, 1L + i)
            for (y in 128 until 192) for (x in 128 until 192) f[y * w + x] = 90f
            assertTrue(stack.add(f, w, h, i * 130L))
        }
        val p = checkNotNull(stack.picture())
        var e = 0.0
        for (y in 136 until 184) for (x in 136 until 184) e += abs(p[y * w + x] - still[y * w + x])
        assertTrue("${e / (48 * 48)}", e / (48 * 48) < 30)
    }
}
