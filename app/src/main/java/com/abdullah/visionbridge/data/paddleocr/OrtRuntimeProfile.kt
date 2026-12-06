package com.abdullah.visionbridge.data.paddleocr

import java.io.File

/**
 * How ONNX Runtime executes the four PP-OCR models on this device, chosen by measuring it.
 *
 * The 06 Dec 2026 bundle (build 78) shows the detector taking about 2 s on a 704-pixel frame and
 * 3.7 s at 960 — eight to ten times a single x86 core, and in exact proportion to the pixel count,
 * so the cost is the inference itself, not contention. Two properties of the models explain why a
 * fixed configuration cannot be trusted: XNNPACK takes the convolutions but not the 24 HardSwish
 * and 10 HardSigmoid layers between them (nor the recognizers' decomposed layer norms), and those
 * run on ONNX Runtime's own CPU path, which the old configuration pinned to one thread; and the six
 * XNNPACK threads included the phone's slow efficiency cores, so every convolution waited for its
 * slowest share. Which of the candidate set-ups wins depends on the chip, so the app measures them
 * once per device and app version and keeps the fastest.
 */
data class OrtRuntimeProfile(val xnnpack: Boolean, val threads: Int) {
    val key: String get() = "${if (xnnpack) "xnnpack" else "cpu"}:$threads"

    companion object {
        fun parse(value: String?): OrtRuntimeProfile? {
            val parts = value?.split(':') ?: return null
            if (parts.size != 2) return null
            val threads = parts[1].toIntOrNull()?.takeIf { it in 1..16 } ?: return null
            return when (parts[0]) {
                "xnnpack" -> OrtRuntimeProfile(true, threads)
                "cpu" -> OrtRuntimeProfile(false, threads)
                else -> null
            }
        }

        /**
         * Cores within a quarter of the fastest core's maximum clock: the performance cluster. A
         * phone with four fast and four slow cores answers 4; a symmetric chip answers all of them.
         * Null when the kernel does not expose the frequencies.
         */
        fun fastCoreCount(maxFrequenciesKhz: List<Long>): Int? {
            val known = maxFrequenciesKhz.filter { it > 0 }
            if (known.isEmpty()) return null
            val fastest = known.max()
            return known.count { it * 4 >= fastest * 3 }
        }

        fun readMaxFrequencies(cores: Int): List<Long> = (0 until cores).map { core ->
            runCatching {
                File("/sys/devices/system/cpu/cpu$core/cpufreq/cpuinfo_max_freq").readText().trim().toLong()
            }.getOrDefault(0L)
        }

        /**
         * The set-ups worth timing. [legacyThreads] is what earlier builds used, kept as a
         * candidate so the measurement can only improve on it.
         */
        fun candidates(cores: Int, fastCores: Int?, legacyThreads: Int): List<OrtRuntimeProfile> {
            val fast = (fastCores ?: (cores - 1)).coerceIn(2, 4)
            return listOf(
                OrtRuntimeProfile(xnnpack = true, threads = legacyThreads),
                OrtRuntimeProfile(xnnpack = true, threads = fast),
                OrtRuntimeProfile(xnnpack = false, threads = fast),
            ).distinct()
        }

        /** The fastest measured profile; ties keep the earlier (legacy) one. */
        fun fastest(timings: Map<OrtRuntimeProfile, Double>): OrtRuntimeProfile? =
            timings.filterValues { it.isFinite() && it > 0 }.minByOrNull { it.value }?.key
    }
}
