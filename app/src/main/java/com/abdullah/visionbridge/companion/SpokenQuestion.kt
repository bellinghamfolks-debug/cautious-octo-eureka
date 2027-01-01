package com.abdullah.visionbridge.companion

import java.util.ArrayDeque

/**
 * What the user is saying, kept until it has been answered.
 *
 * A question spoken while the connection was away, or cut in the middle by losing it, used to be
 * gone: in the build-98 field test «هل تسمعني» was said twice, once into a dead connection and once
 * into one that died three seconds later. The next connection hears it from here instead.
 */
internal class SpokenQuestion {
    private val said = ArrayDeque<VoiceGate.Out>()
    private var ended = false
    private var lastAt = Long.MIN_VALUE / 2

    /** Sound of the user's voice and the end of their turn, in the order the gate let them through. */
    fun heard(parts: List<VoiceGate.Out>, now: Long) {
        for (part in parts) {
            // A new sentence after a finished one is a question of its own only if the first was answered.
            if (part.sound == null) { if (said.isNotEmpty() && said.last().sound != null) { said.addLast(part); ended = true }; continue }
            if (ended && now - lastAt > RELATED_MS) { said.clear() }
            ended = false
            said.addLast(part)
            lastAt = now
            while (said.count { it.sound != null } > MAX_CHUNKS) said.removeFirst()
        }
    }

    fun answered() { said.clear(); ended = false }

    /** Everything still unanswered and recent enough to matter, oldest first. */
    fun unanswered(now: Long): List<VoiceGate.Out> =
        if (now - lastAt > FORGET_MS) emptyList() else said.toList()

    val endedAt: Long? get() = if (ended) lastAt else null

    companion object {
        /** Eight seconds of speech; of a longer story its end is the question. */
        const val MAX_CHUNKS = 200
        private const val FORGET_MS = 25_000L
        private const val RELATED_MS = 8_000L
    }
}
