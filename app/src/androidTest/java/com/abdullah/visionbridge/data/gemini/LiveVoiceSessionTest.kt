package com.abdullah.visionbridge.data.gemini

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.abdullah.visionbridge.capture.CaptureRuntime
import com.abdullah.visionbridge.capture.SharedCameraViewport
import com.abdullah.visionbridge.data.diagnostics.DiagnosticTrace
import com.abdullah.visionbridge.data.speech.LiveAudioOutput
import com.abdullah.visionbridge.data.speech.ReadingPlayout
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class LiveVoiceSessionTest {
    private class Output : LiveAudioOutput {
        var epoch = 0L
        val packets = mutableListOf<ByteArray>()
        private val active = mutableMapOf<String, ReadingPlayout>()
        override fun currentEpoch() = epoch
        override fun interrupt(reason: String) { epoch++; packets.clear(); active.clear() }
        override fun pendingMs() = 0L
        override fun enqueue(packetEpoch: Long, bytes: ByteArray, sampleRateHz: Int) {
            if (packetEpoch == epoch) packets += bytes
        }
        override fun enqueueReading(
            packetEpoch: Long, bytes: ByteArray, sampleRateHz: Int, reading: ReadingPlayout,
        ): Boolean {
            if (packetEpoch != epoch) return false
            active[reading.id] = reading
            enqueue(packetEpoch, bytes, sampleRateHz)
            return true
        }
        override fun finishReading(packetEpoch: Long, cueId: String, generatedFully: Boolean) {
            if (packetEpoch == epoch) active.remove(cueId)?.finished?.invoke(generatedFully)
        }
    }
    private class Wire(val req: Request, val listener: WebSocketListener) : WebSocket {
        val sent = CopyOnWriteArrayList<JSONObject>()
        override fun request() = req
        override fun queueSize() = 0L
        override fun send(text: String): Boolean { sent.add(JSONObject(text)); return true }
        override fun send(bytes: ByteString) = send(bytes.utf8())
        override fun close(code: Int, reason: String?) = true
        override fun cancel() = Unit
        fun message(text: String) = listener.onMessage(this, text.encodeUtf8())
        fun ready() {
            listener.onOpen(this, Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                .code(101).message("OK").build())
            message("""{"setupComplete":{}}""")
        }
    }
    private val keys = object : ApiKeyStore {
        override suspend fun get() = "test-session"
        override suspend fun hasKey() = true
        override suspend fun save(apiKey: String) = Unit
        override suspend fun clear() = Unit
    }
    private val sample = ByteArray(96) { it.toByte() }
    private val pcm get() = pcmMessage(Base64.encodeToString(sample, Base64.NO_WRAP))
    private fun pcmMessage(data: String) =
        """{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"$data"}}]}}}"""
    private val done = """{"serverContent":{"turnComplete":true}}"""
    private val generated = """{"serverContent":{"generationComplete":true}}"""
    private fun words(text: String) = """{"serverContent":{"outputTranscription":{"text":${JSONObject.quote(text)}}}}"""
    private fun report() = """{"toolCall":{"functionCalls":[{"id":"fixture","name":"report_visible_text","args":{"lines":["Price 15","Free delivery"]}}]}}"""

    @Test fun onlyTheReadingCueStreamsAndLatePacketsCannotCrossToTheNextView() = runBlocking {
        val wires = LinkedBlockingQueue<Wire>()
        val audio = Output()
        val runtime = CaptureRuntime()
        val evidence = CompletableDeferred<TextGroundingGate.Evidence>()
        val firstLine = CompletableDeferred<TextGroundingGate.Evidence>()
        val live = GeminiLiveTransport(runtime, keys, audio, opticalEvidence = { image, publish ->
            assertTrue(image.width > 0 && image.height > 0)
            publish(firstLine.await())
            evidence.await()
        }, socketFactory = WebSocket.Factory { request, listener ->
            Wire(request, listener).also { wires.put(it) }
        })
        var settings = AppSettings(describeAlongsideText = true)
        val frame = Bitmap.createBitmap(320, 260, Bitmap.Config.ARGB_8888).apply { eraseColor(0xff768584.toInt()) }
        val crop = checkNotNull(SharedCameraViewport().select(frame, settings)).crop(frame)
        var id = 0
        suspend fun submit() {
            val seq = (++id).toString()
            val ticket = withTimeout(4000) {
                var reserved = live.reserveFrame(settings)
                while (reserved == null) { delay(25); reserved = live.reserveFrame(settings) }
                reserved
            }
            assertTrue(live.submitFrame(crop, DiagnosticTrace(seq, seq, System.currentTimeMillis(),
                SystemClock.elapsedRealtimeNanos()), settings, ticket))
        }
        suspend fun connect(): Wire = coroutineScope {
            val setup = launch(Dispatchers.Default) { live.preconnect(settings) }
            val wire = checkNotNull(wires.poll(4, TimeUnit.SECONDS))
            wire.ready(); setup.join(); wire
        }
        fun retire() { runtime.turnGate.invalidate { runtime.clearVisualResult() }; live.onVisualTargetChanged(true) }
        try {
            val wire = connect()
            submit()
            val parts = wire.sent.last().getJSONObject("clientContent").getJSONArray("turns")
                .getJSONObject(0).getJSONArray("parts")
            assertEquals("image/jpeg", parts.getJSONObject(0).getJSONObject("inlineData").getString("mimeType"))
            val jpeg = Base64.decode(parts.getJSONObject(0).getJSONObject("inlineData").getString("data"), Base64.DEFAULT)
            val decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
            assertTrue(decoded.width > 0); decoded.recycle()
            assertTrue(parts.getJSONObject(1).has("text"))
            wire.message(pcm); wire.message(words("Free delivery")); wire.message(report()); wire.message(done)
            assertTrue(audio.packets.isEmpty())
            assertNull(runtime.state.value.lastResult)
            val optical = TextGroundingGate.Evidence("", 0f, 1,
                listOf(TextGroundingGate.OpticalLine("Price 15", .96f)))
            firstLine.complete(optical)
            withTimeout(4000) { while (wire.sent.none { it.toString().contains("READBACK") && it.has("clientContent") }) delay(10) }
            assertEquals("Price 15", runtime.state.value.lastResult?.text)
            wire.message(pcmMessage("AAA="))
            assertTrue(audio.packets.isEmpty())
            wire.message(pcm)
            // A short phrase is held until the voice has generated all of it, then judged and played.
            assertTrue(audio.packets.isEmpty())
            wire.message(generated)
            assertEquals(1, audio.packets.size)
            assertFalse(evidence.isCompleted)
            wire.message(words("Price fifteen"))
            evidence.complete(optical)
            wire.message(done)
            assertArrayEquals(sample, audio.packets.single())

            retire(); submit()
            wire.message(report()); wire.message(done)
            withTimeout(4000) { while (runtime.state.value.lastResult == null) delay(10) }
            retire()
            wire.message(pcm); wire.message(words("Price 15")); wire.message(done)
            assertTrue(audio.packets.isEmpty())
            assertTrue(wires.isEmpty())

            live.stop(); runtime.turnGate.invalidate()
            settings = settings.copy(mode = AnalysisMode.SCENE_DESCRIPTION)
            val scene = connect()
            repeat(2) {
                submit()
                scene.message(pcm); scene.message(words("وصف")); scene.message(done)
            }
            assertEquals(2, audio.packets.size)
            assertEquals("وصف", runtime.state.value.lastResult?.text)
            assertTrue(wires.isEmpty())
        } finally { live.stop(); if (crop !== frame) crop.recycle(); frame.recycle() }
    }

    @Test fun ordinaryReadingSpeaksNewTextOnTheSameViewWithoutRestarting() = runBlocking {
        val wires = LinkedBlockingQueue<Wire>()
        val output = Output()
        val runtime = CaptureRuntime()
        val settings = AppSettings(describeAlongsideText = false)
        var captures = 0
        val live = GeminiLiveTransport(runtime, keys, output, opticalEvidence = { _, _ ->
            val rows = mutableListOf(
                TextGroundingGate.OpticalLine("قدم مكعب", .797f),
                TextGroundingGate.OpticalLine("Premium cream", .98f),
                TextGroundingGate.OpticalLine("77", .98f),
            )
            if (++captures > 1) rows += TextGroundingGate.OpticalLine("For dry skin", .98f)
            TextGroundingGate.Evidence("", 0f, rows.size, rows)
        }, socketFactory = WebSocket.Factory { r, l -> Wire(r, l).also(wires::add) })
        val frame = Bitmap.createBitmap(320, 260, Bitmap.Config.ARGB_8888)
        try {
            val setup = launch(Dispatchers.Default) { live.preconnect(settings) }
            val wire = checkNotNull(wires.poll(4, TimeUnit.SECONDS))
            wire.ready(); setup.join()
            val ticket = checkNotNull(live.reserveFrame(settings))
            assertTrue(live.submitFrame(frame, DiagnosticTrace("direct", "direct", System.currentTimeMillis(),
                SystemClock.elapsedRealtimeNanos()), settings, ticket))
            withTimeout(4000) {
                while (wire.sent.none { it.has("clientContent") && it.toString().contains("READBACK") }) delay(10)
            }
            assertTrue(wire.sent.none { it.toString().contains("inlineData") })
            assertEquals("قدم مكعب\nPremium cream\n77", runtime.state.value.lastResult?.text)
            // One phrase carries the whole short label, and a bare number stays with the line
            // above it instead of being spoken alone in a request of its own.
            val first = wire.sent.last().toString()
            assertTrue(first.contains("قدم مكعب") && first.contains("Premium cream: 77"))
            val requests = wire.sent.count { it.has("clientContent") }
            wire.message(pcm)
            assertEquals(1, output.packets.size)
            wire.message(done)
            assertEquals(requests, wire.sent.count { it.has("clientContent") })

            // The pixels change slightly but the capture continues on the same visual generation.
            frame.eraseColor(0xff121212.toInt())
            val next = withTimeout(8500L) {
                var found = live.reserveFrame(settings)
                while (found == null) { delay(50); found = live.reserveFrame(settings) }
                found
            }
            assertTrue(live.submitFrame(frame, DiagnosticTrace("next", "next", System.currentTimeMillis(),
                SystemClock.elapsedRealtimeNanos()), settings, next))
            withTimeout(4000) {
                while (wire.sent.none { it.has("clientContent") && it.toString().contains("For dry skin") }) delay(10)
            }
            // Lines already heard on this view are not read again; only the new one is.
            assertEquals(1, wire.sent.count { it.has("clientContent") && it.toString().contains("Premium cream") })
            assertFalse(wire.sent.last().toString().contains("Premium cream"))
            wire.message(pcm); wire.message(done)
            assertEquals(2, output.packets.size)
            assertTrue(wires.isEmpty())
        } finally { live.stop(); frame.recycle() }
    }
}
