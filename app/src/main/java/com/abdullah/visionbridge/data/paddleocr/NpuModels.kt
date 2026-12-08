package com.abdullah.visionbridge.data.paddleocr

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.abdullah.visionbridge.data.diagnostics.DiagnosticHub

/**
 * The AI-processor (NNAPI) sessions, one per fixed input shape, opened when first needed.
 *
 * NNAPI compiles a model for one input shape. The detector is opened at the frame's own size —
 * padding a frame to a common size changed what it detected, because the model's attention layers
 * average over the whole image — and a capture keeps one frame size, so there are few of them. The
 * recognizers are opened at [WIDTHS] with room for [BATCH] lines; a batch is padded up to the next
 * width and the spare lines are zeros, which on the field crops read 140 of 140 lines identically.
 *
 * A shape that will not open is remembered as unavailable and the caller uses the CPU session; the
 * reader never stops because an accelerator refused one shape.
 */
internal class NpuModels(
    private val environment: OrtEnvironment,
    private val options: (Map<String, Long>) -> OrtSession.SessionOptions,
    private val detectorModel: ByteArray?,
    private val arabicModel: ByteArray?,
    private val latinModel: ByteArray?,
) : AutoCloseable {
    private val detectors = LinkedHashMap<Long, OrtSession?>()
    private val recognizers = HashMap<String, OrtSession?>()

    val detects: Boolean get() = detectorModel != null
    val recognizes: Boolean get() = arabicModel != null && latinModel != null

    @Synchronized
    fun detector(width: Int, height: Int): OrtSession? {
        val model = detectorModel ?: return null
        val key = (width.toLong() shl 32) or height.toLong()
        if (key in detectors) return detectors[key]
        // A handful of frame sizes at most; the oldest is closed to bound native memory.
        while (detectors.size >= MAX_DETECTOR_SHAPES) {
            val oldest = detectors.keys.first()
            detectors.remove(oldest)?.let { runCatching { it.close() } }
        }
        val opened = open(model, mapOf(
            "DynamicDimension.0" to 1L, "DynamicDimension.1" to height.toLong(), "DynamicDimension.2" to width.toLong(),
        ), "detector_${width}x$height")
        detectors[key] = opened
        return opened
    }

    /** The session for [script] at the narrowest width that holds [width], and that width. */
    @Synchronized
    fun recognizer(script: OcrScript, width: Int): Pair<OrtSession, Int>? {
        val model = (if (script == OcrScript.ARABIC) arabicModel else latinModel) ?: return null
        val bucket = WIDTHS.firstOrNull { it >= width } ?: return null
        val key = "${script.name}_$bucket"
        val session = if (key in recognizers) recognizers[key] else open(model, mapOf(
            "DynamicDimension.0" to BATCH.toLong(), "line_height" to PaddleOcrEngine.RECOGNITION_HEIGHT.toLong(),
            "DynamicDimension.1" to bucket.toLong(),
        ), "recognizer_$key").also { recognizers[key] = it }
        return session?.let { it to bucket }
    }

    private fun open(model: ByteArray, dimensions: Map<String, Long>, label: String): OrtSession? =
        runCatching { options(dimensions).use { environment.createSession(model, it) } }
            .onFailure { DiagnosticHub.record("PPOCR_NPU_SHAPE_UNAVAILABLE", mapOf("shape" to label, "reason" to (it::class.simpleName ?: "failed"))) }
            .getOrNull()

    @Synchronized
    override fun close() {
        (detectors.values + recognizers.values).forEach { session -> session?.let { runCatching { it.close() } } }
        detectors.clear()
        recognizers.clear()
    }

    companion object {
        val WIDTHS = intArrayOf(320, 640, 960, 1440)
        const val BATCH = 6
        private const val MAX_DETECTOR_SHAPES = 3
    }
}
