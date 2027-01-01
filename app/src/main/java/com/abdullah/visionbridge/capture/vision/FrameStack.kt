package com.abdullah.visionbridge.capture.vision

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * One clear picture out of the last moment of video.
 *
 * The glasses send about 1,280 pixels across, squeezed hard, and the squeezing leaves different marks
 * on every frame while the print stays the same. Frames of one view are laid over the first of them, to
 * a fraction of a pixel, and averaged as they arrive, so the clearer picture is ready when it is wanted
 * and nobody waits for it. On a simulated stream, at the size where one frame begins to fail, Gemini
 * read 41 of 44 numbers from one frame and all 44 from eight.
 *
 * Nothing is invented: every pixel is a mean of what the camera sent. A place that changed between the
 * frames, such as a finger, is taken from the first frame alone.
 *
 * Brightness only. It carries the letters; colour comes from the first frame. Not thread-safe.
 */
class FrameStack(private val maxAgeMs: Long = MAX_AGE_MS) {
    private var width = 0
    private var height = 0
    private var first = FloatArray(0)
    private var sum = FloatArray(0)
    private var weight = FloatArray(0)
    private var tiles = BooleanArray(0)
    private var anchor: FramePyramid? = null
    private var anchorAt = 0L
    private var warp = Warp.identity()

    /** Frames in the picture so far, the first included. */
    var frames = 0
        private set

    /** Adds a frame of [luma] (0..255, row by row). Returns whether it joined the picture, or began a new one. */
    fun add(luma: FloatArray, w: Int, h: Int, atMs: Long): Boolean {
        require(luma.size == w * h)
        val pyramid = pyramid(luma, w, h)
        val onto = anchor
        if (onto == null || w != width || h != height || atMs - anchorAt > maxAgeMs || frames >= MAX_FRAMES) {
            begin(luma, w, h, pyramid, atMs)
            return false
        }
        val found = LucasKanade.align(onto, pyramid, warp, finestLevel = 0)
        if (found == null || !found.converged || found.coverage < MIN_COVERAGE || found.residual > MAX_RESIDUAL || !near(found.warp)) {
            begin(luma, w, h, pyramid, atMs)
            return false
        }
        warp = found.warp
        merge(luma, found.warp.scaledBy(w.toDouble() / onto[0].width))
        frames++
        return true
    }

    /** The mean, its fine detail brought up a little; null while it is no better than one frame. */
    fun picture(): FloatArray? {
        if (frames < WORTH_FRAMES) return null
        val mean = FloatArray(sum.size) { sum[it] / weight[it] }
        val soft = blurred(mean, width, height)
        for (i in mean.indices) mean[i] = (mean[i] + SHARPEN * (mean[i] - soft[i])).coerceIn(0f, 255f)
        return mean
    }

    fun reset() { anchor = null; frames = 0 }

    private fun begin(luma: FloatArray, w: Int, h: Int, pyramid: FramePyramid, atMs: Long) {
        if (sum.size != luma.size) { sum = FloatArray(luma.size); weight = FloatArray(luma.size) }
        width = w; height = h
        first = luma
        luma.copyInto(sum)
        weight.fill(1f)
        anchor = pyramid
        anchorAt = atMs
        warp = Warp.identity()
        frames = 1
    }

    /** A head that turned this far is looking at something else, and its frames overlap too little to help. */
    private fun near(w: Warp): Boolean = abs(w.m[0] - 1) < .06 && abs(w.m[4] - 1) < .06 && abs(w.m[1]) < .08 && abs(w.m[3]) < .08

    private fun merge(luma: FloatArray, w: Warp) {
        val a = w.m[0].toFloat(); val b = w.m[1].toFloat(); val c = w.m[2].toFloat()
        val d = w.m[3].toFloat(); val e = w.m[4].toFloat(); val f = w.m[5].toFloat()
        val across = (width + TILE - 1) / TILE
        val down = (height + TILE - 1) / TILE
        if (tiles.size != across * down) tiles = BooleanArray(across * down)
        // First, where the two frames show the same thing: the mean brightness of small squares.
        for (ty in 0 until down) for (tx in 0 until across) {
            var gap = 0f; var n = 0
            var y = ty * TILE
            while (y < minOf((ty + 1) * TILE, height)) {
                var x = tx * TILE
                while (x < minOf((tx + 1) * TILE, width)) {
                    val u = (a * x + b * y + c).toInt(); val v = (d * x + e * y + f).toInt()
                    if (u in 0 until width && v in 0 until height) { gap += luma[v * width + u] - first[y * width + x]; n++ }
                    x += 4
                }
                y += 4
            }
            tiles[ty * across + tx] = n > 0 && abs(gap / n) < SAME_PLACE
        }
        for (y in 0 until height) {
            val row = y / TILE * across
            var u = b * y + c
            var v = e * y + f
            var i = y * width
            for (x in 0 until width) {
                if (u >= 0f && v >= 0f && u < width - 1 && v < height - 1 && tiles[row + x / TILE]) {
                    val x0 = u.toInt(); val y0 = v.toInt()
                    val fx = u - x0; val fy = v - y0
                    val p = y0 * width + x0
                    val top = luma[p] + (luma[p + 1] - luma[p]) * fx
                    val low = luma[p + width] + (luma[p + width + 1] - luma[p + width]) * fx
                    sum[i] += top + (low - top) * fy
                    weight[i] += 1f
                }
                i++
                u += a; v += d
            }
        }
    }

    private fun pyramid(luma: FloatArray, w: Int, h: Int): FramePyramid {
        val scale = maxOf(1, w / ALIGN_WIDTH)
        val pw = w / scale; val ph = h / scale
        val small = FloatArray(pw * ph)
        for (y in 0 until ph) for (x in 0 until pw) {
            var s = 0f
            for (j in 0 until scale) { var i = (y * scale + j) * w + x * scale; repeat(scale) { s += luma[i++] } }
            small[y * pw + x] = s / (scale * scale)
        }
        val flat = FloatArray(small.size) { 128f }
        return FramePyramid.of(ImagePlane(pw, ph, small, flat, flat), 4)
    }

    companion object {
        const val MAX_AGE_MS = 1_600L
        const val MAX_FRAMES = 10
        const val WORTH_FRAMES = 3
        private const val ALIGN_WIDTH = 440
        private const val MIN_COVERAGE = .8
        private const val MAX_RESIDUAL = 9.0
        private const val SAME_PLACE = 7f
        private const val TILE = 32
        private const val SHARPEN = .8f

        /** A small Gaussian, sigma about 1.6, as two passes of [1 4 6 4 1]. */
        internal fun blurred(source: FloatArray, w: Int, h: Int): FloatArray {
            var from = source
            val spare = FloatArray(source.size)
            var out = FloatArray(source.size)
            repeat(2) {
                for (y in 0 until h) {
                    val r = y * w
                    for (x in 0 until w) {
                        val l2 = r + maxOf(x - 2, 0); val l1 = r + maxOf(x - 1, 0); val r1 = r + minOf(x + 1, w - 1); val r2 = r + minOf(x + 2, w - 1)
                        spare[r + x] = (from[l2] + from[r2] + 4f * (from[l1] + from[r1]) + 6f * from[r + x]) / 16f
                    }
                }
                val next = if (it == 0) out else FloatArray(source.size)
                for (y in 0 until h) {
                    val u2 = maxOf(y - 2, 0) * w; val u1 = maxOf(y - 1, 0) * w; val d1 = minOf(y + 1, h - 1) * w; val d2 = minOf(y + 2, h - 1) * w
                    for (x in 0 until w) next[y * w + x] = (spare[u2 + x] + spare[d2 + x] + 4f * (spare[u1 + x] + spare[d1 + x]) + 6f * spare[y * w + x]) / 16f
                }
                from = next; out = next
            }
            return out
        }
    }
}
