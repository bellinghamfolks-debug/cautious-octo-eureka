package com.abdullah.visionbridge.data.diagnostics

import org.json.JSONObject

/** Counts observed stages only. Zero can mean an old log lacked that event or it never occurred. */
internal class LiveDiagnosticCoverage {
    private val observed = IntArray(STAGES.size)
    private val firstAgeMs = arrayOfNulls<Long>(STAGES.size)
    private val interruptions = linkedMapOf<String, Int>()
    private val readingPlayback = linkedMapOf<String, Int>()
    private var startedAt: Long? = null
    private var mode: String? = null
    private var lastCloseCode: Int? = null

    fun record(event: JSONObject) {
        val type = event.optString("type")
        when (type) {
            "CAPTURE_MODE_OPENED", "PROJECTION_STARTED" -> {
                if (startedAt == null) startedAt = event.optLong("elapsedRealtimeNanos")
                if (mode == null) mode = event.optString("captureMode").ifBlank { event.optString("mode") }
            }
            "CAPTURE_INPUT_GAP", "LIVE_SOCKET_INVALIDATED", "LIVE_AUDIO_FLUSHED", "PROJECTION_RELEASED",
            "COMPANION_RECONNECT", "COMPANION_TURN_INTERRUPTED", "COMPANION_AUDIO_REJECTED" -> {
                val cause = event.optString("reason").ifBlank { event.optString("cause", "unspecified") }
                val key = "${type}:$cause"
                interruptions[key] = (interruptions[key] ?: 0) + 1
            }
            "COMPANION_SOCKET_CLOSED", "LIVE_SOCKET_CLOSING" -> lastCloseCode = event.optInt("code")
            "READING_PLAYOUT_FINISHED" -> {
                val outcome = event.optString("outcome", "unknown")
                readingPlayback[outcome] = (readingPlayback[outcome] ?: 0) + 1
            }
        }
        val stage = stageIndex[type] ?: return
        if (observed[stage]++ == 0) {
            val eventTime = event.optLong("elapsedRealtimeNanos")
            val beginning = startedAt
            if (beginning != null && beginning > 0 && eventTime >= beginning) {
                firstAgeMs[stage] = (eventTime - beginning) / 1_000_000
            }
        }
    }

    fun summary() = JSONObject()
        .put("initialCaptureMode", mode ?: JSONObject.NULL)
        .put("lastSocketCloseCode", lastCloseCode ?: JSONObject.NULL)
        .put("eventsByReason", JSONObject(interruptions as Map<*, *>))
        .put("readingPlaybackOutcomes", JSONObject(readingPlayback as Map<*, *>))
        .put("observedStages", JSONObject().apply {
            STAGES.forEachIndexed { i, name ->
                put(name, JSONObject().put("count", observed[i])
                    .put("firstMsFromCaptureStart", firstAgeMs[i] ?: JSONObject.NULL))
            }
        })

    private companion object {
        val STAGES = listOf(
            "FRAME_ACQUIRED", "FRAME_SELECTED_FOR_ANALYSIS", "LIVE_SETUP_COMPLETE", "LIVE_FRAME_SENT",
            "LIVE_FRAME_SELECTED_FOR_LOCAL_VERIFICATION",
            "LIVE_TOOL_TEXT_REPORTED", "LIVE_OCR_PREWARM", "LIVE_OPTICAL_VERIFICATION", "LIVE_OPTICAL_FINISHED",
            "LIVE_READBACK_SENT", "LIVE_FIRST_AUDIO_PACKET", "LIVE_NATIVE_READING_AUDIO",
            "LIVE_READING_FIRST_PCM_QUEUED", "READING_PLAYOUT_STARTED", "READING_PLAYOUT_FINISHED",
            "READING_PLAYBACK_EVIDENCE_SAVED", "LIVE_READBACK_NO_AUDIO",
            "LIVE_AUDIO_PLAYBACK_STARTED", "LIVE_AUDIO_PLAYHEAD_ADVANCED", "LIVE_AUDIO_WRITE_FAILED",
            "LIVE_READBACK_REJECTED", "LIVE_TURN_SILENT",
            "PPOCR_RECOGNITION_COMPLETED", "TTS_UTTERANCE_STARTED", "TTS_UTTERANCE_DONE",
            "COMPANION_CAPTURE_INPUT", "COMPANION_SETUP_COMPLETE", "COMPANION_VIDEO_STARTED",
            "COMPANION_AUDIO_CONFIGURED", "COMPANION_MICROPHONE_SENT", "COMPANION_MODEL_AUDIO_RECEIVED",
            "COMPANION_AUDIO_OUTPUT_WRITTEN", "COMPANION_AUDIO_RECOVERY", "COMPANION_VIEW_MISSING",
            "COMPANION_MEMORY_OBSERVATION", "COMPANION_MEMORY_RECALLED",
        )
        val stageIndex = STAGES.withIndex().associate { (index, type) -> type to index }
    }
}
