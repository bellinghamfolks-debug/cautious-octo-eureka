package com.abdullah.visionbridge.trial

import android.app.Application
import android.graphics.BitmapFactory
import com.abdullah.visionbridge.data.paddleocr.PaddleOcrEngine
import com.abdullah.visionbridge.data.paddleocr.RecognitionDictionary
import com.abdullah.visionbridge.domain.model.LocalReadingQuality
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * The phone's own reader on pictures with known print, on this machine and at no cost: the app's engine
 * itself, so that what is measured here is what the phone does, but for its speed.
 *
 * VB_LOCAL is a folder of pictures, none of which belong in the repository; what was read goes to its out.jsonl.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LocalReadingBench {
    @Test fun reads() = runBlocking {
        val folder = System.getenv("VB_LOCAL")?.let(::File)
        assumeTrue(folder != null)
        val engine = PaddleOcrEngine(RuntimeEnvironment.getApplication())
        engine.ensureLoaded().getOrThrow()
        withWholeDictionaries(engine, folder!!.parentFile!!)
        other(engine, "VB_DET", "detection"); other(engine, "VB_REC_EN", "latin"); other(engine, "VB_REC_AR", "arabic")
        val (part, parts) = (System.getenv("VB_SHARD") ?: "0/1").split("/").map(String::toInt)
        val out = File(System.getenv("VB_OUT") ?: "${folder.path}/out.jsonl").apply { writeText("") }
        for (file in folder.listFiles { f -> f.extension in listOf("jpg", "png") }!!.sortedBy { it.name }.filterIndexed { i, _ -> i % parts == part }) {
            val picture = BitmapFactory.decodeFile(file.path)
            val lines = JSONArray(); val started = System.nanoTime()
            val result = engine.read(picture, LocalReadingQuality.MAXIMUM, livePreview = true) { text, sure, _ ->
                lines.put(JSONObject().put("text", text).put("sure", sure.toDouble()).put("height", engine.lastLineHeightPx).put("place", engine.lastLinePlace?.let { JSONArray(listOf(it.left, it.top, it.right, it.bottom)) })) }
            out.appendText(JSONObject().put("picture", file.nameWithoutExtension).put("ms", (System.nanoTime() - started) / 1_000_000).put("text", result.text)
                .put("sure", result.confidence.toDouble()).put("boxes", result.detectedBoxCount).put("unreadable", result.unreadableLines)
                .put("zoom", JSONArray(engine.locateText(picture).orEmpty().let { b -> com.abdullah.visionbridge.data.gemini.TrialLook.at(b, picture.width, picture.height) }))
                .put("spots", JSONArray().apply { engine.locateText(picture).orEmpty().forEach { put(JSONArray(listOf(it.left, it.top, it.right, it.bottom))) } }).put("lines", lines).toString() + "\n")
            picture.recycle()
        }
    }

    /** Another model in the place of one of the app's, when it is being weighed whether it reads better. */
    private fun other(engine: PaddleOcrEngine, name: String, field: String) {
        val model = System.getenv(name)?.takeIf(String::isNotEmpty) ?: return
        val sessions = PaddleOcrEngine::class.java.getDeclaredField("sessions").apply { isAccessible = true }.get(engine)!!
        val options = ai.onnxruntime.OrtSession.SessionOptions().apply { setIntraOpNumThreads(2) }
        sessions.javaClass.getDeclaredField(field).apply { isAccessible = true }
            .set(sessions, ai.onnxruntime.OrtEnvironment.getEnvironment().createSession(model, options))
        System.getenv("${name}_WORDS")?.let { words ->
            sessions.javaClass.getDeclaredField(field + "Dictionary").apply { isAccessible = true }.set(sessions, RecognitionDictionary.parse(File(words).readText())) }
    }

    companion object {
        /**
         * The desktop build of ONNX Runtime hands over a model's own text cut short when it holds a letter outside the first
         * plane, so the last characters and the space are missing. The phone's build does not (76 of 76 lines of the
         * field had their spaces). The list is put right here, and only here.
         */
        internal fun withWholeDictionaries(engine: PaddleOcrEngine, folder: File) {
            val sessions = PaddleOcrEngine::class.java.getDeclaredField("sessions").apply { isAccessible = true }.get(engine)!!
            for ((field, name) in listOf("arabicDictionary" to "ar", "latinDictionary" to "en"))
                sessions.javaClass.getDeclaredField(field).apply { isAccessible = true }
                    .set(sessions, RecognitionDictionary.parse(File(folder, "character-$name.txt").readText()))
        }
    }
}
