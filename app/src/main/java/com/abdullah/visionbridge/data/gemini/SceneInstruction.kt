package com.abdullah.visionbridge.data.gemini

import com.abdullah.visionbridge.domain.model.SceneDescriptionStyle

/**
 * What a description turn asks for, built from three facts the transport knows.
 *
 * - The most important thing comes first, in a few words, so it is heard before any detail and
 *   survives the user moving on.
 * - On the same view, the previous description is quoted and only what is new is asked for. Each
 *   description used to be a fresh "describe the current scene", so a small movement of the head
 *   brought the same objects back in the same words.
 * - Print the on-device reader read in this image goes in as exact text. Gemini otherwise reads
 *   signs and prices from the pixels by itself and can guess; the local reader's lines are what was
 *   actually legible.
 */
internal object SceneInstruction {
    const val MAX_PREVIOUS_CHARACTERS = 400
    const val MAX_GROUNDED_LINES = 12

    /** A JSON string literal: the quoted text is data and cannot close the instruction around it. */
    internal fun quote(text: String): String = buildString {
        append('"')
        for (c in text) when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
        }
        append('"')
    }

    fun build(style: SceneDescriptionStyle, previous: String?, groundedLines: List<String>): String {
        val text = groundedLines.map(String::trim).filter(String::isNotEmpty).distinct().take(MAX_GROUNDED_LINES)
        val grounding = if (text.isEmpty()) "" else " Printed text that the device read exactly in this image: " +
            text.joinToString(", ", "[", "]") { quote(it) } + ". When you mention printed text, quote only these lines as written, " +
            "in their own language; say a sign is unreadable rather than guessing other text."
        val earlier = previous?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_PREVIOUS_CHARACTERS)
        if (earlier != null) {
            return "Same view as before. You already said: " + quote(earlier) +
                ". In Arabic, say only what is new or different in this image, most important first, in at most " +
                "two short sentences. Do not repeat what you already said. If nothing that matters has changed, " +
                "say only: نفس المشهد. Do not guess.$grounding"
        }
        return when (style) {
            SceneDescriptionStyle.BRIEF ->
                "Describe the current visible scene in Arabic immediately, one short useful sentence. " +
                    "Put hazards, obstacles or important direction changes first. Do not guess.$grounding"
            SceneDescriptionStyle.COMPREHENSIVE ->
                "Describe the current visible scene in Arabic. Your first sentence must be under eight words and " +
                    "name the single most important thing: an obstacle or hazard, a door or path, a person ahead, " +
                    "or what the main object is. Then up to two short sentences with other objects, relative " +
                    "positions, paths and obstacles. If one detail is unclear, describe the visible details. " +
                    "Do not guess identity or exact distance.$grounding"
        }
    }
}
