package com.abdullah.visionbridge.capture

import kotlin.math.abs

/** Map a producer presentation time into elapsed realtime, the clock used for capture and playback.
 * A reader without presentation timestamps can still supply its latest acquired image. */
internal class ProjectionFrameClock {
    private var lastStamp = 0L
    private var lastCapture = -1L
    private var anchorStamp = 0L
    private var anchorElapsed = 0L

    fun capturedAt(stamp: Long, monotonic: Long, elapsed: Long, wall: Long = 0L): Long? {
        if (stamp == 0L) return elapsed / 1_000_000L
        if (stamp < 0 || stamp == lastStamp) return null
        val ages = listOf(monotonic, elapsed, wall).filter { it > 0 }.map { it - stamp }
        val age = ages.minByOrNull { abs(it) } ?: return null
        val captured = when {
            age in -JITTER_NS..MAX_AGE_NS -> elapsed - age.coerceAtLeast(0)
            // A delayed or future frame on a familiar Android clock is not fresh evidence.
            abs(age) < 86_400_000_000_000L -> return null
            else -> relativeCapture(stamp, elapsed) ?: return null
        }
        if (captured <= lastCapture) return null
        lastStamp = stamp
        lastCapture = captured
        return captured / 1_000_000L
    }

    /** A foreign producer clock needs two advancing samples before its rate is trusted. */
    private fun relativeCapture(stamp: Long, elapsed: Long): Long? {
        if (anchorStamp == 0L || stamp < anchorStamp || elapsed - anchorElapsed > 30_000_000_000L) {
            anchorStamp = stamp
            anchorElapsed = elapsed
            return null
        }
        val delta = stamp - anchorStamp
        if (delta < JITTER_NS || delta > elapsed - anchorElapsed + JITTER_NS) return null
        val mapped = (anchorElapsed + delta).coerceAtMost(elapsed)
        return mapped.takeIf { elapsed - it <= MAX_AGE_NS }
    }

    fun reset() {
        lastStamp = 0L
        lastCapture = -1L
        anchorStamp = 0L
        anchorElapsed = 0L
    }

    private companion object {
        const val JITTER_NS = 50_000_000L
        const val MAX_AGE_NS = 2_000_000_000L
    }
}
