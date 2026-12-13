package com.abdullah.visionbridge.data.paddleocr

import java.io.File

/**
 * Where the reader's work is allowed to run, recorded with every detection.
 *
 * On the Xiaomi 14T the same 704-pixel detection took 0.64 s in one frame and 1.4 to 2.3 s in the
 * frames around it, and the measured runtime set-ups all ran within 25 % of each other no matter
 * how many threads they used — the signature of a process confined to slow cores while another app
 * is in front. Whether that is what happens cannot be read from timings; it can be read from the
 * kernel: the cgroup the process sits in, the cores it may use, and how fast they are clocked.
 */
internal object CpuPlacement {
    fun snapshot(): Map<String, Any?> = mapOf(
        "cpuGroup" to read("/proc/self/cgroup")?.lineSequence()?.firstOrNull { it.contains("cpuset") || it.startsWith("0::") }?.substringAfterLast(':'),
        "cpuset" to read("/proc/self/cpuset"),
        "cpusAllowed" to read("/proc/self/status")?.lineSequence()?.firstOrNull { it.startsWith("Cpus_allowed_list") }?.substringAfter(':')?.trim(),
        "coreKhz" to (0 until Runtime.getRuntime().availableProcessors()).joinToString(",") { core ->
            read("/sys/devices/system/cpu/cpu$core/cpufreq/scaling_cur_freq") ?: "?"
        },
    )

    private fun read(path: String): String? = runCatching { File(path).readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }
}
