package com.abdullah.visionbridge.data.gemini

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.PlaybackParams
import android.util.Base64
import com.abdullah.visionbridge.data.diagnostics.DiagnosticHub
import com.abdullah.visionbridge.domain.repository.ApiKeyStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Lets the user hear a Gemini voice before choosing it: the real voice, saying one sentence of
 * Arabic and English with a number, played at the chosen speech rate. Each voice's sentence is
 * fetched once per run of the app and then replayed from memory, so trying the speed slider
 * costs nothing.
 */
class VoicePreview(private val keys: ApiKeyStore) {
    enum class Result { PLAYED, NO_KEY, FAILED }

    private val client = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS).build()
    private val cache = ConcurrentHashMap<String, ByteArray>()
    @Volatile private var playing: AudioTrack? = null

    suspend fun play(voice: String?, speed: Float, previousModels: Boolean = false): Result {
        stop()
        val key = keys.get()?.takeIf { it.isNotBlank() } ?: return Result.NO_KEY
        val name = LiveVoices.resolve(voice)
        // The sample comes from the model that will speak: the same voice can differ between models.
        val model = if (previousModels) LiveTurnPolicy.PRIMARY_MODEL else LatestLive.MODEL
        val entry = "$model/${name.orEmpty()}"
        val pcm = cache[entry] ?: fetch(key, name, model)?.also { cache[entry] = it }
        DiagnosticHub.record("VOICE_PREVIEW", mapOf("voice" to (name ?: "default"), "model" to model, "speed" to speed,
            "fetched" to (pcm != null), "bytes" to pcm?.size))
        if (pcm == null || pcm.isEmpty()) return Result.FAILED
        return withContext(Dispatchers.IO) { if (playPcm(pcm, speed)) Result.PLAYED else Result.FAILED }
    }

    fun stop() {
        playing?.let { runCatching { it.pause(); it.flush(); it.release() } }
        playing = null
    }

    /** One short Live session: set up with the voice, ask for the sentence, collect the audio. */
    private suspend fun fetch(key: String, voice: String?, model: String): ByteArray? {
        val audio = ByteArrayOutputStream()
        val done = CompletableDeferred<Boolean>()
        val speech = JSONObject()
        if (model != LatestLive.MODEL) speech.put("languageCode", "ar-XA")
        if (voice != null) speech.put("voiceConfig", JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", voice)))
        val setup = JSONObject().put("setup", JSONObject()
            .put("model", "models/$model")
            .put("generationConfig", JSONObject().put("responseModalities", JSONArray().put("AUDIO"))
                .apply { if (model != LatestLive.MODEL) put("temperature", 0) }
                .apply { if (speech.length() > 0) put("speechConfig", speech) })
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text",
                "Say the user's sentence aloud exactly as written, once, with nothing before or after it.")))))
        val sentence = JSONObject().put("clientContent", JSONObject()
            .put("turns", JSONArray().put(JSONObject().put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", LiveVoices.sample(voice))))))
            .put("turnComplete", true))
        val socket = client.newWebSocket(Request.Builder().url(ENDPOINT).header("x-goog-api-key", key).build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) { webSocket.send(setup.toString()) }
                override fun onMessage(webSocket: WebSocket, text: String) = handle(webSocket, text)
                override fun onMessage(webSocket: WebSocket, bytes: ByteString) = handle(webSocket, bytes.utf8())
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { done.complete(false) }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    if (!done.isCompleted) DiagnosticHub.record("VOICE_PREVIEW_CLOSED", mapOf("model" to model, "code" to code, "reason" to reason))
                    done.complete(synchronized(audio) { audio.size() > 0 })
                    webSocket.close(1000, null)
                }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { done.complete(audio.size() > 0) }

                fun handle(webSocket: WebSocket, raw: String) {
                    val root = runCatching { JSONObject(raw) }.getOrNull() ?: return
                    if (root.has("setupComplete")) webSocket.send(sentence.toString())
                    val server = root.optJSONObject("serverContent") ?: return
                    server.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                        for (i in 0 until parts.length()) {
                            val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                            if (!inline.optString("mimeType").startsWith("audio/pcm")) continue
                            runCatching { Base64.decode(inline.optString("data"), Base64.DEFAULT) }.getOrNull()
                                ?.takeIf { it.size >= 2 && it.size % 2 == 0 }?.let { synchronized(audio) { audio.write(it) } }
                        }
                    }
                    // turnComplete, not generationComplete: the voice keeps streaming after generation ends.
                    if (LiveTurnEnd.endsTurn(server)) done.complete(true)
                }
            })
        val ok = withTimeoutOrNull(FETCH_TIMEOUT_MS) { done.await() } == true
        socket.close(1000, null)
        return synchronized(audio) { audio.toByteArray() }.takeIf { ok && it.isNotEmpty() }
    }

    private fun playPcm(pcm: ByteArray, speed: Float): Boolean {
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.size).build()
        }.getOrNull() ?: return false
        return try {
            track.write(pcm, 0, pcm.size)
            // The same pitch-preserving stretch the live player uses, so the preview sounds like reading will.
            runCatching { track.playbackParams = PlaybackParams().setSpeed(speed.coerceIn(0.5f, 2f)).setPitch(1f) }
            playing = track
            track.play()
            val durationMs = pcm.size * 500L / RATE / speed.coerceIn(0.5f, 2f)
            Thread.sleep(durationMs.toLong() + 200)
            true
        } catch (_: Exception) {
            false
        } finally {
            if (playing === track) playing = null
            runCatching { track.release() }
        }
    }

    private companion object {
        const val RATE = 24_000
        const val FETCH_TIMEOUT_MS = 15_000L
        const val ENDPOINT =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    }
}
