package com.abdullah.visionbridge.data.vision

import java.text.Normalizer
import java.util.Locale

/** Optical evidence is independent of the model's self-reported confidence. */
object TextGroundingGate {
    data class Evidence(
        val text: String, val confidence: Float, val detectedBoxes: Int,
        val recognizedLines: List<OpticalLine> = emptyList(),
        /** Whole lines of print the reader found but could not read legibly. */
        val unreadableLines: Int = 0,
    )

    /** Where a line lies on the page: in the page's own frame, in which its rows are level. */
    data class Place(val left: Int, val top: Int, val right: Int, val bottom: Int, val pictureX: Int = (left + right) / 2, val pictureY: Int = (top + bottom) / 2)

    /** [heightPx]: the line's height in the captured frame, 0 when unknown. */
    data class OpticalLine(val text: String, val confidence: Float, val heightPx: Int = 0, val place: Place? = null)

    /** The recognizer's legible lines can speak on the current frame, in either script. */
    fun liveReading(evidence: Evidence): String {
        if (evidence.detectedBoxes < 1) return ""
        return evidence.recognizedLines.mapNotNull { line ->
            val lexical = literalTokens(line.text)
            val letters = lexical.sumOf { token -> token.count(Char::isLetter) }
            val digits = lexical.sumOf { token -> token.count(Char::isDigit) }
            if (!line.confidence.isFinite() || (letters == 0 && digits == 0) || line.text.contains("[؟]") || strewn(lexical)) {
                return@mapNotNull null
            }
            val minimum = when {
                // Figures among words: both readers were asked for them (LostNumbers). At .92 a fifth of the prices of a menu
                // were kept back for the letters beside them; at .9 no figure of 66 was wrong.
                digits > 0 -> if (letters >= 4) .9f else .92f
                letters >= 6 && lexical.count { word -> word.any(Char::isLetter) } >= 2 -> .76f
                letters >= 4 -> .85f
                letters >= 2 -> .91f
                else -> .98f
            }
            line.text.trim().takeIf { line.confidence >= minimum }
        }.joinToString("\n")
    }

    /**
     * Letters strewn about, which is what the reader makes of print it cannot see: single letters with gaps between
     * them, or the same two or three over and over. It is sure enough of each to pass for a line.
     */
    internal fun strewn(tokens: List<String>): Boolean {
        val words = tokens.filter { it.first().isLetter() }
        val single = words.count { it.length == 1 && it != "و" && it != "a" && it != "i" }
        if (single >= 2 && single >= words.size * .25) return true
        val letters = words.sumOf(String::length)
        return letters >= 8 && words.flatMap(String::asIterable).toSet().size <= maxOf(3.0, letters * .3)
    }

    data class Decision(val accepted: Boolean, val retry: Boolean, val reason: String)

    fun modelOnly(text: String, confidence: Int, legible: Boolean, inferred: Boolean): Decision {
        if(text.trim().matches(Regex("(?is)^(NO_TEXT|NO_CHANGE)(\\b.*)?$")) || tokens(text).isEmpty())
            return Decision(false,true,"no_reliable_text")
        if(!legible || inferred || confidence<90) return Decision(false,true,"model_quality_rejected")
        return Decision(true,false,"strict_trust_disabled_model_quality_only")
    }

    fun evaluate(text: String, confidence: Int, legible: Boolean, inferred: Boolean,
                 optical: Evidence): Decision {
        val words = tokens(text)
        if (text.trim().matches(Regex("(?is)^(NO_TEXT|NO_CHANGE)(\\b.*)?$")) || words.isEmpty()) {
            return Decision(false, true, if (optical.detectedBoxes > 0 || optical.text.isNotBlank())
                "no_text_conflicts_with_optical_evidence" else "no_reliable_text")
        }
        if (!legible || inferred || confidence < 90) return Decision(false, true, "model_quality_rejected")
        if (optical.confidence < .80f || optical.text.isBlank()) return Decision(false, true, "optical_evidence_insufficient")
        val remaining = tokens(optical.text).groupingBy { it }.eachCount().toMutableMap()
        for (word in words) {
            val available = remaining[word] ?: 0
            if (available == 0) return Decision(false, true, "ungrounded_token")
            remaining[word] = available - 1
        }
        return Decision(true, false, "all_tokens_optically_supported")
    }

    internal fun literalTokens(text: String): List<String> {
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
            .replace(Regex("[\\p{M}ـ]"), "").replace('٫', '.').replace('٬', ',').replace('٪', '%')
            .map { if (it.isDigit()) ('0'.code + Character.digit(it, 10)).toChar() else it }.joinToString("")
        return Regex("""[+-]?[0-9]+(?:[.,][0-9]+)*|[\p{L}]+|(?<=[0-9])[/:-](?=[0-9])|[%\p{Sc}]""")
            .findAll(normalized).map { it.value }.toList()
    }

    fun canonical(text: String): String = tokens(text).joinToString("\u001f")

    private fun tokens(text: String): List<String> {
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT).replace(Regex("[\\p{M}ـ]"), "")
            .map { ch -> if (ch.isDigit()) Character.digit(ch, 10).let {
                if (it >= 0) ('0'.code + it).toChar() else ch
            } else ch }.joinToString("")
        return Regex("[\\p{L}\\p{N}]+").findAll(normalized).map { it.value }.toList()
    }
}
