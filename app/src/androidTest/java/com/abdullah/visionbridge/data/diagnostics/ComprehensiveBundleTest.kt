package com.abdullah.visionbridge.data.diagnostics

import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.abdullah.visionbridge.capture.CaptureRuntime
import com.abdullah.visionbridge.data.gemini.GeminiLiveTransport
import com.abdullah.visionbridge.data.speech.LivePcmAudioPlayer
import com.abdullah.visionbridge.data.vision.TextGroundingGate
import com.abdullah.visionbridge.domain.model.AnalysisMode
import com.abdullah.visionbridge.domain.model.AppSettings
import com.abdullah.visionbridge.domain.repository.ApiKeyStore
import kotlinx.coroutines.*
import okhttp3.*
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.math.PI
import kotlin.math.sin

/** A scripted field test, exported and opened again: is what happened really in the file? */
@RunWith(AndroidJUnit4::class)
class ComprehensiveBundleTest {
    private class Wire(val req: Request, val listener: WebSocketListener) : WebSocket {
        override fun request() = req
        override fun queueSize() = 0L
        override fun send(text: String) = true
        override fun send(bytes: ByteString) = true
        override fun close(code: Int, reason: String?) = true
        override fun cancel() = Unit
        fun message(text: String) = listener.onMessage(this, text.encodeUtf8())
    }

    private val keys = object : ApiKeyStore {
        override suspend fun get() = SECRET
        override suspend fun hasKey() = true
        override suspend fun save(apiKey: String) = Unit
        override suspend fun clear() = Unit
    }

    /** Half a second of a tone, as the model sends it. */
    private fun tone(hz: Double) = ByteArray(24_000).also { pcm ->
        for (i in 0 until 12_000) {
            val sample = (sin(2 * PI * hz * i / 24_000) * 8_000).toInt()
            pcm[2 * i] = sample.toByte()
            pcm[2 * i + 1] = (sample shr 8).toByte()
        }
    }

    private fun audio(pcm: ByteArray, text: String) =
        """{"serverContent":{"outputTranscription":{"text":${JSONObject.quote(text)}},"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"${Base64.encodeToString(pcm, Base64.NO_WRAP)}"}}]}}}"""

    @Test fun everythingThatHappenedIsInTheExportedBundle() = runBlocking {
        val player = LivePcmAudioPlayer()
        val wires = LinkedBlockingQueue<Wire>()
        val live = GeminiLiveTransport(CaptureRuntime(), keys, player,
            opticalEvidence = { _, _ -> TextGroundingGate.Evidence("", 0f, 0) },
            socketFactory = WebSocket.Factory { request, listener -> Wire(request, listener).also(wires::put) })
        val settings = AppSettings(mode = AnalysisMode.SCENE_DESCRIPTION)
        val frame = Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888).apply { eraseColor(0xff447799.toInt()) }
        try {
            DiagnosticHub.clearHistory()
            DiagnosticHub.setComprehensive(true, microphone = true)
            DiagnosticHub.startSession(mapOf("test" to true))
            val setup = launch(Dispatchers.Default) { live.preconnect(settings) }
            val wire = checkNotNull(wires.poll(5, TimeUnit.SECONDS))
            wire.listener.onOpen(wire, Response.Builder().request(wire.req).protocol(Protocol.HTTP_1_1)
                .code(101).message("OK").build())
            wire.message("""{"setupComplete":{}}""")
            setup.join()
            val ticket = withTimeout(5_000) {
                var reserved = live.reserveFrame(settings)
                while (reserved == null) { delay(20); reserved = live.reserveFrame(settings) }
                reserved
            }
            assertTrue(live.submitFrame(frame, DiagnosticTrace("x", "x", System.currentTimeMillis(),
                SystemClock.elapsedRealtimeNanos()), settings, ticket))
            wire.message(audio(tone(440.0), "أمامك طاولة"))
            delay(1_200) // It is heard.
            // The fault of build 87, on purpose: an answer that arrives and is thrown away.
            live.onVisualTargetChanged(true)
            wire.message(audio(tone(880.0), "كلام مرمي"))
            wire.message("""{"serverContent":{"turnComplete":true}}""")
            DiagnosticHub.audio(DiagnosticHub.MICROPHONE_CHANNEL, ByteArray(32_000), 16_000)
            DiagnosticHub.sentImage(byteArrayOf(-1, -40, 7, 7, 7), "COMPANION")
            delay(10_500) // One heartbeat.
            DiagnosticHub.endSession("test_done")

            val exportStarted = SystemClock.elapsedRealtime()
            val bundle = DiagnosticHub.export()
            val exportMs = SystemClock.elapsedRealtime() - exportStarted
            openEverything(bundle)
            ZipFile(bundle).use { zip -> verify(zip) }
            assertTrue("export took $exportMs ms", exportMs < 60_000)
            val compact = DiagnosticExportParts.compact(bundle, checkNotNull(bundle.parentFile))
            assertTrue(compact.length() < 30_000_000L)
            openEverything(compact)
            DiagnosticExportParts.split(bundle, File(bundle.parentFile, "parts"), limit = bundle.length() / 2).forEach(::openEverything)
        } finally {
            live.stop()
            player.close()
            frame.recycle()
            DiagnosticHub.setComprehensive(false, microphone = false)
            DiagnosticHub.clearHistory()
        }
    }

    /** Reads every entry to its end; a damaged one throws or fails its checksum. */
    private fun openEverything(file: File) = ZipFile(file).use { zip ->
        zip.entries().toList().forEach { entry ->
            val crc = java.util.zip.CRC32()
            try { zip.getInputStream(entry).use { crc.update(it.readBytes()) } }
            catch (damaged: java.io.IOException) { throw AssertionError("${file.name}: ${entry.name} cannot be opened", damaged) }
            assertEquals("${file.name}: ${entry.name}", entry.crc, crc.value)
        }
    }

    private fun verify(zip: ZipFile) {
        val names = zip.entries().toList().map { it.name }
        fun text(name: String) = zip.getInputStream(zip.getEntry(name)).readBytes().decodeToString()
        val events = names.filter { it.endsWith("events.jsonl") }
            .flatMap { text(it).trim().lines() }.map(::JSONObject)
        fun of(type: String) = events.filter { it.optString("type") == type }

        // Sound: received, heard and microphone, each converted for sending and still playable.
        for (channel in listOf("description-voice", "heard-live", DiagnosticHub.MICROPHONE_CHANNEL)) {
            assertTrue("$channel in $names", names.any { "audio-$channel-" in it && it.endsWith(".m4a") })
        }
        // Both answers were received (1 s); only the first was heard (0.5 s).
        fun seconds(channel: String) = names.filter { "audio-$channel-" in it }.sumOf { duration(zip, it) }
        assertEquals(1.0, seconds("description-voice"), 0.25)
        assertEquals(0.5, seconds("heard-live"), 0.2)

        // The ledger says which words were played and which were thrown away.
        val ledger = of("LIVE_WIRE")
        assertTrue("$ledger", ledger.any { it.optString("disposition") == "accepted" && "طاولة" in it.optString("text") })
        assertTrue("$ledger", ledger.any { it.optString("disposition").startsWith("dropped") && "مرمي" in it.optString("text") })

        // Images: the companion's bytes unchanged, and the description's own image.
        val companion = names.single { "/sent-" in it && it.endsWith("companion.jpg") }
        assertArrayEquals(byteArrayOf(-1, -40, 7, 7, 7), zip.getInputStream(zip.getEntry(companion)).readBytes())
        assertTrue("$names", names.any { "/sent-" in it && it.endsWith("scene_description.jpg") })

        // The phone around the app, and the system's own log of it.
        val beat = of("PROCESS_HEARTBEAT").last()
        listOf("batteryPercent", "network", "mediaVolume", "availableMemoryMb", "screenOn").forEach {
            assertTrue("$it in $beat", beat.has(it))
        }
        assertTrue("$names", names.any { it.startsWith("logcat/") })

        // The bundle is honest about what it holds, and holds no key.
        val manifest = JSONObject(text("export_manifest.json"))
        assertTrue(manifest.getBoolean("includesMicrophoneAudio"))
        assertTrue(manifest.getBoolean("companionDiagnosticsContainAudioOrTranscripts"))
        assertTrue(text("EVIDENCE_INTEGRITY.json"), manifest.getBoolean("evidenceIntegrityValid"))
        names.filter { it.endsWith(".jsonl") || it.endsWith(".json") || it.startsWith("logcat/") }
            .forEach { assertFalse(it, SECRET in text(it)) }

        // Times are when things happened, in order, not when the disk got to them.
        val times = ledger.map { it.getLong("elapsedRealtimeNanos") }
        assertEquals(times.sorted(), times)
    }

    private fun duration(zip: ZipFile, name: String): Double {
        val file = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "probe.m4a")
        zip.getInputStream(zip.getEntry(name)).use { input -> file.outputStream().use { input.copyTo(it) } }
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.path)
            extractor.getTrackFormat(0).getLong(MediaFormat.KEY_DURATION) / 1_000_000.0
        } finally {
            extractor.release()
            file.delete()
        }
    }

    private companion object { const val SECRET = "never-in-a-bundle" }
}
