package com.abdullah.visionbridge.capture

import android.graphics.Bitmap

/**
 * Sends the description a sharp frame rather than whichever frame was next.
 *
 * A description was made from the frame that happened to be current when the lane was free, and
 * with a head-worn camera that is often one taken mid-turn and smeared by motion. Sharpness is the
 * variance of the Laplacian — the standard focus measure — on a small grey copy. A frame much
 * blurrier than the sharpest one seen in the last moment waits for a better one, for at most
 * [MAX_WAIT_MS], so a camera that is always moving is still described.
 *
 * It sees movement, not whether print can be read: a small letter is less than a pixel high here. For
 * reading that is judged afterwards, at full size, by PrintLook.
 */
class SharpFrameGate(
    private val windowMs: Long = WINDOW_MS,
    private val ratio: Double = RATIO,
    private val maxWaitMs: Long = MAX_WAIT_MS,
) {
    private val recent = ArrayDeque<Pair<Long, Double>>()
    private var waitingSince: Long? = null

    fun admit(sharpness: Double, nowMs: Long): Boolean {
        while (recent.isNotEmpty() && nowMs - recent.first().first > windowMs) recent.removeFirst()
        val best = recent.maxOfOrNull { it.second }
        recent.addLast(nowMs to sharpness)
        if (best == null || sharpness >= best * ratio) {
            waitingSince = null
            return true
        }
        val since = waitingSince ?: nowMs.also { waitingSince = it }
        if (nowMs - since >= maxWaitMs) {
            waitingSince = null
            return true
        }
        return false
    }

    /** A new view: earlier frames say nothing about how sharp this one can be. */
    fun reset() {
        recent.clear()
        waitingSince = null
    }

    companion object {
        const val WINDOW_MS = 1_500L
        const val RATIO = 0.6
        const val MAX_WAIT_MS = 900L
        private const val SIDE = 160

        /** Variance of the 4-neighbour Laplacian of [luma] ([width] x [height]). */
        fun laplacianVariance(luma: IntArray, width: Int, height: Int): Double {
            if (width < 3 || height < 3) return 0.0
            var sum = 0.0
            var squares = 0.0
            var count = 0
            for (y in 1 until height - 1) for (x in 1 until width - 1) {
                val i = y * width + x
                val value = (luma[i - 1] + luma[i + 1] + luma[i - width] + luma[i + width] - 4 * luma[i]).toDouble()
                sum += value
                squares += value * value
                count++
            }
            val mean = sum / count
            return squares / count - mean * mean
        }

        fun sharpness(bitmap: Bitmap): Double {
            val scale = SIDE.toFloat() / maxOf(bitmap.width, bitmap.height)
            val width = (bitmap.width * scale).toInt().coerceAtLeast(3)
            val height = (bitmap.height * scale).toInt().coerceAtLeast(3)
            // Not the sides: the glasses draw their zoom signs there, which stay sharp while the view is a smear.
            val aside = bitmap.width / 6
            val small = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            android.graphics.Canvas(small).drawBitmap(bitmap, android.graphics.Rect(aside, 0, bitmap.width - aside, bitmap.height),
                android.graphics.Rect(0, 0, width, height), android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
            return try {
                val pixels = IntArray(width * height)
                small.getPixels(pixels, 0, width, 0, 0, width, height)
                val luma = IntArray(pixels.size) { i ->
                    val p = pixels[i]
                    (((p shr 16) and 0xff) * 299 + ((p shr 8) and 0xff) * 587 + (p and 0xff) * 114) / 1000
                }
                laplacianVariance(luma, width, height)
            } finally {
                small.recycle()
            }
        }
    }
}
