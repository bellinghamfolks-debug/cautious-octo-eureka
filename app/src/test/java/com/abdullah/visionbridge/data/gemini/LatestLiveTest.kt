package com.abdullah.visionbridge.data.gemini

import com.abdullah.visionbridge.companion.CompanionProtocol
import com.abdullah.visionbridge.companion.OwedAnswer
import com.abdullah.visionbridge.data.diagnostics.EvidenceTally
import com.abdullah.visionbridge.data.diagnostics.LiveProtocolAudit
import com.abdullah.visionbridge.data.gemini.LatestModelHealth.Trouble
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LatestLiveTest {
    private fun setup(model: String = LatestLive.MODEL) =
        JSONObject(CompanionProtocol.setup(model, "handle", "", 2200, registry = "blood pressure tablets",
            autopilot = true, history = "User said \"my keys are by the door\""))

    @Test fun `an utterance that is not the end does not end the turn`() {
        fun server(json: String) = JSONObject(json)
        assertFalse(LiveTurnEnd.endsTurn(server("""{"turnComplete":true,"interactionStatus":"IN_PROGRESS"}""")))
        assertTrue(LiveTurnEnd.endsUtteranceOnly(server("""{"turnComplete":true,"interactionStatus":"IN_PROGRESS"}""")))
        assertTrue(LiveTurnEnd.endsTurn(server("""{"turnComplete":true,"interactionStatus":"IDLE"}""")))
        // Models without the field, and a field that says nothing, end a turn as they always did.
        assertTrue(LiveTurnEnd.endsTurn(server("""{"turnComplete":true}""")))
        assertTrue(LiveTurnEnd.endsTurn(server("""{"turnComplete":true,"interactionStatus":"INTERACTION_STATUS_UNSPECIFIED"}""")))
        assertFalse(LiveTurnEnd.endsTurn(server("""{"interrupted":true}""")))
    }

    @Test fun `each refusal is told apart`() {
        assertEquals(LiveRefusal.KEY, LiveRefusal.of(1007, "API key not valid. Please pass a valid API key."))
        assertEquals(LiveRefusal.KEY, LiveRefusal.of(403, ""))
        assertEquals(LiveRefusal.QUOTA, LiveRefusal.of(1011, "You exceeded your current quota, please check your plan"))
        assertEquals(LiveRefusal.QUOTA, LiveRefusal.of(429, ""))
        assertEquals(LiveRefusal.MODEL_UNAVAILABLE, LiveRefusal.of(1008,
            "models/gemini-live-1 is not found for API version v1beta, or is not supported for bidiGenerateContent"))
        assertEquals(LiveRefusal.SETUP, LiveRefusal.of(1007, "Request contains an invalid argument."))
        assertEquals(LiveRefusal.TRANSPORT, LiveRefusal.of(1011, "Internal error encountered."))
        assertEquals(LiveRefusal.TRANSPORT, LiveRefusal.of(1006, ""))
    }

    @Test fun `a refused field is left out and the model stays the same`() {
        val corrections = LiveSetupCorrections()
        val sent = setup()
        assertEquals("proactivity", corrections.refuse("Invalid JSON payload: Unknown name \"proactivity\" at 'setup'", sent))
        val plainer = corrections.apply(setup()).getJSONObject("setup")
        assertFalse(plainer.has("proactivity"))
        assertEquals("models/${LatestLive.MODEL}", plainer.getString("model"))
        assertTrue(plainer.has("systemInstruction") && plainer.has("tools"))
        // snake_case in the server's words names the same field.
        assertEquals("contextWindowCompression", corrections.refuse("context_window_compression is not supported", setup()))
    }

    @Test fun `an unnamed refusal gives up one field at a time and then gives them all back`() {
        val corrections = LiveSetupCorrections()
        val sent = JSONObject("""{"setup":{"model":"m","generationConfig":{"temperature":0,"mediaResolution":"HIGH"},"sessionResumption":{}}}""")
        assertEquals("generationConfig.temperature", corrections.refuse("Request contains an invalid argument.", sent))
        assertEquals("sessionResumption", corrections.refuse("Request contains an invalid argument.", sent))
        // Picture detail is what reading depends on, so it goes last.
        assertEquals("generationConfig.mediaResolution", corrections.refuse("Request contains an invalid argument.", sent))
        assertNull(corrections.refuse("Request contains an invalid argument.", sent))
        assertEquals(emptyList<String>(), corrections.omitted())
        assertNull("no endless loop", corrections.refuse("Request contains an invalid argument.", sent))
        corrections.accepted()
        assertNotNull(corrections.refuse("Request contains an invalid argument.", sent))
    }

    @Test fun `trouble is said once it is certain and not again for a while`() {
        val health = LatestModelHealth()
        assertNull(health.trouble(Trouble.SILENT, 0))
        health.answered()
        assertNull("an answer clears it", health.trouble(Trouble.SILENT, 1_000))
        assertEquals(LatestModelHealth.MODEL_NOTICE, health.trouble(Trouble.SILENT, 20_000))
        assertNull(health.trouble(Trouble.UNAVAILABLE, 30_000))
        assertEquals(LatestModelHealth.QUOTA_NOTICE, health.trouble(Trouble.QUOTA, 90_000))
        assertEquals(LatestModelHealth.KEY_NOTICE, LatestModelHealth().trouble(Trouble.KEY, 0))
    }

    @Test fun `the companion is set up for the newest model, not just renamed`() {
        val latest = setup().getJSONObject("setup")
        assertTrue(latest.getJSONObject("proactivity").getBoolean("proactiveAudio"))
        assertTrue(latest.getJSONObject("proactivity").getBoolean("proactiveVideo"))
        assertFalse(latest.has("historyConfig"))
        val told = latest.getJSONObject("systemInstruction").toString()
        assertTrue(told.contains("WHEN TO ANSWER") && told.contains("my keys are by the door"))
        val previous = setup(CompanionProtocol.PREVIOUS).getJSONObject("setup")
        assertFalse(previous.toString().contains("WHEN TO ANSWER"))
        assertFalse(previous.getJSONObject("proactivity").has("proactiveAudio"))
    }

    @Test fun `an owed answer is asked for once`() {
        val owed = OwedAnswer()
        owed.endedEmpty("كم السعر؟", 0)
        assertNull(owed.due(500))
        assertEquals(OwedAnswer.Kind.QUESTION, owed.due(1_300)?.kind)
        owed.endedEmpty("كم السعر؟", 2_000)
        assertNull("not twice in a row", owed.due(9_000))
        owed.resultSent(20_000)
        owed.userSpoke()
        assertNull(owed.due(21_000))
        assertEquals(OwedAnswer.Kind.TOOL_RESULT, owed.due(23_100)?.kind)
        owed.resultSent(30_000); owed.settle()
        assertNull(owed.due(40_000))
        owed.endedEmpty("  ", 60_000)
        assertNull(owed.due(70_000))
    }

    @Test fun `the recorded setup keeps options and never the user's things or the handle`() {
        val kept = LiveProtocolAudit.setup(setup())
        assertFalse(kept.toString().contains("blood pressure"))
        assertFalse(kept.toString().contains("keys"))
        assertFalse(kept.toString().contains("handle"))
        assertEquals("the newest model is never asked to resume", false, kept["resuming"] ?: false)
        assertEquals(true, LiveProtocolAudit.setup(setup(CompanionProtocol.PREVIOUS))["resuming"])
        assertTrue((kept["tools"] as String).contains("read_text_exactly"))
        assertTrue((kept["config"] as String).contains("proactivity"))
    }

    @Test fun `usage, states and unknown fields are recorded`() {
        val events = mutableListOf<Pair<String, Map<String, Any?>>>()
        val audit = LiveProtocolAudit { type, fields -> events += type to fields }
        val message = JSONObject("""{"serverContent":{"turnComplete":true,"interactionStatus":"IDLE","mood":"x"},
            "usageMetadata":{"promptTokenCount":900,"cachedContentTokenCount":600,"responseTokenCount":50,"totalTokenCount":950,
            "promptTokensDetails":[{"modality":"IMAGE","tokenCount":800},{"modality":"TEXT","tokenCount":100}]}}""")
        audit.observe(message, mapOf("mode" to "TEXT_READING")); audit.observe(message, emptyMap())
        assertEquals(1, events.count { it.first == "LIVE_UNKNOWN_FIELD" })
        val usage = events.first { it.first == "LIVE_USAGE" }.second
        assertEquals(600, usage["cachedTokens"])
        assertEquals("IMAGE=800,TEXT=100", usage["promptByModality"])
        assertEquals(listOf("turnComplete", "status=IDLE"), LiveProtocolAudit.flags(message.getJSONObject("serverContent")))
    }

    @Test fun `nothing is lost from the record without being counted`() {
        val tally = EvidenceTally()
        tally.offered("audioBytes:reading-voice", 100); tally.kept("audioBytes:reading-voice", 100)
        assertEquals(true, tally.summary()["complete"])
        tally.offered("audioBytes:reading-voice", 40); tally.lost("audioBytes:reading-voice", "allowance_full", 40)
        assertEquals(false, tally.summary()["complete"])
        assertEquals("offered=140 kept=100 lost[allowance_full]=40", tally.summary()["audioBytes:reading-voice"])
    }
}
