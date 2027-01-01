package com.abdullah.visionbridge.capture.vision

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The last moment of video, and which of its frames shows the print of the view in hand most sharply.
 *
 * The camera of the glasses loses its focus and finds it again: on the field pictures one box went from
 * a smear to sharp print in eight seconds with nothing else changed. So the frame in hand is often not
 * the one to read.
 *
 * Sharpness is measured at full size and only where the print is. The measure before it looked at the
 * whole picture shrunk to 160 pixels, in which a line of small print is less than a pixel high.
 *
 * The frame is given as the camera sent it. Averaging frames was tried twice and is gone: on simulated
 * video whose focus wanders, with known print, the mean of all frames read worse than the sharpest one,
 * and the mean weighed by sharpness no better, because moving a picture by parts of a pixel softens the
 * very letters it was meant to save. Not thread-safe.
 */
class RecentFrames<T>(private val maxAgeMs: Long = MAX_AGE_MS) {
    /** A part of the picture, in pixels of the frame in hand. */
    data class Area(val left: Int, val top: Int, val right: Int, val bottom: Int)

    /** A frame of the same view: [warp] leads from the frame in hand into it; [sharpness] is 1 for the frame in hand. */
    class Seen<T>(val picture: T, val at: Long, val warp: Warp, val sharpness: Double)

    private class Frame<T>(val picture: T, val at: Long, val small: FramePyramid, val detail: FloatArray) {
        /** Leads from this frame into the one before it; null when that showed something else. */
        var back: Warp? = null
    }

    private val kept = ArrayDeque<Frame<T>>()
    private var width = 0
    private var height = 0

    val size get() = kept.size

    fun add(picture: T, luma: ByteArray, w: Int, h: Int, atMs: Long) {
        require(luma.size == w * h)
        if (w != width || h != height) { kept.clear(); width = w; height = h }
        while (kept.isNotEmpty() && (atMs - kept.first().at > maxAgeMs || kept.size >= MAX_FRAMES)) kept.removeFirst()
        val frame = prepared(picture, luma, atMs)
        // Two frames a moment apart are alike and close together, so each is laid on the last as it comes:
        // that is surer than laying a sharp frame on a smeared one a second later, and nobody waits for it.
        frame.back = kept.lastOrNull()?.let { laid(frame.small, it.small) }
        kept.addLast(frame)
    }

    private fun laid(one: FramePyramid, other: FramePyramid): Warp? {
        val found = LucasKanade.align(one, other, finestLevel = FINEST) ?: return null
        if (!found.converged || found.coverage < MIN_COVERAGE || !near(found.warp)) return null
        return found.warp.scaledBy(width.toDouble() / one[FINEST].width)
    }

    fun clear() = kept.clear()

    /** The other frames that show the view of [luma], sharpest within [area] first. */
    fun sharpest(luma: ByteArray, w: Int, h: Int, atMs: Long, area: Area): List<Seen<T>> {
        if (w != width || h != height || kept.isEmpty() || area.right - area.left < TILE || area.bottom - area.top < TILE) return emptyList()
        val now = prepared(null, luma, atMs)
        val here = sharpness(now.detail, Warp.identity(), area) ?: return emptyList()
        val out = ArrayList<Seen<T>>()
        var warp: Warp? = null
        for (k in kept.indices.reversed()) {
            val frame = kept[k]
            if (atMs - frame.at > maxAgeMs) break
            warp = if (warp == null) { if (frame.at == atMs) Warp.identity() else laid(now.small, frame.small) ?: continue }
                else kept[k + 1].back?.let { it * warp!! } ?: laid(now.small, frame.small) ?: break
            if (frame.at == atMs || !near(warp)) continue
            val there = sharpness(frame.detail, warp, area) ?: continue
            out += Seen(frame.picture, frame.at, warp, there / here)
        }
        return out.sortedByDescending { it.sharpness }
    }

    /** Mean sharpness of the tiles of [area], or null when part of it was outside that frame. */
    private fun sharpness(detail: FloatArray, warp: Warp, area: Area): Double? {
        val across = (width + TILE - 1) / TILE; val down = (height + TILE - 1) / TILE
        var sum = 0.0; var n = 0; var outside = 0
        var y = area.top + TILE / 2
        while (y < area.bottom) {
            var x = area.left + TILE / 2
            while (x < area.right) {
                val p = warp.apply(x.toDouble(), y.toDouble())
                n++
                if (p == null || p[0] < 0 || p[1] < 0 || p[0] >= width || p[1] >= height) outside++
                else sum += sqrt(sampled(detail, p[0] / TILE - .5, p[1] / TILE - .5, across, down).toDouble())
                x += TILE / 2
            }
            y += TILE / 2
        }
        return if (n == 0 || outside * 12 > n) null else sum / n + .2
    }

    private fun <P> prepared(picture: P, luma: ByteArray, at: Long): Frame<P> {
        val w = width; val h = height
        val hw = w / 2; val hh = h / 2
        // Two by two: the noise of single pixels is not sharpness.
        val half = FloatArray(hw * hh)
        for (y in 0 until hh) {
            var i = 2 * y * w
            val o = y * hw
            for (x in 0 until hw) {
                half[o + x] = ((luma[i].toInt() and 255) + (luma[i + 1].toInt() and 255) + (luma[i + w].toInt() and 255) + (luma[i + w + 1].toInt() and 255)) * .25f
                i += 2
            }
        }
        val across = (w + TILE - 1) / TILE; val down = (h + TILE - 1) / TILE
        val detail = FloatArray(across * down); val count = IntArray(across * down)
        val side = TILE / 2
        for (y in 0 until hh - 1) {
            val o = y * hw; val row = y / side * across
            for (x in 0 until hw - 1) {
                val p = half[o + x]; val dx = half[o + x + 1] - p; val dy = half[o + hw + x] - p
                val t = row + x / side
                detail[t] += dx * dx + dy * dy; count[t]++
            }
        }
        for (i in detail.indices) if (count[i] > 0) detail[i] /= count[i]
        val qw = hw / 2; val qh = hh / 2
        val small = FloatArray(qw * qh)
        for (y in 0 until qh) for (x in 0 until qw) { val i = 2 * y * hw + 2 * x; small[y * qw + x] = (half[i] + half[i + 1] + half[i + hw] + half[i + hw + 1]) * .25f }
        val flat = FloatArray(small.size) { 128f }
        return Frame(picture, at, FramePyramid.of(ImagePlane(qw, qh, withoutLight(small, qw, qh), flat, flat), 4), detail)
    }

    /**
     * What is printed and not how it is lit: each point against the mean around it, and no more than a little.
     * A patch of reflected light moves its own way over a shiny thing, and frames were laid on it instead of
     * on the letters; and the same print gets lighter and darker as the camera sets its exposure.
     */
    private fun withoutLight(p: FloatArray, w: Int, h: Int): FloatArray {
        val sums = FloatArray((w + 1) * (h + 1))
        for (y in 0 until h) { var row = 0f; for (x in 0 until w) { row += p[y * w + x]; sums[(y + 1) * (w + 1) + x + 1] = sums[y * (w + 1) + x + 1] + row } }
        return FloatArray(w * h) { i ->
            val x = i % w; val y = i / w
            val x0 = max(x - AROUND, 0); val x1 = min(x + AROUND + 1, w); val y0 = max(y - AROUND, 0); val y1 = min(y + AROUND + 1, h)
            val mean = (sums[y1 * (w + 1) + x1] - sums[y0 * (w + 1) + x1] - sums[y1 * (w + 1) + x0] + sums[y0 * (w + 1) + x0]) / ((x1 - x0) * (y1 - y0))
            128f + ((p[i] - mean) * 2).coerceIn(-MOST, MOST)
        }
    }

    private fun near(w: Warp): Boolean = abs(w.m[0] - 1) < .1 && abs(w.m[4] - 1) < .1 && abs(w.m[1]) < .1 && abs(w.m[3]) < .1

    private fun sampled(map: FloatArray, x: Double, y: Double, across: Int, down: Int): Float {
        val cx = x.coerceIn(0.0, across - 1.0); val cy = y.coerceIn(0.0, down - 1.0)
        val x0 = cx.toInt(); val y0 = cy.toInt(); val x1 = min(x0 + 1, across - 1); val y1 = min(y0 + 1, down - 1)
        val fx = (cx - x0).toFloat(); val fy = (cy - y0).toFloat()
        val top = map[y0 * across + x0] * (1 - fx) + map[y0 * across + x1] * fx
        val low = map[y1 * across + x0] * (1 - fx) + map[y1 * across + x1] * fx
        return top * (1 - fy) + low * fy
    }

    companion object {
        const val MAX_AGE_MS = 1_800L
        const val MAX_FRAMES = 9
        private const val TILE = 32
        private const val AROUND = 12
        private const val MOST = 25f
        private const val MIN_COVERAGE = .7
        /** The level of the small pictures at which frames are laid on each other: about 225 pixels across. */
        private const val FINEST = 1
    }
}
