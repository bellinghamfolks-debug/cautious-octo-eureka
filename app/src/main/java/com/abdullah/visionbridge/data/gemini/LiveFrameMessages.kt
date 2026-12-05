package com.abdullah.visionbridge.data.gemini

import org.json.JSONArray
import org.json.JSONObject

/** A single ordered Content binds the JPEG and the visual request on the wire. */
internal object LiveFrameMessages {
    fun turn(instruction: String, jpeg: String? = null): String {
        val parts = JSONArray()
        if (jpeg != null) parts.put(JSONObject().put("inlineData",
            JSONObject().put("mimeType", "image/jpeg").put("data", jpeg)))
        parts.put(JSONObject().put("text", instruction))
        val content = JSONObject().put("role", "user").put("parts", parts)
        return JSONObject().put("clientContent", JSONObject().put("turns", JSONArray().put(content))
            .put("turnComplete", true)).toString()
    }

    fun readback(phrase: String, rate: Float, retry: Boolean = false): String {
        val language = when {
            phrase.any { it in '؀'..'ۿ' && it.isLetter() } && phrase.any { it in 'A'..'Z' || it in 'a'..'z' } ->
                "Switch between Arabic and English exactly where the script changes."
            phrase.any { it in '؀'..'ۿ' && it.isLetter() } -> "Use clear Arabic pronunciation."
            phrase.any(Char::isLetter) -> "Use clear English pronunciation."
            else -> "Say the printed number and any unit exactly; use Arabic for an isolated number."
        }
        val correction = if (retry) " Articulate each word separately and do not repair unusual spelling." else ""
        return turn("READBACK. Read every line of the quoted print once, in order. $language " +
            "Never translate, correct spelling, complete a word, or omit a word or digit. " +
            "No tool call, introduction, or comments.$correction Requested pace: ${rate}x. " +
            "Read the literal contents of this JSON string: " + JSONObject.quote(phrase))
    }
}
