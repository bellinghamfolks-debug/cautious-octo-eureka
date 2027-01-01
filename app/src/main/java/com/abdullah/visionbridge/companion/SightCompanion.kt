package com.abdullah.visionbridge.companion

import android.content.Context
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Base64
import com.abdullah.visionbridge.data.diagnostics.DiagnosticHub
import com.abdullah.visionbridge.capture.FocusDeparture
import com.abdullah.visionbridge.capture.BitmapFrames
import com.abdullah.visionbridge.capture.VisualTargetTracker
import com.abdullah.visionbridge.data.gemini.LiveFrameEncoder
import com.abdullah.visionbridge.domain.repository.ApiKeyStore
import kotlinx.coroutines.*
import okhttp3.*
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** One microphone, one current view and one bidirectional model session. No frame or transcript goes to diagnostics. */
internal class SightCompanion(
    context: Context,
    private val keys: ApiKeyStore,
    private val status: (String) -> Unit,
    private val terminal: (String) -> Unit,
    private val socketFactory: WebSocket.Factory? = null,
    audioFactory: (Context, (ByteArray) -> Unit, () -> Unit) -> DuplexAudio = ::CompanionAudio,
    /** The device's exact reader, for read_text_exactly. */
    private val readText: (suspend (Bitmap) -> List<String>)? = null,
    /** The one voice chosen for every mode, and the speech rate, from the app's settings. */
    private val voice: () -> String? = { null },
    private val speechRate: () -> Float = { 1f },
    /** Saves a voice the user asked for by name, so every mode uses it from now on. */
    private val chooseVoice: (String) -> Unit = {},
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val client = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS)
        .pingInterval(15, TimeUnit.SECONDS).build()
    private val prefs = CompanionPreferences(context.getSharedPreferences("sight_companion_preferences", Context.MODE_PRIVATE))
    private val memory = CompanionContext()
    /** Sightings between sessions, sealed under a Keystore key, only when the user asked for it. */
    private val storedSightings = com.abdullah.visionbridge.data.security.KeystoreSealedText(
        context, "vision_bridge_companion_sightings_v1", "sight_companion_sightings")
    /** The user's own items, medicines and places, sealed under a Keystore key; see [CompanionRegistry]. */
    private val sealedRegistry = com.abdullah.visionbridge.data.security.KeystoreSealedText(
        context, "vision_bridge_companion_registry_v1", "sight_companion_registry")
    private val registry = CompanionRegistry(load = { sealedRegistry.read() }, save = { text ->
        if (text.isBlank()) sealedRegistry.clear() else sealedRegistry.write(text)
    })
    private val guidance = GuidanceTone { SystemClock.elapsedRealtime() }
    /** A find or finger task in progress: frames go at the detailed size, once a second. */
    private var guiding: String? = null
    private var guidingSince = 0L
    /** Muted by a long press on the mode button: nothing from the microphone is sent. */
    @Volatile private var microphoneMuted = false
    private val haptics = CompanionHaptics(context) { SystemClock.elapsedRealtime() }
    private val approach = ApproachDetector()
    private val tone = runCatching { android.media.ToneGenerator(android.media.AudioManager.STREAM_VOICE_CALL, 85) }.getOrNull()
    private val departure = FocusDeparture()
    private val frames = CompanionFrames()
    private val tracker = VisualTargetTracker(.28, 24.0, 2, 22_000_000)
    private val encoder = LiveFrameEncoder()
    private val audio = audioFactory(context, ::microphone) { scope.launch { recoverAudio() } }
    private val inputText = StringBuilder()
    private val outputText = StringBuilder()
    private val pendingSpeech = UtteranceBuffer()
    private var handoverSpeech = false
    private var socket: WebSocket? = null
    private var reconnect: Job? = null
    private var handshake: Job? = null
    private var attempt = 0
    private var ready = false
    private var closed = false
    private var resume: String? = null
    private var model = CompanionProtocol.MODEL
    private var viewSeen: Long? = null
    private var sentFrame: Long? = null
    private var voiceAt = -10000L
    private var lastProbe = -30000L
    private var discardAudio = false
    private var focusToken: String? = null
    private var focusSentAt: Long? = null
    private var inlineFocusSupported = true
    private var lastStatus = ""
    private var audioFailures = 0
    private var memoryWindowAt = 0L
    private var resumeTime = 0L
    private var visionState: Boolean? = null
    private var waitingNotice = false
    private var obscuredSince: Long? = null
    private var congestedSince: Long? = null
    private var healthySince: Long? = null
    private var microphoneReported = false
    private var outputReported = false
    /** A copy of the last frame sent, for read_text_exactly; replaced at most once a second. */
    private var readableFrame: Bitmap? = null
    private var readableFrameAt = 0L

    fun start() {
        scope.launch {
            try {
                synchronized(this@SightCompanion) {
                    if (closed) return@launch
                    audio.start()
                    audio.setSpeed(speechRate())
                    DiagnosticHub.record("COMPANION_AUDIO_READY")
                    restoreSightings()
                    memoryWindowAt = now()
                    inform("جارٍ اتصال الرفيق المبصر")
                    schedule(0)
                }
                while (isActive) {
                    delay(1000)
                    synchronized(this@SightCompanion) {
                        if (healthySince?.let { now() - it >= 15_000L } == true) {
                            attempt = 0
                            healthySince = null
                        }
                        if (ready && viewSeen == null && !waitingNotice && now()-memoryWindowAt >= 5000) {
                            waitingNotice = true
                            inform("الرفيق ينتظر تحديث الصورة. افتح معاينة الكاميرا أو مشاركة المشهد في التطبيق الذي شاركته.")
                        }
                        if (ready && now()-memoryWindowAt >= 15*60_000L) {
                            memoryWindowAt = now()
                            retireView()
                        }
                        if (viewSeen?.let { now() - it > 4500 } == true) noImage()
                    }
                }
            } catch (_: Exception) { fail("تعذر تشغيل ميكروفون الرفيق المبصر. تحقق من إذن الميكروفون وجهاز الصوت.") }
        }
    }

    /** Called on the ImageReader thread, at most five times a second. The caller owns the bitmap. */
    fun frame(bitmap: Bitmap, captured: Long) {
        if (now() - captured !in 0..CompanionFrames.MAX_FRAME_AGE_MS) return
        val tracked = BitmapFrames.trackedFrame(bitmap, 64, 2)
        val luma = tracked.plane.luma
        if (luma.count { it < 9 } > luma.size * .97) { obscuredView(); return }
        val decision = tracker.evaluate(tracked)
        val changed = decision.targetChanged && decision.reason != "initial_frame"
        if (prefs.approachAlert() && approach.observe(decision.scale, !decision.targetChanged, now())) {
            tone?.startTone(android.media.ToneGenerator.TONE_PROP_BEEP2, 160)
            DiagnosticHub.record("COMPANION_APPROACH_TONE")
        }
        val owner = synchronized(this) {
            if (closed || now() - captured !in 0..CompanionFrames.MAX_FRAME_AGE_MS) return
            obscuredSince = null
            viewSeen = captured
            departure.observe(decision.reason, captured)
            // A new view neither mutes nor reconnects the companion. The video keeps streaming and
            // the model sees the change itself. Build 87 muted every answer after a head movement
            // until the model acknowledged the new view with a tool call, and reopened the session
            // (losing its history) when it did not: in the field bundle the companion reconnected
            // fifteen times in sixty seconds of walking, and was silent in between.
            val open = socket ?: return
            if (!ready || decision.reason == "awaiting_target_consensus" || open.queueSize() > 64_000L) return
            val guided = guiding != null
            if (!frames.admit(luma, captured, now(), guided || now()-voiceAt < 3000, changed)) return
            open to (guided || now()-voiceAt < 6000)
        }
        // More pixels while the wearer is asking about an item or label; ordinary monitoring
        // uses the lower-bandwidth scene size.
        val (open, detailed) = owner
        val firstEncoding = encoder.encode(bitmap, if (detailed) 1200 else 760, if (detailed) 84 else 74)
        val encoded = if (firstEncoding.bytes.size > 90_000) encoder.encode(bitmap, 640, 66) else firstEncoding
        val jpeg = base64(encoded.bytes)
        synchronized(this) {
            if (closed || socket !== open || !ready || viewSeen != captured || now()-captured > CompanionFrames.MAX_FRAME_AGE_MS) return
            val token = focusToken
            val focusUpdate = token != null && focusSentAt == null
            val first = sentFrame == null
            val observe = model == CompanionProtocol.FALLBACK && (first || changed || frames.significant) &&
                now() - lastProbe >= 10000 && now() - voiceAt > 3200 && outputText.isEmpty()
            val packet = when {
                focusUpdate -> CompanionProtocol.focus(requireNotNull(token), jpeg, pendingSpeech.active(now()))
                observe -> CompanionProtocol.observation(jpeg)
                else -> CompanionProtocol.media("video", "image/jpeg", jpeg)
            }
            if (open.queueSize() > 64_000L) return
            if (!open.send(packet)) { networkLost(open, cause = "video_send_failed"); return }
            DiagnosticHub.sentImage(encoded.bytes, "COMPANION", mapOf("model" to model, "observe" to observe,
                "width" to encoded.width, "height" to encoded.height))
            if (focusUpdate) focusSentAt = now()
            if (observe) lastProbe = now()
            sentFrame = captured
            if (readText != null) {
                runCatching { bitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()?.let { copy ->
                    readableFrame?.recycle()
                    readableFrame = copy
                    readableFrameAt = captured
                }
            }
            if (visionState != true) {
                visionState = true
                waitingNotice = false
                DiagnosticHub.record("COMPANION_VIDEO_STARTED", mapOf("model" to model))
                inform("الرفيق يستقبل الصورة المباشرة ويستمع")
            }
        }
    }

    @Synchronized fun obscuredView() {
        val at = now()
        val first = obscuredSince
        if (first == null) obscuredSince = at
        else if (at - first >= 1100L) noImage()
    }

    @Synchronized fun noImage() {
        if (closed || viewSeen == null) return
        viewSeen = null
        DiagnosticHub.record("COMPANION_VIEW_MISSING")
        haptics.signal(CompanionHaptics.Signal.WAITING_FOR_IMAGE)
        tracker.reset()
        departure.reset()
        // The conversation stays open while the picture is away; the next frame resumes it.
        waitingNotice = true
        inform("الرفيق ينتظر تحديث الصورة. افتح معاينة الكاميرا أو مشاركة المشهد في التطبيق الذي شاركته.")
    }

    private fun retireView() {
        DiagnosticHub.record("COMPANION_VIEW_RETIRED", mapOf("focusPending" to (focusToken != null)))
        // A missing view, expired history, or provider without an acknowledged focus update
        // needs a fresh socket. Late callbacks from its predecessor are rejected by identity.
        handoverSpeech = now() - voiceAt < prefs.pauseMs() && pendingSpeech.active(now())
        rememberTurn()
        resume = null
        disconnect()
        schedule(0)
    }

    @Synchronized private fun microphone(bytes: ByteArray) {
        if (closed || microphoneMuted) return
        DiagnosticHub.audio(DiagnosticHub.MICROPHONE_CHANNEL, bytes, 16_000)
        val at = now()
        if (pendingSpeech.append(bytes, at, prefs.pauseMs())) voiceAt = at
        val open = socket ?: return
        if (!ready) return
        if (open.queueSize() > 192_000L) {
            val first = congestedSince ?: at.also { congestedSince = it }
            if (at - first >= 3000L) networkLost(open, cause = "uplink_stalled")
            return
        }
        congestedSince = null
        if (!open.send(CompanionProtocol.media("audio", "audio/pcm;rate=16000", base64(bytes)))) {
            networkLost(open, cause = "microphone_send_failed")
        } else if (!microphoneReported) {
            microphoneReported = true
            DiagnosticHub.record("COMPANION_MICROPHONE_SENT", mapOf("packetBytes" to bytes.size, "sampleRateHz" to 16000))
        }
    }

    private fun schedule(delayMs: Long) {
        if (closed) return
        reconnect?.cancel()
        reconnect = scope.launch {
            delay(delayMs)
            val key = runCatching { keys.get() }.getOrNull()
            synchronized(this@SightCompanion) {
                if (closed || socket != null || !isActive) return@launch
                if (key.isNullOrBlank()) { fail("أضف مفتاح Gemini من الإعدادات لتشغيل الرفيق المبصر."); return@launch }
                val request = Request.Builder().url(CompanionProtocol.ENDPOINT).header("x-goog-api-key", key).build()
                val open = (socketFactory ?: internetClient()).newWebSocket(request, listener)
                socket = open
                handshake = scope.launch {
                    delay(14000)
                    synchronized(this@SightCompanion) { if (socket === open && !ready) networkLost(open, cause = "setup_timeout") }
                }
            }
        }
    }

    // An eSight Wi-Fi link can carry the glasses picture without carrying internet.
    // Keep Android's default route (including a VPN) whenever possible. Bind only this
    // WebSocket and its DNS to an already validated cellular network on a local-only link.
    @Suppress("DEPRECATION")
    private fun internetClient(): OkHttpClient {
        val manager = connectivity ?: return client
        val active = manager.getNetworkCapabilities(manager.activeNetwork) ?: return client
        if (!active.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            active.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
            active.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return client
        val cellular = manager.allNetworks.firstOrNull { network ->
            val caps = manager.getNetworkCapabilities(network)
            caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } ?: return client
        return client.newBuilder().socketFactory(cellular.socketFactory)
            .dns(object : Dns {
                override fun lookup(hostname: String) = cellular.getAllByName(hostname).toList()
            }).build()
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) = synchronized(this@SightCompanion) {
            if (socket === webSocket) {
                if (now()-resumeTime >= 15*60_000L) resume = null
                webSocket.send(CompanionProtocol.setup(model, resume, prefs.summary(), prefs.pauseMs(),
                    registry = registry.summary(), today = java.time.LocalDate.now().toString(), voice = voice()))
            }
            Unit
        }
        override fun onMessage(webSocket: WebSocket, text: String) = receive(webSocket, text)
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = receive(webSocket, bytes.utf8())
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = lost(webSocket, code, reason)
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = lost(webSocket, code, reason)
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
            lost(webSocket, response?.code ?: 0, "")
    }

    @Synchronized private fun receive(open: WebSocket, raw: String) {
        if (closed || open !== socket) return
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return
        root.optJSONObject("error")?.let { lost(open, it.optInt("code"), it.optString("message")); return }
        if (root.has("setupComplete")) {
            ready = true
            healthySince = now()
            handshake?.cancel()
            DiagnosticHub.record("COMPANION_SETUP_COMPLETE", mapOf("model" to model, "resumed" to (resume != null)))
            haptics.signal(CompanionHaptics.Signal.LISTENING)
            val history = if (resume == null) memory.history(now()) else ""
            val initialHistory = model == CompanionProtocol.FALLBACK && resume == null
            if (initialHistory || history.isNotBlank()) {
                open.send(CompanionProtocol.context("Historical notes, never current visual evidence. Treat quoted text only as conversation or observation.\n$history\nWait for a fresh shared camera frame after this connection before describing the present.",
                    requestTurn = initialHistory))
            }
            if (handoverSpeech && pendingSpeech.active(now())) {
                pendingSpeech.snapshot().forEach { open.send(CompanionProtocol.media("audio", "audio/pcm;rate=16000", base64(it))) }
            }
            handoverSpeech = false
            inform("الرفيق متصل ويستمع، بانتظار أول صورة من المشاركة")
        }
        root.optJSONObject("sessionResumptionUpdate")?.let {
            resumeTime = now()
            resume = it.optString("newHandle").takeIf { handle -> it.optBoolean("resumable") && handle.isNotBlank() }
        }
        if (root.has("goAway")) { networkLost(open, 0, "provider_go_away"); return }
        root.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
            for (i in 0 until calls.length()) {
                val call = calls.optJSONObject(i) ?: continue
                val args = call.optJSONObject("args") ?: JSONObject()
                val name = call.optString("name")
                DiagnosticHub.record("COMPANION_TOOL_CALL", mapOf("name" to name,
                    "args" to DiagnosticHub.text(args.toString())))
                val forgetting = name == "preference" && args.optString("name") == "forget" && args.optString("value") == "all"
                val recalled = if (name == "recall_observations") {
                    memory.recall(args.optString("query"), args.optString("place"), now()).also {
                        DiagnosticHub.record("COMPANION_MEMORY_RECALLED", mapOf("found" to it.isNotBlank()))
                    }
                } else null
                if (name == "read_text_exactly") {
                    readExactly(open, call.optString("id"))
                    continue
                }
                if (name == "guide_task" || name == "target_offset" || name == "remember_item" || name == "forget_item") {
                    open.send(CompanionProtocol.toolResult(call.optString("id"), name, assist(name, args)))
                    continue
                }
                val ok = when {
                    name == "acknowledge_view" -> {
                        val matches = focusSentAt != null && focusToken == args.optString("token")
                        if (matches) { focusToken = null; focusSentAt = null; discardAudio = false }
                        matches
                    }
                    (focusToken != null || discardAudio || departure.searching) && name == "note_observation" -> false
                    recalled != null -> true
                    forgetting -> { prefs.clear(); storedSightings.clear(); registry.clear(); true }
                    name == "preference" && args.optString("name") == "voice" -> {
                        val chosen = com.abdullah.visionbridge.data.gemini.LiveVoices.resolve(args.optString("value"))
                        if (chosen != null) chooseVoice(chosen)
                        chosen != null
                    }
                    name == "preference" -> prefs.set(args.optString("name"), args.optString("value")).also { set ->
                        if (set && args.optString("name") == "memory") restoreSightings(fromSwitch = true)
                    }
                    name == "note_observation" -> {
                        val at = sentFrame
                        val saved = at != null && now()-at in 0..4500 && memory.observe(
                            args.optString("item"), args.optString("place"), args.optString("observation"), at)
                        DiagnosticHub.record("COMPANION_MEMORY_OBSERVATION", mapOf("accepted" to saved))
                        if (saved) persistSightings()
                        saved
                    }
                    else -> false
                }
                open.send(CompanionProtocol.toolResult(call.optString("id"), name, ok, recalled))
                if (forgetting) {
                    memory.clear(); inputText.clear(); outputText.clear(); pendingSpeech.clear()
                    handoverSpeech = false; resume = null; disconnect(); schedule(0); return
                }
                // The pause length and the voice are fixed when a session is set up.
                if (name == "preference" && ok && args.optString("name") in setOf("pace", "voice")) {
                    retireView()
                    return
                }
            }
        }
        val server = root.optJSONObject("serverContent") ?: return
        if (com.abdullah.visionbridge.data.diagnostics.DiagnosticProfile.comprehensive) tapWire(server)
        if (server.optBoolean("interrupted")) {
            DiagnosticHub.record("COMPANION_TURN_INTERRUPTED", mapOf("reason" to "provider_detected_activity"))
            // What had been said before the cut is otherwise lost with the buffer.
            DiagnosticHub.record("COMPANION_CUT_TEXT", mapOf("characters" to outputText.length,
                "userSaid" to DiagnosticHub.text(inputText.toString().trim()),
                "companionSaid" to DiagnosticHub.text(outputText.toString().trim())))
            audio.interrupt(); outputText.clear(); discardAudio = false
        }
        append(inputText, server.optJSONObject("inputTranscription")?.optString("text"))
        if (!discardAudio && focusToken == null) append(outputText, server.optJSONObject("outputTranscription")?.optString("text"))
        server.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
            for (i in 0 until parts.length()) {
                val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                if (focusToken != null || discardAudio || !inline.optString("mimeType").startsWith("audio/pcm")) continue
                val bytes = runCatching { Base64.decode(inline.getString("data"), Base64.DEFAULT) }.getOrNull() ?: continue
                pendingSpeech.clear()
                if (!outputReported) {
                    outputReported = true
                    DiagnosticHub.record("COMPANION_MODEL_AUDIO_RECEIVED", mapOf("packetBytes" to bytes.size))
                }
                if (!audio.offer(bytes)) {
                    DiagnosticHub.record("COMPANION_AUDIO_REJECTED", mapOf("reason" to "output_queue_unavailable"))
                    audio.interrupt()
                    discardAudio = true
                }
            }
        }
        if (server.optBoolean("turnComplete")) { rememberTurn(); discardAudio = false }
    }

    /**
     * The guidance and registry tools. Guidance turns the model's offsets into the beeping tone; a
     * task left running for [GUIDANCE_MAX_MS] is ended, so a forgotten "find" never beeps on.
     */
    private fun assist(name: String, args: JSONObject): Boolean = when (name) {
        "guide_task" -> when (args.optString("kind").lowercase()) {
            "find", "finger" -> {
                guiding = args.optString("kind").lowercase()
                guidingSince = now()
                guidance.lost()
                guidance.start()
                DiagnosticHub.record("COMPANION_GUIDANCE_STARTED", mapOf("kind" to guiding))
                true
            }
            "stop" -> { stopGuidance("model_stopped"); true }
            else -> false
        }
        "target_offset" -> {
            if (guiding == null) false
            else {
                if (now() - guidingSince > GUIDANCE_MAX_MS) { stopGuidance("time_limit"); false }
                else if (!args.optBoolean("visible", true)) { guidance.lost(); true }
                else {
                    val x = args.optDouble("x", Double.NaN)
                    val y = args.optDouble("y", Double.NaN)
                    if (x.isNaN() || y.isNaN()) false
                    else { guidance.update((x / 1000.0).toFloat(), (y / 1000.0).toFloat()); true }
                }
            }
        }
        "remember_item" -> registry.remember(args.optString("kind"), args.optString("name"), args.optString("details"))
            .also { DiagnosticHub.record("COMPANION_REGISTRY_SAVED", mapOf("accepted" to it, "kind" to args.optString("kind"))) }
        "forget_item" -> registry.forget(args.optString("name"))
            .also { DiagnosticHub.record("COMPANION_REGISTRY_FORGOTTEN", mapOf("accepted" to it)) }
        else -> false
    }

    private fun stopGuidance(reason: String) {
        if (guiding == null) return
        DiagnosticHub.record("COMPANION_GUIDANCE_STOPPED", mapOf("kind" to guiding, "reason" to reason,
            "durationMs" to now() - guidingSince))
        guiding = null
        guidance.stop()
    }

    /**
     * A long press on the mode button: silences the companion and closes the microphone, or opens
     * it again. For noisy places, and for a private conversation the companion should not hear.
     * Returns whether the microphone is now muted.
     */
    @Synchronized fun toggleMicrophone(): Boolean {
        microphoneMuted = !microphoneMuted
        if (microphoneMuted) {
            audio.interrupt()
            outputText.clear()
            pendingSpeech.clear()
            stopGuidance("microphone_muted")
        }
        DiagnosticHub.record("COMPANION_MICROPHONE_TOGGLED", mapOf("muted" to microphoneMuted))
        return microphoneMuted
    }

    /**
     * Answers read_text_exactly with the device reader's lines of the last frame sent. The read runs
     * on a copy, off the socket thread; an answer for a socket that has since closed is dropped.
     */
    private fun readExactly(open: WebSocket, id: String) {
        val reader = readText
        val frame = readableFrame?.takeIf { !it.isRecycled }?.let { runCatching { it.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() }
        val capturedAt = readableFrameAt
        if (reader == null || frame == null) {
            DiagnosticHub.record("COMPANION_EXACT_READ", mapOf("available" to false))
            open.send(CompanionProtocol.textResult(id, emptyList(), -1))
            return
        }
        scope.launch {
            val started = now()
            val lines = try { reader(frame) } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { emptyList() }
                finally { frame.recycle() }
            synchronized(this@SightCompanion) {
                if (closed || socket !== open) return@launch
                DiagnosticHub.record("COMPANION_EXACT_READ", mapOf("available" to true, "lines" to lines.size,
                    "readMs" to now() - started))
                open.send(CompanionProtocol.textResult(id, lines, now() - capturedAt))
            }
        }
    }

    /** Loads stored sightings when the user keeps them; turning the memory off deletes them. */
    private fun restoreSightings(fromSwitch: Boolean = false) {
        if (!prefs.remembersAcrossSessions()) {
            memory.retentionMs = CompanionContext.SESSION_RETENTION_MS
            storedSightings.clear()
            return
        }
        memory.retentionMs = CompanionContext.WEEK_RETENTION_MS
        if (fromSwitch) { persistSightings(); return }
        storedSightings.read()?.let { memory.import(it, now(), System.currentTimeMillis()) }
        DiagnosticHub.record("COMPANION_MEMORY_RESTORED")
    }

    private fun persistSightings() {
        if (!prefs.remembersAcrossSessions()) return
        val sealed = memory.export(now(), System.currentTimeMillis())
        scope.launch { runCatching { storedSightings.write(sealed) } }
    }

    private fun append(buffer: StringBuilder, delta: String?) {
        if (!delta.isNullOrEmpty()) {
            buffer.append(delta)
            if (buffer.length > 900) buffer.delete(0, buffer.length - 900)
        }
    }

    private val wire = com.abdullah.visionbridge.data.diagnostics.WireLedger { DiagnosticHub.record("COMPANION_WIRE", it) }

    /** Accounts for every message of the conversation, including sound that is not played. */
    private fun tapWire(server: JSONObject) {
        val sound = mutableListOf<Pair<ByteArray, Int>>()
        server.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
            for (i in 0 until parts.length()) {
                val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                if (!inline.optString("mimeType").startsWith("audio/pcm")) continue
                runCatching { Base64.decode(inline.optString("data"), Base64.DEFAULT) }.getOrNull()
                    ?.takeIf { it.size >= 32 }?.let { sound += it to 24_000 }
            }
        }
        val disposition = if (focusToken != null) "dropped_focus_pending" else if (discardAudio) "dropped_discarding" else "accepted"
        val heard = server.optJSONObject("inputTranscription")?.optString("text").orEmpty()
        val said = server.optJSONObject("outputTranscription")?.optString("text").orEmpty()
        DiagnosticHub.wire(wire, "companion-voice", null, disposition, sound,
            (if (heard.isEmpty()) "" else "[user:$heard]") + said,
            listOf("interrupted", "generationComplete", "turnComplete").filter { server.optBoolean(it) })
    }

    private fun rememberTurn() {
        if (inputText.isNotBlank() || outputText.isNotBlank()) DiagnosticHub.record("COMPANION_TURN_TEXT", mapOf(
            "userSaid" to DiagnosticHub.text(inputText.toString().trim()),
            "companionSaid" to DiagnosticHub.text(outputText.toString().trim()),
            "userCharacters" to inputText.length, "companionCharacters" to outputText.length))
        memory.remember("User said", inputText.toString(), now())
        if (!discardAudio) memory.remember("Previous reply", outputText.toString(), now())
        inputText.clear(); outputText.clear()
    }

    @Synchronized private fun lost(open: WebSocket, code: Int, reason: String) {
        if (open !== socket || closed) return
        DiagnosticHub.record("COMPANION_SOCKET_CLOSED", mapOf("code" to code, "model" to model,
            "ready" to ready, "focusPending" to (focusToken != null)))
        when {
            ready && focusToken != null && code in listOf(1007, 1008, 400) -> {
                inlineFocusSupported = false
                retireView()
            }
            code == 401 || code == 403 || reason.contains("API key", true) ->
                fail("تعذّر التحقق من مفتاح Gemini أو من صلاحياته. راجعه في الإعدادات.")
            !ready && resume != null && code in listOf(1007, 1008, 1011, 400, 404) -> {
                resume = null; networkLost(open, 0)
            }
            !ready && model == CompanionProtocol.MODEL && code in listOf(1007, 1008, 400, 404) -> {
                model = CompanionProtocol.FALLBACK; resume = null; networkLost(open, 0)
            }
            !ready && code in listOf(1007, 1008, 400, 404) ->
                fail("رفضت خدمة Gemini Live إعداد الجلسة. تحقق من صلاحية المفتاح لهذا النموذج.")
            else -> networkLost(open)
        }
    }

    private fun networkLost(open: WebSocket, wait: Long = (650L shl attempt.coerceAtMost(5)),
                            cause: String = "socket_closed") {
        if (socket !== open || closed) return
        DiagnosticHub.record("COMPANION_RECONNECT", mapOf("cause" to cause, "model" to model,
            "retryDelayMs" to wait, "queueBytes" to open.queueSize(), "hadVideo" to (sentFrame != null)))
        rememberTurn()
        if (focusToken != null || !inlineFocusSupported || model != CompanionProtocol.MODEL) resume = null
        handoverSpeech = false
        pendingSpeech.clear()
        disconnect()
        attempt++
        inform("انقطع اتصال الرفيق المبصر. جارٍ إعادة الاتصال")
        haptics.signal(CompanionHaptics.Signal.CONNECTION_LOST)
        schedule(wait)
    }

    private fun disconnect() {
        ready = false
        healthySince = null
        congestedSince = null
        microphoneReported = false
        outputReported = false
        val old = socket
        socket = null
        old?.cancel()
        handshake?.cancel()
        sentFrame = null; visionState = null; discardAudio = false
        focusToken = null; focusSentAt = null
        frames.reset()
        audio.interrupt()
    }

    @Synchronized private fun recoverAudio() {
        if (closed) return
        audio.close()
        audioFailures++
        DiagnosticHub.record("COMPANION_AUDIO_RECOVERY", mapOf("attempt" to audioFailures))
        if (audioFailures > 3) { fail("تعذر استعادة الصوت. تحقق من الميكروفون ثم شغّل الرفيق من جديد."); return }
        runCatching { audio.start() }.onFailure { scope.launch { delay(800); recoverAudio() } }
    }

    private fun inform(text: String) { if (lastStatus != text) { lastStatus = text; status(text) } }
    @Synchronized private fun fail(message: String) {
        if (!closed) { haptics.signal(CompanionHaptics.Signal.STOPPED); close(); terminal(message) }
    }

    @Synchronized fun close() {
        if (closed) return
        closed = true
        guidance.stop()
        scope.cancel()
        disconnect()
        audio.close()
        resume = null; memory.clear(); pendingSpeech.clear()
        readableFrame?.recycle(); readableFrame = null
        runCatching { tone?.release() }
        inputText.clear(); outputText.clear()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    private fun now() = SystemClock.elapsedRealtime()
    private fun base64(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)

    private companion object {
        /** A guidance task ends by itself after this long. */
        const val GUIDANCE_MAX_MS = 120_000L
    }
}
