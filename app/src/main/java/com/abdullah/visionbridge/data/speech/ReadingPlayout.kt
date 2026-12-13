package com.abdullah.visionbridge.data.speech

/** A single approved readback and its position in a streaming AudioTrack. */
data class ReadingPlayout(
    val id: String,
    val trace: Map<String, Any?>,
    val requestedAtNanos: Long,
    val started: (atNanos: Long) -> Unit = {},
    val finished: (fullyPlayed: Boolean) -> Unit,
)

internal class PlayedSamples {
    var total = 0
        private set
    var firstFrame: Long? = null
        private set
    var written = 0
        private set
    var played = 0
        private set

    fun queued(frames: Int) { total += frames }

    fun wrote(startFrame: Long, frames: Int) {
        if (firstFrame == null) firstFrame = startFrame
        written = (written + frames).coerceAtMost(total)
    }

    fun observe(head: Long): Int {
        val start = firstFrame ?: return 0
        played = maxOf(played, (head - start).coerceIn(0L, written.toLong()).toInt())
        return played
    }
}
