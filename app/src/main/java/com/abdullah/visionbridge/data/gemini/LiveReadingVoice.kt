package com.abdullah.visionbridge.data.gemini

import com.abdullah.visionbridge.data.speech.ReadingPlayout
import com.abdullah.visionbridge.data.vision.TextGroundingGate
import java.util.ArrayDeque

/**
 * Queues legible lines from a single fresh image in their original reading order.
 *
 * A phrase is what one readback request to the voice carries. The first phrase of an image goes
 * out with the first legible line so speech starts as early as the print allows; lines recognized
 * while it is spoken are batched into the next one. A phrase no longer breaks where the script
 * changes or at a bare number: on the refrigerator label that split one panel into five requests,
 * the fifth starting 10.3 s after capture, and left "77" in a request of its own, away from its
 * heading and unit. The voice switches language inside a phrase by itself.
 */
internal class LiveReadingVoice {
    var evidence: TextGroundingGate.Evidence? = null
    var evidenceComplete = false
    var verifiedText = ""
    var scene = ""
    var scanComplete = false
    var playout: ReadingPlayout? = null
    var queuedPackets = 0
    var inputEnded = false
    /** Lines this image has queued for the voice, so a re-published row is not queued twice. */
    val queuedKeys = mutableListOf<List<String>>()
    private var current: Phrase? = null
    val cue: String? get() = current?.text
    val lineKeys: List<List<String>> get() = current?.lineKeys.orEmpty()
    var retried = false
        private set
    var cuesRequested = 0
    var generationCompleteSeen = false
    var framesAfterGenerationComplete = 0
    var framesRefused = 0
    /**
     * A short phrase's audio is held until the voice says it has finished generating, so a phrase
     * the voice cut off can be asked for again before any of it is heard (see [ReadbackTruncation]).
     */
    var holding = false
    val held = mutableListOf<HeldPacket>()
    var truncated = false
    var pageDecided = false
    var firstLineAtMs = 0L
    private data class Phrase(val text: String, val lineKeys: List<List<String>>)
    private val remaining = ArrayDeque<Phrase>()

    val hasQueued: Boolean get() = remaining.isNotEmpty()

    fun prepare(text: String, tail: String) {
        val lines = mutableListOf<String>()
        val keys = mutableListOf<List<String>>()
        var length = 0
        fun flush() {
            if (lines.isNotEmpty()) remaining.addLast(Phrase(lines.joinToString("\n"), keys.toList()))
            lines.clear()
            keys.clear()
            length = 0
        }
        for (line in ReadingPhrases.attachNumbers(text.lines())) {
            val lineKeys = line.sources.map(TextGroundingGate::literalTokens).filter { it.isNotEmpty() }
            if (lineKeys.isEmpty() || lineKeys.all { it in queuedKeys }) continue
            for (piece in ReadingPhrases.wrap(line.text, MAX_PHRASE_CHARACTERS)) {
                if (lines.isNotEmpty() && (lines.size >= MAX_PHRASE_LINES || length + piece.length + 1 > MAX_PHRASE_CHARACTERS)) {
                    flush()
                }
                lines += piece
                length += piece.length + 1
            }
            keys += lineKeys
            queuedKeys += lineKeys
        }
        flush()
        if (tail.isNotBlank()) {
            ReadingPhrases.wrap(tail.trim(), MAX_PHRASE_CHARACTERS).forEach { remaining.addLast(Phrase(it, emptyList())) }
        }
    }

    fun next(): String? {
        resetPlayout()
        retried = false
        current = remaining.pollFirst()
        return cue
    }

    fun retry(): Boolean {
        if (retried || cue == null) return false
        retried = true
        resetPlayout()
        return true
    }

    private fun resetPlayout() {
        playout = null
        queuedPackets = 0
        inputEnded = false
        generationCompleteSeen = false
        framesAfterGenerationComplete = 0
        framesRefused = 0
        holding = false
        held.clear()
        truncated = false
    }

    class HeldPacket(val epoch: Long, val bytes: ByteArray, val rate: Int)

    companion object {
        /**
         * Every phrase is one request, and the voice answers a request only after the previous
         * one has finished playing: the server closes a turn when its audio would have played
         * out, so each new phrase starts with 0.4 to 1 s of silence. In the build-79 bundle one
         * refrigerator label took five requests and five such pauses. A phrase therefore carries
         * as much as was recognized while the previous one played; only the first is kept short,
         * by nature, because it goes out with the first legible line.
         */
        const val MAX_PHRASE_LINES = 8
        const val MAX_PHRASE_CHARACTERS = 280
    }
}

/** Pure text rules for turning recognized lines into spoken phrases. */
internal object ReadingPhrases {
    data class Line(val text: String, val sources: List<String>)

    private val NUMBER_ONLY = Regex("""^[\s()\[\]+\-–]*[0-9٠-٩]+(?:[.,٫٬:/][0-9٠-٩]+)*\s*[%٪]?[\s()\[\]]*$""")
    private val UNIT = Regex(
        """(?i)\b(liters?|litres?|kwh|kw|w|v|kg|g|mg|ml|l|cm|mm|m|cubic\s*f(?:ee|oo)t|cu\.?\s*ft|ft|in|oz|lb|kcal|cal|hz|db)\b|""" +
            """لتر|كجم|كغ|كيلو|غرام|جم|مل|سم|مم|قدم|واط|كيلوواط|سعرة|درجة""",
    )

    fun isNumberOnly(line: String): Boolean = NUMBER_ONLY.matches(line.trim())

    /** A short line naming a unit, such as "LITERS لتر" or "(Cubic Feet) (قدم مكعب)". */
    fun isUnitLabel(line: String): Boolean {
        val trimmed = line.trim()
        if (trimmed.any(Char::isDigit) || trimmed.split(Regex("""\s+""")).size > 5) return false
        return UNIT.containsMatchIn(trimmed)
    }

    /**
     * Keeps a bare number with the line naming it. A label prints the unit above the value
     * ("LITERS لتر" then "77"); spoken, the value leads: "77 LITERS لتر". A number under any other
     * short heading stays after it, in the same phrase.
     */
    fun attachNumbers(lines: List<String>): List<Line> {
        val result = mutableListOf<Line>()
        for (raw in lines) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            val previous = result.lastOrNull()
            if (isNumberOnly(line) && previous != null && previous.sources.size == 1 &&
                !isNumberOnly(previous.text)
            ) {
                val joined = if (isUnitLabel(previous.text)) "$line ${previous.text}" else "${previous.text}: $line"
                result[result.lastIndex] = Line(joined, previous.sources + line)
            } else {
                result += Line(line, listOf(line))
            }
        }
        return result
    }

    /** Splits an over-long line at word boundaries so no request exceeds [limit] characters. */
    fun wrap(line: String, limit: Int): List<String> {
        if (line.length <= limit) return listOf(line)
        val pieces = mutableListOf<String>()
        var piece = ""
        for (word in line.split(Regex("""\s+""")).filter(String::isNotEmpty)) {
            if (piece.isNotEmpty() && piece.length + word.length + 1 > limit) {
                pieces += piece
                piece = ""
            }
            piece = if (piece.isEmpty()) word else "$piece $word"
        }
        if (piece.isNotEmpty()) pieces += piece
        return pieces
    }

    /** A line worth waiting a moment for its value: short, no digits, more lines may follow. */
    fun mayPrecedeValue(line: String): Boolean =
        line.none(Char::isDigit) && line.trim().split(Regex("""\s+""")).size <= 4 && isUnitLabel(line)
}
