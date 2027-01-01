package com.abdullah.visionbridge.capture.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.exp

class RecentFramesTest {
    private val w = 880
    private val h = 480
    private val area = RecentFrames.Area(200, 120, 680, 360)

    /** Made-up print on a page in front of a room, seen [dx], [dy] further on, out of focus by [blur] pixels, [light] times as bright. */
    private fun seen(seed: Long, dx: Int, dy: Int, blur: Double, light: Double = 1.0, glare: Int? = null, noise: Long = seed): ByteArray {
        val r = Random(seed)
        val p = FloatArray(w * h) { 70f }
        fun box(x: Int, y: Int, bw: Int, bh: Int, v: Float) { for (j in maxOf(0, y + dy) until minOf(h, y + dy + bh)) for (i in maxOf(0, x + dx) until minOf(w, x + dx + bw)) p[j * w + i] = v }
        repeat(14) { box(r.nextInt(w), r.nextInt(h), 30 + r.nextInt(80), 20 + r.nextInt(60), 50f + r.nextInt(50)) }
        box(180, 100, 520, 280, 170f)
        for (line in 0 until 9) { var x = 215; while (x < 660) { val l = 3 + r.nextInt(9); box(x, 130 + line * 25, l, 4 + r.nextInt(9), 40f); x += l + 3 + r.nextInt(6) } }
        glare?.let { g -> for (y in 0 until h) for (x in 0 until w) { val d = ((x - g) * (x - g) / 3600.0 + (y - 220) * (y - 220) / 1600.0); p[y * w + x] += (230 * exp(-d)).toFloat() } }
        var q = p
        if (blur > 0) {
            val k = (blur * 3).toInt(); val g = FloatArray(2 * k + 1) { exp(-.5 * ((it - k) / blur) * ((it - k) / blur)).toFloat() }; val s = g.sum()
            val t = FloatArray(w * h) { i -> var v = 0f; for (j in -k..k) v += g[j + k] * p[i / w * w + (i % w + j).coerceIn(0, w - 1)]; v / s }
            q = FloatArray(w * h) { i -> var v = 0f; for (j in -k..k) v += g[j + k] * t[(i / w + j).coerceIn(0, h - 1) * w + i % w]; v / s }
        }
        val n = Random(noise * 31)
        return ByteArray(w * h) { (q[it] * light + n.nextGaussian() * 4).toInt().coerceIn(0, 255).toByte() }
    }

    @Test fun theFrameBeforeTheFocusWasLostIsFound() {
        val recent = RecentFrames<String>()
        recent.add("soft", seen(5, 0, 0, 2.5, noise = 1), w, h, 0)
        recent.add("sharp", seen(5, 3, -2, 0.0, noise = 2), w, h, 160)
        recent.add("softer", seen(5, 7, -4, 1.6, noise = 3), w, h, 320)
        val now = seen(5, 10, -5, 2.8, .8, noise = 4)
        recent.add("now", now, w, h, 480)
        val found = recent.sharpest(now, w, h, 480, area)
        assertEquals("the frame in hand is not among them", 3, found.size)
        assertEquals("sharp", found.first().picture)
        assertTrue("${found.first().sharpness}", found.first().sharpness > 1.5)
        // And it is known where the print was in it: seven pixels to the left and three down.
        val p = found.first().warp.apply(440.0, 240.0)!!
        assertEquals(433.0, p[0], 2.0); assertEquals(243.0, p[1], 2.0)
    }

    @Test fun aSharpFrameInHandHasNothingBetter() {
        val recent = RecentFrames<Int>()
        repeat(5) { recent.add(it, seen(8, it, 0, if (it == 4) 0.0 else 2.0, noise = it + 1L), w, h, it * 160L) }
        val found = recent.sharpest(seen(8, 4, 0, 0.0, noise = 5), w, h, 640, area)
        assertTrue(found.all { it.sharpness < 1.0 })
    }

    @Test fun somethingElseSharpAMomentAgoIsNotTakenForThisView() {
        val recent = RecentFrames<String>()
        repeat(3) { recent.add("other", seen(77, it, 0, 0.0, noise = it + 1L), w, h, it * 160L) }
        val now = seen(5, 300, 150, 2.0, noise = 9)
        recent.add("now", now, w, h, 480)
        assertTrue(recent.sharpest(now, w, h, 480, area).isEmpty())
    }

    @Test fun framesAreLaidOnThePrintAndNotOnTheLightMirroredInIt() {
        val recent = RecentFrames<Int>()
        repeat(5) { recent.add(it, seen(5, it * 2, 0, if (it == 1) 0.0 else 1.8, glare = 560 - it * 40, noise = it + 1L), w, h, it * 160L) }
        val found = recent.sharpest(seen(5, 8, 0, 1.8, glare = 400, noise = 5), w, h, 640, area)
        assertEquals(1, found.first().picture)
        assertEquals(434.0, found.first().warp.apply(440.0, 240.0)!![0], 2.5)
    }

    @Test fun oldFramesAreLetGo() {
        val recent = RecentFrames<Int>()
        repeat(30) { recent.add(it, seen(5, 0, 0, 0.0, noise = it + 1L), w, h, it * 160L) }
        assertEquals(RecentFrames.MAX_FRAMES, recent.size)
        assertTrue(recent.sharpest(seen(5, 0, 0, 0.0), w, h, 29 * 160L + RecentFrames.MAX_AGE_MS + 1, area).isEmpty())
        recent.add(1, ByteArray(100 * 100), 100, 100, 9_000)
        assertEquals("a turned phone begins again", 1, recent.size)
    }
}
