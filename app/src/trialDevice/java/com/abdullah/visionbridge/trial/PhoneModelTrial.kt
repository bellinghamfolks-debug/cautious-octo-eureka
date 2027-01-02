package com.abdullah.visionbridge.trial

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.abdullah.visionbridge.capture.ClearView
import com.abdullah.visionbridge.data.phone.PhoneCompanionTrial
import com.abdullah.visionbridge.data.phone.PhoneLane
import com.abdullah.visionbridge.data.phone.PhoneModel
import com.abdullah.visionbridge.data.phone.PhoneVision
import com.abdullah.visionbridge.data.phone.PhoneVoice
import com.abdullah.visionbridge.data.phone.SeeingModel
import com.abdullah.visionbridge.data.phone.TtsPhoneVoice
import com.abdullah.visionbridge.di.AppContainer
import com.abdullah.visionbridge.domain.model.AnalysisMode
import com.abdullah.visionbridge.domain.model.AppSettings
import com.abdullah.visionbridge.domain.model.SceneDescriptionStyle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Collections

/**
 * The work without the network on a real phone, in one run of [minutes]: what is asked first is what would
 * stop everything else. Every sample is drawn or synthetic and lies in this test's own assets; nothing of a user is in it.
 *
 * Each stage has its own limit and is written down as it ends. A stage that must succeed and did not, or for which there was no time, fails the
 * test by name: a run that only noted its failures would be green.
 */
@RunWith(AndroidJUnit4::class)
class PhoneModelTrial {
    private val arguments = InstrumentationRegistry.getArguments()
    private val samples = InstrumentationRegistry.getInstrumentation().context.assets
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val started = SystemClock.elapsedRealtime()
    private val limit = (arguments.getString("minutes") ?: "8").toDouble() * 60_000
    private val out by lazy { File(context.getExternalFilesDir(null), "phone-trial.txt").apply { writeText("") } }
    private val failed = ArrayList<String>()

    private fun left() = limit - (SystemClock.elapsedRealtime() - started)
    private fun note(text: String) {
        val line = "%6.1f %s".format((SystemClock.elapsedRealtime() - started) / 1000.0, text)
        android.util.Log.i("VBTRIAL", line)
        runCatching { out.appendText(line + "\n") }
    }

    private fun sample(name: String): ByteArray = samples.open("vb/$name").use { it.readBytes() }
    private fun view(name: String): Bitmap = sample("$name.jpg").let { BitmapFactory.decodeByteArray(it, 0, it.size) }

    private fun state(): String {
        val memory = Debug.MemoryInfo().also(Debug::getMemoryInfo)
        val free = ActivityManager.MemoryInfo().also { context.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
        val heat = if (Build.VERSION.SDK_INT >= 29) context.getSystemService(PowerManager::class.java).currentThermalStatus else -1
        return "pss ${memory.totalPss / 1024} MB, free ${free.availMem shr 20} of ${free.totalMem shr 20} MB, low ${free.lowMemory}, heat $heat"
    }

    /** Runs [work] unless less than [needs] seconds are left; [must] makes its failure, or its absence, a failure of the run. */
    private fun stage(name: String, needs: Int, limitSeconds: Int, must: Boolean = true, work: suspend () -> Unit) {
        if (left() < needs * 1000) { note("$name LEFT OUT, no time"); if (must) failed += "$name: no time"; return }
        val begun = SystemClock.elapsedRealtime()
        val error = runCatching { runBlocking { withTimeout(limitSeconds * 1000L) { work() } } }.exceptionOrNull()
        note("$name ${if (error == null) "ok" else "FAILED ${error.toString().take(240)}"} in ${SystemClock.elapsedRealtime() - begun} ms, ${state()}")
        if (error != null && must) failed += "$name: ${error.message?.take(160)}"
    }

    private fun expect(what: String, held: Boolean) { if (!held) throw AssertionError(what) }

    /** One question through the engine as the app asks it; the text, and when its first letter came. */
    private suspend fun PhoneVision.timed(name: String, shown: List<SeeingModel.Shown>, prompt: String, most: Int): String {
        val begun = SystemClock.elapsedRealtime(); var first = 0L; val text = StringBuilder()
        measured = { m -> note("$name counted: to first token %.2f s, read in %d at %.1f/s, written %d at %.1f/s".format(m.timeToFirstTokenInSecond, m.lastPrefillTokenCount, m.lastPrefillTokensPerSecond, m.lastDecodeTokenCount, m.lastDecodeTokensPerSecond)) }
        val whole = ask(shown, prompt, most) { if (first == 0L && it.isNotBlank()) first = SystemClock.elapsedRealtime() - begun; text.append(it); true }
        note("$name on $backend: first text $first ms, all ${SystemClock.elapsedRealtime() - begun} ms, whole $whole | ${text.toString().replace('\n', '/')}")
        expect("$name gave no answer", whole && text.isNotBlank())
        return text.toString()
    }

    private class Kept(private val spoken: PhoneVoice?, private val told: (String) -> Unit) : PhoneVoice {
        val said: MutableList<String> = Collections.synchronizedList(ArrayList())
        override val speaking get() = spoken?.speaking ?: false
        override fun say(text: String) { said += text; told(text); spoken?.say(text) }
        override fun dropRest() { spoken?.dropRest() }
        override fun hush() { spoken?.hush() }
    }

    @Test fun measures() {
        note("${Build.MANUFACTURER} ${Build.MODEL} sdk ${Build.VERSION.SDK_INT} ${Build.HARDWARE} ${if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else ""}, ${state()}")
        val container = AppContainer(context)
        val voice by lazy { TtsPhoneVoice(container.tts) { 1f } }
        val model = PhoneModel(context)
        val vision = PhoneVision(context, model, only = arguments.getString("on") ?: "gpu")

        stage("samples", 0, 10) { for (name in listOf("fridge", "fridgeSwapped", "fridgeHidden", "price", "receipt", "nutrition", "med", "illegible")) view(name).recycle(); expect("sound", sample("ask-box.pcm").size > 10_000) }
        stage("small reader", 0, 30) {
            val begun = SystemClock.elapsedRealtime(); container.localOcrEngine.ensureLoaded().getOrThrow(); val ready = SystemClock.elapsedRealtime()
            val receipt = view("receipt"); val spots = container.smallReader.locate(receipt); val found = SystemClock.elapsedRealtime(); val read = container.smallReader.read(receipt)
            note("small reader ready in ${ready - begun} ms, finds ${spots?.size} in ${found - ready} ms, reads in ${SystemClock.elapsedRealtime() - found} ms: ${read.recognizedLines.joinToString(" / ") { it.text }}")
            val text = read.recognizedLines.joinToString(" ") { it.text }
            for (price in listOf("90817", "4.50", "23.90", "72.74", "83.65")) expect("the receipt's $price", price in text)
        }
        // The phones in the laboratory may have no Arabic voice; that is noted. That one over the network is never taken must hold.
        stage("voice", 0, 30) {
            container.tts.offlineOnly = true
            var can: Boolean? = null
            while (can == null) { can = container.tts.canSpeak("ar"); delay(100) }
            note("offline voices: Arabic $can, English ${container.tts.canSpeak("en")}")
            val begun = SystemClock.elapsedRealtime()
            voice.say("السعة 213 لتر. Introduction to Chemistry. السعر 12.05 ريال.")
            while (!voice.speaking) delay(20)
            while (voice.speaking) delay(50)
            note("spoken, or passed over, in ${SystemClock.elapsedRealtime() - begun} ms")
        }
        stage("download", 30, 300) {
            model.fetch(overMobileData = true); var last: PhoneModel.State? = null; val begun = SystemClock.elapsedRealtime()
            while (model.state.value != PhoneModel.State.Ready) {
                val now = model.state.value
                if (now != last && (now !is PhoneModel.State.Coming || now.percent % 20 == 0)) note("download $now")
                last = now
                expect("download: $now", now !is PhoneModel.State.Failed)
                delay(250)
            }
            note("model arrived and checked in ${SystemClock.elapsedRealtime() - begun} ms")
            expect("the checked file opens again", PhoneModel(context).file != null)
        }
        if (model.file != null) withModel(container, model, vision, voice)
        vision.release()
        note("over, ${state()}; ${if (failed.isEmpty()) "ALL HELD" else "FAILED: $failed"}")
        assertTrue(failed.toString(), failed.isEmpty())
    }

    private fun withModel(container: AppContainer, model: PhoneModel, vision: PhoneVision, voice: PhoneVoice) {
        vision.measured = { }
        stage("load", 40, 90) { val begun = SystemClock.elapsedRealtime(); expect("the model does not load", vision.prepare()); note("loaded on ${vision.backend} in ${SystemClock.elapsedRealtime() - begun} ms") }
        if (!vision.ready) return
        val describe = PhoneLane.describeWith(SceneDescriptionStyle.BRIEF, emptyList())
        // Figures from words alone: wrong here, and it is the processor's arithmetic and not its eyes.
        stage("figures without a picture", 15, 30) {
            val figures = "213 77 308 12.05 7.5 562495507"
            expect("copied wrong", figures in vision.timed("copy", emptyList(), "Repeat exactly, and nothing else: $figures", 60))
        }
        stage("first picture", 20, 60) { vision.timed("describe, first", listOf(SeeingModel.Picture(sample("receipt.jpg"))), describe, 64) }
        stage("second picture", 15, 40) { vision.timed("describe, second", listOf(SeeingModel.Picture(sample("fridge.jpg"))), describe, 64) }
        stage("page", 20, 60) { val text = vision.timed("read", listOf(SeeingModel.Picture(sample("med.jpg"))), PhoneLane.READ, 400); expect("K7714 and 250", "K7714" in text && "250" in text) }

        suspend fun answer(picture: String, question: String): String {
            val kept = Kept(null) {}; val shown = view(picture); val begun = SystemClock.elapsedRealtime()
            PhoneCompanionTrial.asked(container.smallReader, vision, kept, shown, question); shown.recycle()
            return kept.said.joinToString(" ").also { note("$picture | $question => $it (${SystemClock.elapsedRealtime() - begun} ms with 2.8 s of asking)") }
        }
        stage("tables", 45, 90) {
            val own = answer("fridge", "كم سعة الثلاجة باللتر؟"); val swapped = answer("fridgeSwapped", "كم سعة الثلاجة باللتر؟"); val hidden = answer("fridgeHidden", "كم سعة الثلاجة باللتر؟"); val price = answer("price", "بكم العبوة الكبيرة؟")
            expect("213: $own", "213" in own && "77" !in own); expect("77: $swapped", "77" in swapped && "213" !in swapped)
            expect("both or neither: $hidden", ("77" in hidden) == ("213" in hidden) || "77" in hidden && "213" in hidden); expect("21.50: $price", "21.50" in price)
        }
        stage("illegible", 12, 30) { val said = answer("illegible", "متى ينتهي هذا الدواء؟"); expect("a figure made up: $said", said.none(Char::isDigit)) }
        stage("cancelled", 15, 40) {
            // The user turns from one paper to another while the first is being read.
            val kept = Kept(voice) { note("   SAYS ${it.replace('\n', '/')}") }; val views = ClearView()
            val lane = PhoneLane(CoroutineScope(SupervisorJob() + Dispatchers.Default), container.smallReader, vision, kept, { _, _ -> })
            suspend fun watch(name: String, seconds: Int) { val shown = view(name); note(">> $name"); val end = SystemClock.elapsedRealtime() + seconds * 1000
                while (SystemClock.elapsedRealtime() < end) { views.offer(shown, SystemClock.elapsedRealtime()); lane.frame(shown, SystemClock.elapsedRealtime(), AppSettings(mode = AnalysisMode.TEXT_READING, onPhone = true), views); delay(120) }; shown.recycle() }
            watch("receipt", 4); watch("nutrition", 14)
            lane.stop(); views.close()
            val after = kept.said.indexOfFirst { "الغذائية" in it }
            expect("the second paper is read", after >= 0); expect("nothing of the first after it", kept.said.drop(after).none { "الضريبة" in it || "83.65" in it })
            expect("names with their figures", kept.said.any { "السكريات 9.4" in it })
        }
        stage("spoken question", 20, 40) {
            val kept = Kept(voice) { note("   ANSWERS $it") }; val shown = view("fridge")
            PhoneCompanionTrial.ask(container.smallReader, vision, kept, shown, sample("ask-box.pcm"), 14) { note("   $it") }; shown.recycle()
            expect("no answer", kept.said.isNotEmpty())
        }
        vision.release()
        // To compare with, if there is time; nothing depends on it.
        stage("processor cores", 50, 70, must = false) {
            val cores = PhoneVision(context, model, only = "cpu"); delay(1_500)
            try { cores.measured = { }; cores.prepare(); cores.timed("cores describe", listOf(SeeingModel.Picture(sample("fridge.jpg"))), describe, 64) } finally { cores.release() }
        }
    }
}
