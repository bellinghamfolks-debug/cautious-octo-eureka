package com.abdullah.visionbridge.data.network

/**
 * What the phone is really managing to send, measured while something is waiting to go.
 *
 * Android's own figure for the build-98 Wi-Fi was 12 Mbit/s up at the moment nothing was leaving
 * the phone. This counts the bytes this app put on the network instead; with nothing waiting there is
 * nothing to measure, and the last finding fades.
 */
class UplinkMeter(private val sentBytes: () -> Long = ::appBytesSent) {
    enum class Level { GOOD, WEAK, POOR }

    private data class Sample(val at: Long, val sent: Long)
    private val samples = ArrayDeque<Sample>()
    private var waitingSince: Long? = null
    private var movedAt = 0L
    private var level = Level.GOOD
    private var judgedAt = Long.MIN_VALUE / 2
    private var measured: Long? = null

    /** Bytes per second at the last measurement, or null when the link was never the limit. */
    val bytesPerSecond: Long? @Synchronized get() = measured

    /** To be called a few times a second with what waits in the socket's queue. */
    @Synchronized fun sample(now: Long, queued: Long) {
        if (queued <= 0) {
            waitingSince = null
            samples.clear()
            return
        }
        val sent = sentBytes()
        val since = waitingSince ?: now.also { waitingSince = it; movedAt = it }
        val last = samples.lastOrNull()
        if (last != null && now - last.at < SAMPLE_MS) return
        if (last != null && sent - last.sent >= MOVING_BYTES) movedAt = now
        samples.addLast(Sample(now, sent))
        while (samples.size > 2 && now - samples.first().at > WINDOW_MS) samples.removeFirst()
        if (now - since < SETTLE_MS) return
        val first = samples.first()
        val span = now - first.at
        if (span < SETTLE_MS) return
        val rate = (sent - first.sent).coerceAtLeast(0) * 1000 / span
        measured = rate
        judgedAt = now
        level = when {
            rate < POOR_BYTES -> Level.POOR
            rate < WEAK_BYTES -> Level.WEAK
            else -> Level.GOOD
        }
    }

    @Synchronized fun level(now: Long): Level = if (now - judgedAt > FADE_MS) Level.GOOD else level

    /** How long something has been waiting without the phone sending anything to speak of. */
    @Synchronized fun stalledMs(now: Long): Long = if (waitingSince == null) 0 else now - movedAt

    @Synchronized fun newConnection() { waitingSince = null; samples.clear() }

    companion object {
        private const val SAMPLE_MS = 120L
        private const val WINDOW_MS = 2_500L
        private const val SETTLE_MS = 500L
        private const val FADE_MS = 12_000L
        /** Retransmissions of a dead link are smaller than this between two samples. */
        private const val MOVING_BYTES = 1_500L
        const val POOR_BYTES = 50_000L
        const val WEAK_BYTES = 130_000L

        /** Replaced only where there is no Android to count, in the recorded field trials. */
        internal var counter: () -> Long = { android.net.TrafficStats.getUidTxBytes(android.os.Process.myUid()) }

        private fun appBytesSent(): Long = runCatching { counter() }.getOrDefault(0L).coerceAtLeast(0L)
    }
}
