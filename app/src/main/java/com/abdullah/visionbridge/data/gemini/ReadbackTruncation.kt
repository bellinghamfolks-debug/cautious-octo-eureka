package com.abdullah.visionbridge.data.gemini

import kotlin.math.abs

/**
 * Recognizes a short phrase the native voice stopped generating in the middle of a word.
 *
 * In both field bundles, about one phrase in six came back as 0.68 to 0.77 s of audio that ends at
 * full volume — "213" heard as "two hundred thir", "SASO" as "S A S", "CARVED OUD" as "carved a" —
 * and the server marked it complete: the audio was not lost on the way, the voice ended early. Every
 * one was a short phrase, and every complete phrase, short or long, ends in near silence (its last
 * 50 ms below 1 % of its peak). A short clip whose end is still loud is therefore cut off, and is
 * asked for again before any of it plays.
 */
internal object ReadbackTruncation {
    /** Phrases this short are held until generation completes and checked. */
    const val HOLD_MAX_CHARACTERS = 24

    /** Held audio is released unchecked once it is this long; a clip this long was never cut off. */
    const val HOLD_MAX_MS = 1_500L

    /** Only clips between these lengths are judged; every cut-off clip was 0.68 to 0.77 s. */
    const val MIN_JUDGED_MS = 300L
    const val MAX_TRUNCATED_MS = 1_200L

    private const val TAIL_MS = 50
    // Complete clips end at 0 to 1 % of their peak, cut-off ones at 10 to 96 %: 55 clips, two bundles.
    private const val LOUD_TAIL_SHARE = 0.05f
    private const val MIN_PEAK = 1_000

    fun shouldHold(cue: String): Boolean = cue.trim().length <= HOLD_MAX_CHARACTERS

    /** 16-bit little-endian mono PCM, concatenated in arrival order. */
    fun isCutOff(packets: List<ByteArray>, sampleRateHz: Int): Boolean {
        val samples = packets.sumOf { it.size / 2 }
        val durationMs = samples * 1_000L / sampleRateHz
        if (durationMs < MIN_JUDGED_MS || durationMs >= MAX_TRUNCATED_MS) return false
        val tail = (sampleRateHz * TAIL_MS / 1_000).coerceAtLeast(1)
        var peak = 0
        var tailPeak = 0
        var position = 0
        for (packet in packets) {
            var offset = 0
            while (offset + 1 < packet.size) {
                val value = abs(((packet[offset + 1].toInt() shl 8) or (packet[offset].toInt() and 0xff)).toShort().toInt())
                if (value > peak) peak = value
                if (position >= samples - tail && value > tailPeak) tailPeak = value
                position++
                offset += 2
            }
        }
        return peak >= MIN_PEAK && tailPeak >= peak * LOUD_TAIL_SHARE
    }

    fun heldMs(packets: List<ByteArray>, sampleRateHz: Int): Long = packets.sumOf { it.size / 2 } * 1_000L / sampleRateHz
}
