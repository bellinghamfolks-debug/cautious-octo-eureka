package com.abdullah.visionbridge.capture.vision

import com.abdullah.visionbridge.capture.vision.PageMemory.Box
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class PageMemoryTest {
    private val w = 900; private val h = 506
    private fun page(seed: Long, size: Int = 1400): ImagePlane { val r = Random(seed); val p = FloatArray(size * size) { 200f }
        repeat(1500) { val x = r.nextInt(size - 40); val y = r.nextInt(size - 30); val bw = 5 + r.nextInt(30); val bh = 4 + r.nextInt(18); val v = 30f + r.nextInt(60); for (j in y until y + bh) for (i in x until x + bw) p[j * size + i] = v }
        val f = FloatArray(p.size) { 128f }; return ImagePlane(size, size, p, f, f) }
    /** The part of [big] that starts at ([x], [y]), seen from [far] times as far. */
    private fun seen(big: ImagePlane, x: Double, y: Double, far: Double, seed: Long = 3): PageMemory.Sight { val r = Random(seed); val f = FloatArray(w * h) { 128f }
        return PageMemory.Sight.of(ImagePlane(w, h, FloatArray(w * h) { big.sampleLuma(x + it % w * far, y + it / w * far) + (r.nextGaussian() * 4).toFloat() }, f, f)) }
    /** A line of the page, as it lies in such a view. */
    private fun line(pageX: Double, pageY: Double, x: Double, y: Double, far: Double) = Box((pageX - x) / far, (pageY - y) / far, (pageX + 300 - x) / far, (pageY + 24 - y) / far)

    @Test fun steppingBackShowsWhatIsAboveAndBelow() {
        val big = page(1); val memory = PageMemory()
        memory.begin(seen(big, 200.0, 420.0, 1.0))
        val far = 1.5; val view = seen(big, 20.0, 230.0, far, 9)
        val place = memory.place(view); assertNotNull(place)
        // Title above, two lines that were read, one that was cut at the lower edge, one below.
        val boxes = listOf(300.0, 480.0, 700.0, 915.0, 938.0).map { line(400.0, it, 20.0, 230.0, far) }
        val unread = memory.unread(boxes, place!!)
        assertEquals(listOf(0, 3, 4), unread)
        assertEquals(listOf(listOf(0), listOf(3, 4)), PageMemory.runs(boxes, unread.toSet(), 2))
        memory.seen(view, place)
        assertTrue("and only once", memory.unread(boxes, place).isEmpty())
    }

    @Test fun movingAlongAPageFindsEachNewPart() {
        val big = page(2); val memory = PageMemory(); memory.begin(seen(big, 200.0, 50.0, 1.0))
        for (k in 1..3) {
            val y = 50.0 + k * 220; val view = seen(big, 200.0, y, 1.0, k.toLong()); val place = memory.place(view)!!
            val boxes = (0 until 9).map { line(300.0, y + 30 + it * 50, 200.0, y, 1.0) }
            val unread = memory.unread(boxes, place)
            assertTrue("$k: $unread", unread.isNotEmpty() && unread.size < 7 && unread.last() == 8)
            memory.seen(view, place)
        }
        // Back at the top nothing is new.
        val top = seen(big, 205.0, 60.0, 1.0, 8)
        assertTrue(memory.unread((0 until 8).map { line(300.0, 90.0 + it * 50, 205.0, 60.0, 1.0) }, memory.place(top)!!).isEmpty())
    }

    @Test fun somethingElseHasNoPlaceOnThePage() {
        val memory = PageMemory(); memory.begin(seen(page(3), 200.0, 200.0, 1.0))
        for (seed in 4L..8L) assertNull(memory.place(seen(page(seed), 200.0, 200.0, 1.0, seed * 7)))
        assertNull(memory.place(PageMemory.Sight.of(FloatArray(w * h) { 128f }.let { ImagePlane(w, h, it, it, it) }))); memory.forget(); assertNull(memory.place(seen(page(3), 200.0, 200.0, 1.0, 5)))
    }

    @Test fun manyPiecesAreJoinedWithTheirNeighbours() {
        val boxes = (0 until 10).map { Box(10.0, it * 40.0, 300.0, it * 40.0 + 20) }
        assertEquals(listOf(listOf(0), listOf(4, 6), listOf(9)), PageMemory.runs(boxes, setOf(0, 4, 6, 9), 3))
    }
}
