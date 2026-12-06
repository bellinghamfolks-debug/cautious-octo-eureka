package com.abdullah.visionbridge.data.paddleocr

import java.io.File

/**
 * How ONNX Runtime executes a PP-OCR model on this device, chosen by measuring it.
 *
 * The build-78 and build-79 bundles show the detector taking 2 to 3 s a frame on a Dimensity 8300,
 * whose GPU and big cores could do it many times faster. Three things stood in the way, and each
 * candidate below answers one of them:
 *
 *  - **XNNPACK** takes the convolutions but not the 24 HardSwish and 10 HardSigmoid layers between
 *    them, so those ran on ONNX Runtime's CPU path, one thread.
 *  - **Thread placement.** A reading app is not the app in front — the camera or the glasses' view
 *    is — and the scheduler puts its threads on the efficiency cores. Pinning the inference threads
 *    to the performance cores ([pinned]) keeps them there when the system allows it.
 *  - **The GPU.** The onnxruntime-android library ships the WebGPU execution provider (Dawn over
 *    Vulkan), which runs the whole convolution stack on the GPU and accepts the variable input
 *    sizes a camera frame and a line of text produce.
 *  - **The AI processor (APU).** NNAPI needs fixed shapes and has no HardSigmoid, HardSwish or
 *    ConvTranspose. Build-time variants of the models rewrite those exactly
 *    (`scripts/derive_npu_models.py`), and the app fixes the shapes when it opens them: the
 *    detector at the frame's own size — padding a frame changed the detection, because the model's
 *    attention layers average over the whole image — and the recognizers at a few padded widths,
 *    which read 140 of 140 field crops identically. Full precision only: FP16 moved thousands of
 *    pixels of the detector's text mask on the field frames.
 *
 * Which wins depends on the chip and on what else is running, so the app times each one once and
 * keeps the fastest — separately for the detector and for the recognizers, whose workloads differ.
 */
data class OrtRuntimeProfile(val accelerator: Accelerator, val threads: Int, val pinned: Boolean = false) {
    enum class Accelerator(val id: String, val offloaded: Boolean = false) {
        CPU("cpu"), XNNPACK("xnnpack"), WEBGPU("webgpu", offloaded = true), NNAPI("nnapi", offloaded = true)
    }

    val key: String get() = "${accelerator.id}:$threads" + if (pinned) ":pinned" else ""

    /** Backwards-compatible constructor for the two set-ups earlier builds stored. */
    constructor(xnnpack: Boolean, threads: Int) : this(if (xnnpack) Accelerator.XNNPACK else Accelerator.CPU, threads)

    val xnnpack: Boolean get() = accelerator == Accelerator.XNNPACK

    companion object {
        fun parse(value: String?): OrtRuntimeProfile? {
            val parts = value?.split(':') ?: return null
            if (parts.size !in 2..3) return null
            val accelerator = Accelerator.entries.firstOrNull { it.id == parts[0] } ?: return null
            val threads = parts[1].toIntOrNull()?.takeIf { it in 1..16 } ?: return null
            val pinned = parts.getOrNull(2)?.let { if (it == "pinned") true else return null } ?: false
            return OrtRuntimeProfile(accelerator, threads, pinned)
        }

        /**
         * Cores within a quarter of the fastest core's maximum clock: the performance cluster. A
         * phone with four fast and four slow cores answers 4; a symmetric chip answers all of them.
         * Null when the kernel does not expose the frequencies.
         */
        fun fastCoreCount(maxFrequenciesKhz: List<Long>): Int? = fastCores(maxFrequenciesKhz)?.size

        /** Zero-based indices of the performance cores, or null when frequencies are unknown. */
        fun fastCores(maxFrequenciesKhz: List<Long>): List<Int>? {
            if (maxFrequenciesKhz.none { it > 0 }) return null
            val fastest = maxFrequenciesKhz.max()
            return maxFrequenciesKhz.indices.filter { maxFrequenciesKhz[it] * 4 >= fastest * 3 }
        }

        fun readMaxFrequencies(cores: Int): List<Long> = (0 until cores).map { core ->
            runCatching {
                File("/sys/devices/system/cpu/cpu$core/cpufreq/cpuinfo_max_freq").readText().trim().toLong()
            }.getOrDefault(0L)
        }

        /**
         * ONNX Runtime's thread-affinity setting for [threads] intra-op threads on [cores]: one entry
         * per thread after the first (the calling thread), each the 1-based processor list it may use.
         */
        fun affinities(threads: Int, cores: List<Int>): String =
            (1 until threads).joinToString(";") { cores.joinToString(",") { core -> (core + 1).toString() } }

        /**
         * The set-ups worth timing. [legacyThreads] is what earlier builds used, kept as a candidate
         * so the measurement can only improve on it. Pinning is offered only when there is a smaller
         * set of performance cores to pin to; the GPU only when it is not known to fail here.
         */
        fun candidates(
            cores: Int,
            fastCores: Int?,
            legacyThreads: Int,
            pinnable: Boolean = false,
            gpu: Boolean = false,
            npu: Boolean = false,
        ): List<OrtRuntimeProfile> {
            val fast = (fastCores ?: (cores - 1)).coerceIn(2, 4)
            return buildList {
                add(OrtRuntimeProfile(Accelerator.XNNPACK, legacyThreads))
                add(OrtRuntimeProfile(Accelerator.XNNPACK, fast))
                add(OrtRuntimeProfile(Accelerator.CPU, fast))
                if (pinnable && fastCores != null && fastCores < cores) add(OrtRuntimeProfile(Accelerator.CPU, fast, pinned = true))
                if (gpu) add(OrtRuntimeProfile(Accelerator.WEBGPU, fast))
                if (npu) add(OrtRuntimeProfile(Accelerator.NNAPI, fast))
            }.distinct()
        }

        /** The fastest measured profile; ties keep the earlier (legacy) one. */
        fun fastest(timings: Map<OrtRuntimeProfile, Double>): OrtRuntimeProfile? =
            timings.filterValues { it.isFinite() && it > 0 }.minByOrNull { it.value }?.key
    }
}

/** The runtime set-up for each kind of model. */
data class OrtRuntimeChoice(val detector: OrtRuntimeProfile, val recognizer: OrtRuntimeProfile) {
    val key: String get() = "${detector.key}|${recognizer.key}"

    companion object {
        fun parse(value: String?): OrtRuntimeChoice? {
            val parts = value?.split('|') ?: return null
            // Earlier builds stored a single profile for every model.
            if (parts.size == 1) return OrtRuntimeProfile.parse(parts[0])?.let { OrtRuntimeChoice(it, it) }
            if (parts.size != 2) return null
            val detector = OrtRuntimeProfile.parse(parts[0]) ?: return null
            val recognizer = OrtRuntimeProfile.parse(parts[1]) ?: return null
            return OrtRuntimeChoice(detector, recognizer)
        }
    }
}
