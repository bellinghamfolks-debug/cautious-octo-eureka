package com.abdullah.visionbridge.trial

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.abdullah.visionbridge.capture.ClearView
import com.abdullah.visionbridge.data.phone.PhoneCompanionTrial
import com.abdullah.visionbridge.data.phone.PhoneLane
import com.abdullah.visionbridge.data.phone.PhoneModel
import com.abdullah.visionbridge.data.phone.PhoneVision
import com.abdullah.visionbridge.data.phone.PhoneVoice
import com.abdullah.visionbridge.di.AppContainer
import com.abdullah.visionbridge.domain.model.AnalysisMode
import com.abdullah.visionbridge.domain.model.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.nio.file.Files
import java.time.Duration

/**
 * A blind user without the network: the app's own lane, its reader and the language model itself, on this machine.
 *
 * VB_LOCAL holds the pictures, the model and the word lists, none of which belong in the repository. VB_DAY lists what
 * the glasses look at: "picture:seconds" one after another, or "picture?question.pcm" for the companion.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneLaneTrial {
    private val started = System.nanoTime()
    private fun now() = (System.nanoTime() - started) / 1_000_000

    /** Speaks as fast as the phone would: a word takes about 380 ms. */
    private inner class Mouth(private val out: File) : PhoneVoice {
        private val queue = ArrayDeque<String>()
        @Volatile private var until = 0L
        override val speaking get() = now() < until
        @Synchronized override fun say(text: String) {
            val starts = maxOf(now(), until)
            until = starts + 380L * text.split(Regex("\\s+")).size
            queue.addLast(text)
            log("says", "at" to starts, "text" to text)
        }
        @Synchronized override fun dropRest() { until = minOf(until, now() + 1_500); log("drops") }
        @Synchronized override fun hush() { if (speaking) log("hushed"); until = now() }
        @Synchronized fun log(what: String, vararg fields: Pair<String, Any>) =
            out.appendText(JSONObject().put("t", now()).put("type", what).apply { fields.forEach { (k, v) -> put(k, v) } }.toString() + "\n")
    }

    @Test fun day() = runBlocking {
        val folder = System.getenv("VB_LOCAL")?.let(::File)
        assumeTrue(folder != null)
        val ticking = Thread { var last = System.nanoTime(); while (true) { Thread.sleep(4); val t = System.nanoTime(); ShadowSystemClock.advanceBy(Duration.ofNanos(t - last)); last = t } }.apply { isDaemon = true; start() }
        val context: Context = RuntimeEnvironment.getApplication()
        val container = AppContainer(context)
        com.abdullah.visionbridge.data.diagnostics.DiagnosticHub.initialize(container.diagnostics)
        com.abdullah.visionbridge.data.diagnostics.DiagnosticHub.startSession(emptyMap())
        container.localOcrEngine.ensureLoaded().getOrThrow()
        LocalReadingBench.withWholeDictionaries(container.localOcrEngine, File(folder, "sets"))
        if (System.getenv("VB_NO_MODEL") == null) {
            val at = File(context.getExternalFilesDir("phone-model"), PhoneModel.FILE)
            Files.createSymbolicLink(at.toPath(), File(folder, "vlm/e4b.litertlm").toPath())
            context.getSharedPreferences("phone_model", Context.MODE_PRIVATE).edit().putString("checked", PhoneModel.SHA256).commit()
        }
        val vision = PhoneVision(context, PhoneModel(context))
        val out = File(System.getenv("VB_OUT")!!).apply { writeText("") }
        val mouth = Mouth(out); val views = ClearView()
        if (vision.available && System.getenv("VB_COLD") == null) { val opened = vision.prepare(); if (!opened) com.google.ai.edge.litertlm.Engine(com.google.ai.edge.litertlm.EngineConfig(File(folder, "vlm/e4b.litertlm").path, backend = com.google.ai.edge.litertlm.Backend.CPU(4))).initialize(); mouth.log("model", "backend" to vision.backend) }
        val lane = PhoneLane(CoroutineScope(SupervisorJob() + Dispatchers.Default), container.smallReader, vision, mouth, { _, _ -> })
        val mode = if (System.getenv("VB_MODE") == "scene") AnalysisMode.SCENE_DESCRIPTION else AnalysisMode.TEXT_READING
        val settings = AppSettings(mode = mode, onPhone = true)
        for (part in System.getenv("VB_DAY")!!.split(",")) {
            val name = part.substringBefore(':').substringBefore('?')
            if (name == "hush") { mouth.log("hushAsked"); lane.hush(); continue }
            val file = listOf("png", "jpg").map { File(folder, "sets/all/$name.$it") }.firstOrNull { it.exists() }
            val view = file?.let { BitmapFactory.decodeFile(it.path) } ?: Bitmap.createBitmap(1628, 916, Bitmap.Config.ARGB_8888).apply { eraseColor(0xff5a6a60.toInt()) }
            mouth.log("looks", "picture" to name)
            if ('?' in part) PhoneCompanionTrial.ask(container.smallReader, vision, mouth, view, File(folder, "../trial/voice/" + part.substringAfter('?')).readBytes()) { mouth.log("status", "text" to it) }
            else {
                val end = now() + part.substringAfter(':').toLong() * 1000
                while (now() < end) { views.offer(view, ShadowSystemClock.currentTimeMillis()); lane.frame(view, android.os.SystemClock.elapsedRealtime(), settings, views); Thread.sleep(120) }
            }
            view.recycle()
        }
        mouth.log("over")
        lane.stop()
        Thread.sleep(1_500)
        context.filesDir.walk().plus(context.noBackupFilesDir.walk()).filter { it.name == "events.jsonl" }.forEach { file ->
            File(out.path + ".events").appendText(file.readLines().filter { "PHONE_" in it || "FAIL" in it || "PRINT_LOOK" in it }.joinToString("\n") + "\n") }
    }

    /** Written questions through the app's own companion: VB_DAY is "picture|question;picture|question". */
    @Test fun asks() = runBlocking {
        val folder = System.getenv("VB_LOCAL")?.let(::File)
        assumeTrue(folder != null)
        Thread { var last = System.nanoTime(); while (true) { Thread.sleep(4); val t = System.nanoTime(); ShadowSystemClock.advanceBy(Duration.ofNanos(t - last)); last = t } }.apply { isDaemon = true; start() }
        val context: Context = RuntimeEnvironment.getApplication()
        val container = AppContainer(context)
        container.localOcrEngine.ensureLoaded().getOrThrow()
        LocalReadingBench.withWholeDictionaries(container.localOcrEngine, File(folder, "sets"))
        Files.createSymbolicLink(File(context.getExternalFilesDir("phone-model"), PhoneModel.FILE).toPath(), File(folder, "vlm/e4b.litertlm").toPath())
        context.getSharedPreferences("phone_model", Context.MODE_PRIVATE).edit().putString("checked", PhoneModel.SHA256).commit()
        val vision = PhoneVision(context, PhoneModel(context), only = "cpu"); check(vision.prepare())
        val out = File(System.getenv("VB_OUT")!!).apply { writeText("") }
        for (part in System.getenv("VB_DAY")!!.split(";")) {
            val (name, question) = part.split("|")
            val view = BitmapFactory.decodeFile(listOf("tab", "all").flatMap { d -> listOf("png", "jpg").map { File(folder, "sets/$d/$name.$it") } }.first { it.exists() }.path)
            val said = java.util.Collections.synchronizedList(ArrayList<String>())
            val voice = object : PhoneVoice { override val speaking = false; override fun say(text: String) { said += text }; override fun dropRest() = Unit; override fun hush() = Unit }
            val begun = System.nanoTime()
            PhoneCompanionTrial.asked(container.smallReader, vision, voice, view, question)
            out.appendText(JSONObject().put("t", (System.nanoTime() - begun) / 1_000_000).put("type", "says").put("text", "$name | $question => ${said.joinToString(" / ")}").toString() + "\n")
            view.recycle()
        }
    }
}
