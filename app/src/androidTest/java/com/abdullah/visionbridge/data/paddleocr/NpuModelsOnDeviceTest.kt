package com.abdullah.visionbridge.data.paddleocr

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.providers.NNAPIFlags
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.FloatBuffer
import java.util.EnumSet

/**
 * The AI-processor models, run through ONNX Runtime's NNAPI execution provider at fixed shapes,
 * must read exactly what the original models read on the CPU.
 *
 * On the emulator NNAPI runs on its reference driver, not on a phone's APU; what this proves is that
 * the derived models load through NNAPI with their shapes fixed by name, that NNAPI accepts every
 * operator, and that the rewrite changed nothing — the same gate the app applies on the phone.
 */
@RunWith(AndroidJUnit4::class)
class NpuModelsOnDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val environment = OrtEnvironment.getEnvironment()

    private fun run(model: String, input: FloatArray, shape: LongArray, nnapi: Boolean, dimensions: Map<String, Long>): FloatArray {
        val options = OrtSession.SessionOptions().apply {
            if (nnapi) {
                dimensions.forEach { (name, value) -> setSymbolicDimensionValue(name, value) }
                addNnapi(EnumSet.noneOf(NNAPIFlags::class.java))
            }
        }
        return options.use {
            environment.createSession(BundledOcrModels.read(context, model), it).use { session ->
                OnnxTensor.createTensor(environment, FloatBuffer.wrap(input), shape).use { tensor ->
                    session.run(mapOf(session.inputNames.first() to tensor)).use { result ->
                        val value = result[0] as OnnxTensor
                        FloatArray(value.floatBuffer.remaining()).also { value.floatBuffer.get(it) }
                    }
                }
            }
        }
    }

    @Test
    fun theAiProcessorModelsReadWhatTheOriginalsRead() {
        assumeTrue("AI-processor models are packaged", BundledOcrModels.npuPresent(context))
        val inputs = BenchmarkInputs.render(416, NpuModels.BATCH, NpuModels.WIDTHS[1])

        val detectorShape = longArrayOf(1, 3, inputs.side.toLong(), inputs.side.toLong())
        val cpuDetector = run(BundledOcrModels.DETECTION, inputs.page, detectorShape, nnapi = false, dimensions = emptyMap())
        val npuDetector = run(BundledOcrModels.DETECTION_NPU, inputs.page, detectorShape, nnapi = true, dimensions = mapOf(
            "DynamicDimension.0" to 1L, "DynamicDimension.1" to inputs.side.toLong(), "DynamicDimension.2" to inputs.side.toLong()))
        assertTrue("the detector's text mask must not change", BenchmarkInputs.sameMask(cpuDetector, npuDetector))

        val lineShape = longArrayOf(inputs.lines.toLong(), 3, PaddleOcrEngine.RECOGNITION_HEIGHT.toLong(), inputs.lineWidth.toLong())
        val dimensions = mapOf("DynamicDimension.0" to inputs.lines.toLong(),
            "line_height" to PaddleOcrEngine.RECOGNITION_HEIGHT.toLong(), "DynamicDimension.1" to inputs.lineWidth.toLong())
        for ((original, derived) in listOf(
            BundledOcrModels.ARABIC_RECOGNITION to BundledOcrModels.ARABIC_RECOGNITION_NPU,
            BundledOcrModels.ENGLISH_RECOGNITION to BundledOcrModels.ENGLISH_RECOGNITION_NPU,
        )) {
            val cpu = run(original, inputs.lineBatch, lineShape, nnapi = false, dimensions = emptyMap())
            val npu = run(derived, inputs.lineBatch, lineShape, nnapi = true, dimensions = dimensions)
            val classes = cpu.size / inputs.lines / (inputs.lineWidth / 8)
            assertTrue("$derived must pick the same character at every step", BenchmarkInputs.sameCharacters(cpu, npu, classes))
        }
    }
}
