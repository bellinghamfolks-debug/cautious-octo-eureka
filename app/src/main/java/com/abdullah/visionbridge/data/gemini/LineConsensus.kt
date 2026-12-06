package com.abdullah.visionbridge.data.gemini

import com.abdullah.visionbridge.data.vision.TextGroundingGate

/**
 * Speaks a doubtful line only after a second, different frame read it the same way.
 *
 * Small print is where the recognizer is wrong at full confidence — "LIZERS" for LITERS at 0.89,
 * "GEN-CL2-376" for 370, "غاز الأوزين" for الأوزون — and no confidence threshold separates those
 * from correct readings. A misreading is a property of one frame's pixels; a different frame of the
 * same print rarely produces the same wrong string. So a doubtful line waits for the next frame of
 * the page (re-read every 1.5 to 3 s anyway) and is spoken when that frame reads it identically:
 * letter for letter, and for any line with digits, digit and separator for digit and separator. A
 * clear line is spoken at once, as before.
 *
 * Doubtful means short print ([SMALL_LINE_PX] tall or less in the captured frame) or a number read
 * below [CERTAIN_NUMBER]. A frame whose pixels are identical to the first one — a stream repeating
 * a frame — is not a second reading.
 */
internal class LineConsensus(private val clock: () -> Long) {
    private data class Sighting(val frame: String, val atMs: Long)
    private val waiting = HashMap<String, Sighting>()

    fun doubtful(line: TextGroundingGate.OpticalLine): Boolean =
        line.heightPx in 1..SMALL_LINE_PX || (line.text.any(Char::isDigit) && line.confidence < CERTAIN_NUMBER)

    /** True when [line] may be spoken now; a doubtful line is remembered until a second frame agrees. */
    fun admit(line: TextGroundingGate.OpticalLine, frame: String?): Boolean {
        if (!doubtful(line)) return true
        val now = clock()
        waiting.entries.removeAll { now - it.value.atMs > EXPIRY_MS }
        val key = key(line.text)
        val earlier = waiting[key]
        if (earlier != null && frame != null && earlier.frame != frame) {
            waiting.remove(key)
            return true
        }
        if (earlier == null) waiting[key] = Sighting(frame ?: "", now)
        return false
    }

    /** Doubtful lines still waiting for a second reading. */
    val pending: Int get() = waiting.size

    /** Doubtful lines that have waited longer than [ageMs]: a later frame read them differently. */
    fun unconfirmed(ageMs: Long = UNCONFIRMED_AFTER_MS): Int {
        val now = clock()
        return waiting.values.count { now - it.atMs >= ageMs }
    }

    fun clear() = waiting.clear()

    companion object {
        const val SMALL_LINE_PX = 17
        const val CERTAIN_NUMBER = 0.97f
        const val EXPIRY_MS = 20_000L
        const val UNCONFIRMED_AFTER_MS = 2_500L

        /** Exact for numbers; for words, the same letters once marks and spacing are set aside. */
        internal fun key(text: String): String =
            if (text.any(Char::isDigit)) text.filterNot(Char::isWhitespace)
            else TextGroundingGate.literalTokens(text).joinToString(" ")
    }
}
