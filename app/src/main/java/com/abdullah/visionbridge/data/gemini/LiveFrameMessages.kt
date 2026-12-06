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
}
