package com.abdullah.visionbridge.data.gemini

import org.json.JSONArray
import org.json.JSONObject

/** A single ordered Content binds the JPEG and the visual request on the wire. */
internal object LiveFrameMessages {
    fun turn(instruction: String, jpeg: String? = null): String = pages(instruction, listOfNotNull(jpeg))

    /** Several pictures of one page, in the order the camera passed over it. */
    fun pages(instruction: String, jpegs: List<String>): String {
        val parts = JSONArray()
        for (jpeg in jpegs) parts.put(JSONObject().put("inlineData",
            JSONObject().put("mimeType", "image/jpeg").put("data", jpeg)))
        parts.put(JSONObject().put("text", instruction))
        val content = JSONObject().put("role", "user").put("parts", parts)
        return JSONObject().put("clientContent", JSONObject().put("turns", JSONArray().put(content))
            .put("turnComplete", true)).toString()
    }

    /**
     * The same request as two messages of the live input stream, which keeps their order. Used for
     * the newest model only if it closes the session over an image inside a conversation turn.
     */
    fun streamed(instruction: String, jpeg: String): List<String> = listOf(
        JSONObject().put("realtimeInput", JSONObject().put("video",
            JSONObject().put("mimeType", "image/jpeg").put("data", jpeg))).toString(),
        JSONObject().put("realtimeInput", JSONObject().put("text", instruction)).toString(),
    )
}
