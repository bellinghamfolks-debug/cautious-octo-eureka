package com.abdullah.visionbridge.data.paddleocr

import kotlin.math.abs

/** Advisory geometry from the broad scan. It can select pixels only on a new image of that target. */
data class TextDetailWindow(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    internal val area: Float get() = (right - left) * (bottom - top)

    companion object {
        internal fun forDensePrint(boxes: List<TextBox>, width: Int, height: Int): TextDetailWindow? {
            val small = boxes.filter { box -> box.width >= box.height && box.height < height * .055 }
                .take(70)
            if (small.size < 4) return null
            // A cluster of small neighboring regions is usually denser print than the scattered
            // graphics around it. Use a broad margin to retain locally missing lines on retry.
            val cluster = small.map { anchor ->
                small.filter {
                    abs(it.centerX - anchor.centerX) <= width * .24f &&
                        abs(it.centerY - anchor.centerY) <= height * .20f
                }
            }.maxBy { it.size }
            if (cluster.size < 4) return null
            val l = cluster.minOf { it.left }.toFloat() / width
            val t = cluster.minOf { it.top }.toFloat() / height
            val r = cluster.maxOf { it.right }.toFloat() / width
            val b = cluster.maxOf { it.bottom }.toFloat() / height
            val marginX = maxOf(.095f, (.33f - (r - l)) / 2)
            val marginY = maxOf(.11f, (.35f - (b - t)) / 2)
            val window = TextDetailWindow(
                (l - marginX).coerceAtLeast(0f), (t - marginY).coerceAtLeast(0f),
                (r + marginX).coerceAtMost(1f), (b + marginY).coerceAtMost(1f),
            )
            return window.takeIf { it.area <= .60f }
        }
    }
}
