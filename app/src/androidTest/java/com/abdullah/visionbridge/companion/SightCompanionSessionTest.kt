package com.abdullah.visionbridge.companion

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.abdullah.visionbridge.capture.BitmapFrames
import com.abdullah.visionbridge.capture.SharedCameraViewport
import com.abdullah.visionbridge.domain.model.AppSettings
import com.abdullah.visionbridge.capture.vision.EsightShareLayout
import com.abdullah.visionbridge.domain.repository.ApiKeyStore
import okhttp3.*
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class SightCompanionSessionTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private class Mic : DuplexAudio {
        var interruptions = 0
        var packets = 0
        var closed = false
        @Volatile var pending = 0L
        override fun pendingMs() = pending
        override fun start() { closed = false }
        override fun close() { closed = true }
        override fun interrupt() { interruptions++ }
        override fun offer(bytes: ByteArray): Boolean { packets++; return true }
    }

    private class Wire(private val req: Request, val listener: WebSocketListener) : WebSocket {
        val sent = mutableListOf<JSONObject>()
        var cancelled = false
        var queuedBytes = 0L
        override fun request() = req
        override fun queueSize() = queuedBytes
        override fun send(text: String): Boolean { sent.add(JSONObject(text)); return true }
        override fun send(bytes: ByteString) = send(bytes.utf8())
        override fun close(code: Int, reason: String?) = true
        override fun cancel() { cancelled = true }
        fun start() {
            listener.onOpen(this, Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                .code(101).message("Switching Protocols").build())
            message("""{"setupComplete":{}}""")
        }
        fun message(json: String) { listener.onMessage(this, json.encodeUtf8()) }
    }

    private val keys = object : ApiKeyStore {
        override suspend fun get() = "synthetic-test-value"
        override suspend fun hasKey() = true
        override suspend fun clear() = Unit
        override suspend fun save(apiKey: String) = Unit
    }

    /** 120 ms of something loud enough to be a voice. */
    private fun talk(input: (ByteArray) -> Unit) = repeat(3) { input(loud()) }
    private fun loud() = ByteArray(1280) { i -> if (i % 2 == 1) (if (i % 4 == 1) 12 else -12).toByte() else 0 }

    @Test fun onlySpeechIsSentAndAQuestionCutByALostConnectionIsHeardByTheNextOne() {
        CompanionAutopilot.shared.clear()
        val wires = LinkedBlockingQueue<Wire>()
        lateinit var input: (ByteArray) -> Unit
        val session = SightCompanion(context, keys, {}, { error(it) },
            socketFactory = WebSocket.Factory { r, l -> Wire(r, l).also(wires::add) },
            audioFactory = { _, send, _ -> input = send; Mic() })
        val frame = Bitmap.createBitmap(220, 120, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.BLUE) }
        fun Wire.sounds() = sent.toList().count { it.optJSONObject("realtimeInput")?.has("audio") == true }
        fun Wire.ends() = sent.toList().count { it.optJSONObject("realtimeInput")?.optBoolean("audioStreamEnd") == true }
        try {
            session.start()
            val first = requireNotNull(wires.poll(5, TimeUnit.SECONDS)).also { it.start() }
            assertFalse(first.sent.first().getJSONObject("setup").has("sessionResumption"))
            session.frame(frame, SystemClock.elapsedRealtime())
            repeat(20) { input(ByteArray(1280)) }
            assertEquals("silence stays on the phone", 0, first.sounds())
            talk(input)
            assertTrue("the moment before the voice goes too", first.sounds() > 3)
            val spoken = first.sounds()
            val until = SystemClock.elapsedRealtime() + 6_000
            while (first.ends() == 0 && SystemClock.elapsedRealtime() < until) { input(ByteArray(1280)); SystemClock.sleep(40) }
            assertEquals("the end of the question is told", 1, first.ends())
            assertTrue("and its silence is not", first.sounds() - spoken < 25)

            first.listener.onFailure(first, java.io.IOException("gone"), null)
            val second = requireNotNull(wires.poll(5, TimeUnit.SECONDS)).also { it.start() }
            assertEquals("not before there is a picture to answer from", 0, second.sounds())
            session.frame(frame, SystemClock.elapsedRealtime())
            assertEquals("a picture is seen a moment after it is sent", 0, second.sounds())
            val heardBy = SystemClock.elapsedRealtime() + 4_000
            while (second.ends() == 0 && SystemClock.elapsedRealtime() < heardBy) SystemClock.sleep(40)
            assertTrue(second.sounds() >= spoken)
            assertEquals(1, second.ends())
            // Answered: a third connection is not asked the same thing again.
            second.message("""{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AAAAAA=="}}]}}}""")
            second.message("""{"serverContent":{"turnComplete":true}}""")
            second.listener.onFailure(second, java.io.IOException("gone"), null)
            val third = requireNotNull(wires.poll(6, TimeUnit.SECONDS)).also { it.start() }
            session.frame(frame, SystemClock.elapsedRealtime())
            assertEquals(0, third.sounds())
        } finally { session.close(); frame.recycle(); CompanionAutopilot.shared.clear() }
    }

    @Test fun fullDuplexHandoverMemoryInterruptionAndStop() {
        val wires = LinkedBlockingQueue<Wire>()
        val mic = Mic()
        lateinit var input: (ByteArray) -> Unit
        fun wire() = requireNotNull(wires.poll(5, TimeUnit.SECONDS))
        val session = SightCompanion(context, keys, {}, { error(it) },
            socketFactory = WebSocket.Factory { r,l -> Wire(r,l).also(wires::add) },
            audioFactory = { _, send, _ -> input = send; mic }, previousModels = { true })
        val frame = Bitmap.createBitmap(220, 120, Bitmap.Config.ARGB_8888).apply { eraseColor(0xffbd8032.toInt()) }
        val audio = """{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AAAAAA=="}}]}}}"""
        try {
            session.start()
            val first = wire().also { it.start() }
            assertEquals("synthetic-test-value", first.request().header("x-goog-api-key"))
            val config = first.sent.first().getJSONObject("setup")
            assertTrue(config.getJSONObject("proactivity").getBoolean("proactiveVideo"))
            val vad = config.getJSONObject("realtimeInputConfig").getJSONObject("automaticActivityDetection")
            assertTrue(vad.getInt("silenceDurationMs") >= 2000)
            assertEquals("START_SENSITIVITY_LOW", vad.getString("startOfSpeechSensitivity"))
            assertFalse(first.request().url.toString().contains("synthetic"))
            session.frame(frame, SystemClock.elapsedRealtime())
            input(ByteArray(1280))
            assertTrue(first.sent.any { it.optJSONObject("realtimeInput")?.has("video") == true })
            assertTrue(first.sent.any { it.optJSONObject("realtimeInput")?.has("audio") == true })
            first.message(audio)
            assertEquals(1, mic.packets)
            val before = mic.interruptions
            first.message("""{"serverContent":{"interrupted":true}}""")
            assertTrue(mic.interruptions > before)
            first.message("""{"toolCall":{"functionCalls":[{"id":"n1","name":"note_observation","args":{"observation":"remote by sofa"}}]}}""")
            first.message("""{"toolCall":{"functionCalls":[{"id":"r1","name":"recall_observations","args":{}}]}}""")
            assertTrue(first.sent.last().getJSONObject("toolResponse").toString().contains("remote by sofa"))
            first.message("""{"sessionResumptionUpdate":{"resumable":true,"newHandle":"test-handle"}}""")
            first.message("""{"goAway":{"timeLeft":"2s"}}""")
            val resumed = wire().also { it.start() }
            assertEquals("test-handle", resumed.sent.first().getJSONObject("setup").getJSONObject("sessionResumption").getString("handle"))
            first.message(audio)
            assertEquals("late audio from retired socket", 1, mic.packets)
            resumed.message(audio)
            // A resumed reply goes on being heard on the new socket; nothing waits for a tool call.
            assertEquals(2, mic.packets)
            session.frame(frame, SystemClock.elapsedRealtime())
            // A picture that goes missing keeps the conversation open: no new socket.
            session.noImage()
            assertNull(wires.poll(1500, TimeUnit.MILLISECONDS))
            resumed.message(audio)
            assertEquals(3, mic.packets)
            // A replaced socket resumes the same conversation; the retired one is never heard again.
            resumed.message("""{"goAway":{"timeLeft":"1s"}}""")
            val fresh = wire().also { it.start() }
            assertEquals("test-handle", fresh.sent.first().getJSONObject("setup").getJSONObject("sessionResumption").getString("handle"))
            resumed.message(audio)
            assertEquals(3, mic.packets)
            fresh.message(audio)
            assertEquals(4, mic.packets)
            session.close()
            fresh.message(audio)
            assertTrue(mic.closed && fresh.cancelled)
            assertEquals(4, mic.packets)
        } finally { session.close(); frame.recycle() }
    }

    @Test fun findsTheDrinkFromTheRestaurantAfterTheCameraMovesAndTheSocketIsReplaced() {
        val wires = LinkedBlockingQueue<Wire>()
        val session = SightCompanion(context, keys, {}, { error(it) },
            socketFactory = WebSocket.Factory { r, l -> Wire(r, l).also(wires::add) },
            audioFactory = { _, _, _ -> Mic() })
        val frame = Bitmap.createBitmap(220, 120, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.BLUE)
        }
        fun connect() = requireNotNull(wires.poll(5, TimeUnit.SECONDS)).also { it.start() }
        fun recall(wire: Wire) = wire.sent.last().getJSONObject("toolResponse")
            .getJSONArray("functionResponses").getJSONObject(0).getJSONObject("response")
        try {
            session.start()
            val before = connect()
            session.frame(frame, SystemClock.elapsedRealtime())
            before.message("""{"toolCall":{"functionCalls":[{"id":"seen","name":"note_observation",
                "args":{"item":"بيبسي مشروب غازي","place":"المطعم","observation":"بجوار صندوق المحاسب"}}]}}""")
            assertTrue(recall(before).getBoolean("accepted"))
            before.message("""{"goAway":{"timeLeft":"1s"}}""")
            val after = connect()
            after.message("""{"toolCall":{"functionCalls":[{"id":"find","name":"recall_observations",
                "args":{"query":"المشروب","place":"مطعم"}}]}}""")
            assertTrue(recall(after).getBoolean("historicalOnly"))
            assertTrue(recall(after).getString("history").contains("بجوار صندوق المحاسب"))
            after.message("""{"toolCall":{"functionCalls":[{"id":"forget","name":"preference",
                "args":{"name":"forget","value":"all"}}]}}""")
            val cleared = connect()
            cleared.message("""{"toolCall":{"functionCalls":[{"id":"again","name":"recall_observations",
                "args":{"query":"المشروب","place":"مطعم"}}]}}""")
            assertEquals("", recall(cleared).getString("history"))
        } finally { session.close(); frame.recycle() }
    }

    @Test fun briefDarkFrameAndTemporaryUploadBacklogKeepTheLiveConversationOpen() {
        val wires = LinkedBlockingQueue<Wire>()
        val mic = Mic()
        lateinit var input: (ByteArray) -> Unit
        val session = SightCompanion(context, keys, {}, { error(it) },
            socketFactory = WebSocket.Factory { r, l -> Wire(r, l).also(wires::add) },
            audioFactory = { _, send, _ -> input = send; mic })
        val bright = Bitmap.createBitmap(200, 140, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.GREEN)
        }
        val dark = Bitmap.createBitmap(200, 140, Bitmap.Config.ARGB_8888)
        try {
            session.start()
            val wire = requireNotNull(wires.poll(5, TimeUnit.SECONDS)).also { it.start() }
            session.frame(bright, SystemClock.elapsedRealtime())
            val interruptions = mic.interruptions
            session.frame(dark, SystemClock.elapsedRealtime())
            wire.queuedBytes = 200_000
            talk(input)
            session.frame(bright, SystemClock.elapsedRealtime())
            assertFalse(wire.cancelled)
            assertEquals(interruptions, mic.interruptions)
            assertTrue(wires.isEmpty())
            wire.queuedBytes = 0
            talk(input)
            assertTrue(wire.sent.last().getJSONObject("realtimeInput").has("audio"))
        } finally { session.close(); bright.recycle(); dark.recycle() }
    }

    @Test fun fallbackCompletesHistoryBeforeSendingTheFirstCameraViewAndMicrophoneAudio() {
        val wires = LinkedBlockingQueue<Wire>()
        lateinit var input: (ByteArray) -> Unit
        val session = SightCompanion(context, keys, {}, { error(it) },
            socketFactory = WebSocket.Factory { req, listener -> Wire(req, listener).also(wires::add) },
            audioFactory = { _, send, _ -> input = send; Mic() }, previousModels = { true })
        val frame = Bitmap.createBitmap(200, 140, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.GREEN)
        }
        try {
            session.start()
            val primary = requireNotNull(wires.poll(5, TimeUnit.SECONDS))
            primary.listener.onClosing(primary, 1008, "Unsupported model")
            val fallback = requireNotNull(wires.poll(5, TimeUnit.SECONDS)).also { it.start() }
            val setup = fallback.sent.first().getJSONObject("setup")
            assertTrue(setup.getJSONObject("historyConfig").getBoolean("initialHistoryInClientContent"))
            assertTrue(fallback.sent[1].getJSONObject("clientContent").getBoolean("turnComplete"))
            session.frame(frame, SystemClock.elapsedRealtime())
            val parts = fallback.sent.last().getJSONObject("clientContent")
                .getJSONArray("turns").getJSONObject(0).getJSONArray("parts")
            assertTrue((0 until parts.length()).any { parts.getJSONObject(it).has("inlineData") })
            input(ByteArray(1280))
            assertTrue(fallback.sent.last().getJSONObject("realtimeInput").has("audio"))
        } finally { session.close(); frame.recycle() }
    }

    @Test fun theNewestModelIsNeverExchangedAndItsSetupIsCorrectedInstead() {
        val wires = LinkedBlockingQueue<Wire>()
        val said = java.util.concurrent.CopyOnWriteArrayList<String>()
        val previous = java.util.concurrent.atomic.AtomicBoolean(false)
        val session = SightCompanion(context, keys, {}, { error(it) },
            socketFactory = WebSocket.Factory { r, l -> Wire(r, l).also(wires::add) },
            audioFactory = { _, _, _ -> Mic() }, previousModels = previous::get, announce = { said.add(it) })
        fun next() = requireNotNull(wires.poll(10, TimeUnit.SECONDS))
        fun Wire.open() = listener.onOpen(this, Response.Builder().request(request()).protocol(Protocol.HTTP_1_1)
            .code(101).message("Switching Protocols").build())
        fun Wire.setup() = sent.first().getJSONObject("setup")
        try {
            session.start()
            val first = next().also { it.open() }
            assertEquals("models/gemini-live-1", first.setup().getString("model"))
            assertTrue(first.setup().has("contextWindowCompression"))
            first.listener.onClosing(first, 1007, "context_window_compression is not supported by this model")
            val second = next().also { it.start() }
            assertEquals("models/gemini-live-1", second.setup().getString("model"))
            assertFalse(second.setup().has("contextWindowCompression"))
            assertTrue(said.isEmpty())

            // A question whose turn ends without a word is asked about once, on the same session.
            second.message("""{"serverContent":{"inputTranscription":{"text":"كم السعر؟"}}}""")
            second.message("""{"serverContent":{"turnComplete":true,"interactionStatus":"IDLE"}}""")
            val until = SystemClock.elapsedRealtime() + 5_000
            while (SystemClock.elapsedRealtime() < until && second.sent.toList().none { it.toString().contains("ended without a word") }) Thread.sleep(50)
            assertEquals(1, second.sent.toList().count { it.toString().contains("ended without a word") })

            // A service that keeps failing is said aloud, and is still the same model.
            var failing = second
            repeat(3) {
                failing.listener.onClosing(failing, 1011, "Internal error encountered.")
                failing = next().also { wire -> wire.start() }
                assertEquals("models/gemini-live-1", failing.setup().getString("model"))
            }
            assertEquals(1, said.size)

            // Only the user's own switch changes the model.
            previous.set(true)
            session.modelsChanged()
            val third = next().also { it.start() }
            assertEquals("models/gemini-4-live", third.setup().getString("model"))
        } finally { session.close() }
    }

    @Test fun aNewViewNeitherMutesTheAnswerNorReopensTheConversation() {
        val wires = LinkedBlockingQueue<Wire>()
        val mic = Mic()
        lateinit var input: (ByteArray) -> Unit
        val session = SightCompanion(context, keys, {}, { error(it) },
            socketFactory = WebSocket.Factory { r, l -> Wire(r, l).also(wires::add) },
            audioFactory = { _, send, _ -> input = send; mic })
        val first = Bitmap.createBitmap(220, 120, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.RED) }
        val second = Bitmap.createBitmap(220, 120, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.BLUE) }
        val audio = """{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AAAAAA=="}}]}}}"""
        try {
            session.start()
            val wire = requireNotNull(wires.poll(5, TimeUnit.SECONDS)).also { it.start() }
            session.frame(first, SystemClock.elapsedRealtime())
            wire.message(audio)
            assertEquals(1, mic.packets)
            val initialInterruptions = mic.interruptions
            SystemClock.sleep(1050) // The provider accepts at most one image per second.
            session.frame(second, SystemClock.elapsedRealtime())
            session.frame(second, SystemClock.elapsedRealtime())
            // The answer goes on being heard: no mute, no acknowledgement to wait for.
            assertEquals(initialInterruptions, mic.interruptions)
            wire.message(audio)
            assertEquals(2, mic.packets)
            // The new view simply streams on the same connection.
            assertTrue(wire.sent.any { it.optJSONObject("realtimeInput")?.has("video") == true })
            talk(input)
            assertTrue(wire.sent.last().getJSONObject("realtimeInput").has("audio"))
            assertFalse(wire.cancelled)
            assertTrue(wires.isEmpty())
        } finally {
            session.close()
            first.recycle()
            second.recycle()
        }
    }

    /** What the user asked before the connection went is answered after it, and the sentence being heard goes on. */
    @Test fun aQuestionLostWithTheConnectionIsAskedAgainAndTheTaskIsCarriedOver() {
        CompanionAutopilot.shared.clear()
        val wires = LinkedBlockingQueue<Wire>()
        val mic = Mic()
        val session = SightCompanion(context, keys, {}, { error(it) },
            socketFactory = WebSocket.Factory { r, l -> Wire(r, l).also(wires::add) }, audioFactory = { _, _, _ -> mic })
        val frame = Bitmap.createBitmap(220, 120, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.BLUE) }
        try {
            session.start()
            val first = requireNotNull(wires.poll(5, TimeUnit.SECONDS)).also { it.start() }
            assertTrue(first.sent.first().toString().contains("track_task"))
            session.frame(frame, SystemClock.elapsedRealtime())
            first.message("""{"toolCall":{"functionCalls":[{"id":"a","name":"set_activity","args":{"activity":"shopping","place":"بنده"}}]}}""")
            assertTrue(first.sent.last().toString().contains("howToBehave"))
            first.message("""{"toolCall":{"functionCalls":[{"id":"b","name":"track_task","args":{"goal":"مقاضي","remaining":"حليب، خبز","done":""}}]}}""")
            first.message("""{"serverContent":{"inputTranscription":{"text":"وين الحليب"}}}""")
            val interruptions = mic.interruptions
            first.listener.onFailure(first, java.io.IOException("gone"), null)
            assertEquals("speech already received is not cut", interruptions, mic.interruptions)
            val second = requireNotNull(wires.poll(5, TimeUnit.SECONDS)).also { it.start() }
            val instruction = second.sent.first().getJSONObject("setup").getJSONObject("systemInstruction").toString()
            assertTrue(instruction.contains("activity=shopping") && instruction.contains("حليب، خبز"))
            session.frame(frame, SystemClock.elapsedRealtime())
            val askedBy = SystemClock.elapsedRealtime() + 4_000
            while (second.sent.toList().none { it.has("clientContent") } && SystemClock.elapsedRealtime() < askedBy) SystemClock.sleep(40)
            val again = second.sent.toList().last { it.has("clientContent") }.getJSONObject("clientContent")
            assertTrue(again.getBoolean("turnComplete") && again.toString().contains("وين الحليب"))
        } finally { session.close(); frame.recycle(); CompanionAutopilot.shared.clear() }
    }

    @Test fun aServiceMoveWaitsForTheEndOfTheSentence() {
        val wires = LinkedBlockingQueue<Wire>()
        val mic = Mic()
        val session = SightCompanion(context, keys, {}, { error(it) },
            socketFactory = WebSocket.Factory { r, l -> Wire(r, l).also(wires::add) }, audioFactory = { _, _, _ -> mic })
        try {
            session.start()
            val first = requireNotNull(wires.poll(5, TimeUnit.SECONDS)).also { it.start() }
            mic.pending = 4_000
            first.message("""{"goAway":{"timeLeft":"50s"}}""")
            assertNull(wires.poll(1_500, TimeUnit.MILLISECONDS))
            assertFalse(first.cancelled)
            mic.pending = 0
            requireNotNull(wires.poll(5, TimeUnit.SECONDS)).start()
            assertTrue(first.cancelled)
        } finally { session.close() }
    }

    @Test fun visualPreferencesRememberHowToDescribeThingsAndCanBeErased() {
        val store = context.getSharedPreferences("synthetic_companion_preferences", Context.MODE_PRIVATE)
        val prefs = CompanionPreferences(store)
        try {
            assertTrue(prefs.set("visual_cues", "high_contrast"))
            assertFalse(prefs.set("visual_cues", "unstructured personal information"))
            assertTrue(CompanionPreferences(store).summary().contains("visual_cues=high_contrast"))
            prefs.clear()
            assertTrue(CompanionPreferences(store).summary().isEmpty())
        } finally { prefs.clear() }
    }

    @Test fun cameraOccupiesTheFullOutputWhileOverlappingControlsAreMasked() {
        val source = Bitmap.createBitmap(1356,610,Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(source)
        val paint = android.graphics.Paint()
        fun rect(x: Int, y: Int, r: Int, b: Int, color: Int) {
            paint.color = color
            canvas.drawRect(x.toFloat(),y.toFloat(),r.toFloat(),b.toFloat(),paint)
        }
        val scene=0xff5588aa.toInt()
        rect(69,76,1034,534,scene)
        val yellow=0xffffff44.toInt()
        rect(1140,140,1240,190,yellow); rect(1230,260,1290,475,yellow)
        rect(1140,515,1240,555,yellow); rect(1100,268,1140,307,yellow)
        rect(107,40,171,99,0xffff2211.toInt())
        rect(137,24,281,31,0xff55aa22.toInt()); rect(137,95,281,103,0xff55aa22.toInt())
        val layout=requireNotNull(EsightShareLayout.detect(BitmapFrames.aspectPlane(source,320),1356,610))
        val viewport = SharedCameraViewport()
        val out = requireNotNull(viewport.select(source, AppSettings())).crop(source)
        val camera = Bitmap.createBitmap(380, 240, Bitmap.Config.ARGB_8888).apply { eraseColor(scene) }
        assertNull(viewport.select(camera, AppSettings()))
        viewport.reset()
        val selected = requireNotNull(viewport.select(camera, AppSettings())).crop(camera)
        assertEquals(scene, selected.getPixel(selected.width / 2, selected.height / 2))
        if (selected !== camera) selected.recycle()
        camera.recycle()
        try {
            assertTrue(layout.closeVisible && layout.closeFocused)
            // The glasses send 16 by 9; their app draws it wider.
            fun across(x: Int) = (x - 69) * 814 / 965
            assertEquals(814,out.width); assertEquals(458,out.height)
            assertEquals(scene,out.getPixel(0,200)); assertEquals(scene,out.getPixel(813,457))
            assertEquals(android.graphics.Color.BLACK,out.getPixel(across(140),88-76))
            assertEquals(android.graphics.Color.BLACK,out.getPixel(across(240),98-76))
            assertEquals(scene,out.getPixel(across(240),87-76))
        } finally { out.recycle(); source.recycle() }
    }

    /** The companion asks for the print: it comes enlarged, before the answer, with the device's own lines beside it. */
    @Test fun readTextExactlyAnswersWithTheDeviceReadersLines() {
        val wires = LinkedBlockingQueue<Wire>()
        val session = SightCompanion(context, keys, {}, { error(it) },
            socketFactory = WebSocket.Factory { r, l -> Wire(r, l).also(wires::add) },
            audioFactory = { _, _, _ -> Mic() },
            readText = { image -> assertTrue(image.width > 0); listOf("NIVEA", "Creme 150 ml") },
            locateText = { listOf(com.abdullah.visionbridge.data.paddleocr.TextBox(80, 40, 140, 60, .9f)) })
        val frame = Bitmap.createBitmap(220, 120, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.BLUE) }
        try {
            session.start()
            val wire = requireNotNull(wires.poll(5, TimeUnit.SECONDS)).also { it.start() }
            val setup = wire.sent.first().getJSONObject("setup").toString()
            assertTrue(setup.contains("read_text_exactly"))
            session.frame(frame, SystemClock.elapsedRealtime())
            val pictures = { wire.sent.toList().count { it.optJSONObject("realtimeInput")?.has("video") == true } }
            val before = pictures()
            wire.message("""{"toolCall":{"functionCalls":[{"id":"t1","name":"read_text_exactly","args":{}}]}}""")
            val deadline = SystemClock.elapsedRealtime() + 5_000
            var response: JSONObject? = null
            while (response == null && SystemClock.elapsedRealtime() < deadline) {
                response = runCatching { wire.sent.toList() }.getOrDefault(emptyList()).lastOrNull { it.has("toolResponse") }
                    ?.getJSONObject("toolResponse")?.getJSONArray("functionResponses")?.getJSONObject(0)
                if (response == null) Thread.sleep(20)
            }
            val answer = requireNotNull(response).getJSONObject("response")
            assertEquals("read_text_exactly", response.getString("name"))
            assertEquals("NIVEA", answer.getJSONArray("linesReadByThePhone").getString(0))
            assertEquals("Creme 150 ml", answer.getJSONArray("linesReadByThePhone").getString(1))
            assertEquals("the print is sent before the model is told to read it", before + 1, pictures())
            assertTrue(answer.getString("howToUse").contains("enlarged"))
        } finally { session.close(); frame.recycle() }
    }
}
