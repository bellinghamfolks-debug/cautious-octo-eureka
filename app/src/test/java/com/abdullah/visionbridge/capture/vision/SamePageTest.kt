package com.abdullah.visionbridge.capture.vision

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Random

class SamePageTest {
    private val w = 900
    private val h = 427
    private var noise = 0L
    private fun page(seed: Long): FloatArray { val r = java.util.SplittableRandom(seed * 7_919); val p = FloatArray(w * 2 * h * 2) { 210f }
        repeat(900) { val shade = 20f + r.nextInt(150); val x = r.nextInt(w * 2 - 40); val y = r.nextInt(h * 2 - 30); val l = 6 + r.nextInt(34); val t = 5 + r.nextInt(24)
            for (j in y until y + t) for (i in x until x + l) p[j * w * 2 + i] = shade }
        return p }
    /** What the camera sees with its corner at [x], [y]. */
    private fun seen(p: FloatArray, x: Double, y: Double): List<Feature> {
        val big = ImagePlane(w * 2, h * 2, p, p, p); val r = Random(++noise); val flat = FloatArray(w * h) { 128f }
        return SamePage.points(ImagePlane(w, h, FloatArray(w * h) { big.sampleLuma(x + it % w, y + it / w) + (r.nextGaussian() * 5).toFloat() }, flat, flat))
    }

    @Test fun aPageMovedIsKnownAndAnotherIsNot() {
        val same = SamePage(); val page = page(1)
        same.begin(seen(page, 200.0, 100.0))
        assertEquals(SamePage.Answer.SAME, same.compare(seen(page, 320.0, 190.0)))
        // Coming closer was measured on six real pages, 54 to 334 points agreeing at 12 %; rectangles at
        // random have no corners distinct enough to stand in for that.
        for (seed in 2L..9L) assertEquals("page $seed", SamePage.Answer.OTHER, same.compare(seen(page(seed), 200.0, 100.0)))
        same.begin(seen(page, 200.0, 100.0))
        org.junit.Assert.assertFalse("a hand that trembles", same.showsNewPart(seen(page, 212.0, 94.0)))
        org.junit.Assert.assertTrue("further along the page", same.showsNewPart(seen(page, 260.0, 230.0)))
        org.junit.Assert.assertTrue(same.showsNewPart(seen(page(3), 200.0, 100.0)))
        same.moved(seen(page, 420.0, 300.0))
        assertEquals("the part it had moved to", SamePage.Answer.SAME, same.compare(seen(page, 620.0, 400.0)))
        assertEquals(SamePage.Answer.TOO_PLAIN, same.compare(emptyList()))
        same.forget(); assertEquals(SamePage.Answer.OTHER, same.compare(seen(page, 200.0, 100.0)))
    }
}
