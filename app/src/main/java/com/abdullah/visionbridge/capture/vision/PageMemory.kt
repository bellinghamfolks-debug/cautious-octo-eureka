package com.abdullah.visionbridge.capture.vision

/**
 * What of a page has been read, kept in the page's own place however the camera moves over it.
 *
 * In the build-98 field test a label was read from a picture that showed its middle. Ten seconds later the
 * user stepped back, the whole of it was in view for half a minute, and its title and its last lines were
 * never read: the page counted as read. Going on "after the last words heard" finds what is printed below
 * them and never what is above. So the phone keeps which part each picture showed, and every line of a new
 * view is either inside one of them or has not been read.
 *
 * All places are in pixels of a picture [SamePage.WIDTH] wide. Not thread-safe.
 */
class PageMemory {
    data class Box(val left: Double, val top: Double, val right: Double, val bottom: Double)

    /**
     * The points of a view by which it is known again, as they look from here and from further away. Points are
     * only known at about the size they were seen: on the field pictures the same label was lost when the user
     * stepped back, and found in every clear frame once it had been looked at smaller as well. Of 153 pairs of
     * different field pictures none was taken for the same.
     */
    class Sight private constructor(private val plane: ImagePlane, private val print: Box?) {
        val width get() = plane.width
        val height get() = plane.height
        private val kept = arrayOfNulls<List<Feature>>(FAR.size)

        internal fun from(step: Int): List<Feature> = kept[step] ?: run {
            val far = FAR[step]
            val seen = SamePage.points(if (step == 0) plane else smaller(plane, far))
            // What lies around the print belongs to it; a room behind a thing held in the hand moves its own way.
            val near = print?.let { b -> val aside = maxOf(b.right - b.left, b.bottom - b.top) * .3
                seen.filter { it.x * far in b.left - aside..b.right + aside && it.y * far in b.top - aside..b.bottom + aside } }
            (near?.takeIf { it.size >= AGREEING * 3 } ?: seen).also { kept[step] = it }
        }

        companion object {
            /** [print] is where the print is in [plane], all of it together. */
            fun of(plane: ImagePlane, print: Box? = null) = Sight(plane, print)
        }
    }

    private class View(val sight: Sight, val toPage: Warp, val fromPage: Warp)
    private val views = ArrayDeque<View>()

    val isEmpty get() = views.isEmpty()

    /** A reading begins on a view: all its print is being read. */
    fun begin(sight: Sight) {
        views.clear()
        views.addLast(View(sight, Warp.identity(), Warp.identity()))
    }

    fun forget() = views.clear()

    /** Leads from a view of the same page into the page; null when it does not show enough of it to be sure. */
    fun place(sight: Sight): Warp? {
        for (known in views.reversed()) return known.toPage * (between(known.sight, sight)?.inverse() ?: continue)
        return null
    }

    /** From one view into another: as they are, or with either looked at from further away. */
    private fun between(a: Sight, b: Sight): Warp? {
        var best: Homography.Estimate? = null; var warp: Warp? = null
        for (step in FAR.indices) for (ours in if (step == 0) listOf(true) else listOf(true, false)) {
            val found = Homography.estimate(if (ours) Features.match(a.from(step), b.from(0)) else Features.match(a.from(0), b.from(step))) ?: continue
            if (!sure(found.inliers, found.inlierRatio) || !found.warp.isPlausible()) continue
            if (found.inliers <= (best?.inliers ?: 0)) continue
            best = found
            val far = FAR[step]
            val scale = Warp(doubleArrayOf(far, 0.0, 0.0, 0.0, far, 0.0, 0.0, 0.0, 1.0))
            warp = if (ours) found.warp * scale.inverse()!! else scale * found.warp
            if (found.inliers >= SURE) return warp
        }
        return warp
    }

    /** Which of the [boxes] of the view at [toPage] no picture has shown whole. */
    fun unread(boxes: List<Box>, toPage: Warp): List<Int> = boxes.indices.filter { i ->
        val b = boxes[i]
        val middle = (b.top + b.bottom) / 2
        val aside = (b.right - b.left) * .08
        val places = listOf(b.left + aside to middle, (b.left + b.right) / 2 to middle, b.right - aside to middle).map { (x, y) -> toPage.apply(x, y) }
        views.none { view -> places.all { p -> p != null && view.fromPage.apply(p[0], p[1])?.let { inside(it, view) } == true } }
    }

    /** All print of this view has been read now, or is about to be. */
    fun seen(sight: Sight, toPage: Warp) {
        views.addLast(View(sight, toPage, toPage.inverse() ?: return))
        while (views.size > MOST_VIEWS) views.removeAt(1)
    }

    /** How far down the page a place of the view is, to read what was missed in its order. */
    fun down(x: Double, y: Double, toPage: Warp): Double = toPage.apply(x, y)?.get(1) ?: y

    /** A line at the very edge was cut, and counts as not read. */
    private fun inside(p: DoubleArray, view: View): Boolean {
        val edge = view.sight.width * EDGE
        return p[0] >= edge && p[1] >= edge && p[0] <= view.sight.width - edge && p[1] <= view.sight.height - edge
    }

    companion object {
        private const val AGREEING = 16

        /** A few points that nearly all agree, or many of which a fair share does. */
        internal fun sure(agreeing: Int, share: Double) = agreeing >= AGREEING && share >= .3 || agreeing >= 22 && share >= .2
        private const val SURE = 40
        private val FAR = doubleArrayOf(1.0, 1.28, 1.64, 2.1)

        private fun smaller(p: ImagePlane, far: Double): ImagePlane {
            val w = (p.width / far).toInt(); val h = (p.height / far).toInt()
            val out = FloatArray(w * h)
            for (y in 0 until h) for (x in 0 until w) {
                val x0 = (x * far).toInt(); val y0 = (y * far).toInt()
                val x1 = minOf(((x + 1) * far).toInt(), p.width - 1); val y1 = minOf(((y + 1) * far).toInt(), p.height - 1)
                var sum = 0f; var n = 0
                for (v in y0..y1) for (u in x0..x1) { sum += p.luma[v * p.width + u]; n++ }
                out[y * w + x] = sum / n
            }
            val flat = FloatArray(out.size) { 128f }
            return ImagePlane(w, h, out, flat, flat)
        }
        private const val MOST_VIEWS = 8
        private const val EDGE = .012

        /** Runs of neighbours among the lines of a view from top to bottom: each becomes a picture of its own. */
        fun runs(boxes: List<Box>, unread: Set<Int>, most: Int): List<List<Int>> {
            val order = boxes.indices.sortedBy { boxes[it].top + boxes[it].bottom }
            val out = ArrayList<MutableList<Int>>()
            var going = false
            for (i in order) {
                if (i in unread) { if (going) out.last() += i else out += mutableListOf(i) }
                going = i in unread
            }
            // Too many pieces: the ones closest to each other go together.
            while (out.size > most) {
                fun middle(run: List<Int>) = run.sumOf { boxes[it].top + boxes[it].bottom } / run.size
                val k = (0 until out.size - 1).minByOrNull { middle(out[it + 1]) - middle(out[it]) }!!
                out[k] += out.removeAt(k + 1)
            }
            return out
        }
    }
}
