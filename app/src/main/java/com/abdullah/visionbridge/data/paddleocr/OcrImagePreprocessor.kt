package com.abdullah.visionbridge.data.paddleocr

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Image preparation for the PP-OCR models, implemented directly rather than through OpenCV.
 *
 * Only a handful of operations are needed — scale to a multiple of 32, crop, scale a crop to a
 * fixed height, rotate, and pack pixels into a normalized CHW tensor — and writing them out keeps a
 * large native dependency out of an APK that already ships four models.
 *
 * The two normalizations below are not interchangeable. PP-OCR's detector is trained with ImageNet
 * statistics, while its recognition and orientation heads are trained with a plain symmetric
 * `(x/255 - 0.5) / 0.5`. Feeding a recognizer ImageNet-normalized pixels puts its input at more than
 * twice the scale it expects, and it answers with confident nonsense rather than an error.
 */
object OcrImagePreprocessor {

    /**
     * A small luminance plane for measuring text size, not for recognising anything.
     *
     * Separate from the detection path because it answers a different question — how big is the
     * text — and answering it needs far fewer pixels than reading it does.
     */
    fun probePlane(source: Bitmap, longEdge: Int): com.abdullah.visionbridge.capture.vision.ImagePlane {
        val scale = longEdge.toFloat() / maxOf(source.width, source.height)
        val width = (source.width * scale).toInt().coerceAtLeast(1)
        val height = (source.height * scale).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(source, width, height, true)
        return try {
            val pixels = IntArray(width * height)
            scaled.getPixels(pixels, 0, width, 0, 0, width, height)
            com.abdullah.visionbridge.capture.vision.ImagePlane.fromArgb(width, height, pixels)
        } finally {
            if (scaled !== source) scaled.recycle()
        }
    }

    /** The detector's input side must be a multiple of this. */
    private const val SIZE_MULTIPLE = 32

    /** ImageNet normalization — the detector only. */
    private val DETECTION_MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
    private val DETECTION_STD = floatArrayOf(0.229f, 0.224f, 0.225f)

    /** Symmetric normalization — the recognition and orientation heads. */
    private val SYMMETRIC_MEAN = floatArrayOf(0.5f, 0.5f, 0.5f)
    private val SYMMETRIC_STD = floatArrayOf(0.5f, 0.5f, 0.5f)

    class Tensor(val data: FloatArray, val width: Int, val height: Int)

    /**
     * Scales [source] so its long edge is at most [maxLongEdge], rounding both sides up to a
     * multiple of 32, and returns the CHW tensor plus the factors that map detector coordinates
     * back to source pixels.
     */
    fun prepareForDetection(source: Bitmap, maxLongEdge: Int): DetectionInput {
        val longest = max(source.width, source.height).coerceAtLeast(1)
        val ratio = min(1f, maxLongEdge.toFloat() / longest)
        val width = roundToMultiple((source.width * ratio).roundToInt())
        val height = roundToMultiple((source.height * ratio).roundToInt())

        val scaled = Bitmap.createScaledBitmap(source, width, height, true)
        return try {
            DetectionInput(
                tensor = toTensor(scaled, DETECTION_MEAN, DETECTION_STD),
                scaleX = source.width.toFloat() / width,
                scaleY = source.height.toFloat() / height,
            )
        } finally {
            if (scaled !== source) scaled.recycle()
        }
    }

    class DetectionInput(val tensor: Tensor, val scaleX: Float, val scaleY: Float)

    /**
     * Crops one detected box and scales it to the recognizer's fixed height, preserving aspect
     * ratio.
     *
     * The recognizers take a fixed height and a variable width up to a maximum. Stretching a short
     * word to the full width distorts the glyphs badly enough to change the reading, so the crop is
     * scaled by height alone.
     *
     * A bitmap is returned rather than a tensor because the orientation classifier has to see the
     * crop before the recognizer does, and may hand back a rotated one.
     */
    fun cropLine(
        source: Bitmap,
        box: TextBox,
        targetHeight: Int,
        maxWidth: Int,
    ): Bitmap? {
        val left = box.left.coerceIn(0, source.width - 1)
        val top = box.top.coerceIn(0, source.height - 1)
        val width = box.width.coerceAtMost(source.width - left)
        val height = box.height.coerceAtMost(source.height - top)
        if (width < 2 || height < 2) return null

        val crop = Bitmap.createBitmap(source, left, top, width, height)
        val scaledWidth = ((width.toFloat() / height) * targetHeight).roundToInt().coerceIn(1, maxWidth)
        val scaled = Bitmap.createScaledBitmap(crop, scaledWidth, targetHeight, true)
        if (scaled !== crop && crop !== source) crop.recycle()
        return if (scaled === source) source.copy(Bitmap.Config.ARGB_8888, false) else scaled
    }

    fun rectifiedLine(
        source: Bitmap, line: TextBaseline, height: Int, maxWidth: Int, extraSideSpace: Float = 0f,
    ): Bitmap? {
        val along = hypot(line.x1 - line.x0, line.y1 - line.y0)
        val across = hypot(line.x2 - line.x0, line.y2 - line.y0)
        if (across < 2f || along < 2f) return null
        val pad = across * extraSideSpace / along
        val dx = (line.x1 - line.x0) * pad
        val dy = (line.y1 - line.y0) * pad
        val width = (height * (along / across + 2 * extraSideSpace)).roundToInt().coerceIn(2, maxWidth)
        val matrix = Matrix()
        val corners = floatArrayOf(line.x0 - dx, line.y0 - dy, line.x1 + dx, line.y1 + dy, line.x2 - dx, line.y2 - dy)
        val target = floatArrayOf(0f, 0f, width.toFloat(), 0f, 0f, height.toFloat())
        if (!matrix.setPolyToPoly(corners, 0, target, 0, 3)) return null
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
            Canvas(it).drawBitmap(source, matrix, Paint(Paint.FILTER_BITMAP_FLAG))
        }
    }

    /**
     * Narrowest input a recognition head is given. PP-OCRv5's recognizers were trained on lines
     * resized to a 48-pixel height and padded on the right to at least 320 pixels, and PaddleOCR's
     * own inference pads the same way. Shown a short line at its exact width instead, the heads read
     * worse: on the chemistry page of the build-79 bundle padding raised the legible lines from 6 to
     * 11 and turned "بطافة" into "بطاقة", "أجهزة الكيف" into "أجهزة التكييف".
     */
    const val RECOGNITION_MIN_WIDTH = 320

    /** Several recognition tensors of one height, right-padded with zeros to a common width. */
    class Batch(val data: FloatArray, val count: Int, val width: Int, val height: Int, val widths: IntArray)

    fun stack(tensors: List<Tensor>, minWidth: Int = RECOGNITION_MIN_WIDTH, quantum: Int = 1): Batch {
        require(tensors.isNotEmpty()) { "an empty batch" }
        val height = tensors.first().height
        require(tensors.all { it.height == height }) { "a batch needs one height" }
        val widest = maxOf(minWidth, tensors.maxOf { it.width })
        val width = (widest + quantum - 1) / quantum * quantum
        val plane = width * height
        val data = FloatArray(tensors.size * 3 * plane)
        tensors.forEachIndexed { index, tensor ->
            val sourcePlane = tensor.width * tensor.height
            for (channel in 0 until 3) {
                for (y in 0 until height) {
                    System.arraycopy(
                        tensor.data, channel * sourcePlane + y * tensor.width,
                        data, index * 3 * plane + channel * plane + y * width,
                        tensor.width,
                    )
                }
            }
        }
        return Batch(data, tensors.size, width, height, IntArray(tensors.size) { tensors[it].width })
    }

    /** Packs an upright line crop for a recognition head. */
    fun toRecognitionTensor(crop: Bitmap, normalizePolarity: Boolean = false): Tensor =
        toTensor(crop, SYMMETRIC_MEAN, SYMMETRIC_STD, invertLightOnDark = normalizePolarity)

    /** Below this median luminance a line crop is light print on a dark ground. */
    const val LIGHT_ON_DARK_MEDIAN = 110

    /**
     * True when the crop's median luminance is dark, which for a tight line crop means the glyphs
     * are the light pixels. The recognizers were trained on dark print; a phone screen in dark mode
     * read inverted recovered "النقية" and "والثلاجات" that the plain crop misspelled.
     */
    fun isLightOnDark(pixels: IntArray): Boolean {
        if (pixels.isEmpty()) return false
        val histogram = IntArray(256)
        for (pixel in pixels) histogram[luminance(pixel)]++
        var seen = 0
        for (level in 0 until 256) {
            seen += histogram[level]
            if (seen * 2 >= pixels.size) return level < LIGHT_ON_DARK_MEDIAN
        }
        return false
    }

    private fun luminance(pixel: Int): Int =
        (((pixel shr 16) and 0xFF) * 299 + ((pixel shr 8) and 0xFF) * 587 + (pixel and 0xFF) * 114) / 1000

    /**
     * Packs a line crop for the orientation classifier, which takes one fixed input size. A crop
     * narrower than that is padded rather than stretched, matching PaddleOCR's own preprocessing.
     */
    fun toOrientationTensor(crop: Bitmap, targetHeight: Int, targetWidth: Int): Tensor {
        val scaledWidth = ((crop.width.toFloat() / crop.height) * targetHeight)
            .roundToInt()
            .coerceIn(1, targetWidth)
        val scaled = Bitmap.createScaledBitmap(crop, scaledWidth, targetHeight, true)
        return try {
            toTensor(scaled, SYMMETRIC_MEAN, SYMMETRIC_STD, paddedWidth = targetWidth)
        } finally {
            if (scaled !== crop) scaled.recycle()
        }
    }

    /** Packs a bitmap into a normalized CHW float tensor, optionally padding the width. */
    private fun toTensor(
        bitmap: Bitmap,
        mean: FloatArray,
        std: FloatArray,
        paddedWidth: Int = bitmap.width,
        invertLightOnDark: Boolean = false,
    ): Tensor {
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        if (invertLightOnDark && isLightOnDark(pixels)) {
            for (index in pixels.indices) pixels[index] = pixels[index] xor 0x00FFFFFF
        }

        val plane = paddedWidth * height
        val data = FloatArray(3 * plane)
        for (y in 0 until height) {
            val rowStart = y * width
            val outRow = y * paddedWidth
            for (x in 0 until width) {
                val pixel = pixels[rowStart + x]
                val red = ((pixel shr 16) and 0xFF) / 255f
                val green = ((pixel shr 8) and 0xFF) / 255f
                val blue = (pixel and 0xFF) / 255f
                val index = outRow + x
                data[index] = (red - mean[0]) / std[0]
                data[plane + index] = (green - mean[1]) / std[1]
                data[2 * plane + index] = (blue - mean[2]) / std[2]
            }
        }
        return Tensor(data, paddedWidth, height)
    }

    /**
     * Straightens a tilted page before detection.
     *
     * Applied to the whole frame rather than to a line crop. A wide strip rotated on its own gains
     * so much vertical padding that the text becomes a sliver of the crop's height and reads worse
     * than the tilt did; the page keeps its proportions.
     */
    fun rotate(bitmap: Bitmap, degrees: Float): Bitmap {
        if (degrees == 0f) return bitmap
        val matrix = android.graphics.Matrix().apply { postRotate(-degrees) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    /** Rotates a crop by 180 degrees, for lines the orientation classifier reports upside down. */
    fun rotate180(bitmap: Bitmap): Bitmap {
        val matrix = android.graphics.Matrix().apply { postRotate(180f) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    private fun roundToMultiple(value: Int): Int =
        max(SIZE_MULTIPLE, ((value + SIZE_MULTIPLE - 1) / SIZE_MULTIPLE) * SIZE_MULTIPLE)
}
