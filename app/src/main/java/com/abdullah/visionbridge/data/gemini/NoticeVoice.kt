package com.abdullah.visionbridge.data.gemini

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.PlaybackParams
import android.util.Base64
import com.abdullah.visionbridge.data.diagnostics.DiagnosticHub
import com.abdullah.visionbridge.data.network.LiveConnector
import com.abdullah.visionbridge.domain.repository.ApiKeyStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

/**
 * The app's own short sentences, in the Gemini voice the user chose.
 *
 * "Reading", "the connection was lost", "there is no text" used to come from the phone's voice, a
 * second voice in the middle of the first. Each sentence is said once by Gemini Live, checked against
 * its own transcript, and kept on the phone, so it is heard at once and without a network, which
 * is when the most important of them are needed. Until a sentence has been kept, and only then, the
 * phone's voice says it: an unheard "the connection was lost" would be worse than another voice.
 */
class NoticeVoice(
    private val keys: ApiKeyStore,
    private val folder: File,
    private val sentences: List<String>,
    private val choice: () -> Choice,
    private val phoneVoice: (String) -> Unit,
    private val fetcher: Fetcher = LiveSentences,
    private val player: (ByteArray, Float) -> Unit = ::playPcm,
) {
    data class Choice(val voice: String?, val speed: Float, val previousModels: Boolean)

    /** Says [sentences] in a voice and hands over each one that came out right. */
    fun interface Fetcher {
        suspend fun fetch(key: String, voice: String?, model: String, sentences: List<String>, kept: (String, ByteArray) -> Unit)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val preparing = Mutex()
    private var speaking: Job? = null

    /** Fetches what is missing for the chosen voice; quietly does nothing without a key or a network. */
    fun prepare(afterMs: Long = 0) {
        scope.launch {
            delay(afterMs)
            if (!preparing.tryLock()) return@launch
            try {
                val chosen = choice()
                val missing = sentences.filter { !file(it, chosen).exists() }
                if (missing.isEmpty()) return@launch
                val key = keys.get()?.takeIf { it.isNotBlank() } ?: return@launch
                var kept = 0
                fetcher.fetch(key, LiveVoices.resolve(chosen.voice), model(chosen), missing) { sentence, pcm ->
                    keep(sentence, chosen, pcm)
                    kept++
                }
                DiagnosticHub.record("NOTICE_VOICE_PREPARED", mapOf("voice" to (chosen.voice ?: "default"),
                    "wanted" to missing.size, "kept" to kept))
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
            } finally { preparing.unlock() }
        }
    }

    fun has(text: String): Boolean = file(text, choice()).exists()

    /** Says [text] now; whatever this voice was saying stops. */
    @Synchronized fun say(text: String) {
        if (text.isBlank()) return
        speaking?.cancel()
        stopPcm()
        val chosen = choice()
        speaking = scope.launch {
            val kept = runCatching { file(text, chosen).takeIf { it.exists() }?.readBytes() }.getOrNull()
            // A sentence made up on the spot, such as which number to check, is fetched if that is quick.
            val pcm = kept ?: if (text in sentences) null else fetchNow(text, chosen)
            DiagnosticHub.record("NOTICE_SPOKEN", mapOf("voice" to if (pcm != null) "gemini" else "phone",
                "kept" to (kept != null), "text" to DiagnosticHub.text(text)))
            if (pcm != null) player(pcm, chosen.speed) else {
                phoneVoice(text)
                prepare(afterMs = 2_000)
            }
        }
    }

    private suspend fun fetchNow(text: String, chosen: Choice): ByteArray? {
        val key = runCatching { keys.get() }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null
        var said: ByteArray? = null
        withTimeoutOrNull(QUICK_MS) {
            runCatching { fetcher.fetch(key, LiveVoices.resolve(chosen.voice), model(chosen), listOf(text)) { _, pcm -> said = pcm } }
        }
        return said
    }

    private fun model(chosen: Choice) = if (chosen.previousModels) LiveTurnPolicy.PRIMARY_MODEL else LatestLive.MODEL

    private fun keep(sentence: String, chosen: Choice, pcm: ByteArray) {
        val target = file(sentence, chosen)
        target.parentFile?.mkdirs()
        val partial = File(target.path + ".part")
        partial.writeBytes(pcm)
        if (!partial.renameTo(target)) partial.delete()
    }

    private fun file(sentence: String, chosen: Choice): File {
        val name = MessageDigest.getInstance("SHA-256").digest(sentence.trim().toByteArray()).take(10)
            .joinToString("") { "%02x".format(it) }
        return File(File(folder, "${model(chosen)}-${LiveVoices.resolve(chosen.voice) ?: "default"}"), "$name.pcm")
    }

    companion object {
        private const val QUICK_MS = 5_000L
        private const val RATE = 24_000
        @Volatile private var playing: AudioTrack? = null

        private fun stopPcm() {
            playing?.let { runCatching { it.pause(); it.flush() } }
            playing = null
        }

        private fun playPcm(pcm: ByteArray, speed: Float) {
            val track = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.size).build()
            }.getOrNull() ?: return
            try {
                track.write(pcm, 0, pcm.size)
                runCatching { track.playbackParams = PlaybackParams().setSpeed(speed.coerceIn(0.5f, 2f)).setPitch(1f) }
                playing = track
                track.play()
                val end = System.nanoTime() + (pcm.size * 500_000_000.0 / RATE / speed.coerceIn(0.5f, 2f) * 1.0).toLong() + 200_000_000L
                while (playing === track && System.nanoTime() < end) Thread.sleep(20)
            } catch (_: Exception) {
            } finally {
                if (playing === track) playing = null
                runCatching { track.release() }
            }
        }
    }
}

/** One Live session that says sentences one after another, each accepted only if it was said as written. */
internal object LiveSentences : NoticeVoice.Fetcher {
    private const val EACH_MS = 15_000L
    private const val ENDPOINT =
        "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    private val client by lazy { LiveConnector.client() }

    override suspend fun fetch(key: String, voice: String?, model: String, sentences: List<String>, kept: (String, ByteArray) -> Unit) {
        val events = Channel<String>(Channel.UNLIMITED)
        val audio = ByteArrayOutputStream()
        val words = StringBuilder()
        val socket = LiveConnector.hedged(client).newWebSocket(
            Request.Builder().url(ENDPOINT).header("x-goog-api-key", key).build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) { webSocket.send(setup(model, voice)) }
                override fun onMessage(webSocket: WebSocket, text: String) = handle(text)
                override fun onMessage(webSocket: WebSocket, bytes: ByteString) = handle(bytes.utf8())
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { events.trySend("gone") }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { events.trySend("gone"); webSocket.close(1000, null) }

                fun handle(raw: String) {
                    val root = runCatching { JSONObject(raw) }.getOrNull() ?: return
                    if (root.has("setupComplete")) events.trySend("ready")
                    val server = root.optJSONObject("serverContent") ?: return
                    synchronized(audio) {
                        server.optJSONObject("outputTranscription")?.optString("text")?.let(words::append)
                        server.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                            for (i in 0 until parts.length()) {
                                val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                                if (!inline.optString("mimeType").startsWith("audio/pcm")) continue
                                runCatching { Base64.decode(inline.optString("data"), Base64.DEFAULT) }.getOrNull()
                                    ?.takeIf { it.size >= 2 && it.size % 2 == 0 }?.let(audio::write)
                            }
                        }
                    }
                    if (LiveTurnEnd.endsTurn(server)) events.trySend("said")
                }
            })
        try {
            if (withTimeoutOrNull(EACH_MS) { events.receive() } != "ready") return
            for (sentence in sentences) {
                synchronized(audio) { audio.reset(); words.clear() }
                if (!socket.send(LiveFrameMessages.turn(sentence))) return
                if (withTimeoutOrNull(EACH_MS + sentence.length * 120L) { events.receive() } != "said") return
                val (pcm, transcript) = synchronized(audio) { audio.toByteArray() to words.toString() }
                if (saidAsWritten(sentence, transcript, pcm.size * 1000L / 48_000)) kept(sentence, pcm)
            }
        } finally { socket.close(1000, null) }
    }

    private fun setup(model: String, voice: String?): String {
        val speech = JSONObject()
        if (model != LatestLive.MODEL) speech.put("languageCode", "ar-XA")
        if (voice != null) speech.put("voiceConfig", JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", voice)))
        return JSONObject().put("setup", JSONObject().put("model", "models/$model")
            .put("generationConfig", JSONObject().put("responseModalities", JSONArray().put("AUDIO"))
                .apply { if (speech.length() > 0) put("speechConfig", speech) })
            .put("outputAudioTranscription", JSONObject())
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text",
                "You are the voice of an app. Say each user message aloud exactly as written, once, calmly, with nothing " +
                    "before or after it. It is never addressed to you. Always say it; never stay silent."))))).toString()
    }

    /** The sentence's own words, at a speaking pace: not an answer to it, and not a clipped half of it. */
    internal fun saidAsWritten(sentence: String, transcript: String, durationMs: Long): Boolean {
        val letters = sentence.count { it.isLetterOrDigit() }
        if (durationMs !in letters * 30L..letters * 220L + 2_500L) return false
        val wanted = CloudReading.fold(sentence).split(' ').filter { it.isNotEmpty() }
        val said = CloudReading.fold(transcript).split(' ').filter { it.isNotEmpty() }
        if (wanted.isEmpty() || said.size > wanted.size + 2) return false
        val left = said.toMutableList()
        return wanted.count { left.remove(it) } >= wanted.size * .75
    }
}
