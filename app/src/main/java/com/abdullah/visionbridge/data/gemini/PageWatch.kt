package com.abdullah.visionbridge.data.gemini

import android.graphics.Bitmap
import com.abdullah.visionbridge.capture.BitmapFrames
import com.abdullah.visionbridge.capture.vision.PageMemory
import com.abdullah.visionbridge.capture.vision.SamePage
import com.abdullah.visionbridge.data.paddleocr.TextBox
import kotlin.math.abs

/**
 * Finds the print of a page that has not been read, while it is being read and afterwards, and cuts it out.
 *
 * Only what was missed is sent, as pictures of its own from the top of the page down: whatever side of the
 * first picture it lay on, and however the user moved to bring it into view. See [PageMemory].
 */
internal class PageWatch(private val encode: (Bitmap) -> LiveFrameEncoder.EncodedFrame) {
    class Piece(val picture: LiveFrameEncoder.EncodedFrame, val down: Double)

    private val memory = PageMemory()
    private val found = ArrayList<Piece>()
    private var still: FloatArray? = null

    /** Whether nothing is waiting to be read. */
    val isEmpty: Boolean @Synchronized get() = found.isEmpty()

    /** A reading of all the print at [spots] in [picture] begins. */
    @Synchronized fun begin(picture: Bitmap, spots: List<TextBox>) {
        found.clear(); still = null
        memory.begin(sight(picture, spots))
    }

    /** What was found is no longer wanted; the page is still known. */
    @Synchronized fun drop() { found.clear() }

    /** The page is over, or the user wants quiet. */
    @Synchronized fun forget() { found.clear(); still = null; memory.forget() }

    /** Whether the camera shows something else than when it was last looked through in vain. */
    @Synchronized fun worthALook(sample: FloatArray): Boolean = !memory.isEmpty &&
        still.let { last -> last == null || last.size != sample.size || last.indices.count { abs(last[it] - sample[it]) > 14 } > last.size / 20 }

    /** The view [sample] was made from has been looked through. */
    @Synchronized fun lookedThrough(sample: FloatArray) { still = sample }

    /** Keeps what [pieces] of the page were missed, to be read when the voice is free. */
    @Synchronized fun keep(pieces: List<Piece>) { found += pieces }

    /** All that waits to be read, from the top of the page down. */
    @Synchronized fun take(): List<Piece> = found.sortedBy { it.down }.take(MOST_PIECES).also { found.clear() }

    /**
     * The print at [spots] that no picture of this page has shown, cut out; empty when all of it was read,
     * null when this is not the page or cannot be told. What is returned counts as read.
     */
    fun missed(picture: Bitmap, spots: List<TextBox>): List<Piece>? {
        val sight = sight(picture, spots)
        val k = sight.width.toDouble() / picture.width
        val boxes = spots.map { PageMemory.Box(it.left * k, it.top * k, it.right * k, it.bottom * k) }
        val runs = ArrayList<List<Int>>(); val down = ArrayList<Double>()
        synchronized(this) {
            if (memory.isEmpty) return null
            val toPage = memory.place(sight) ?: return null
            val unread = memory.unread(boxes, toPage)
            // A mark or a speck is not a line that was missed.
            PageMemory.runs(boxes, unread.toSet(), MOST_PIECES).filter { run -> run.any { spots[it].width >= spots[it].height * 3 / 2 } }.forEach { run ->
                runs += run
                down += run.minOf { memory.down((boxes[it].left + boxes[it].right) / 2, boxes[it].top, toPage) }
            }
            memory.seen(sight, toPage)
        }
        return runs.mapIndexed { i, run ->
            val part = part(spots, run, picture.width, picture.height)
            val cut = Bitmap.createBitmap(picture, part.left, part.top, part.width, part.height)
            try { Piece(encode(cut), down[i]) } finally { if (cut !== picture) cut.recycle() }
        }
    }

    /** Whether [picture] shows the page, from however far; a view with little on it cannot be told. */
    fun shows(picture: Bitmap): SamePage.Answer {
        val sight = sight(picture, emptyList())
        return synchronized(this) { when {
            memory.isEmpty -> SamePage.Answer.TOO_PLAIN
            memory.place(sight) != null -> SamePage.Answer.SAME
            sight.from(0).size < PLAIN -> SamePage.Answer.TOO_PLAIN
            else -> SamePage.Answer.OTHER
        } }
    }

    private fun sight(picture: Bitmap, spots: List<TextBox>): PageMemory.Sight {
        val plane = BitmapFrames.aspectPlane(picture, SamePage.WIDTH)
        val k = plane.width.toDouble() / picture.width
        val print = TextZoom.whole(spots, picture.width, picture.height)?.let { PageMemory.Box(it.left * k, it.top * k, it.right * k, it.bottom * k) }
        return PageMemory.Sight.of(plane, print)
    }

    companion object {
        const val MOST_PIECES = 4
        private const val PLAIN = 60

        /**
         * What is cut out for the lines [run]: as wide as all the print, for the phone finds a word of a line and
         * misses its neighbour, and beyond the first and the last line of the page by another line or two, where
         * there may be fainter print it did not find. It never reaches into the lines that were read.
         */
        fun part(spots: List<TextBox>, run: List<Int>, width: Int, height: Int): TextZoom.Part {
            val lines = run.map { spots[it] }
            val line = lines.map { minOf(it.width, it.height) }.sorted()[lines.size / 2]
            val first = lines.minOf { it.top }; val last = lines.maxOf { it.bottom }
            val others = spots.indices.filter { it !in run }.map { spots[it] }
            val above = others.filter { it.centerY < first }.maxOfOrNull { it.bottom }
            val below = others.filter { it.centerY > last }.minOfOrNull { it.top }
            val top = if (above == null) first - line * 2 else maxOf(first - line / 2 - 4, minOf(above, first))
            val bottom = if (below == null) last + line * 5 / 2 else minOf(last + line / 2 + 4, maxOf(below, last))
            val aside = line + 4
            return TextZoom.Part((spots.minOf { it.left } - aside).coerceAtLeast(0), top.coerceAtLeast(0),
                (spots.maxOf { it.right } + aside).coerceAtMost(width), bottom.coerceAtMost(height))
        }
    }
}
