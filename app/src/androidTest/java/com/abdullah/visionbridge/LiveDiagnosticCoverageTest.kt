package com.abdullah.visionbridge

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.abdullah.visionbridge.data.diagnostics.LiveDiagnosticCoverage
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LiveDiagnosticCoverageTest {
    @Test fun distinguishesUploadResponseAndPlaybackWithoutCopyingContent() {
        val coverage = LiveDiagnosticCoverage()
        fun record(type: String, elapsedMs: Long, vararg fields: Pair<String, Any>) {
            val event = JSONObject().put("type", type).put("elapsedRealtimeNanos", elapsedMs * 1_000_000)
            fields.forEach { (name, value) -> event.put(name, value) }
            coverage.record(event)
        }
        record("CAPTURE_MODE_OPENED", 100, "captureMode" to "SIGHT_COMPANION")
        record("COMPANION_VIDEO_STARTED", 170)
        record("COMPANION_MICROPHONE_SENT", 200, "text" to "private fixture")
        record("COMPANION_MODEL_AUDIO_RECEIVED", 700)
        record("COMPANION_SOCKET_CLOSED", 800, "code" to 1011)
        record("COMPANION_RECONNECT", 800, "cause" to "socket_closed")
        val summary = coverage.summary()
        val stages = summary.getJSONObject("observedStages")
        assertEquals("SIGHT_COMPANION", summary.getString("initialCaptureMode"))
        assertEquals(1011, summary.getInt("lastSocketCloseCode"))
        assertEquals(1, summary.getJSONObject("eventsByReason").getInt("COMPANION_RECONNECT:socket_closed"))
        assertEquals(70L, stages.getJSONObject("COMPANION_VIDEO_STARTED").getLong("firstMsFromCaptureStart"))
        assertEquals(1, stages.getJSONObject("COMPANION_MODEL_AUDIO_RECEIVED").getInt("count"))
        assertEquals(0, stages.getJSONObject("COMPANION_AUDIO_OUTPUT_WRITTEN").getInt("count"))
        assertFalse(summary.toString().contains("private fixture"))
    }
}
