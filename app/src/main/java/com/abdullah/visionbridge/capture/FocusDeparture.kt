package com.abdullah.visionbridge.capture

/** Distinguishes a passing hand from leaving the subject before the next one has settled. */
internal class FocusDeparture(private val thresholdMs: Long = 650L) {
    private var since: Long? = null
    private var retired = false
    val searching get() = since != null

    fun observe(reason: String, elapsed: Long): Boolean {
        if (reason != "awaiting_target_consensus") { reset(); return false }
        val first = since ?: elapsed.also { since = it }
        if (retired || elapsed - first < thresholdMs) return false
        retired = true
        return true
    }

    fun reset() { since = null; retired = false }
}
