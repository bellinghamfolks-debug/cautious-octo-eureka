package com.abdullah.visionbridge.capture

/** MediaProjection producers may use monotonic time or time since boot including sleep.
 * acquireLatestImage also permits producers without presentation timestamps. */
internal class ProjectionFrameClock {
    private var lastStamp = 0L

    fun capturedAt(stamp: Long, monotonic: Long, elapsed: Long): Long? {
        if (stamp == 0L) return elapsed / 1_000_000
        if (stamp <= lastStamp) return null
        lastStamp = stamp
        val age = listOf(monotonic - stamp, elapsed - stamp)
            .filter { it >= -50_000_000L }.minOrNull() ?: return null
        if (age > 2_000_000_000L) return null
        return (elapsed - age.coerceAtLeast(0L)) / 1_000_000
    }

    fun reset() { lastStamp = 0L }
}
