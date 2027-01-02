package com.abdullah.visionbridge.trial

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import com.abdullah.visionbridge.capture.CaptureRuntime
import com.abdullah.visionbridge.companion.SightCompanion
import com.abdullah.visionbridge.data.diagnostics.DiagnosticTrace
import com.abdullah.visionbridge.data.gemini.GeminiLiveTransport
import com.abdullah.visionbridge.data.gemini.LatestLive
import com.abdullah.visionbridge.data.gemini.LiveSentences
import com.abdullah.visionbridge.data.network.LiveConnector
import com.abdullah.visionbridge.data.network.UplinkMeter
import com.abdullah.visionbridge.data.paddleocr.TextBox
import com.abdullah.visionbridge.data.vision.TextGroundingGate
import com.abdullah.visionbridge.domain.model.AnalysisMode
import com.abdullah.visionbridge.domain.model.AppSettings
import com.abdullah.visionbridge.domain.repository.ApiKeyStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.WebSocket
import org.json.JSONObject
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.time.Duration
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.atomic.AtomicLong

/**
 * A blind user without a phone: the app's own transports, driven by recorded views and spoken
 * questions, against the live service. Nothing here decides whether an answer was good; it writes
 * down what was asked, said, heard and when, for that to be judged afterwards.
 *
 * VB_TRIAL is a folder with trial.json and the pictures it names, none of which belong in the
 * repository. The key is never here: the request carries a placeholder that the network replaces.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BlindUserTrial {
    private val folder = System.getenv("VB_TRIAL")?.let(::File)
    private val out by lazy { File(folder, System.getenv("VB_RUN") ?: "run").apply { mkdirs() } }
    private val minutes = System.getenv("VB_MINUTES")?.toDouble() ?: 1.0
    private val previous = System.getenv("VB_PREVIOUS") == "1"
    private val purse = Purse(System.getenv("VB_LIMIT")?.toDouble() ?: 0.5)
    private val script by lazy { JSONObject(File(folder, System.getenv("VB_SCRIPT") ?: "trial.json").readText()) }
    /** "1/3": only every third scene, the second of each three, so that parts of a long script can run side by side. */
    private val part = System.getenv("VB_PART")?.split('/')?.map(String::toInt)
    private val tag = part?.let { "-${it[0]}" }.orEmpty()
    /** Through the script once instead of round and round until the time is up. */
    private val once = System.getenv("VB_ONCE") == "1"
    private fun scenesOf(name: String): org.json.JSONArray {
        val all = script.getJSONArray(name)
        val mine = part?.let { (i, n) -> org.json.JSONArray((0 until all.length()).filter { it % n == i }.map(all::getJSONObject)) } ?: all
        return mine
    }
    private val ticking = java.util.concurrent.atomic.AtomicBoolean(true)

    private val keys = object : ApiKeyStore {
        override suspend fun get() = System.getenv("GEMINI_TEST_KEY") ?: "placeholder-replaced-on-the-way"
        override suspend fun hasKey() = true
        override suspend fun save(apiKey: String) = Unit
        override suspend fun clear() = Unit
    }

    @Before fun clock() {
        assumeTrue(folder != null)
        // Robolectric's clock stands still by itself; this one follows the real one.
        Thread({
            var last = System.nanoTime()
            while (ticking.get()) { Thread.sleep(4); val t = System.nanoTime(); ShadowSystemClock.advanceBy(Duration.ofNanos(t - last)); last = t }
        }, "trial-clock").apply { isDaemon = true }.start()
    }

    @After fun stopClock() { ticking.set(false) }

    private fun service(): WebSocket.Factory =
        if (System.getenv("VB_FAKE") == "1") PretendService() else LiveConnector.hedged(LiveConnector.client())

    private fun picture(name: String): Bitmap = requireNotNull(BitmapFactory.decodeFile(File(folder, name).path)) { name }
    private val boxes by lazy { script.optJSONObject("boxes") ?: JSONObject() }
    private fun print(name: String): List<TextBox> = boxes.optJSONArray(name)?.let { a ->
        List(a.length()) { i -> a.getJSONArray(i).let { TextBox(it.getInt(0), it.getInt(1), it.getInt(2), it.getInt(3), .9f) } }
    } ?: emptyList()

    /** How surely the phone's reader read each picture, worked out beforehand: it does not run here. */
    private val certainties by lazy { script.optJSONObject("certainty") ?: JSONObject() }
    private fun certainty(name: String): Float? = certainties.optDouble(name).takeIf { !it.isNaN() }?.toFloat()

    @Test fun reading() = lookAt("reading", AnalysisMode.TEXT_READING)
    @Test fun describing() = lookAt("describing", AnalysisMode.SCENE_DESCRIPTION)

    private fun lookAt(name: String, mode: AnalysisMode) = runBlocking {
        val log = TrialLog(File(out, "$name$tag.jsonl"))
        val line = Line(service(), log, purse)
        val counted = AtomicLong()
        UplinkMeter.counter = { line.sent.get() + counted.get() }
        val speed = script.optDouble("speed", 1.1).toFloat()
        val ear = Ear(log, File(out, "$name$tag.wav"), speed)
        val runtime = CaptureRuntime()
        var showing = ""
        val live = GeminiLiveTransport(runtime, keys, ear, opticalEvidence = { _, _ -> TextGroundingGate.Evidence("", 0f, 0, emptyList()) },
            socketFactory = line, speakNotice = { log.add("notice", "text" to it) }, locateText = { Thread.sleep(170); print(showing) }, legibility = { _, _ -> certainty(showing) })
        val settings = AppSettings(mode = mode, liveVoice = "Kore", speechRate = speed, previousModels = previous, describeAlongsideText = false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scenes = scenesOf(name)
        var frame = 0
        try {
            live.preconnect(settings)
            val end = now() + (minutes * 60_000).toLong()
            var index = 0
            while (now() < end && !purse.empty() && !(once && index >= scenes.length())) {
                val scene = scenes.getJSONObject(index++ % scenes.length())
                line.upload = scene.optLong("upload", 0).takeIf { it > 0 }
                showing = scene.getString("image")
                var bitmap = picture(showing)
                log.add("scene", "image" to showing, "round" to (index - 1) / scenes.length(), "upload" to line.upload, "note" to scene.optString("note"))
                runtime.turnGate.invalidate { runtime.clearVisualResult() }
                live.onVisualTargetChanged(true)
                val began = now()
                val least = scene.optLong("least", 4_000); val most = scene.optLong("most", 40_000)
                val moves = scene.optJSONArray("moves")
                var moved = 0
                var calmSince = began
                val cutAt = scene.optLong("cutAt", 0)
                var cut = false
                while (now() < end && !purse.empty()) {
                    val at = now() - began
                    if (at >= most) break
                    if (ear.sounding) calmSince = now()
                    if (at >= least && now() - calmSince >= scene.optLong("calm", 3_500) && (moves == null || moved >= moves.length())) break
                    if (cutAt in 1..at && !cut) { cut = true; line.cut() }
                    if (moves != null && moved < moves.length() && at >= moves.getJSONObject(moved).getLong("at")) {
                        showing = moves.getJSONObject(moved++).getString("image")
                        bitmap = picture(showing)
                        log.add("moved", "image" to showing)
                        runtime.turnGate.invalidate { runtime.clearVisualResult() }
                        live.onVisualTargetChanged(false)
                    }
                    val view = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                    val ticket = live.reserveFrame(settings)
                    if (ticket == null) { live.watchPage(view, SystemClock.elapsedRealtime(), settings) }
                    else {
                        val id = "T${++frame}"; val generation = runtime.turnGate.generation()
                        scope.launch {
                            runCatching { live.submitFrame(view, DiagnosticTrace(id, id, System.currentTimeMillis(), SystemClock.elapsedRealtimeNanos()), settings, ticket, generation) }
                                .onFailure { log.add("error", "what" to it.toString()) }
                        }
                    }
                    Thread.sleep(260)
                }
            }
            log.add("end", "spent" to purse.total())
        } finally { live.stop(); scope.cancel(); ear.stop() }
    }

    @Test fun companion() {
        val log = TrialLog(File(out, "companion$tag.jsonl"))
        val line = Line(service(), log, purse)
        UplinkMeter.counter = { line.sent.get() }
        val speed = script.optDouble("speed", 1.1).toFloat()
        val ear = Ear(log, File(out, "companion$tag.wav"), speed)
        val mouth = LinkedBlockingDeque<ByteArray>()
        var failed: String? = null
        var looking = ""
        val session = SightCompanion(RuntimeEnvironment.getApplication(), keys, { log.add("status", "text" to it) }, { failed = it; log.add("terminal", "text" to it) },
            socketFactory = line, audioFactory = { _, input, _ ->
                val random = java.util.Random(7)
                Thread({
                    while (ticking.get()) {
                        Thread.sleep(40)
                        input(mouth.poll() ?: ByteArray(1280).also { b -> for (i in 0 until 640) { val v = (random.nextGaussian() * 14).toInt(); b[2 * i] = v.toByte(); b[2 * i + 1] = (v shr 8).toByte() } })
                    }
                }, "trial-mouth").apply { isDaemon = true }.start()
                ear
            }, readText = { emptyList() }, locateText = { Thread.sleep(170); print(looking) }, voice = { "Kore" }, speechRate = { speed }, previousModels = { previous }, announce = { log.add("notice", "text" to it) })
        val scenes = scenesOf("companion")
        try {
            session.start()
            val end = now() + (minutes * 60_000).toLong()
            var index = 0
            while (now() < end && !purse.empty() && failed == null && !(once && index >= scenes.length())) {
                val scene = scenes.getJSONObject(index++ % scenes.length())
                line.upload = scene.optLong("upload", 0).takeIf { it > 0 }
                looking = scene.getString("image")
                val bitmap = picture(looking)
                log.add("scene", "image" to scene.getString("image"), "round" to (index - 1) / scenes.length(), "upload" to line.upload, "note" to scene.optString("note"))
                val began = now(); val lasts = scene.optLong("lasts", 15_000)
                val question = scene.optString("question").takeIf { it.isNotEmpty() }
                val askAt = scene.optLong("askAt", 1_500); var asked = false
                val cutAt = scene.optLong("cutAt", 0); var cut = false; var speechEnds = Long.MAX_VALUE
                while (now() < end && now() - began < lasts) {
                    val at = now() - began
                    if (question != null && !asked && at >= askAt) {
                        asked = true
                        val pcm = File(folder, "voice/$question.pcm").readBytes()
                        for (i in pcm.indices step 1280) mouth.add(pcm.copyOfRange(i, minOf(i + 1280, pcm.size)).copyOf(1280))
                        speechEnds = now() + pcm.size / 32
                        log.add("asks", "question" to question, "ms" to pcm.size / 32)
                    }
                    if (now() >= speechEnds) { speechEnds = Long.MAX_VALUE; log.add("askedAll", "question" to question) }
                    if (cutAt in 1..at && !cut) { cut = true; line.cut() }
                    session.frame(bitmap, now())
                    Thread.sleep(250)
                }
            }
            log.add("end", "spent" to purse.total())
        } finally { session.close(); ear.stop() }
    }

    /** The user's questions, said once by another Gemini voice and kept as 16 kHz sound in the trial folder. */
    @Test fun voices() = runBlocking {
        val wanted = script.getJSONObject("questions")
        val names = wanted.keys().asSequence().toList()
        val target = File(folder, "voice").apply { mkdirs() }
        val missing = names.filter { !File(target, "$it.pcm").exists() }
        if (missing.isEmpty()) return@runBlocking
        LiveSentences.fetch(keys.get(), "Puck", LatestLive.MODEL, missing.map(wanted::getString)) { sentence, pcm ->
            val name = missing.first { wanted.getString(it) == sentence }
            // 24 kHz to 16 kHz: three samples become two.
            val n = pcm.size / 2; val s = ShortArray(n) { ((pcm[2 * it].toInt() and 255) or (pcm[2 * it + 1].toInt() shl 8)).toShort() }
            val m = n * 2 / 3; val o = ByteArray(m * 2)
            for (i in 0 until m) { val x = i * 1.5; val a = x.toInt(); val f = x - a; val v = (s[a] * (1 - f) + s[minOf(a + 1, n - 1)] * f).toInt(); o[2 * i] = v.toByte(); o[2 * i + 1] = (v shr 8).toByte() }
            File(target, "$name.pcm").writeBytes(o)
            println("VOICE $name ${m / 16} ms")
        }
        println("VOICES kept ${names.count { File(target, "$it.pcm").exists() }} of ${names.size}")
    }
}
