package com.abdullah.visionbridge.companion

import java.util.ArrayDeque
import kotlin.math.abs

/**
 * Lets the user's speech through to the network and keeps silence on the phone.
 *
 * The microphone used to be streamed without a pause, 43 kB every second, and on the weak Wi-Fi of
 * the build-98 field test the user's questions waited behind their own silence until the connection
 * was given up. What is sent now is speech, with the moment before it so that no first syllable is lost, and the
 * end is told to the service by name ("audioStreamEnd") once the user has been quiet for as long as
 * they asked to be waited for, which also lets it answer without counting the silence itself.
 *
 * It leans towards sending: the bar is low, and everything between two words goes through.
 */
internal class VoiceGate {
    /** Sound to send, or the end of the user's turn when [sound] is null. */
    class Out(val sound: ByteArray?)

    private val before = ArrayDeque<ByteArray>()
    private val withheld = ArrayDeque<ByteArray>()
    private var floor = 60.0
    private var lastVoice = Long.MIN_VALUE / 2
    private var voicedInRow = 0

    var open = false
        private set

    /** Whether the last chunk sounded like a voice; for the clock of "the user just spoke". */
    var voiced = false
        private set

    fun offer(chunk: ByteArray, now: Long, pauseMs: Int): List<Out> {
        val level = level(chunk)
        voiced = level > maxOf(MIN_LEVEL, floor * OVER_FLOOR)
        // The floor falls quickly into a pause and climbs slowly, so a steady fan becomes the floor
        // in some seconds and a long sentence does not.
        floor += (level - floor) * if (level < floor) .25 else .004
        voicedInRow = if (voiced) voicedInRow + 1 else 0
        if (voiced) lastVoice = now
        if (!open) {
            before.addLast(chunk)
            while (before.size > BEFORE_CHUNKS) before.removeFirst()
            // Two chunks, 80 ms: a click or a tap on the glasses is one.
            if (voicedInRow < 2) return emptyList()
            open = true
            return before.map { Out(it) }.also { before.clear() }
        }
        val quiet = now - lastVoice
        if (quiet >= pauseMs) {
            end()
            return listOf(Out(null))
        }
        if (quiet > TAIL_MS) {
            withheld.addLast(chunk)
            return emptyList()
        }
        if (withheld.isEmpty()) return listOf(Out(chunk))
        // The user went on after a pause: the pause is sent too, so the words keep their rhythm.
        return (withheld.map { Out(it) } + Out(chunk)).also { withheld.clear() }
    }

    /** What was said so far, when a new connection has to hear it from the beginning. */
    fun end() { open = false; withheld.clear(); before.clear(); voicedInRow = 0 }

    private fun level(chunk: ByteArray): Double {
        var total = 0L
        for (i in 0 until chunk.size - 1 step 2) total += abs((chunk[i].toInt() and 255) or (chunk[i + 1].toInt() shl 8))
        return total.toDouble() / (chunk.size / 2).coerceAtLeast(1)
    }

    companion object {
        /** 480 ms before the first voiced chunk. */
        const val BEFORE_CHUNKS = 12
        /** Silence sent after a word before the rest of a pause waits on the phone. */
        const val TAIL_MS = 600L
        private const val MIN_LEVEL = 90.0
        private const val OVER_FLOOR = 2.2
    }
}
