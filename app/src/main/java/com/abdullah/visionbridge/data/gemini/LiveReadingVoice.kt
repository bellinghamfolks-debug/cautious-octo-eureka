package com.abdullah.visionbridge.data.gemini

import com.abdullah.visionbridge.data.speech.ReadingPlayout
import com.abdullah.visionbridge.data.vision.TextGroundingGate
import java.util.ArrayDeque

/** Queues legible lines from a single fresh image in their original reading order. */
internal class LiveReadingVoice(val priorSpoken: Set<List<String>> = emptySet()) {
    var evidence: TextGroundingGate.Evidence? = null
    var evidenceComplete = false
    var verifiedText = ""
    var scene = ""
    var scanComplete = false
    var playout: ReadingPlayout? = null
    var queuedPackets = 0
    var inputEnded = false
    private var current: Phrase? = null
    val cue: String? get() = current?.text
    val lineKeys: List<List<String>> get() = current?.lineKeys.orEmpty()
    var retried = false
        private set
    private data class Phrase(val text: String, val lineKeys: List<List<String>>)
    private val remaining = ArrayDeque<Phrase>()

    fun prepare(text: String, tail: String, alreadySpoken: Set<List<String>> = emptySet()) {
        val lines = mutableListOf<String>()
        val keys = mutableListOf<List<String>>()
        var length = 0
        var script = 0
        fun flush() {
            if (lines.isNotEmpty()) remaining.addLast(Phrase(lines.joinToString("\n"), keys.toList()))
            lines.clear()
            keys.clear()
            length = 0
        }
        fun add(phrase: String) {
            val key = TextGroundingGate.literalTokens(phrase)
            if (key.isEmpty() || key in alreadySpoken || key in keys) return
            val direction = when {
                phrase.any { it in '\u0600'..'\u06ff' && it.isLetter() } -> 1
                phrase.any(Char::isLetter) -> 2
                else -> 0
            }
            if (direction == 0 || script != direction || lines.size >= 3 || length + phrase.length + 1 > 96) flush()
            lines += phrase
            keys += key
            length += phrase.length + 1
            script = direction
            if (direction == 0) flush()
        }
        fun queue(block: String) {
            for (line in block.lines()) {
                val words = line.trim().split(Regex("""\s+""")).filter(String::isNotEmpty)
                var phrase = ""
                for (word in words) {
                    if (phrase.isNotEmpty() && phrase.length + word.length + 1 > 96) {
                        add(phrase)
                        phrase = ""
                    }
                    phrase = if (phrase.isEmpty()) word else "$phrase $word"
                }
                if (phrase.isNotEmpty()) add(phrase)
            }
            flush()
        }
        queue(text)
        queue(tail)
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
    }
}
