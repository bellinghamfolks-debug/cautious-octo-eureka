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

/** The cloud reading path on a real ART runtime, against a scripted socket. */
@RunWith(AndroidJUnit4::class)
class LiveVoiceSessionTest {
    private class Output : LiveAudioOutput {
        var epoch = 0L
        /** Every packet accepted for playback, across interruptions. */
        var accepted = 0
        private val active = mutableMapOf<String, ReadingPlayout>()
        private val frames = mutableMapOf<String, Int>()
        override fun currentEpoch() = epoch
        override fun interrupt(reason: String) {
            epoch++
            active.values.toList().forEach { it.finished(false) }
            active.clear()
        }
        override fun pendingMs() = 0L
        override fun enqueue(packetEpoch: Long, bytes: ByteArray, sampleRateHz: Int) {
            if (packetEpoch == epoch) accepted++
        }
        override fun enqueueReading(
            packetEpoch: Long, bytes: ByteArray, sampleRateHz: Int, reading: ReadingPlayout,
        ): Boolean {
            if (packetEpoch != epoch) return false
            active[reading.id] = reading
            frames[reading.id] = (frames[reading.id] ?: 0) + bytes.size / 2
            accepted++
            return true
        }
        override fun finishReading(packetEpoch: Long, cueId: String, generatedFully: Boolean) {
            if (packetEpoch == epoch) active.remove(cueId)?.finished?.invoke(generatedFully)
        }
        var playbackSpeed = 1f
        override fun setSpeed(rate: Float) { playbackSpeed = rate }
        /** Everything queued counts as heard, as on a device that keeps up. */
        override fun playedFrames(cueId: String): Int? = frames[cueId]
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
        fun turns() = sent.filter { it.has("clientContent") }
        fun lastInstruction(): String = turns().last().getJSONObject("clientContent").getJSONArray("turns")
            .getJSONObject(0).getJSONArray("parts").let { it.getJSONObject(it.length() - 1).getString("text") }
    }
    private val keys = object : ApiKeyStore {
        override suspend fun get() = "test-session"
        override suspend fun hasKey() = true
        override suspend fun save(apiKey: String) = Unit
        override suspend fun clear() = Unit
    }
    private val sample = ByteArray(96) { it.toByte() }
    private val pcm = """{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"${Base64.encodeToString(sample, Base64.NO_WRAP)}"}}]}}}"""
    /** One packet of [ms] of sound: a reading heard to its end is as long as its words need. */
    private fun sound(ms: Int) = pcm.replace(Base64.encodeToString(sample, Base64.NO_WRAP), Base64.encodeToString(ByteArray(ms * 48) { it.toByte() }, Base64.NO_WRAP))
    private val end = "\nهذا كل المكتوب، انتهى النص."
    private val done = """{"serverContent":{"turnComplete":true}}"""
    private val interrupted = """{"serverContent":{"interrupted":true}}"""
    private fun words(text: String) = """{"serverContent":{"outputTranscription":{"text":${JSONObject.quote(text)}}}}"""
    private val report = """{"toolCall":{"functionCalls":[{"id":"fixture","name":"report_visible_text","args":{"lines":["Dose 27 mg","Free delivery"]}}]}}"""

    private class Session(val live: GeminiLiveTransport, val runtime: CaptureRuntime, val wires: LinkedBlockingQueue<Wire>)

    private fun session(audio: Output, spots: (() -> List<com.abdullah.visionbridge.data.paddleocr.TextBox>)? = null, sure: (Bitmap) -> Float? = { null },
                        onNotice: (String) -> Unit = {}): Session {
        val wires = LinkedBlockingQueue<Wire>()
        val runtime = CaptureRuntime()
        val live = GeminiLiveTransport(runtime, keys, audio, opticalEvidence = { image, _ ->
            assertTrue(image.width > 0 && image.height > 0)
            TextGroundingGate.Evidence("", 0f, 2, listOf(
                TextGroundingGate.OpticalLine("Dose 2.7 mg", .98f, 26),
                TextGroundingGate.OpticalLine("Free delivery", .98f, 26),
            ))
        }, socketFactory = WebSocket.Factory { request, listener -> Wire(request, listener).also { wires.put(it) } },
            speakNotice = onNotice, locateText = { spots?.invoke() }, legibility = { image, _ -> sure(image) })
        return Session(live, runtime, wires)
    }

    private suspend fun Session.connect(settings: AppSettings): Wire = coroutineScope {
        val setup = launch(Dispatchers.Default) { live.preconnect(settings) }
        val wire = checkNotNull(wires.poll(4, TimeUnit.SECONDS))
        wire.ready(); setup.join(); wire
    }

    /** A page of made-up strokes, with enough in it to be known again. */
    private fun printed(seed: Long): Bitmap = Bitmap.createBitmap(960, 520, Bitmap.Config.ARGB_8888).apply {
        eraseColor(0xffe8e4d8.toInt())
        val random = java.util.SplittableRandom(seed * 7_919); val canvas = android.graphics.Canvas(this)
        val paint = android.graphics.Paint().apply { color = 0xff202020.toInt() }
        repeat(220) { val x = random.nextInt(900) + 20f; val y = random.nextInt(460) + 20f
            canvas.drawRect(x, y, x + 6 + random.nextInt(34), y + 5 + random.nextInt(24), paint) }
    }

    private var id = 0
    private suspend fun Session.submit(frame: Bitmap, settings: AppSettings, views: com.abdullah.visionbridge.capture.ClearView? = null) {
        val seq = (++id).toString()
        val ticket = withTimeout(8000) {
            var reserved = live.reserveFrame(settings)
            while (reserved == null) { delay(25); reserved = live.reserveFrame(settings) }
            reserved
        }
        assertTrue(live.submitFrame(frame, DiagnosticTrace(seq, seq, System.currentTimeMillis(),
            SystemClock.elapsedRealtimeNanos()), settings, ticket, views = views))
    }

    private fun Session.retire(interrupt: Boolean) {
        runtime.turnGate.invalidate { runtime.clearVisualResult() }
        live.onVisualTargetChanged(interrupt)
    }

    @Test fun theCloudReadsAloudDirectlyAndThePhoneChecksItsNumbers() = runBlocking {
        val audio = Output()
        val notice = CompletableDeferred<String>()
        val s = session(audio) { notice.complete(it) }
        val settings = AppSettings(mode = AnalysisMode.TEXT_READING, describeAlongsideText = false,
            liveVoice = "Kore", speechRate = 1.4f, previousModels = true)
        val frame = Bitmap.createBitmap(320, 260, Bitmap.Config.ARGB_8888).apply { eraseColor(0xff768584.toInt()) }
        val crop = checkNotNull(SharedCameraViewport().select(frame, settings)).crop(frame)
        try {
            val wire = s.connect(settings)
            val setup = wire.sent.first().getJSONObject("setup")
            assertTrue(setup.has("tools"))
            assertTrue(setup.toString().contains("reading voice"))
            // The one voice chosen in settings, and the speech rate, reach this session.
            assertEquals("Kore", setup.getJSONObject("generationConfig").getJSONObject("speechConfig")
                .getJSONObject("voiceConfig").getJSONObject("prebuiltVoiceConfig").getString("voiceName"))
            assertEquals(1.4f, audio.playbackSpeed, 0.001f)

            s.submit(crop, settings)
            val parts = wire.turns().last().getJSONObject("clientContent").getJSONArray("turns")
                .getJSONObject(0).getJSONArray("parts")
            val jpeg = Base64.decode(parts.getJSONObject(0).getJSONObject("inlineData").getString("data"), Base64.DEFAULT)
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size).also { assertTrue(it.width > 0) }.recycle()
            assertTrue(wire.lastInstruction().contains("from the beginning"))

            // The model's own voice plays as it arrives once its first words show it is reading:
            // no phrase-by-phrase readback.
            wire.message(words("Dose twenty seven milligrams. Free delivery."))
            wire.message(pcm)
            assertEquals(1, audio.accepted)
            wire.message(pcm)
            wire.message(report)
            wire.message(done)
            assertEquals(2, audio.accepted)
            assertEquals("Dose 27 mg\nFree delivery", s.runtime.state.value.lastResult?.text)
            assertTrue(wire.turns().none { it.toString().contains("READBACK") })

            // The phone saw 2.7 where the cloud said 27, on large confident print.
            val warning = withTimeout(4000) { notice.await() }
            assertTrue(warning.contains("27") && warning.contains("2.7"))

            // The page was read to its end: on the same view nothing is sent again.
            delay(3200)
            assertNull(s.live.reserveFrame(settings))

            // A new view is told what was heard, so the same page is not read twice.
            s.retire(interrupt = true)
            s.submit(crop, settings)
            assertTrue(wire.lastInstruction().contains("«نفس النص»"))
            assertTrue(wire.lastInstruction().contains("Free delivery"))

            // Late output of a retired view is never played.
            s.retire(interrupt = true)
            wire.message(pcm); wire.message(done)
            assertEquals(2, audio.accepted)
            assertTrue(s.wires.isEmpty())
        } finally { s.live.stop(); if (crop !== frame) crop.recycle(); frame.recycle() }
    }

    @Test fun aMovedCameraContinuesWhereTheUserLeftOffOnTheSameSocket() = runBlocking {
        val audio = Output()
        val s = session(audio)
        val settings = AppSettings(mode = AnalysisMode.TEXT_READING, describeAlongsideText = false)
        val frame = printed(1)
        try {
            val wire = s.connect(settings)
            s.submit(frame, settings)
            wire.message(pcm)
            // Audio waits for the opening words, which arrive with it, then plays.
            assertEquals(0, audio.accepted)
            wire.message(words("Premium cream 77 litres"))
            assertEquals(1, audio.accepted)

            // Slight movements do not cut the reading, and the next view waits for it.
            s.retire(interrupt = false)
            s.retire(interrupt = false)
            wire.message(pcm)
            assertEquals(2, audio.accepted)
            assertNull(s.live.reserveFrame(settings))

            // A strong change supersedes it in place, with where the user left off.
            s.retire(interrupt = true)
            s.submit(frame, settings)
            assertTrue(wire.lastInstruction().contains("only up to these words"))
            assertTrue(wire.lastInstruction().contains("Premium cream 77 litres"))

            // The old generation's last packets, before the server's boundary, are not played.
            wire.message(pcm)
            assertEquals(2, audio.accepted)
            wire.message(interrupted)
            // The old turn's own turnComplete follows its interruption, and does not end this one.
            wire.message(done)
            wire.message(words("Price 15$end"))
            wire.message(sound(4_000))
            assertEquals(3, audio.accepted)
            wire.message(done)
            assertTrue(s.wires.isEmpty())

            // «لا يوجد نص» is heard once until something is read again; «نفس النص» never.
            suspend fun statusTurn(reply: String) {
                s.retire(interrupt = true)
                s.submit(frame, settings)
                wire.message(words(reply)); wire.message(pcm); wire.message(done)
            }
            statusTurn("لا يوجد نص.")
            assertEquals(4, audio.accepted)
            // Nothing to continue from after an empty view.
            statusTurn("لا يوجد نص.")
            assertTrue(wire.lastInstruction().contains("from the beginning"))
            assertEquals(4, audio.accepted)
            statusTurn("نفس النص.")
            assertEquals(4, audio.accepted)

            // Describing still streams its own voice.
            s.live.stop(); s.runtime.turnGate.invalidate()
            val scene = AppSettings(mode = AnalysisMode.SCENE_DESCRIPTION)
            val sceneWire = s.connect(scene)
            s.submit(frame, scene)
            sceneWire.message(pcm); sceneWire.message(words("وصف")); sceneWire.message(done)
            assertEquals(5, audio.accepted)
            assertEquals("وصف", s.runtime.state.value.lastResult?.text)
        } finally { s.live.stop(); frame.recycle() }
    }

    @Test fun theNewestModelServesBothModesAndOneSentenceIsNotTheWholeAnswer() = runBlocking {
        val audio = Output()
        val s = session(audio)
        val settings = AppSettings(mode = AnalysisMode.SCENE_DESCRIPTION)
        val frame = Bitmap.createBitmap(320, 260, Bitmap.Config.ARGB_8888)
        try {
            val wire = s.connect(settings)
            val setup = wire.sent.first().getJSONObject("setup")
            assertEquals("models/gemini-live-1", setup.getString("model"))
            assertTrue(setup.getJSONObject("systemInstruction").toString().contains("never stay silent"))
            s.submit(frame, settings)
            wire.message(pcm); wire.message(words("باب أمامك."))
            wire.message("""{"serverContent":{"turnComplete":true,"interactionStatus":"IN_PROGRESS"}}""")
            // The rest of the same answer is still heard, and no new picture cuts in before it.
            assertNull(s.live.reserveFrame(settings))
            wire.message(pcm); wire.message(words(" وعن يمينك طاولة."))
            assertEquals(2, audio.accepted)
            assertEquals("باب أمامك. وعن يمينك طاولة.", s.runtime.state.value.lastResult?.text)
            wire.message("""{"serverContent":{"turnComplete":true,"interactionStatus":"IDLE"}}""")
            s.submit(frame, settings)
            assertTrue(s.wires.isEmpty())

            // The previous models come back only through the setting.
            s.live.stop(); s.runtime.turnGate.invalidate()
            val previous = s.connect(settings.copy(previousModels = true))
            assertEquals("models/gemini-3.8-live", previous.sent.first().getJSONObject("setup").getString("model"))
        } finally { s.live.stop(); frame.recycle() }
    }

    @Test fun aModelThatWillNotServeIsSaidAloudAndNeverReplacedInSecret() = runBlocking {
        val said = CopyOnWriteArrayList<String>()
        val s = session(Output()) { said.add(it) }
        val settings = AppSettings(mode = AnalysisMode.TEXT_READING)
        try {
            val setup = launch(Dispatchers.Default) { s.live.preconnect(settings) }
            val wire = checkNotNull(s.wires.poll(4, TimeUnit.SECONDS))
            wire.listener.onClosing(wire, 1008, "models/gemini-live-1 is not found for API version v1beta")
            setup.join()
            assertEquals(listOf(LatestModelHealth.MODEL_NOTICE), said.toList())
            val again = launch(Dispatchers.Default) { delay(3100); s.live.preconnect(settings) }
            val retry = checkNotNull(s.wires.poll(8, TimeUnit.SECONDS))
            retry.ready(); again.join()
            assertEquals("models/gemini-live-1", retry.sent.first().getJSONObject("setup").getString("model"))
        } finally { s.live.stop() }
    }

    /** Build 98 in the field: whole pages reported in writing, and a user who heard nothing. */
    @Test fun anAnswerWithoutSoundIsAskedForAgainInTheSameVoice() = runBlocking {
        val audio = Output()
        val said = CopyOnWriteArrayList<String>()
        val s = session(audio) { said.add(it) }
        val settings = AppSettings(mode = AnalysisMode.TEXT_READING, describeAlongsideText = false)
        val frame = Bitmap.createBitmap(320, 260, Bitmap.Config.ARGB_8888)
        try {
            val wire = s.connect(settings)
            val setup = wire.sent.first().getJSONObject("setup")
            assertFalse("no tool to answer with instead of speaking", setup.has("tools"))
            assertFalse(setup.has("sessionResumption"))
            assertFalse(setup.toString().contains("report_visible_text"))
            s.submit(frame, settings)
            wire.message(words("الفصل الأول، مقدمة في علم الكيمياء")); wire.message(done)
            assertTrue(wire.lastInstruction().contains("No sound reached the user"))
            assertNull("the view is still being answered", s.live.reserveFrame(settings))
            assertTrue("with the text it had written", wire.lastInstruction().contains("مقدمة في علم الكيمياء"))
            wire.message(words("الفصل الأول، مقدمة في علم الكيمياء$end")); wire.message(sound(5_000))
            assertEquals(1, audio.accepted)
            wire.message(done)
            assertTrue("the phone's voice never reads the page", said.isEmpty())

            // Silent twice: the same view goes to a new session rather than being counted as read.
            s.retire(interrupt = true)
            s.submit(frame, settings)
            wire.message(words("النقي زبدة")); wire.message(done)
            wire.message(words("النقي زبدة")); wire.message(done)
            val next = launch(Dispatchers.Default) { s.submit(frame, settings) }
            val fresh = checkNotNull(s.wires.poll(6, TimeUnit.SECONDS))
            fresh.ready(); next.join()
            assertEquals(1, fresh.turns().size)
        } finally { s.live.stop(); frame.recycle() }
    }

    /** "THAMEEN CARVED OUD" was heard as "THAMEEN": the sound stopped after two seconds and the turn was called complete. */
    @Test fun aReadingCutBeforeItsEndIsSaidAgainAndThenLeftAlone() = runBlocking {
        val audio = Output()
        val s = session(audio)
        val settings = AppSettings(mode = AnalysisMode.TEXT_READING, describeAlongsideText = false)
        val frame = Bitmap.createBitmap(320, 260, Bitmap.Config.ARGB_8888)
        try {
            val wire = s.connect(settings)
            s.submit(frame, settings)
            assertTrue(wire.lastInstruction().contains("انتهى النص"))
            wire.message(words("THAMEEN CARVED OUD")); wire.message(sound(1_950)); wire.message(done)
            assertEquals(2, wire.turns().size)
            assertTrue(wire.lastInstruction().contains("Your voice was cut off"))
            assertNull("the view is still being answered", s.live.reserveFrame(settings))
            wire.message(words("THAMEEN CARVED OUD$end")); wire.message(sound(5_000)); wire.message(done)
            assertEquals("heard whole: nothing more is asked", 2, wire.turns().size)
            assertEquals(2, audio.accepted)
            // The end mark is not part of what the next picture is told was read.
            s.retire(interrupt = true); s.submit(frame, settings)
            assertTrue(wire.lastInstruction().contains("THAMEEN CARVED OUD\""))
        } finally { s.live.stop(); frame.recycle() }
    }

    /** In the trial the old page was read on over a telephone's lock screen. */
    @Test fun somethingElseInFrontOfTheCameraIsReadFromItsStart() = runBlocking {
        val audio = Output()
        val s = session(audio)
        val settings = AppSettings(mode = AnalysisMode.TEXT_READING, describeAlongsideText = false)
        val page = printed(1); val other = printed(2)
        try {
            val wire = s.connect(settings)
            s.submit(page, settings)
            wire.message(words("المادة الكيميائية لها تركيب محدد")); wire.message(sound(4_000))
            s.retire(interrupt = true)
            s.submit(other, settings)
            assertTrue(wire.lastInstruction().contains("something else"))
            assertFalse(wire.lastInstruction().contains("المادة الكيميائية"))
        } finally { s.live.stop(); page.recycle(); other.recycle() }
    }

    /** On real phones the answer to the newer of two quick requests was thrown away for want of a boundary. */
    @Test fun theAnswerToTheNewerOfTwoQuickRequestsIsHeardWithoutABoundary() = runBlocking {
        val audio = Output()
        val s = session(audio)
        val settings = AppSettings(mode = AnalysisMode.TEXT_READING, describeAlongsideText = false)
        val one = printed(1); val two = printed(2); val three = printed(3)
        try {
            val wire = s.connect(settings)
            s.submit(one, settings)
            s.retire(interrupt = true); s.submit(two, settings)
            wire.message(words("السعر")); wire.message(sound(1_000))
            assertEquals("it may still be the old one's", 0, audio.accepted)
            delay(1_600)
            wire.message(words(" خمسة عشر$end")); wire.message(sound(4_000))
            assertEquals("both parts, in order", 2, audio.accepted)
            wire.message(done)
            assertTrue(s.wires.isEmpty())

            // Where the boundary does come, what was before it is the old answer and is not heard.
            s.retire(interrupt = true); s.submit(three, settings)
            s.retire(interrupt = true); s.submit(one, settings)
            wire.message(words("قديم")); wire.message(sound(500)); wire.message(interrupted); wire.message(done)
            wire.message(words("جديد$end")); wire.message(sound(4_000))
            assertEquals(3, audio.accepted)
        } finally { s.live.stop(); one.recycle(); two.recycle(); three.recycle() }
    }

    @Test fun nothingNewInASceneIsNotSaid() = runBlocking {
        val audio = Output()
        val s = session(audio)
        val settings = AppSettings(mode = AnalysisMode.SCENE_DESCRIPTION)
        val frame = Bitmap.createBitmap(320, 260, Bitmap.Config.ARGB_8888)
        try {
            val wire = s.connect(settings)
            s.submit(frame, settings)
            wire.message(words("سرير أمامك.")); wire.message(pcm); wire.message(done)
            assertEquals(1, audio.accepted)
            assertNull("a described view rests", s.live.reserveFrame(settings))
            s.submit(frame, settings)
            assertTrue(wire.lastInstruction().startsWith("Same view"))
            wire.message(pcm); wire.message(words("نفس المشهد.")); wire.message(pcm); wire.message(done)
            assertEquals(1, audio.accepted)
        } finally { s.live.stop(); frame.recycle() }
    }

    /** A page with lines at known places, and views of it: from nearby only its middle is seen. */
    private class Page(val whole: Bitmap) {
        private val lines = listOf(90, 190, 480, 580, 680, 1010, 1110)
        fun near(x: Int = 300, y: Int = 400): Bitmap = Bitmap.createBitmap(whole, x, y, 1000, 560)
        fun nearLines(x: Int = 300, y: Int = 400) = lines.filter { it > y && it + 44 < y + 560 }.map { com.abdullah.visionbridge.data.paddleocr.TextBox(420 - x, it - y, 1180 - x, it + 44 - y, .9f) }
        fun far(): Bitmap = Bitmap.createScaledBitmap(whole, 1000, 750, true)
        fun farLines() = lines.map { com.abdullah.visionbridge.data.paddleocr.TextBox(420 * 5 / 8, it * 5 / 8, 1180 * 5 / 8, (it + 44) * 5 / 8, .9f) }
    }
    private fun bigPage(seed: Long) = Page(Bitmap.createBitmap(1600, 1200, Bitmap.Config.ARGB_8888).apply {
        eraseColor(0xffe8e4d8.toInt()); val r = java.util.SplittableRandom(seed * 104_729); val c = android.graphics.Canvas(this); val p = android.graphics.Paint()
        repeat(900) { val x = r.nextInt(1540) + 10f; val y = r.nextInt(1150) + 10f; p.color = android.graphics.Color.rgb(r.nextInt(90), r.nextInt(90), r.nextInt(90))
            c.drawRect(x, y, x + 8 + r.nextInt(44), y + 7 + r.nextInt(30), p) }
    })
    private fun Wire.pictures() = Regex("inlineData").findAll(turns().last().toString()).count()
    private suspend fun GeminiLiveTransport.watchUntilLooked(view: Bitmap, settings: AppSettings) { repeat(40) { watchPage(view, SystemClock.elapsedRealtime(), settings); delay(60) } }

    @Test fun whatWasOutsideThePictureIsReadWhenTheUserStepsBackDuringTheReading() = runBlocking {
        val audio = Output(); val page = bigPage(3); var spots = page.nearLines()
        val s = session(audio, spots = { spots }, sure = { .95f })
        val settings = AppSettings(mode = AnalysisMode.TEXT_READING, describeAlongsideText = false)
        val near = page.near(); val far = page.far()
        try {
            val wire = s.connect(settings)
            s.submit(near, settings)
            wire.message(words("الكتابة ناقصة من أكثر من جهة، ابتعد قليلًا. LITERS 213")); wire.message(sound(7_000))
            spots = page.farLines()
            s.live.watchUntilLooked(far, settings)
            assertEquals("nothing is asked while the voice reads", 1, wire.turns().size)
            wire.message(words(end)); wire.message(done)
            s.submit(far, settings)
            assertEquals(2, wire.turns().size)
            assertEquals("the title above and the last lines below, and nothing else", 2, wire.pictures())
            assertTrue(wire.lastInstruction(), wire.lastInstruction().contains("These 2 images are parts of the page just read"))
            wire.message(words("بطاقة SASO 2892$end")); wire.message(sound(4_000)); wire.message(done)
            assertEquals(2, audio.accepted)
            // All of it has been read now.
            s.live.watchUntilLooked(far, settings)
            assertNull(s.live.reserveFrame(settings))
        } finally { s.live.stop(); near.recycle(); far.recycle(); page.whole.recycle() }
    }

    @Test fun steppingBackAfterTheReadingIsNoticedToo() = runBlocking {
        val audio = Output(); val page = bigPage(5); var spots = page.nearLines()
        val s = session(audio, spots = { spots }, sure = { .95f })
        val settings = AppSettings(mode = AnalysisMode.TEXT_READING, describeAlongsideText = false)
        val near = page.near(); val moved = page.near(312, 408); val far = page.far()
        try {
            val wire = s.connect(settings)
            s.submit(near, settings)
            wire.message(words("LITERS 213$end")); wire.message(sound(4_000)); wire.message(done)
            // A hand that trembles brings nothing new.
            spots = page.nearLines(312, 408)
            s.live.watchUntilLooked(moved, settings)
            assertNull(s.live.reserveFrame(settings)); assertEquals(1, wire.turns().size)
            spots = page.farLines()
            s.live.watchUntilLooked(far, settings)
            s.submit(far, settings)
            assertEquals(2, wire.pictures())
            assertTrue(wire.lastInstruction().contains("has not heard yet"))
        } finally { s.live.stop(); near.recycle(); moved.recycle(); far.recycle(); page.whole.recycle() }
    }

    @Test fun aReadingCutByTheStepBackGoesOnAndThenReadsWhatWasAbove() = runBlocking {
        val audio = Output(); val page = bigPage(11); var spots = page.nearLines()
        val s = session(audio, spots = { spots }, sure = { .95f })
        val settings = AppSettings(mode = AnalysisMode.TEXT_READING, describeAlongsideText = false)
        val near = page.near(); val step = Bitmap.createBitmap(page.whole, 250, 60, 1100, 620)
        try {
            val wire = s.connect(settings)
            s.submit(near, settings)
            wire.message(words("LITERS 213")); wire.message(sound(1_500))
            s.retire(interrupt = true)
            // A little further back: the two lines above the first picture are in view now.
            spots = listOf(90, 190, 480, 580).map { com.abdullah.visionbridge.data.paddleocr.TextBox(170, it - 60, 930, it - 16, .9f) }
            s.submit(step, settings)
            assertTrue(wire.lastInstruction(), wire.lastInstruction().contains("only up to these words"))
            wire.message(interrupted); wire.message(done)
            wire.message(words("LITERS 77$end")); wire.message(sound(4_000)); wire.message(done)
            s.submit(step, settings)
            assertEquals("the title", 1, wire.pictures())
            assertTrue(wire.lastInstruction(), wire.lastInstruction().startsWith("This image is a part of the page"))
        } finally { s.live.stop(); near.recycle(); step.recycle(); page.whole.recycle() }
    }

    @Test fun aMovementSoStrongThatItCountsAsAnotherViewStillReadsOnlyWhatWasMissed() = runBlocking {
        val audio = Output(); val page = bigPage(7); var spots = page.nearLines()
        val s = session(audio, spots = { spots }, sure = { .95f })
        val settings = AppSettings(mode = AnalysisMode.TEXT_READING, describeAlongsideText = false)
        val near = page.near(); val far = page.far(); val other = bigPage(8).far()
        try {
            val wire = s.connect(settings)
            s.submit(near, settings)
            wire.message(words("LITERS 213$end")); wire.message(sound(4_000)); wire.message(done)
            s.retire(interrupt = true); spots = page.farLines()
            s.submit(far, settings)
            assertTrue(wire.lastInstruction(), wire.lastInstruction().contains("of the page just read"))
            wire.message(words("SASO 2892$end")); wire.message(sound(4_000)); wire.message(done)
            // And something else is something else.
            s.retire(interrupt = true)
            s.submit(other, settings)
            assertTrue(wire.lastInstruction(), wire.lastInstruction().contains("from the beginning"))
        } finally { s.live.stop(); near.recycle(); far.recycle(); other.recycle(); page.whole.recycle() }
    }

    private val twoLines = listOf(com.abdullah.visionbridge.data.paddleocr.TextBox(60, 80, 860, 130, .9f),
        com.abdullah.visionbridge.data.paddleocr.TextBox(60, 200, 860, 250, .9f))

    /** [page] as it looks out of focus. */
    private fun soft(page: Bitmap): Bitmap = Bitmap.createScaledBitmap(page, page.width / 9, page.height / 9, true).let { small ->
        Bitmap.createScaledBitmap(small, page.width, page.height, true).also { small.recycle() } }

    /** Whether its strokes have hard edges: a stand-in for the phone's reader. */
    private fun sharpness(image: Bitmap): Float {
        val row = IntArray(image.width); var hard = 0
        for (y in 60 until 300 step 7) { image.getPixels(row, 0, image.width, 0, y, image.width, 1)
            for (x in 61 until 860) if (kotlin.math.abs((row[x] shr 8 and 255) - (row[x - 1] shr 8 and 255)) > 70) hard++ }
        return if (hard > 60) .95f else .3f
    }

    @Test fun theSharpFrameOfAMomentAgoIsSentInsteadOfTheSoftOneInHand() = runBlocking {
        val audio = Output(); val s = session(audio, spots = { twoLines }, sure = ::sharpness)
        val settings = AppSettings(mode = AnalysisMode.TEXT_READING, describeAlongsideText = false)
        val page = printed(5); val blurred = soft(page); val views = com.abdullah.visionbridge.capture.ClearView()
        try {
            assertEquals(.95f, sharpness(page)); assertEquals(.3f, sharpness(blurred))
            suspend fun offer(image: Bitmap) { val at = SystemClock.elapsedRealtime(); views.offer(image, at); withTimeout(3_000) { while (views.newestAt < at) delay(5) } }
            offer(page); delay(60); offer(blurred)
            val wire = s.connect(settings)
            s.submit(blurred, settings, views)
            val parts = wire.turns().last().getJSONObject("clientContent").getJSONArray("turns").getJSONObject(0).getJSONArray("parts")
            val jpeg = Base64.decode(parts.getJSONObject(0).getJSONObject("inlineData").getString("data"), Base64.DEFAULT)
            val sent = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
            assertEquals("the sharp one went out", .95f, sharpness(sent)); sent.recycle()
        } finally { s.live.stop(); views.close(); page.recycle(); blurred.recycle() }
    }

    @Test fun aSharpFrameThatComesWhileTheReaderIsStillLookingIsWaitedFor() = runBlocking {
        val audio = Output(); val s = session(audio, spots = { twoLines }, sure = { Thread.sleep(320); sharpness(it) })
        val settings = AppSettings(mode = AnalysisMode.TEXT_READING, describeAlongsideText = false)
        val page = printed(8); val blurred = soft(page); val views = com.abdullah.visionbridge.capture.ClearView()
        try {
            val wire = s.connect(settings)
            views.offer(blurred, SystemClock.elapsedRealtime())
            val focusing = launch(Dispatchers.Default) { delay(520); views.offer(page, SystemClock.elapsedRealtime()) }
            s.submit(blurred, settings, views); focusing.join()
            val parts = wire.turns().last().getJSONObject("clientContent").getJSONArray("turns").getJSONObject(0).getJSONArray("parts")
            val jpeg = Base64.decode(parts.getJSONObject(0).getJSONObject("inlineData").getString("data"), Base64.DEFAULT)
            val sent = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
            assertEquals(.95f, sharpness(sent)); sent.recycle()
        } finally { s.live.stop(); views.close(); page.recycle(); blurred.recycle() }
    }

    @Test fun aPageReadWhileBlurredIsReadOnceMoreWhenItBecomesClear() = runBlocking {
        val audio = Output(); val s = session(audio, spots = { twoLines }, sure = ::sharpness)
        val settings = AppSettings(mode = AnalysisMode.TEXT_READING, describeAlongsideText = false)
        val page = printed(6); val blurred = soft(page)
        try {
            val wire = s.connect(settings)
            s.submit(blurred, settings)
            wire.message(words("JAMAL$end")); wire.message(sound(3_000)); wire.message(done)
            // Still blurred: looked at, and nothing asked.
            s.submit(blurred, settings)
            assertEquals(1, wire.turns().size)
            s.submit(page, settings)
            assertEquals(2, wire.turns().size)
            assertTrue(wire.lastInstruction(), wire.lastInstruction().contains("«صارت أوضح:»"))
            wire.message(words("صارت أوضح: JAMAL EAU DE PARFUM$end")); wire.message(sound(5_000)); wire.message(done)
            assertEquals(2, audio.accepted)
            // Once. A clear page that was read is left alone.
            delay(1_500)
            assertNull(s.live.reserveFrame(settings))
        } finally { s.live.stop(); page.recycle(); blurred.recycle() }
    }

    @Test fun whatIsSaidOfABlurredPictureGivesWayToTheClearOne() = runBlocking {
        val audio = Output(); val s = session(audio, spots = { twoLines }, sure = ::sharpness)
        val settings = AppSettings(mode = AnalysisMode.TEXT_READING, describeAlongsideText = false)
        val page = printed(9); val blurred = soft(page)
        try {
            val wire = s.connect(settings)
            s.submit(blurred, settings)
            wire.message(words("phone 0559")); wire.message(sound(600))
            assertEquals(1, audio.accepted)
            // Its first wrong digits are being said when the picture becomes clear.
            s.submit(page, settings)
            assertEquals(2, wire.turns().size)
            assertTrue(wire.lastInstruction().contains("«صارت أوضح:»"))
            wire.message(sound(600))
            assertEquals("the old answer is over", 1, audio.accepted)
            wire.message(interrupted); wire.message(done)
            wire.message(words("صارت أوضح: phone 0553918264$end")); wire.message(sound(5_000)); wire.message(done)
            assertEquals(2, audio.accepted)
            delay(1_500)
            assertNull("and not again", s.live.reserveFrame(settings))
        } finally { s.live.stop(); page.recycle(); blurred.recycle() }
    }

    @Test fun twoRequestsInASecondAreOwedTwoClosings() = runBlocking {
        val audio = Output(); val s = session(audio, spots = { twoLines }, sure = ::sharpness)
        val settings = AppSettings(mode = AnalysisMode.TEXT_READING, describeAlongsideText = false)
        val before = printed(20); val page = printed(21); val blurred = soft(page)
        try {
            val wire = s.connect(settings)
            s.submit(before, settings)
            wire.message(words("an older page")); wire.message(sound(900))
            assertEquals(1, audio.accepted)
            s.retire(interrupt = true)
            s.submit(blurred, settings)
            s.submit(page, settings)
            assertEquals(3, wire.turns().size)
            // As it came on a Xiaomi 14: the older page closed, the blurred one begun and closed, then the clear one.
            wire.message(interrupted); wire.message(done)
            wire.message(words("غير واضح")); wire.message(sound(400))
            wire.message(interrupted); wire.message(done)
            assertEquals("nothing of the blurred one is heard", 1, audio.accepted)
            wire.message(words("صارت أوضح: 0553918264 رخصة 731-4408$end")); wire.message(sound(5_000)); wire.message(done)
            assertEquals(2, audio.accepted)
            delay(1_500)
            assertNull("it was answered, and is not asked again", s.live.reserveFrame(settings))
            assertEquals(3, wire.turns().size)
        } finally { s.live.stop(); before.recycle(); page.recycle(); blurred.recycle() }
    }

    @Test fun printThatIsLargeAndSmearedAsksForAStillHandAndNotToComeCloser() = runBlocking {
        val audio = Output(); val notice = CompletableDeferred<String>()
        val s = session(audio, spots = { twoLines }, sure = { .2f }) { notice.complete(it) }
        val settings = AppSettings(mode = AnalysisMode.TEXT_READING, describeAlongsideText = false)
        val page = printed(7)
        try {
            val wire = s.connect(settings)
            s.submit(page, settings)
            wire.message(words("النص صغير، قرّب قليلًا")); wire.message(sound(1_500)); wire.message(done)
            assertEquals(com.abdullah.visionbridge.capture.SpokenNotices.HOLD_STILL, withTimeout(3_000) { notice.await() })
            assertEquals("the other advice is not heard", 0, audio.accepted)
        } finally { s.live.stop(); page.recycle() }
    }
}
