package com.abdullah.visionbridge.trial

import android.app.ActivityManager
import android.content.Context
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
import com.abdullah.visionbridge.di.AppContainer
import com.abdullah.visionbridge.domain.model.AnalysisMode
import com.abdullah.visionbridge.domain.model.AppSettings
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * The work without the network on a real phone: does the model load, how fast is it, what does it take, and what does
 * the user hear. Every step is written down as it ends, so that a run that is cut off has still told something.
 *
 * Pictures and sounds are pushed beside the app (VB_PICTURES); none belong in the repository.
 */
@RunWith(AndroidJUnit4::class)
class PhoneModelTrial {
    private val arguments = InstrumentationRegistry.getArguments()
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val pictures = File(arguments.getString("pictures") ?: "/sdcard/Download/vb")
    private val started = SystemClock.elapsedRealtime()
    private val out by lazy { File(context.getExternalFilesDir(null), "phone-trial.txt").apply { writeText("") } }

    private fun note(text: String) {
        val line = "%6.1f %s".format((SystemClock.elapsedRealtime() - started) / 1000.0, text)
        android.util.Log.i("VBTRIAL", line)
        runCatching { out.appendText(line + "\n") }
    }

    private fun state(): String {
        val memory = Debug.MemoryInfo().also(Debug::getMemoryInfo)
        val free = ActivityManager.MemoryInfo().also { context.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
        val heat = if (Build.VERSION.SDK_INT >= 29) context.getSystemService(PowerManager::class.java).currentThermalStatus else -1
        return "pss ${memory.totalPss / 1024} MB, free ${free.availMem shr 20} of ${free.totalMem shr 20} MB, heat $heat"
    }

    /** Fetches what the app would fetch, and checks it the same way. */
    private fun fetch(url: String, to: File, sha: String): Boolean {
        if (to.exists()) return true
        val client = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build()
        val begun = SystemClock.elapsedRealtime(); val digest = MessageDigest.getInstance("SHA-256")
        client.newCall(Request.Builder().url(url).build()).execute().use { reply ->
            if (!reply.isSuccessful) { note("download ${to.name} refused ${reply.code}"); return false }
            to.parentFile!!.mkdirs()
            reply.body.byteStream().use { input -> to.outputStream().use { file ->
                val block = ByteArray(1 shl 20)
                while (true) { val n = input.read(block); if (n < 0) break; digest.update(block, 0, n); file.write(block, 0, n) }
            } }
        }
        val right = digest.digest().joinToString("") { "%02x".format(it) } == sha
        note("downloaded ${to.name} ${to.length() shr 20} MB in ${(SystemClock.elapsedRealtime() - begun) / 1000} s, right: $right")
        return right
    }

    private fun ask(engine: Engine, shown: List<Content>, prompt: String, most: Int): String {
        val begun = SystemClock.elapsedRealtime(); var first = 0L; val text = StringBuilder(); var pieces = 0
        engine.createConversation(ConversationConfig(samplerConfig = SamplerConfig(topK = 1, topP = 1.0, temperature = 0.0), maxOutputToken = most)).use { talk ->
            runBlocking { talk.sendMessageAsync(Contents.of(shown + Content.Text(prompt))).collect { message ->
                if (first == 0L) first = SystemClock.elapsedRealtime() - begun
                pieces++
                message.contents.contents.filterIsInstance<Content.Text>().forEach { text.append(it.text) }
            } }
        }
        val all = SystemClock.elapsedRealtime() - begun
        return "first $first ms, all $all ms, ${"%.1f".format((pieces - 1) * 1000.0 / (all - first).coerceAtLeast(1))} pieces/s | ${text.toString().replace('\n', '/')}"
    }

    /** One size on one processor: cold and warm start, a description, a page, a question. */
    private fun measure(name: String, model: File, graphics: Boolean) = runCatching {
        fun open(): Engine { val begun = SystemClock.elapsedRealtime()
            val on = if (graphics) Backend.GPU() else Backend.CPU(4)
            return Engine(EngineConfig(model.path, backend = on, visionBackend = on, audioBackend = Backend.CPU(4), maxNumTokens = 2_048,
                cacheDir = File(context.noBackupFilesDir, "phone-vision").apply { mkdirs() }.path)).also { it.initialize(); note("$name opened in ${SystemClock.elapsedRealtime() - begun} ms, ${state()}") } }
        open().close()
        open().use { engine ->
            fun picture(file: String) = Content.ImageBytes(File(pictures, file).readBytes())
            note("$name describes: " + ask(engine, listOf(picture("f49.jpg")), PhoneLane.describeWith(com.abdullah.visionbridge.domain.model.SceneDescriptionStyle.BRIEF, emptyList()), 120))
            note("$name reads: " + ask(engine, listOf(picture("f79.jpg")), PhoneLane.READ, 500))
            note("$name hears: " + ask(engine, listOf(Content.AudioBytes(com.abdullah.visionbridge.data.phone.PhoneCompanion.wav(File(pictures, "box.pcm").readBytes()))), com.abdullah.visionbridge.data.phone.PhoneCompanion.LISTEN, 60))
            note("$name after: ${state()}")
        }
    }.onFailure { note("$name FAILED ${it.toString().take(300)}") }

    @Test fun measures() {
        note("${Build.MANUFACTURER} ${Build.MODEL} sdk ${Build.VERSION.SDK_INT} ${Build.HARDWARE} ${if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else ""}, ${state()}")
        val small = File(context.getExternalFilesDir("phone-model"), "e2b.litertlm")
        val large = File(context.getExternalFilesDir("phone-model"), PhoneModel.FILE)
        val sizes = (arguments.getString("sizes") ?: "e4b").split("+")
        if ("e2b" in sizes && fetch("https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/c6a1202a829ddd234650c1adaebfa7215c935c8b/gemma-4-E2B-it.litertlm", small, "3bbd6af6e175fec302cf1a0ebbbf13a0dd15a446215e20abec980042d9f27415"))
            for (on in (arguments.getString("on") ?: "gpu").split("+")) measure("e2b/$on", small, on == "gpu")
        if ("e4b" in sizes && fetch(PhoneModel.URL, large, PhoneModel.SHA256)) {
            for (on in (arguments.getString("on") ?: "gpu").split("+")) measure("e4b/$on", large, on == "gpu")
            if (arguments.getString("day") != "no") day()
        }
        note("over, ${state()}")
    }

    /** What the user hears, through the app's own lane and companion, with the phone's own small reader. */
    private fun day() = runBlocking {
        context.getSharedPreferences("phone_model", Context.MODE_PRIVATE).edit().putString("checked", PhoneModel.SHA256).commit()
        val container = AppContainer(context)
        var until = 0L
        val mouth = object : PhoneVoice {
            override val speaking get() = SystemClock.elapsedRealtime() < until
            override fun say(text: String) { until = maxOf(SystemClock.elapsedRealtime(), until) + 380L * text.split(Regex("\\s+")).size; note("   SAYS ${text.replace('\n', '/')}") }
            override fun dropRest() { until = minOf(until, SystemClock.elapsedRealtime() + 1_500) }
            override fun hush() { until = 0 }
        }
        val begun = SystemClock.elapsedRealtime()
        container.localOcrEngine.ensureLoaded().getOrThrow(); note("small reader ready in ${SystemClock.elapsedRealtime() - begun} ms")
        val vision: SeeingModel = PhoneVision(context, PhoneModel(context)); vision.prepare(); note("model ready on ${(vision as PhoneVision).backend}")
        val views = ClearView(); val lane = PhoneLane(CoroutineScope(SupervisorJob() + Dispatchers.Default), container.smallReader, vision, mouth, { _, _ -> })
        suspend fun watch(name: String, seconds: Int, mode: AnalysisMode) {
            val view = BitmapFactory.decodeFile(File(pictures, "$name.jpg").path) ?: return note("no picture $name")
            val one = SystemClock.elapsedRealtime(); val spots = container.smallReader.locate(view); val two = SystemClock.elapsedRealtime(); container.smallReader.read(view)
            note(">> $name $mode, small reader finds ${spots?.size} in ${two - one} ms, reads in ${SystemClock.elapsedRealtime() - two} ms")
            val end = SystemClock.elapsedRealtime() + seconds * 1000
            while (SystemClock.elapsedRealtime() < end) { views.offer(view, SystemClock.elapsedRealtime()); lane.frame(view, SystemClock.elapsedRealtime(), AppSettings(mode = mode, onPhone = true), views); Thread.sleep(120) }
            view.recycle()
        }
        for (name in listOf("f58", "f79", "f64", "f18")) watch(name, if (name == "f58") 8 else 22, AnalysisMode.TEXT_READING)
        for (name in listOf("f57", "f49")) watch(name, 12, AnalysisMode.SCENE_DESCRIPTION)
        lane.stop()
        val view = BitmapFactory.decodeFile(File(pictures, "f58.jpg").path)
        note(">> asks"); PhoneCompanionTrial.ask(container.smallReader, vision, mouth, view, File(pictures, "perfume.pcm").readBytes(), 14) { note("   $it") }
        vision.release()
    }
}
