package com.abdullah.visionbridge.data.vision

import java.text.Normalizer
import java.util.Locale

/** Optical evidence is independent of the model's self-reported confidence. */
object TextGroundingGate {
    data class Evidence(val text: String, val confidence: Float, val detectedBoxes: Int)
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

    /** Keep independently supported lines in visual order, with no reused words.
     * Compare decimal marks and money signs as well as digits (5.00 is not 500). */
    fun confirmedLines(reported: String, optical: Evidence): String {
        if (optical.detectedBoxes < 1 || !optical.confidence.isFinite() || optical.confidence < .80f) return ""
        val evidence = literalTokens(optical.text)
        var cursor = 0
        return reported.lineSequence().map(String::trim).filter { line ->
            val words = literalTokens(line)
            if (words.isEmpty() || words.none { word -> word.any(Char::isLetterOrDigit) } ||
                line.uppercase(Locale.ROOT) in setOf("NO_TEXT", "NO_CHANGE") || line.contains("[؟]")) return@filter false
            val start = (cursor..evidence.size - words.size).firstOrNull { offset ->
                words.indices.all { words[it] == evidence[offset + it] }
            } ?: return@filter false
            cursor = start + words.size
            true
        }.joinToString("\n")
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
