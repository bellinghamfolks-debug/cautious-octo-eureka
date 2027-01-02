package com.abdullah.visionbridge.trial

import android.Manifest
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.abdullah.visionbridge.capture.CaptureRuntime
import com.abdullah.visionbridge.capture.ClearView
import com.abdullah.visionbridge.companion.CompanionAudio
import com.abdullah.visionbridge.companion.DuplexAudio
import com.abdullah.visionbridge.companion.SightCompanion
import com.abdullah.visionbridge.data.diagnostics.DiagnosticTrace
import com.abdullah.visionbridge.data.gemini.GeminiLiveTransport
import com.abdullah.visionbridge.data.gemini.LatestLive
import com.abdullah.visionbridge.data.gemini.LiveSentences
import com.abdullah.visionbridge.data.network.LiveConnector
import com.abdullah.visionbridge.data.vision.TextGroundingGate
import com.abdullah.visionbridge.data.paddleocr.PaddleOcrEngine
import com.abdullah.visionbridge.domain.repository.ApiKeyStore
import com.abdullah.visionbridge.data.speech.LiveAudioOutput
import com.abdullah.visionbridge.data.speech.LivePcmAudioPlayer
import com.abdullah.visionbridge.data.speech.ReadingPlayout
import com.abdullah.visionbridge.domain.model.AnalysisMode
import com.abdullah.visionbridge.domain.model.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Random
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The app's own parts on a real phone against the real service: its reader, its sound output and its
 * picture stacking, which no workstation has. Compiled only with -PfieldTrial; the key comes with the run.
 */
@RunWith(AndroidJUnit4::class)
class LivePhoneTrial {
    private val arguments = InstrumentationRegistry.getArguments()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val secret: String? = arguments.getString("trialKey")
    private val keys = object : ApiKeyStore {
        override suspend fun get() = secret
        override suspend fun hasKey() = true
        override suspend fun save(apiKey: String) = Unit
        override suspend fun clear() = Unit
    }

    private fun note(line: String) { Log.i("PHONETRIAL", line) }

    /** A label as the glasses stream it: soft and noisy, and moving a little from one frame to the next. */
    private fun label(lines: List<String>, size: Float, seed: Long, soft: Float = 0f): Bitmap {
        val random = Random(seed)
        val small = Bitmap.createBitmap(1280, 608, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(small)
        canvas.drawColor(Color.rgb(70, 80, 72))
        canvas.translate(random.nextFloat() * 5, random.nextFloat() * 5)
        canvas.rotate(-2f + random.nextFloat() * .3f, 640f, 304f)
        canvas.drawRect(300f, 60f, 980f, 550f, Paint().apply { color = Color.rgb(176, 196, 172) })
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(30, 42, 34); textSize = size; textAlign = Paint.Align.CENTER }
        lines.forEachIndexed { i, line -> canvas.drawText(line, 640f, 120f + i * size * 1.7f, paint) }
        if (soft > 0f) {
            // Out of focus: a smaller picture brought back to size, twice.
            repeat(2) {
                val tiny = Bitmap.createScaledBitmap(small, (1280 / (1 + soft)).toInt(), (608 / (1 + soft)).toInt(), true)
                canvas.setMatrix(null); canvas.drawBitmap(tiny, null, android.graphics.Rect(0, 0, 1280, 608), Paint(Paint.FILTER_BITMAP_FLAG)); tiny.recycle()
            }
        }
        val pixels = IntArray(1280 * 608).also { small.getPixels(it, 0, 1280, 0, 0, 1280, 608) }
        for (i in pixels.indices) {
            val n = (random.nextGaussian() * 9).toInt(); val p = pixels[i]
            pixels[i] = Color.rgb((Color.red(p) + n).coerceIn(0, 255), (Color.green(p) + n).coerceIn(0, 255), (Color.blue(p) + n).coerceIn(0, 255))
        }
        small.setPixels(pixels, 0, 1280, 0, 0, 1280, 608)
        return Bitmap.createScaledBitmap(small, 1930, 916, true).also { small.recycle() }
    }

    /** Notes what goes over the line and when. */
    private inner class Tapped(private val real: WebSocket.Factory) : WebSocket.Factory {
        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            note("wire connecting")
            fun saw(text: String) {
                val s = JSONObject(text).optJSONObject("serverContent") ?: return
                val words = s.optJSONObject("outputTranscription")?.optString("text").orEmpty()
                val sound = s.optJSONObject("modelTurn") != null
                val flags = listOf("interrupted", "generationComplete", "turnComplete").filter { s.optBoolean(it) }
                if (words.isNotEmpty() || flags.isNotEmpty()) note("wire < ${words.take(30).replace('\n', ' ')} $flags sound=$sound")
            }
            // The app knows its connection by the object it was given, so that is what its listener hears from.
            val given = object : WebSocket {
                lateinit var line: WebSocket
                override fun request() = request
                override fun queueSize() = line.queueSize()
                override fun send(text: String): Boolean { if (text.contains("clientContent")) note("wire > ask ${text.length}"); return line.send(text) }
                override fun send(bytes: ByteString) = line.send(bytes)
                override fun close(code: Int, reason: String?) = line.close(code, reason)
                override fun cancel() = line.cancel()
            }
            given.line = real.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) = listener.onOpen(given, response)
                override fun onMessage(webSocket: WebSocket, text: String) { saw(text); listener.onMessage(given, text) }
                override fun onMessage(webSocket: WebSocket, bytes: ByteString) { saw(bytes.utf8()); listener.onMessage(given, bytes) }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { note("wire closing $code $reason"); listener.onClosing(given, code, reason) }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = listener.onClosed(given, code, reason)
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { note("wire failed $t"); listener.onFailure(given, t, response) }
            })
            return given
        }
    }

    /** The real player, with the times at which its sound began and ended. */
    private class Heard(private val real: LivePcmAudioPlayer) : LiveAudioOutput by real {
        @Volatile var began = 0L
        @Volatile var ended = 0L
        @Volatile var whole = false
        override fun enqueueReading(packetEpoch: Long, bytes: ByteArray, sampleRateHz: Int, reading: ReadingPlayout): Boolean =
            real.enqueueReading(packetEpoch, bytes, sampleRateHz, reading.copy(
                started = { at -> if (began == 0L) began = SystemClock.elapsedRealtime(); reading.started(at) },
                finished = { full -> ended = SystemClock.elapsedRealtime(); whole = full; reading.finished(full) }))
    }

    @Test fun readsPrintAloudOnThisPhone() = runBlocking {
        assumeTrue(secret != null)
        val reader = PaddleOcrEngine(context)
        val runtime = CaptureRuntime()
        val ear = Heard(LivePcmAudioPlayer())
        var locating = 0L
        val live = GeminiLiveTransport(runtime, keys, ear, opticalEvidence = { _, _ -> TextGroundingGate.Evidence("", 0f, 0, emptyList()) },
            speakNotice = { note("notice $it") }, socketFactory = Tapped(LiveConnector.hedged(LiveConnector.client())),
            locateText = { image -> val t = SystemClock.elapsedRealtime(); reader.locateText(image).also { locating = SystemClock.elapsedRealtime() - t; note("located ${it?.size} in $locating ms") } },
            legibility = { image, spots -> val t = SystemClock.elapsedRealtime(); reader.legibility(image, spots).also { note("certainty $it in ${SystemClock.elapsedRealtime() - t} ms") } })
        val clear = ClearView()
        val settings = AppSettings(mode = AnalysisMode.TEXT_READING, liveVoice = "Kore", speechRate = 1.1f, describeAlongsideText = false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var heard = 0
        try {
            val loading = SystemClock.elapsedRealtime()
            note("reader loaded=${reader.ensureLoaded().isSuccess} in ${SystemClock.elapsedRealtime() - loading} ms")
            live.preconnect(settings)
            val scenes = listOf(
                Triple(listOf("SAMARA NIGHT"), 54f, listOf("SAMARA", "NIGHT")),
                Triple(listOf("لوميدركس ٢٥٠ ملجم", "Take one tablet twice daily", "EXP 02/2029  LOT K7714"), 34f, listOf("02/2029", "K7714", "twice")),
                Triple(listOf("مكونات: ماء، زيت جوز الهند، حمض الستريك", "رخصة رقم 840-2719 هاتف 0138046275", "Batch RB-58036, best before 09/2028",
                    "barcode 6281047930562", "سجل تجاري 2050117364"), 19f, listOf("840-2719", "0138046275", "RB-58036", "09/2028", "6281047930562", "2050117364")),
                // The same kind of label while the camera is looking for its focus.
                Triple(listOf("هاتف 0553918264", "Licence 731-4408, Lot QX-90217, use before 11/2030", "barcode 6290415573308", "السعر 148.75 ريال"), 22f,
                    listOf("0553918264", "731-4408", "QX-90217", "11/2030", "6290415573308", "148.75")),
            )
            for ((number, scene) in scenes.withIndex()) {
                val (lines, size, wanted) = scene
                runtime.turnGate.invalidate { runtime.clearVisualResult() }
                live.onVisualTargetChanged(true); clear.reset()
                ear.began = 0; ear.ended = 0
                val start = SystemClock.elapsedRealtime()
                var used = 0; var frame = 0L; var said = ""; var last = ""
                while (SystemClock.elapsedRealtime() - start < 45_000 && !(ear.began > 0 && ear.ended > ear.began && SystemClock.elapsedRealtime() - ear.ended > 1_500 &&
                        (number < 3 || wanted.all { said.contains(it) }))) {
                    val since = (SystemClock.elapsedRealtime() - start) / 1000f
                    val soft = if (number < 3) 0f else (4.2f - maxOf(since - .6f, 0f) * 5f).coerceAtLeast(0f)
                    val view = label(lines, size, number * 1000 + frame++, soft)
                    val at = SystemClock.elapsedRealtime()
                    clear.offer(view, at)
                    val ticket = live.reserveFrame(settings)
                    if (ticket == null) { live.watchPage(view, at, settings, clear); view.recycle() } else {
                        val generation = runtime.turnGate.generation(); val id = "P$number-$frame"
                        scope.launch {
                            runCatching { live.submitFrame(view, DiagnosticTrace(id, id, System.currentTimeMillis(), at * 1_000_000L), settings, ticket, generation,
                                views = clear) }
                                .onFailure { note("error $it") }
                            view.recycle()
                        }
                    }
                    val text = runtime.state.value.lastResult?.text.orEmpty().replace('\n', ' ')
                    if (text != last) { last = text; note("  +${SystemClock.elapsedRealtime() - start} text ${text.takeLast(40)}") }
                    if (text.length > said.length || (text.startsWith("صارت") && !said.startsWith("صارت"))) { said = text; if (number == 3) note("blurred scene after ${SystemClock.elapsedRealtime() - start} ms: ${text.take(160)}") }
                    Thread.sleep(60)
                }
                val right = wanted.count { said.contains(it, ignoreCase = true) }
                if (ear.began > 0) heard++
                note("scene $number firstSound=${if (ear.began > 0) ear.began - start else -1}ms wholeHeard=${ear.whole} right=$right/${wanted.size} clearUsed=$used said=$said")
            }
        } finally { live.stop(); scope.cancel(); clear.close(); reader.release("trial_over") }
        assertTrue("heard $heard of 4", heard == 4)
    }

    @Test fun companionHearsAndAnswersOnThisPhone() {
        assumeTrue(secret != null)
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
        val asked = listOf("متى ينتهي هذا الدواء؟", "كم قرص آخذ في اليوم؟")
        val questions = mutableMapOf<String, ByteArray>()
        runBlocking { LiveSentences.fetch(checkNotNull(secret), "Puck", LatestLive.MODEL, asked) { sentence, pcm ->
            val n = pcm.size / 2; val m = n * 2 / 3; val out = ByteArray(m * 2)
            for (i in 0 until m) { val x = (i * 1.5).toInt().coerceAtMost(n - 1); out[2 * i] = pcm[2 * x]; out[2 * i + 1] = pcm[2 * x + 1] }
            questions[sentence] = out
        } }
        note("questions ready ${questions.size}")
        val running = AtomicBoolean(true)
        val mouth = LinkedBlockingDeque<ByteArray>()
        val played = mutableListOf<Long>()
        var failed: String? = null
        val reader = PaddleOcrEngine(context)
        val session = SightCompanion(context, keys, { note("status $it") }, { failed = it; note("terminal $it") },
            audioFactory = { c, input, lost ->
                // The phone's own sound path; its microphone hears an empty room, so the question is put in its place.
                val real = CompanionAudio(c, { }, lost)
                Thread({ while (running.get()) { Thread.sleep(40); input(mouth.poll() ?: ByteArray(1280)) } }, "trial-mouth").apply { isDaemon = true }.start()
                object : DuplexAudio by real {
                    override fun offer(bytes: ByteArray): Boolean = real.offer(bytes).also { synchronized(played) { played += SystemClock.elapsedRealtime() } }
                }
            }, locateText = { reader.locateText(it) }, voice = { "Kore" }, speechRate = { 1.1f }, announce = { note("notice $it") })
        var answered = 0
        runBlocking { reader.ensureLoaded() }
        try {
            session.start()
            val begun = SystemClock.elapsedRealtime(); var frame = 0L
            fun look(ms: Long) { val until = SystemClock.elapsedRealtime() + ms
                while (SystemClock.elapsedRealtime() < until) {
                    val view = label(listOf("لوميدركس ٢٥٠ ملجم", "Take one tablet twice daily", "EXP 02/2029  LOT K7714"), 34f, frame++)
                    session.frame(view, SystemClock.elapsedRealtime()); view.recycle(); Thread.sleep(120)
                } }
            look(5_000)
            for (q in asked) {
                val pcm = questions[q] ?: continue
                for (i in pcm.indices step 1280) mouth.add(pcm.copyOfRange(i, minOf(i + 1280, pcm.size)).copyOf(1280))
                val over = SystemClock.elapsedRealtime() + pcm.size / 32
                look(pcm.size / 32 + 12_000L)
                val first = synchronized(played) { played.firstOrNull { it > over - 300 } }
                if (first != null) answered++
                note("question «$q» answeredAfter=${first?.minus(over)}ms")
            }
            note("companion ran ${SystemClock.elapsedRealtime() - begun} ms, terminal=$failed")
        } finally { running.set(false); session.close(); runBlocking { reader.release("trial_over") } }
        assertTrue("answered $answered", answered == asked.size)
    }
}
