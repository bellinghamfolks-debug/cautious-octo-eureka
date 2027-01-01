package com.abdullah.visionbridge.data.diagnostics

import org.json.JSONObject

/**
 * What a bundle must say about the protocol itself, for both Live sessions: how many tokens each
 * answer cost, the status fields beside each message, and any field this build does not know. A
 * new model can add a field that explains a fault; one that is silently ignored explains nothing.
 */
internal class LiveProtocolAudit(private val record: (String, Map<String, Any?>) -> Unit) {
    private val reported = mutableSetOf<String>()

    /** Call for every message received. [context] says whose message it is. */
    @Synchronized fun observe(root: JSONObject, context: Map<String, Any?>) {
        unknown(root, "", ROOT_FIELDS, context)
        root.optJSONObject("serverContent")?.let { unknown(it, "serverContent.", CONTENT_FIELDS, context) }
        root.optJSONObject("usageMetadata")?.let { usage -> record("LIVE_USAGE", context + usage(usage)) }
    }

    private fun unknown(json: JSONObject, prefix: String, known: Set<String>, context: Map<String, Any?>) {
        json.keys().forEach { name ->
            // The name only: the value may hold content.
            if (name !in known && reported.add("$prefix$name")) {
                record("LIVE_UNKNOWN_FIELD", context + mapOf("field" to "$prefix$name"))
            }
        }
    }

    companion object {
        private val ROOT_FIELDS = setOf("setupComplete", "serverContent", "toolCall", "toolCallCancellation",
            "goAway", "sessionResumptionUpdate", "usageMetadata", "error", "voiceActivity", "voiceActivityDetectionSignal")
        private val CONTENT_FIELDS = setOf("modelTurn", "turnComplete", "interrupted", "generationComplete",
            "groundingMetadata", "inputTranscription", "outputTranscription", "urlContextMetadata",
            "turnCompleteReason", "waitingForInput", "interimInputTranscription", "interactionStatus")

        fun usage(usage: JSONObject): Map<String, Any?> {
            fun count(name: String) = usage.optInt(name, -1).takeIf { it >= 0 }
            fun byModality(name: String): String? = usage.optJSONArray(name)?.let { details ->
                (0 until details.length()).mapNotNull { details.optJSONObject(it) }
                    .joinToString(",") { "${it.optString("modality")}=${it.optInt("tokenCount")}" }.ifEmpty { null }
            }
            return mapOf(
                "promptTokens" to count("promptTokenCount"),
                "cachedTokens" to count("cachedContentTokenCount"),
                "responseTokens" to (count("responseTokenCount") ?: count("candidatesTokenCount")),
                "thoughtTokens" to count("thoughtsTokenCount"),
                "toolTokens" to count("toolUsePromptTokenCount"),
                "totalTokens" to count("totalTokenCount"),
                "promptByModality" to byModality("promptTokensDetails"),
                "cachedByModality" to byModality("cacheTokensDetails"),
                "responseByModality" to byModality("responseTokensDetails"),
            )
        }

        /** The states carried beside a message, as ledger flags. */
        fun flags(server: JSONObject): List<String> =
            listOf("interrupted", "generationComplete", "turnComplete", "waitingForInput")
                .filter { server.optBoolean(it, false) } +
                listOfNotNull(
                    server.optString("interactionStatus").takeIf { it.isNotBlank() }?.let { "status=$it" },
                    server.optString("turnCompleteReason").takeIf { it.isNotBlank() }?.let { "reason=$it" },
                )

        /**
         * A setup message as it can be kept: every option and the tools' names, never the
         * instruction (the companion's holds the user's own items and medicines) nor the handle.
         */
        fun setup(message: JSONObject): Map<String, Any?> {
            val setup = JSONObject(message.optJSONObject("setup")?.toString() ?: "{}")
            val instruction = setup.remove("systemInstruction")?.toString()?.length ?: 0
            val tools = setup.remove("tools") as? org.json.JSONArray
            val names = tools?.let { list ->
                (0 until list.length()).flatMap { i ->
                    val declared = list.optJSONObject(i)?.optJSONArray("functionDeclarations") ?: return@flatMap emptyList<String>()
                    (0 until declared.length()).map { declared.optJSONObject(it)?.optString("name").orEmpty() }
                }
            }.orEmpty()
            val resuming = setup.optJSONObject("sessionResumption")?.remove("handle") != null
            return mapOf("config" to setup.toString(), "instructionCharacters" to instruction,
                "tools" to names.joinToString(",").ifEmpty { null }, "resuming" to resuming)
        }
    }
}
