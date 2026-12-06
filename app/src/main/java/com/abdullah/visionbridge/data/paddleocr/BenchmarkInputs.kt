package com.abdullah.visionbridge.data.paddleocr

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import kotlin.math.abs

/**
 * Real print for the runtime measurement, and the rule every candidate must pass.
 *
 * A faster set-up is worthless if it reads differently. An accelerator driver may compute in
 * reduced precision without saying so — FP16 moved thousands of pixels of the detector's text mask
 * on the field frames — so each candidate is run on Arabic and English print drawn on the device
 * and compared with ONNX Runtime's own CPU kernels: the detector's text mask must match and the
 * recognizer must pick the same character at every step. A candidate that differs is never chosen,
 * however fast it is.
 */
internal class BenchmarkInputs(
    val side: Int,
    val page: FloatArray,
    val lines: Int,
    val lineWidth: Int,
    val lineBatch: FloatArray,
) {
    companion object {
        private val SAMPLES = listOf(
            "بطاقة كفاءة الطاقة 2.7", "Introduction to Chemistry", "غاز الأوزون في الجو",
            "REFRIGERATOR AND FREEZER 77", "فقد يكون هناك علاقة بين الحالتين", "NIVEA Creme 0:42",
        )

        fun render(side: Int, lines: Int, lineWidth: Int): BenchmarkInputs {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
            val page = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(page)
                canvas.drawColor(Color.WHITE)
                paint.textSize = side / 18f
                SAMPLES.forEachIndexed { index, text -> canvas.drawText(text, side * .05f, side * (.12f + index * .14f), paint) }
                val pageTensor = OcrImagePreprocessor.prepareForDetection(page, side).tensor
                val tensors = (0 until lines).map { index ->
                    val line = Bitmap.createBitmap(lineWidth, PaddleOcrEngine.RECOGNITION_HEIGHT, Bitmap.Config.ARGB_8888)
                    try {
                        Canvas(line).apply {
                            drawColor(Color.WHITE)
                            paint.textSize = PaddleOcrEngine.RECOGNITION_HEIGHT * .62f
                            drawText(SAMPLES[index % SAMPLES.size], 6f, PaddleOcrEngine.RECOGNITION_HEIGHT * .72f, paint)
                        }
                        OcrImagePreprocessor.toRecognitionTensor(line)
                    } finally {
                        line.recycle()
                    }
                }
                val batch = OcrImagePreprocessor.stack(tensors, minWidth = lineWidth)
                return BenchmarkInputs(pageTensor.width, pageTensor.data, lines, batch.width, batch.data)
            } finally {
                page.recycle()
            }
        }

        /** The detector's text masks (probability >= 0.3) agree on all but 0.05 % of pixels. */
        fun sameMask(reference: FloatArray, candidate: FloatArray, threshold: Float = DbPostProcessor.BINARY_THRESHOLD): Boolean {
            if (reference.size != candidate.size || reference.isEmpty()) return false
            var differing = 0
            for (index in reference.indices) {
                if ((reference[index] >= threshold) != (candidate[index] >= threshold)) differing++
                if (abs(reference[index] - candidate[index]) > MAX_PROBABILITY_DIFFERENCE) return false
            }
            return differing * 2_000L <= reference.size
        }

        /** The recognizer picks the same character at every step of every line. */
        fun sameCharacters(reference: FloatArray, candidate: FloatArray, classes: Int): Boolean {
            if (reference.size != candidate.size || classes <= 0 || reference.size % classes != 0) return false
            for (step in 0 until reference.size / classes) {
                if (argmax(reference, step * classes, classes) != argmax(candidate, step * classes, classes)) return false
            }
            return true
        }

        private fun argmax(values: FloatArray, offset: Int, length: Int): Int {
            var best = 0
            for (index in 1 until length) if (values[offset + index] > values[offset + best]) best = index
            return best
        }

        private const val MAX_PROBABILITY_DIFFERENCE = 0.05f
    }
}
