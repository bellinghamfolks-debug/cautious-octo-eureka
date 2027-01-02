package com.abdullah.visionbridge.data.gemini

import com.abdullah.visionbridge.data.paddleocr.TextBox
import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * Chooses which parts of a picture are sent enlarged.
 *
 * Gemini looks at every picture with the same amount of detail whatever its size: 1,104 tokens each
 * in the build-98 field log. The whole view of the glasses spent half of that on the wall behind a
 * bottle, and small print on it was called too small to read. The phone finds where the print is, and
 * that part goes as a picture of its own.
 */
internal object TextZoom {
    /** Pixels, left, top, right and bottom, in the frame the boxes were found in. */
    data class Part(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width get() = right - left
        val height get() = bottom - top
        val area get() = width.toLong() * height
    }

    /** About what one picture is looked at with; more pixels than this are averaged away. */
    private const val SEEN_PIXELS = 870_000.0
    /** Below this height, as the model sees it, a line of print is worth enlarging further. */
    private const val COMFORTABLE_HEIGHT = 20.0
    private const val WORTH_IT = 1.2
    const val MAX_PARTS = 3

    /**
     * [parts] and, when there is room for it, the larger piece of the same thing above or below them.
     *
     * The phone misses faint print. On the field picture of a refrigerator's energy label it found
     * the table and not the letter in the arrow above it; with only the table enlarged Gemini named
     * the wrong class in four readings of twelve, and with the piece above enlarged as well, in none.
     */
    fun partsWithSurroundings(boxes: List<TextBox>, width: Int, height: Int): List<Part> {
        val parts = parts(boxes, width, height)
        if (parts.isEmpty() || parts.size >= MAX_PARTS) return parts
        val left = parts.minOf { it.left }; val right = parts.maxOf { it.right }
        val top = parts.minOf { it.top }; val bottom = parts.maxOf { it.bottom }
        val aside = (right - left) / 4
        val above = top >= height - bottom
        if ((if (above) top else height - bottom) < height / 4 || right - left < width / 5) return parts
        val rest = if (above) Part((left - aside).coerceAtLeast(0), 0, (right + aside).coerceAtMost(width), top)
            else Part((left - aside).coerceAtLeast(0), bottom, (right + aside).coerceAtMost(width), height)
        if (sqrt(SEEN_PIXELS / rest.area).coerceAtMost(1.0) < sqrt(SEEN_PIXELS / (width.toDouble() * height)).coerceAtMost(1.0) * WORTH_IT) return parts
        return if (above) listOf(rest) + parts else parts + rest
    }

    /** All the print together, with a little room around it. */
    fun whole(boxes: List<TextBox>, width: Int, height: Int): Part? {
        if (boxes.isEmpty() || width <= 0 || height <= 0) return null
        val pad = (middleHeight(boxes) * 1.5).toInt().coerceAtLeast(12)
        return Part(
            (boxes.minOf { it.left } - pad).coerceAtLeast(0), (boxes.minOf { it.top } - pad).coerceAtLeast(0),
            (boxes.maxOf { it.right } + pad).coerceAtMost(width), (boxes.maxOf { it.bottom } + pad).coerceAtMost(height))
            .takeIf { it.width >= 8 && it.height >= 8 }
    }

    private fun middleHeight(boxes: List<TextBox>) = boxes.map { minOf(it.height, it.width) }.sorted()[boxes.size / 2].coerceAtLeast(8)

    fun parts(boxes: List<TextBox>, width: Int, height: Int): List<Part> {
        val whole = whole(boxes, width, height) ?: return emptyList()
        val heights = boxes.map { minOf(it.height, it.width) }.sorted()
        val line = middleHeight(boxes)
        fun seen(area: Double) = minOf(1.0, sqrt(SEEN_PIXELS / area))
        val frame = width.toDouble() * height
        // Small lines decide: a label's heading is easy, its table is not.
        val small = heights[heights.size / 5].coerceAtLeast(6)
        var count = 1
        while (count < MAX_PARTS && small * seen(whole.area.toDouble() / count) < COMFORTABLE_HEIGHT &&
            seen(whole.area.toDouble() / (count + 1)) > seen(whole.area.toDouble() / count) * 1.1) count++
        if (seen(whole.area.toDouble() / count) < seen(frame) * WORTH_IT) return emptyList()
        if (count == 1) return listOf(whole)
        // Cut across the long way, each part repeating a little of the last so that no line is cut in both.
        val overlap = line * 2
        return List(count) { i ->
            if (whole.height >= whole.width * .6) {
                val step = ceil(whole.height / count.toDouble()).toInt()
                Part(whole.left, (whole.top + i * step - if (i > 0) overlap else 0).coerceAtLeast(0), whole.right,
                    (whole.top + (i + 1) * step).coerceAtMost(whole.bottom))
            } else {
                val step = ceil(whole.width / count.toDouble()).toInt()
                Part((whole.left + i * step - if (i > 0) overlap * 3 else 0).coerceAtLeast(0), whole.top,
                    (whole.left + (i + 1) * step).coerceAtMost(whole.right), whole.bottom)
            }
        }
    }

    /** Print so small that single frames begin to lose its letters: most lines under [SMALL_LINE] of the view's width. */
    fun smallPrint(boxes: List<TextBox>, width: Int): Boolean {
        if (boxes.isEmpty() || width <= 0) return false
        val heights = boxes.map { minOf(it.height, it.width) }.sorted()
        return heights[heights.size / 2] < width * SMALL_LINE
    }
    private const val SMALL_LINE = .016

    enum class Side { ABOVE, BELOW, LEFT, RIGHT }

    /**
     * The sides on which print runs up to the edge of the picture, so that more of it may lie outside.
     *
     * Only for a page of many lines. Asked about everything, the model also called the whole print of a perfume box
     * cut, because the box was. On the field pictures this finds seven of the eight pages that were cut, each with
     * the side, and nothing else.
     */
    fun cutSides(boxes: List<TextBox>, width: Int, height: Int): Set<Side> {
        if (boxes.size < PAGE_LINES) return emptySet()
        // The boxes of long lines held at a tilt are as tall as several; the shorter ones tell the height of a line.
        val line = boxes.map { minOf(it.width, it.height) }.sorted()[boxes.size / 4] * 8 / 5
        return buildSet {
            if (boxes.minOf { it.top } < line) add(Side.ABOVE)
            if (boxes.maxOf { it.bottom } > height - line) add(Side.BELOW)
            if (boxes.minOf { it.left } < line) add(Side.LEFT)
            if (boxes.maxOf { it.right } > width - line) add(Side.RIGHT)
        }
    }
    private const val PAGE_LINES = 10

    /** How much print there is, to tell a label that came into view from the specks seen before it. */
    fun printed(boxes: List<TextBox>): Long = boxes.sumOf { it.width.toLong() * it.height }
}

/**
 * Keeps views without print from occupying the reader.
 *
 * In the build-98 field test 32 of 83 requests were about a floor, a bed or a box with nothing on it,
 * and a label lifted into view had to wait for the answer to the last of them. The phone's detector
 * sees in a fifth of a second that there is nothing to read. It is not trusted with a final no: a view
 * it finds empty is still asked about once it has stayed so for a while, and then less and less often.
 */
internal class BlankViews {
    private var since: Long? = null
    private var asked = 0
    private var askedAt = 0L
    private var lastPrinted = 0L
    /** Print the cloud has called nothing is asked about once more without much delay. */
    private var secondLook = false

    /** Whether the cloud is to be asked about a view on which the phone found [printed] pixels of print. */
    fun ask(printed: Long, now: Long, lastAnswerEmpty: Boolean): Boolean {
        if (printed > 0) {
            // The same specks the cloud has already called nothing are not asked about at once again.
            val wait = if (secondLook) waitMs() else SECOND_LOOK_MS
            val same = lastAnswerEmpty && printed < lastPrinted * 8 / 5 && now - askedAt < wait
            if (same) return false
            since = null
            if (!lastAnswerEmpty) asked = 0
            secondLook = lastAnswerEmpty
            lastPrinted = printed
            askedAt = now
            return true
        }
        val start = since ?: now.also { since = it }
        if (now - start < SETTLED_MS || (asked > 0 && now - askedAt < waitMs())) return false
        asked++
        askedAt = now
        lastPrinted = 0
        return true
    }

    fun readSomething() { since = null; asked = 0 }
    fun reset() { readSomething(); lastPrinted = 0; askedAt = 0 }

    private fun waitMs() = (4_000L shl (asked - 1).coerceIn(0, 3)).coerceAtMost(20_000L)

    companion object { const val SETTLED_MS = 1_800L; const val SECOND_LOOK_MS = 700L }
}
