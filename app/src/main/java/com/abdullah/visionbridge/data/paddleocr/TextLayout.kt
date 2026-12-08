package com.abdullah.visionbridge.data.paddleocr

import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The page's own coordinate system: the frame rotated by the page angle about its centre.
 *
 * The live camera reader never holds a page square to the lens. On the chemistry page of the
 * 06 Dec 2026 bundle the lines ran at about eight degrees, so each line's axis-aligned box covered
 * a third of the line above and below it: grouping then joined neighbouring lines, a merge threw
 * the tilt correction away, and the recognizer was shown two slanted lines squeezed into one
 * 48-pixel strip. It answered with "الحد للللين". Ordering, merging and cropping in this frame keep
 * every line a straight, separate strip without a second detection pass.
 */
data class PageFrame(val angle: Float, val centerX: Float, val centerY: Float) {
    private val c = cos(angle.toDouble()).toFloat()
    private val s = sin(angle.toDouble()).toFloat()

    fun toPageU(x: Float, y: Float): Float = (x - centerX) * c + (y - centerY) * s + centerX
    fun toPageV(x: Float, y: Float): Float = (y - centerY) * c - (x - centerX) * s + centerY
    fun toSourceX(u: Float, v: Float): Float = (u - centerX) * c - (v - centerY) * s + centerX
    fun toSourceY(u: Float, v: Float): Float = (u - centerX) * s + (v - centerY) * c + centerY

    /** The source-image corners of a rectangle given in page coordinates. */
    fun corners(left: Float, top: Float, right: Float, bottom: Float): TextBaseline = TextBaseline(
        toSourceX(left, top), toSourceY(left, top),
        toSourceX(right, top), toSourceY(right, top),
        toSourceX(left, bottom), toSourceY(left, bottom),
    )

    companion object {
        fun upright(width: Int, height: Int) = PageFrame(0f, width / 2f, height / 2f)
    }
}

/**
 * Reading order for the live camera reader: blocks first, then lines inside each block.
 *
 * Grouping a whole frame into rows reads straight across columns. On the refrigerator label that
 * turned three panels into "سعة المجمد / CAPACITY OF FREEZER / سعة الثلاجة / LITERS / لتر /
 * LITERS …" and the 77 litres of the freezer were never heard beside their heading. A recursive
 * XY cut keeps each panel together: a gutter that crosses the whole group and has at least two
 * rows of text on both sides splits it into columns, otherwise the widest empty band splits it
 * into stacked blocks. A single row with a wide gap stays one row, so a phrase is not cut apart.
 *
 * Boxes are in page coordinates (see [PageFrame]); every unit returned is a list of boxes that is
 * recognized as one line.
 */
object TextLayout {
    /** A gutter narrower than this many median line heights is a word gap, not a column. */
    const val MIN_GUTTER_LINE_HEIGHTS = 1.2f
    private const val MAX_DEPTH = 12

    /**
     * [units] in left-to-right block order; [rightSideStart], when the page divides into two
     * side-by-side halves of at least [SIDE_MIN_LINES] lines each — two pages of an open book, two
     * columns — is where the right half's units begin. Which half is read first depends on the
     * script, which only recognition can tell: an Arabic book starts on the right.
     */
    data class Layout(val units: List<List<TextBox>>, val rightSideStart: Int?)

    const val SIDE_MIN_LINES = 5

    fun readingLayout(boxes: List<TextBox>, frame: PageFrame): Layout {
        val units = readingUnits(boxes, frame)
        val aligned = boxes.filterNot { isTurned(it, frame) }
        if (aligned.size < 2 * SIDE_MIN_LINES) return Layout(units, null)
        val heights = aligned.map { it.height }.sorted()
        val lineHeight = heights[heights.size / 2].coerceAtLeast(1)
        val gutter = gaps(aligned.map { it.left to it.right }, aligned.minOf { it.left }, aligned.maxOf { it.right })
            .filter { (a, b) -> b - a >= lineHeight * MIN_GUTTER_LINE_HEIGHTS }
            .maxByOrNull { (a, b) -> b - a } ?: return Layout(units, null)
        val cut = (gutter.first + gutter.second) / 2
        val leftLines = TextLineOrdering.groupIntoLines(aligned.filter { it.right <= cut }).size
        val rightLines = TextLineOrdering.groupIntoLines(aligned.filter { it.left >= cut }).size
        if (leftLines < SIDE_MIN_LINES || rightLines < SIDE_MIN_LINES) return Layout(units, null)
        val start = units.indexOfFirst { unit -> unit.minOf { it.left } >= cut }
        // Units are left blocks then right blocks; a turned word placed among them breaks that.
        if (start <= 0 || units.drop(start).any { unit -> unit.maxOf { it.right } <= cut && !unit.all { isTurned(it, frame) } }) {
            return Layout(units, null)
        }
        return Layout(units, start)
    }

    fun readingUnits(boxes: List<TextBox>, frame: PageFrame): List<List<TextBox>> {
        if (boxes.isEmpty()) return emptyList()
        // A word turned away from the page — a tin held at an angle beside a printed label — is
        // cropped along its own axis and read on its own. Grouped with the page's rows it would be
        // merged with a neighbour and cut as one crooked strip.
        val turned = boxes.filter { isTurned(it, frame) }
        val aligned = boxes.filterNot { isTurned(it, frame) }
        val units = mutableListOf<List<TextBox>>()
        if (aligned.isNotEmpty()) {
            val heights = aligned.map { it.height }.sorted()
            val lineHeight = heights[heights.size / 2].coerceAtLeast(1)
            blocks(aligned, lineHeight).forEach { block ->
                TextLineOrdering.groupIntoLines(block).forEach { row ->
                    units += TextLineOrdering.separateColumns(mergeInFrame(row, frame))
                }
            }
        }
        for (box in turned.sortedWith(compareBy<TextBox>({ it.centerY }, { it.left }))) {
            val at = units.indexOfFirst { unit -> unit.minOf { it.top } > box.centerY }
            units.add(if (at < 0) units.size else at, listOf(box))
        }
        return units
    }

    /** True when [box] is cut along an axis well away from the page's. */
    internal fun isTurned(box: TextBox, frame: PageFrame): Boolean {
        val base = box.baseline ?: return false
        val axis = kotlin.math.atan2((base.y1 - base.y0).toDouble(), (base.x1 - base.x0).toDouble())
        return kotlin.math.abs(DbPostProcessor.axialDifference(axis, frame.angle.toDouble())) > DbPostProcessor.MAX_OWN_AXIS_DEVIATION
    }

    internal fun blocks(boxes: List<TextBox>, lineHeight: Int, depth: Int = 0): List<List<TextBox>> {
        if (boxes.size < 2 || depth > MAX_DEPTH) return listOf(boxes)
        val left = boxes.minOf { it.left }
        val right = boxes.maxOf { it.right }
        val top = boxes.minOf { it.top }
        val bottom = boxes.maxOf { it.bottom }

        val gutters = gaps(boxes.map { it.left to it.right }, left, right)
            .filter { (a, b) -> b - a >= lineHeight * MIN_GUTTER_LINE_HEIGHTS }
            .sortedByDescending { (a, b) -> b - a }
        for ((a, b) in gutters) {
            val cut = (a + b) / 2
            val before = boxes.filter { it.right <= cut }
            val after = boxes.filter { it.left >= cut }
            if (TextLineOrdering.groupIntoLines(before).size >= 2 &&
                TextLineOrdering.groupIntoLines(after).size >= 2
            ) {
                return blocks(before, lineHeight, depth + 1) + blocks(after, lineHeight, depth + 1)
            }
        }
        val bands = gaps(boxes.map { it.top to it.bottom }, top, bottom)
        val widest = bands.maxByOrNull { (a, b) -> b - a } ?: return listOf(boxes)
        val cut = (widest.first + widest.second) / 2
        return blocks(boxes.filter { it.bottom <= cut }, lineHeight, depth + 1) +
            blocks(boxes.filter { it.top >= cut }, lineHeight, depth + 1)
    }

    /** Interior stretches of [low, high] that no interval covers. */
    internal fun gaps(intervals: List<Pair<Int, Int>>, low: Int, high: Int): List<Pair<Int, Int>> {
        val result = mutableListOf<Pair<Int, Int>>()
        var reached = low
        for ((start, end) in intervals.sortedBy { it.first }) {
            if (start > reached) result += reached to start
            reached = max(reached, end)
        }
        return result.filter { it.first > low && it.second < high }
    }

    /**
     * [TextLineOrdering.mergeAdjacent], keeping a straight crop for the merged region. A merged box
     * is the union in page coordinates, so its crop follows the page angle.
     */
    fun mergeInFrame(line: List<TextBox>, frame: PageFrame): List<TextBox> =
        TextLineOrdering.mergeAdjacent(line).map { box ->
            if (box.baseline != null || line.contains(box)) box
            else box.copy(baseline = frame.corners(
                box.left.toFloat(), box.top.toFloat(), box.right.toFloat(), box.bottom.toFloat()))
        }

    /** A page-coordinate box expanded by [pixels] on every side, crop corners included. */
    fun padded(box: TextBox, pixels: Float, frame: PageFrame): TextBaseline {
        val base = box.baseline ?: frame.corners(
            box.left.toFloat(), box.top.toFloat(), box.right.toFloat(), box.bottom.toFloat())
        val alongX = base.x1 - base.x0
        val alongY = base.y1 - base.y0
        val acrossX = base.x2 - base.x0
        val acrossY = base.y2 - base.y0
        val along = kotlin.math.hypot(alongX, alongY).coerceAtLeast(1f)
        val across = kotlin.math.hypot(acrossX, acrossY).coerceAtLeast(1f)
        val ux = alongX / along * pixels
        val uy = alongY / along * pixels
        val vx = acrossX / across * pixels
        val vy = acrossY / across * pixels
        return TextBaseline(
            base.x0 - ux - vx, base.y0 - uy - vy,
            base.x1 + ux - vx, base.y1 + uy - vy,
            base.x2 - ux + vx, base.y2 - uy + vy,
        )
    }

    internal fun roundBox(left: Float, top: Float, right: Float, bottom: Float, score: Float, baseline: TextBaseline?) =
        TextBox(left.roundToInt(), top.roundToInt(), max(left.roundToInt() + 1, right.roundToInt()),
            max(top.roundToInt() + 1, bottom.roundToInt()), score, baseline)
}
