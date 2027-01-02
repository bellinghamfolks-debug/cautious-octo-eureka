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
import com.abdullah.visionbridge.data.diagnostics.LiveProtocolAudit
import com.abdullah.visionbridge.data.gemini.LatestModelHealth
import com.abdullah.visionbridge.data.network.LiveConnector
import com.abdullah.visionbridge.data.network.UplinkMeter
import com.abdullah.visionbridge.data.gemini.LiveFrameEncoder
import com.abdullah.visionbridge.data.gemini.LiveRefusal
import com.abdullah.visionbridge.data.gemini.LiveSetupCorrections
import com.abdullah.visionbridge.data.gemini.LiveTurnEnd
import com.abdullah.visionbridge.domain.repository.ApiKeyStore
import kotlinx.coroutines.*
import okhttp3.*
import okio.ByteString
import org.json.JSONObject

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
    /** Where the print is in a picture, so that it can be sent enlarged; null when that is not known. */
    private val locateText: suspend (Bitmap) -> List<com.abdullah.visionbridge.data.paddleocr.TextBox>? = { null },
    /** How surely the phone reads the print at the places given; null when it cannot say. */
    legibility: suspend (Bitmap, List<com.abdullah.visionbridge.data.paddleocr.TextBox>) -> Float? = { _, _ -> null },
    /** The last moment of video, for a sharper frame of the view asked about. */
    private val views: com.abdullah.visionbridge.capture.ClearView? = null,
    /** The one voice chosen for every mode, and the speech rate, from the app's settings. */
    private val voice: () -> String? = { null },
    private val speechRate: () -> Float = { 1f },
    /** Saves a voice the user asked for by name, so every mode uses it from now on. */
    private val chooseVoice: (String) -> Unit = {},
    /** The user's switch in settings: the models build 97 used instead of the newest one. */
    private val previousModels: () -> Boolean = { false },
    /** Says something the user must hear now: the newest model is not answering. */
    private val announce: (String) -> Unit = {},
) : CompanionSession {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val client = LiveConnector.client()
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
    private val autonomous = prefs.autopilot()
    private val autopilot = CompanionAutopilot(CompanionAutopilot.shared)
    private val earcons = CompanionEarcons(prefs::tones) { SystemClock.elapsedRealtime() }
    private val power = context.getSystemService(android.os.PowerManager::class.java)
    private val battery = context.getSystemService(android.os.BatteryManager::class.java)
    /** The network the open socket runs on; its loss is known here long before a ping fails. */
    private var socketNetwork: android.net.Network? = null
    private var networkWatch: ConnectivityManager.NetworkCallback? = null
    private var lostAt: Long? = null
    private var lossSounded = false
    private var everReady = false
    private var noPictureToneAt = -60_000L
    private var deviceCheckedAt = -60_000L
    /** Set when the service says it will close: the move waits for the end of a sentence. */
    private var moveBy: Long? = null
    private val guidance = GuidanceTone(played = { beep ->
        DiagnosticHub.record("COMPANION_GUIDANCE_BEEP", mapOf("pan" to beep.pan, "frequencyHz" to beep.frequencyHz,
            "gapMs" to beep.gapMs, "onTarget" to beep.onTarget))
    }) { SystemClock.elapsedRealtime() }
    /** A find or finger task in progress: frames go at the detailed size, once a second. */
    private var guiding: String? = null
    private var guidingSince = 0L
    private var guidingTarget = ""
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
    /** The newest model is sent speech, not silence; see [VoiceGate]. */
    private val gate = VoiceGate()
    private val question = SpokenQuestion()
    private val uplink = UplinkMeter()
    private val printLook = com.abdullah.visionbridge.data.gemini.PrintLook(locateText, legibility)
    /** Speech from before this connection waits for its first picture, at most until then. */
    private var replayBy: Long? = null
    /** What the model said while it waited for the print: often the answer itself. */
    private val saidSinceTool = StringBuilder()
    private var voiceBeganAt = 0L
    private var pictureInVoice = false
    /** Whether this connection has shown that it hears the user. */
    private var heardHere = false
    private var unheardRetryAt = -60_000L
    private var handoverSpeech = false
    private var socket: WebSocket? = null
    private var reconnect: Job? = null
    private var handshake: Job? = null
    private var attempt = 0
    private var ready = false
    private var closed = false
    private var resume: String? = null
    private var model = if (previousModels()) CompanionProtocol.PREVIOUS else CompanionProtocol.MODEL
    private val corrections = LiveSetupCorrections.of("COMPANION")
    private val health = LatestModelHealth()
    private var sentSetup: JSONObject? = null
    /** When the last utterance the server marked as unfinished ended; see [LiveTurnEnd]. */
    private var utteranceEndedAt: Long? = null
    private var answering = false
    private var toolsThisTurn = false
    private val owed = OwedAnswer()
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

    override fun start() {
        scope.launch {
            try {
                synchronized(this@SightCompanion) {
                    if (closed) return@launch
                    audio.start()
                    audio.setSpeed(speechRate())
                    DiagnosticHub.record("COMPANION_AUDIO_READY")
                    restoreSightings()
                    memoryWindowAt = now()
                    autopilot.begin(now())
                    DiagnosticHub.record("COMPANION_AUTOPILOT", mapOf("enabled" to autonomous, "tones" to prefs.tones(),
                        "activity" to autopilot.activity.wire, "goal" to DiagnosticHub.text(autopilot.goal)))
                    watchNetwork()
                    inform("جارٍ اتصال الرفيق المبصر")
                    schedule(0)
                }
                while (isActive) {
                    delay(500)
                    synchronized(this@SightCompanion) {
                        supervise()
                        if (healthySince?.let { now() - it >= 15_000L } == true) {
                            attempt = 0
                            healthySince = null
                        }
                        if (ready && viewSeen == null && !waitingNotice && now()-memoryWindowAt >= 5000) {
                            waitingNotice = true
                            noPictureTone()
                            inform("الرفيق ينتظر تحديث الصورة. افتح معاينة الكاميرا أو مشاركة المشهد في التطبيق الذي شاركته.")
                        }
                        // The renewal waits for a pause: it used to cut whatever was being said.
                        val renewalAge = now() - memoryWindowAt
                        if (ready && renewalAge >= 15*60_000L && (!autonomous || !conversing() || renewalAge >= 20*60_000L)) {
                            memoryWindowAt = now()
                            retireView()
                        }
                        if (viewSeen?.let { now() - it > 4500 } == true) noImage()
                    }
                }
            } catch (_: Exception) { fail("تعذر تشغيل ميكروفون الرفيق المبصر. تحقق من إذن الميكروفون وجهاز الصوت.") }
        }
    }

    /** Self-management, twice a second under the lock: overdue answers, moves, heat, tones. */
    private fun supervise() {
        if (closed) return
        val at = now()
        if (lostAt?.let { at - it >= 2_000L } == true && !ready && !lossSounded) {
            lossSounded = true
            earcons.play(CompanionEarcons.Tone.LOST)
        }
        if (ready) socket?.let { finishOwnTurns(it, at) }
        if (!autonomous) return
        if (at - deviceCheckedAt >= 15_000L) {
            deviceCheckedAt = at
            val thermal = if (android.os.Build.VERSION.SDK_INT >= 29) power?.currentThermalStatus ?: 0 else 0
            val level = battery?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 100
            if (autopilot.deviceState(thermal, level, battery?.isCharging == true)) {
                DiagnosticHub.record("COMPANION_DEVICE_STRAIN", mapOf("thermal" to thermal, "batteryPercent" to level))
            }
        }
        val open = socket ?: return
        if (!ready) return
        moveBy?.let { deadline ->
            if (!conversing() || at >= deadline) { networkLost(open, 0, "provider_go_away"); return }
        }
        if (microphoneMuted) return
        // No picture is coming: the question may not need one.
        if (sentFrame == null && healthySince?.let { at - it >= 3_000L } == true) askAgain(open)
        when (autopilot.tick(at, prefs.pauseMs())) {
            CompanionAutopilot.Action.THINKING_TONE -> earcons.play(CompanionEarcons.Tone.THINKING)
            CompanionAutopilot.Action.RECOVER -> {
                // Resuming brought the same silence back once; the second time starts clean.
                if (autopilot.fruitlessRecoveries > 1) resume = null
                trouble(LatestModelHealth.Trouble.SILENT, "answer_overdue")
                networkLost(open, 0, "answer_overdue")
            }
            CompanionAutopilot.Action.NONE -> Unit
        }
    }

    /**
     * The new connection hears what the user said to the old one, once it has a picture to answer
     * from. Words the service had already written down are asked again as text instead.
     */
    private fun replayQuestion(open: WebSocket) {
        if (replayBy == null) return
        replayBy = null
        if (microphoneMuted) return
        val parts = if (autonomous && autopilot.hasLostQuestion(now())) emptyList() else question.unanswered(now())
        if (parts.isEmpty()) return
        parts.forEach { send(open, it) }
        DiagnosticHub.record("COMPANION_SPEECH_REPLAYED", mapOf("ms" to parts.count { it.sound != null } * 40,
            "finished" to (parts.last().sound == null)))
    }

    private fun send(open: WebSocket, part: VoiceGate.Out): Boolean = open.send(
        part.sound?.let { CompanionProtocol.media("audio", "audio/pcm;rate=16000", base64(it)) } ?: CompanionProtocol.audioEnd())

    /** What the newest model leaves to the phone, whether or not self-management is on. */
    private fun finishOwnTurns(open: WebSocket, at: Long) {
        if (model == CompanionProtocol.MODEL) {
            uplink.sample(at, open.queueSize())
            if (replayBy?.let { at >= it } == true) replayQuestion(open)
            // A finished question, all of it sent, on a connection that has never shown it hears.
            val endedAt = question.endedAt
            if (!heardHere && endedAt != null && open.queueSize() == 0L && at - endedAt in UNHEARD_MS..25_000L &&
                at - unheardRetryAt >= 60_000L) {
                unheardRetryAt = at
                DiagnosticHub.record("COMPANION_QUESTION_UNHEARD", mapOf("sinceSpeechMs" to at - endedAt))
                networkLost(open, 0, "question_unheard")
                return
            }
        }
        if (utteranceEndedAt?.let { at - it >= LiveTurnEnd.QUIET_AFTER_UTTERANCE_MS } == true) {
            DiagnosticHub.record("COMPANION_TURN_CLOSED_BY_QUIET", mapOf("model" to model))
            endTurn(interrupted = false)
        }
        if (model == CompanionProtocol.MODEL && !microphoneMuted && audio.pendingMs() == 0L && now() - voiceAt >= prefs.pauseMs()) {
            owed.due(at)?.let { due ->
                DiagnosticHub.record("COMPANION_ANSWER_REQUESTED_AGAIN", mapOf("kind" to due.kind.name,
                    "question" to DiagnosticHub.text(due.question)))
                open.send(CompanionProtocol.owed(due))
            }
        }
    }

    /** Someone is in the middle of a sentence: the companion, aloud or arriving, or the user. */
    private fun conversing() = audio.pendingMs() > 0 || outputText.isNotEmpty() || inputText.isNotEmpty() || guiding != null

    private fun askAgain(open: WebSocket) {
        val question = autopilot.takeLostQuestion(now()) ?: return
        open.send(CompanionProtocol.unanswered(question))
        DiagnosticHub.record("COMPANION_QUESTION_ASKED_AGAIN", mapOf("question" to DiagnosticHub.text(question)))
    }

    private fun noPictureTone() {
        if (now() - noPictureToneAt < 20_000L) return
        noPictureToneAt = now()
        earcons.play(CompanionEarcons.Tone.NO_PICTURE)
    }

    /**
     * Follows the phone between Wi-Fi and cellular. A socket on a network that has gone fails only
     * at the next ping, up to half a minute later, and a retry can be twenty seconds away when the
     * network is already back; both are known here at once.
     */
    private fun watchNetwork() {
        if (!autonomous || networkWatch != null) return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: android.net.Network) = synchronized(this@SightCompanion) {
                val open = socket
                if (!closed && open != null && network == socketNetwork) networkLost(open, 300, "network_gone")
            }
            override fun onAvailable(network: android.net.Network) = synchronized(this@SightCompanion) {
                if (!closed && socket == null && lostAt != null && attempt > 1) {
                    DiagnosticHub.record("COMPANION_NETWORK_BACK", mapOf("attempt" to attempt))
                    attempt = 1
                    schedule(300)
                }
            }
        }
        val request = android.net.NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
        networkWatch = callback.takeIf { runCatching { connectivity?.registerNetworkCallback(request, it) }.isSuccess }
    }

    /** Called on the ImageReader thread, at most five times a second. The caller owns the bitmap. */
    override fun frame(bitmap: Bitmap, captured: Long) {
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
            if (!ready || decision.reason == "awaiting_target_consensus") return
            val latest = model == CompanionProtocol.MODEL
            // On the newest model a picture goes only when no speech is waiting to leave.
            if (open.queueSize() > if (latest) 12_000L else 64_000L) { autopilot.uplinkCongested(now()); return }
            val level = if (latest) uplink.level(now()) else UplinkMeter.Level.GOOD
            if (level != UplinkMeter.Level.GOOD && gate.open && pictureInVoice) return
            val guided = guiding != null
            // One detailed picture belongs to a question, taken as the user begins to speak and again if
            // the view changes; the same one used to be sent every second until the answer was over.
            val asking = if (latest) gate.open || (!answering && now() - voiceAt < 6000) else now() - voiceAt < 6000
            val plan = autopilot.forUplink(if (autonomous) autopilot.framePlan(now(), guided, asking)
                else CompanionAutopilot.FramePlan(1_000, 3_000, if (guided || asking) 1200 else 760, if (guided || asking) 84 else 74), level, guided || asking)
            val admitted = frames.admit(luma, captured, now(),
                guided || if (latest) gate.open && !pictureInVoice else now()-voiceAt < 3000, changed, plan.fastMs, plan.restMs)
            if (frames.significant) autopilot.sceneMoved()
            if (!admitted) return
            open to plan
        }
        // More pixels while the wearer is asking about an item or label; ordinary monitoring
        // uses the lower-bandwidth scene size.
        val (open, plan) = owner
        val encoded = encodeWithin(bitmap, plan)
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
            if (open.queueSize() > if (model == CompanionProtocol.MODEL) 12_000L else 64_000L) return
            if (!open.send(packet)) { networkLost(open, cause = "video_send_failed"); return }
            DiagnosticHub.sentImage(encoded.bytes, "COMPANION", mapOf("model" to model, "observe" to observe,
                "width" to encoded.width, "height" to encoded.height))
            if (focusUpdate) focusSentAt = now()
            if (observe) lastProbe = now()
            sentFrame = captured
            val asked = gate.open && !pictureInVoice
            if (gate.open) pictureInVoice = true
            // A picture is seen a moment after it is sent; asked sooner, the model answers as if it had none.
            if (replayBy != null) {
                if (question.unanswered(now()).isEmpty()) replayBy = null
                else scope.launch {
                    delay(PICTURE_SEEN_MS)
                    synchronized(this@SightCompanion) { if (!closed && socket === open && ready) replayQuestion(open) }
                }
            }
            if (readText != null) {
                runCatching { bitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()?.let { copy ->
                    readableFrame?.recycle()
                    readableFrame = copy
                    readableFrameAt = captured
                }
            }
            // The print goes enlarged with the question itself. Left to ask for it, the model answered from the
            // ordinary picture and called a refrigerator's yearly 308 kWh its size in litres.
            if (asked && model == CompanionProtocol.MODEL) {
                runCatching { bitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()?.let { copy ->
                    scope.launch {
                        try { sendEnlarged(open, copy, captured, orWhole = false) } finally { copy.recycle() }
                    }
                }
            }
            if (first && autonomous && !microphoneMuted) scope.launch {
                delay(PICTURE_SEEN_MS)
                synchronized(this@SightCompanion) { if (!closed && socket === open && ready && !microphoneMuted) askAgain(open) }
            }
            if (visionState != true) {
                visionState = true
                waitingNotice = false
                DiagnosticHub.record("COMPANION_VIDEO_STARTED", mapOf("model" to model))
                inform("الرفيق يستقبل الصورة المباشرة ويستمع")
            }
        }
    }

    /**
     * The plan's picture within what the uplink carries beside the microphone. A dense page at full
     * detail used to fall straight to 640 pixels — smaller than an ordinary scene, exactly when the
     * user asked what was written. It now gives up quality first, then size.
     */
    private fun encodeWithin(bitmap: Bitmap, plan: CompanionAutopilot.FramePlan): LiveFrameEncoder.EncodedFrame {
        var encoded = encoder.encode(bitmap, plan.edge, plan.quality)
        for ((edge, quality) in listOf(1_200 to 68, 960 to 68, 640 to 66)) {
            if (encoded.bytes.size <= MAX_JPEG_BYTES) break
            if (edge <= plan.edge) encoded = encoder.encode(bitmap, edge, quality)
        }
        return encoded
    }

    @Synchronized override fun obscuredView() {
        val at = now()
        val first = obscuredSince
        if (first == null) obscuredSince = at
        else if (at - first >= 1100L) noImage()
    }

    @Synchronized override fun noImage() {
        if (closed || viewSeen == null) return
        viewSeen = null
        DiagnosticHub.record("COMPANION_VIEW_MISSING")
        haptics.signal(CompanionHaptics.Signal.WAITING_FOR_IMAGE)
        noPictureTone()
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
        // The newest model's sessions all hear unanswered speech again; see [replayQuestion].
        handoverSpeech = model != CompanionProtocol.MODEL && now() - voiceAt < prefs.pauseMs() && pendingSpeech.active(now())
        // Speech handed over as sound is not also asked again as text.
        autopilot.connectionLost(now())
        if (handoverSpeech) autopilot.takeLostQuestion(now())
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
        if (model == CompanionProtocol.MODEL) { speak(bytes, at); return }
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

    /** Sends the newest model the user's speech as it is spoken, and says when it is over. */
    private fun speak(chunk: ByteArray, at: Long) {
        val wasOpen = gate.open
        val parts = gate.offer(chunk, at, prefs.pauseMs())
        if (gate.open && gate.voiced) voiceAt = at
        if (gate.open && !wasOpen) { voiceBeganAt = at; pictureInVoice = false }
        question.heard(parts, at)
        val open = socket
        if (open != null && ready) {
            uplink.sample(at, open.queueSize())
            if (uplink.stalledMs(at) >= STALLED_MS || open.queueSize() > MAX_QUEUED) {
                networkLost(open, cause = "uplink_stalled")
                return
            }
        }
        if (parts.isEmpty()) return
        if (gate.open != wasOpen) DiagnosticHub.record("COMPANION_USER_VOICE", mapOf("began" to gate.open,
            "ms" to if (gate.open) null else at - voiceBeganAt, "connected" to (open != null && ready),
            "uplink" to uplink.level(at).name, "uplinkBytesPerSecond" to uplink.bytesPerSecond, "queueBytes" to open?.queueSize()))
        // Before the connection is ready, or while older speech waits to go first, it is kept in [question].
        if (open == null || !ready || replayBy != null) return
        for (part in parts) if (!send(open, part)) { networkLost(open, cause = "microphone_send_failed"); return }
        if (!microphoneReported) {
            microphoneReported = true
            DiagnosticHub.record("COMPANION_MICROPHONE_SENT", mapOf("packetBytes" to chunk.size, "sampleRateHz" to 16000, "speechOnly" to true))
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
                val open = (socketFactory ?: LiveConnector.hedged(internetClient())).newWebSocket(request, listener)
                socket = open
                socketNetwork = boundNetwork ?: connectivity?.activeNetwork
                handshake = scope.launch {
                    delay(if (model == CompanionProtocol.MODEL) 12_000L else 14_000L)
                    synchronized(this@SightCompanion) { if (socket === open && !ready) networkLost(open, cause = "setup_timeout") }
                }
            }
        }
    }

    // An eSight Wi-Fi link can carry the glasses picture without carrying internet.
    // Keep Android's default route (including a VPN) whenever possible. Bind only this
    // WebSocket and its DNS to an already validated cellular network on a local-only link.
    private var boundNetwork: android.net.Network? = null

    @Suppress("DEPRECATION")
    private fun internetClient(): OkHttpClient {
        boundNetwork = null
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
        boundNetwork = cellular
        return LiveConnector.client(cellular.socketFactory, object : Dns {
            override fun lookup(hostname: String) = cellular.getAllByName(hostname).toList()
        })
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) = synchronized(this@SightCompanion) {
            if (socket === webSocket) {
                if (now()-resumeTime >= 15*60_000L) resume = null
                val latest = model == CompanionProtocol.MODEL
                val setup = JSONObject(CompanionProtocol.setup(model, resume, prefs.summary(), prefs.pauseMs(),
                    registry = registry.summary(), today = java.time.LocalDate.now().toString(), voice = voice(),
                    autopilot = autonomous, carryOver = if (!autonomous) "" else
                        autopilot.carryOver(guiding?.let { "$it ${JSONObject.quote(guidingTarget)}" }, now()),
                    // Always sent to the newest model: whether it restores a resumed session is not
                    // documented, and a companion that forgets the last minutes is worse than one told twice.
                    history = if (latest) memory.history(now()) else ""))
                if (latest) corrections.apply(setup)
                sentSetup = setup
                DiagnosticHub.record("COMPANION_SETUP_SENT", mapOf("model" to model,
                    "leftOut" to (if (latest) corrections.omitted().joinToString(",").ifEmpty { null } else null)) +
                    LiveProtocolAudit.setup(setup))
                webSocket.send(setup.toString())
            }
            Unit
        }
        override fun onMessage(webSocket: WebSocket, text: String) = receive(webSocket, text)
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = receive(webSocket, bytes.utf8())
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = lost(webSocket, code, reason)
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = lost(webSocket, code, reason)
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
            lost(webSocket, response?.code ?: 0, "", t.javaClass.simpleName)
    }

    @Synchronized private fun receive(open: WebSocket, raw: String) {
        if (closed || open !== socket) return
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return
        audit.observe(root, mapOf("mode" to "COMPANION", "model" to model))
        root.optJSONObject("error")?.let { lost(open, it.optInt("code"), it.optString("message")); return }
        if (root.has("setupComplete")) {
            ready = true
            healthySince = now()
            handshake?.cancel()
            heardHere = false
            uplink.newConnection()
            if (model == CompanionProtocol.MODEL) replayBy = now() + REPLAY_WAIT_MS
            if (model == CompanionProtocol.MODEL) corrections.accepted()
            DiagnosticHub.record("COMPANION_SETUP_COMPLETE", mapOf("model" to model, "resumed" to (resume != null)))
            haptics.signal(CompanionHaptics.Signal.LISTENING)
            if (lossSounded) earcons.play(CompanionEarcons.Tone.RESTORED)
            else if (!everReady) earcons.play(CompanionEarcons.Tone.READY)
            everReady = true; lossSounded = false; lostAt = null
            val history = if (resume == null && model != CompanionProtocol.MODEL) memory.history(now()) else ""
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
        root.optJSONObject("goAway")?.let { warning ->
            val leftMs = (warning.optString("timeLeft").removeSuffix("s").toDoubleOrNull() ?: 0.0) * 1000
            if (!autonomous || leftMs < 5_000 || !conversing()) { networkLost(open, 0, "provider_go_away"); return }
            // Time enough to finish the sentence first; the move happens in supervise().
            moveBy = now() + (leftMs - 2_500).toLong()
            DiagnosticHub.record("COMPANION_MOVE_DEFERRED", mapOf("leftMs" to leftMs.toLong()))
        }
        root.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
            autopilot.serverBusy(now())
            toolsThisTurn = true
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
                if (autonomous && name in setOf("set_activity", "track_task", "quiet_time")) {
                    manage(open, call.optString("id"), name, args)
                    continue
                }
                if (name == "guide_task" || name == "target_offset" || name == "remember_item" || name == "forget_item") {
                    open.send(CompanionProtocol.toolResult(call.optString("id"), name, assist(name, args), note = deviceNote()))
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
                open.send(CompanionProtocol.toolResult(call.optString("id"), name, ok, recalled, note = deviceNote()))
                if (recalled != null) owed.resultSent(now())
                if (forgetting) {
                    autopilot.forget()
                    memory.clear(); inputText.clear(); outputText.clear(); pendingSpeech.clear(); question.answered(); gate.end()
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
        if (server.optBoolean("interrupted")) {
            DiagnosticHub.record("COMPANION_TURN_INTERRUPTED", mapOf("reason" to "provider_detected_activity"))
            // What had been said before the cut is otherwise lost with the buffer.
            DiagnosticHub.record("COMPANION_CUT_TEXT", mapOf("characters" to outputText.length,
                "userSaid" to DiagnosticHub.text(inputText.toString().trim()),
                "companionSaid" to DiagnosticHub.text(outputText.toString().trim())))
            autopilot.turnEnded(now(), interrupted = true, complete = server.optBoolean("turnComplete"))
            audio.interrupt(); outputText.clear(); discardAudio = false; withheld = false
            answering = false; utteranceEndedAt = null
        }
        server.optJSONObject("inputTranscription")?.optString("text")?.let { words ->
            append(inputText, words)
            if (words.isNotBlank()) { wordsHeardAt = now(); owed.userSpoke(); heardHere = true }
            autopilot.userWords(words, voiceAt, now())
        }
        if (server.has("modelTurn") || server.has("outputTranscription")) {
            health.answered()
            owed.settle()
            heardHere = true
            // The user may already be saying the next thing; only what was finished has been answered.
            if (!gate.open) question.answered()
            utteranceEndedAt = null
            if (!answering) {
                answering = true
                DiagnosticHub.record("COMPANION_ANSWER_BEGAN", mapOf("model" to model,
                    // From the end of the user's voice as the phone heard it; large when unprompted.
                    "sinceUserVoiceMs" to (now() - voiceAt).takeIf { voiceAt > 0 },
                    "sinceUserWordsMs" to (now() - wordsHeardAt).takeIf { wordsHeardAt > 0 },
                    "sinceCameraImageMs" to sentFrame?.let { now() - it }, "pauseMs" to prefs.pauseMs()))
            }
            val asked = guiding != null || now() - maxOf(voiceAt, wordsHeardAt) < 20_000L
            val withhold = !autopilot.modelSpeaks(now(), asked) && autonomous
            if (withhold && !withheld) DiagnosticHub.record("COMPANION_REMARK_WITHHELD", mapOf("reason" to "quiet_time"))
            withheld = withhold
        }
        if (com.abdullah.visionbridge.data.diagnostics.DiagnosticProfile.comprehensive) tapWire(server)
        append(saidSinceTool, server.optJSONObject("outputTranscription")?.optString("text"))
        if (!discardAudio && !withheld && focusToken == null) append(outputText, server.optJSONObject("outputTranscription")?.optString("text"))
        server.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
            for (i in 0 until parts.length()) {
                val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                if (focusToken != null || discardAudio || withheld || !inline.optString("mimeType").startsWith("audio/pcm")) continue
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
        // Still working, or waiting for the user to finish: neither is an overdue answer.
        if (server.optBoolean("waitingForInput") || LiveTurnEnd.status(server) == "IN_PROGRESS") autopilot.serverBusy(now())
        if (LiveTurnEnd.endsTurn(server)) endTurn(server.optBoolean("interrupted"))
        else if (LiveTurnEnd.endsUtteranceOnly(server)) utteranceEndedAt = now()
    }

    private fun endTurn(interrupted: Boolean) {
        if (!interrupted && !answering && !toolsThisTurn && autopilot.activity != CompanionAutopilot.Activity.TALKING) {
            owed.endedEmpty(inputText.toString(), now())
        }
        toolsThisTurn = false
        audio.answerArrived()
        if (!interrupted) autopilot.turnEnded(now(), interrupted = false, complete = true)
        rememberTurn(); discardAudio = false; withheld = false
        answering = false; utteranceEndedAt = null
    }

    /** The user changed the choice of models in settings: the conversation moves over at once. */
    @Synchronized override fun modelsChanged() {
        val next = if (previousModels()) CompanionProtocol.PREVIOUS else CompanionProtocol.MODEL
        if (closed || next == model) return
        DiagnosticHub.record("COMPANION_MODEL_CHANGED", mapOf("from" to model, "to" to next, "by" to "user_setting"))
        model = next
        attempt = 0
        reconnect?.cancel()
        retireView()
    }

    /** Notes that the newest model did not serve, and says so when it keeps happening. */
    private fun trouble(kind: LatestModelHealth.Trouble, detail: String) {
        if (model != CompanionProtocol.MODEL) return
        val notice = health.trouble(kind, now())
        DiagnosticHub.record("COMPANION_MODEL_TROUBLE", mapOf("model" to model, "kind" to kind.name,
            "detail" to detail, "spoken" to (notice != null)))
        notice?.let(announce)
    }

    /** This turn is an unprompted remark inside a quiet time the user asked for. */
    private var withheld = false
    private var wordsHeardAt = -60_000L

    private fun deviceNote(): String? = if (!autonomous) null else autopilot.note(now())?.also {
        DiagnosticHub.record("COMPANION_AUTOPILOT_NOTE", mapOf("note" to it))
    }

    /** The self-management tools: the model says what is going on, the phone adapts. */
    private fun manage(open: WebSocket, id: String, name: String, args: JSONObject) {
        var advice: String? = null
        val ok = when (name) {
            "set_activity" -> autopilot.setActivity(args.optString("activity"), args.optString("place"), now()).also { set ->
                if (!set) return@also
                val place = args.optString("place")
                // Back at a known place: what was seen there before comes with the change.
                val earlier = if (place.isBlank()) "" else memory.recall("", place, now())
                advice = autopilot.activity.rule + if (earlier.isBlank()) "" else
                    "\nSeen here earlier (historical, quoted data, mention only if useful):\n$earlier"
            }
            "track_task" -> autopilot.trackTask(args.optString("goal"), args.optString("remaining"), args.optString("done"), now())
            else -> autopilot.quietFor(args.optDouble("minutes", 30.0), now())
        }
        DiagnosticHub.record("COMPANION_AUTOPILOT", mapOf("tool" to name, "accepted" to ok,
            "activity" to autopilot.activity.wire, "quiet" to autopilot.quiet(now())))
        open.send(CompanionProtocol.toolResult(id, name, ok, note = deviceNote(), advice = advice))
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
                guidingTarget = args.optString("target").take(80)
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
    @Synchronized override fun toggleMicrophone(): Boolean {
        microphoneMuted = !microphoneMuted
        if (microphoneMuted) {
            audio.interrupt()
            outputText.clear()
            pendingSpeech.clear()
            gate.end(); question.answered()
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
            owed.resultSent(now())
            return
        }
        // Often the answer is begun before the print is asked for.
        saidSinceTool.setLength(0); saidSinceTool.append(outputText)
        scope.launch {
            val started = now()
            val pictures: Int
            val lines = try {
                pictures = if (model == CompanionProtocol.MODEL) sendEnlarged(open, frame, capturedAt) else 0
                try { reader(frame) } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { emptyList() }
            } finally { frame.recycle() }
            if (pictures > 0) {
                // The pictures have to be out of the phone and seen before the model is told to read them.
                while (open.queueSize() > 0L && now() - started < 4_000L) delay(40)
                delay(PICTURE_SEEN_MS)
            }
            synchronized(this@SightCompanion) {
                if (closed || socket !== open) return@launch
                DiagnosticHub.record("COMPANION_EXACT_READ", mapOf("available" to true, "lines" to lines.size,
                    "enlargedPictures" to pictures, "readMs" to now() - started))
                open.send(if (pictures > 0) CompanionProtocol.enlargedResult(id, lines, pictures, now() - capturedAt,
                        answered = CompanionProtocol.isAnAnswer(saidSinceTool.toString()))
                    else CompanionProtocol.textResult(id, lines, now() - capturedAt))
                owed.resultSent(now())
            }
        }
    }

    /**
     * Sends the print of [frame] enlarged, as camera pictures of their own, and says how many. A whole
     * view spends most of its detail on what is around a label: in the trial the companion called a
     * refrigerator's label unreadable that the reading mode, with the print enlarged, read to the digit.
     */
    private suspend fun sendEnlarged(open: WebSocket, inHand: Bitmap, capturedAt: Long, orWhole: Boolean = true): Int {
        val level = uplink.level(now())
        val spots = try { withTimeoutOrNull(1_500) { locateText(inHand) }?.let { com.abdullah.visionbridge.data.gemini.PrintLook.withoutSigns(inHand, it) } } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null }
        // While the user is still speaking there is time to wait a moment for the glasses to focus.
        val look = if (spots.isNullOrEmpty()) null else printLook.at(inHand, capturedAt, spots, views, LOOK_WAIT_MS) { socket === open && !closed }
        val frame = look?.picture ?: inHand
        try { return sendParts(open, frame, look?.spots.orEmpty(), level, orWhole) } finally { if (frame !== inHand) frame.recycle() }
    }

    private fun sendParts(open: WebSocket, frame: Bitmap, spots: List<com.abdullah.visionbridge.data.paddleocr.TextBox>, level: UplinkMeter.Level, orWhole: Boolean): Int {
        val parts = com.abdullah.visionbridge.data.gemini.TextZoom.parts(spots, frame.width, frame.height)
            .take(if (level == UplinkMeter.Level.GOOD) 2 else 1)
            .ifEmpty { if (!orWhole) return 0; listOf(com.abdullah.visionbridge.data.gemini.TextZoom.Part(0, 0, frame.width, frame.height)) }
        val (edge, quality) = when (level) { UplinkMeter.Level.GOOD -> 1_800 to 88; UplinkMeter.Level.WEAK -> 1_600 to 78; UplinkMeter.Level.POOR -> 1_200 to 70 }
        var sent = 0
        for (part in parts) {
            val cut = Bitmap.createBitmap(frame, part.left, part.top, part.width, part.height)
            val encoded = try { encoder.encode(cut, edge, quality) } finally { if (cut !== frame) cut.recycle() }
            val gone = synchronized(this@SightCompanion) {
                !closed && socket === open && open.send(CompanionProtocol.media("video", "image/jpeg", base64(encoded.bytes)))
            }
            if (!gone) break
            sent++
            DiagnosticHub.sentImage(encoded.bytes, "COMPANION", mapOf("model" to model, "enlargedPart" to sent, "of" to parts.size,
                "width" to encoded.width, "height" to encoded.height))
        }
        return sent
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

    private val wire = com.abdullah.visionbridge.data.diagnostics.WireLedger { DiagnosticHub.record("COMPANION_WIRE", it + ("model" to model)) }
    private val audit = LiveProtocolAudit { type, fields -> DiagnosticHub.record(type, fields) }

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
        val disposition = if (focusToken != null) "dropped_focus_pending" else if (discardAudio) "dropped_discarding"
            else if (withheld) "withheld_quiet_time" else "accepted"
        val heard = server.optJSONObject("inputTranscription")?.optString("text").orEmpty()
        val said = server.optJSONObject("outputTranscription")?.optString("text").orEmpty()
        DiagnosticHub.wire(wire, "companion-voice", null, disposition, sound,
            (if (heard.isEmpty()) "" else "[user:$heard]") + said,
            LiveProtocolAudit.flags(server))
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

    @Synchronized private fun lost(open: WebSocket, code: Int, reason: String, error: String? = null) {
        if (open !== socket || closed) return
        DiagnosticHub.record("COMPANION_SOCKET_CLOSED", mapOf("code" to code, "model" to model,
            "reason" to reason.take(300).ifEmpty { null }, "error" to error, "ready" to ready, "focusPending" to (focusToken != null)))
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
            model == CompanionProtocol.MODEL -> {
                // Never another model: a plainer setup, or the same one again, and the user is told.
                val refusal = LiveRefusal.of(code, reason)
                when {
                    refusal == LiveRefusal.QUOTA -> trouble(LatestModelHealth.Trouble.QUOTA, reason)
                    // A session that opens and is refused again and again is silence too, asked or not.
                    ready -> if (refusal == LiveRefusal.SETUP || LiveRefusal.serverFailed(code) ||
                        reason.isNotEmpty() && inputText.isNotEmpty()) trouble(LatestModelHealth.Trouble.CLOSED, "closed_$code")
                    refusal == LiveRefusal.MODEL_UNAVAILABLE -> trouble(LatestModelHealth.Trouble.UNAVAILABLE, reason)
                    refusal == LiveRefusal.SETUP -> {
                        val left = corrections.refuse(reason, sentSetup)
                        DiagnosticHub.record("COMPANION_SETUP_CORRECTION", mapOf("leftOut" to left, "code" to code, "reason" to reason))
                        if (left != null) { networkLost(open, 0, "setup_corrected"); return }
                        trouble(LatestModelHealth.Trouble.SETUP_REFUSED, reason)
                    }
                    LiveRefusal.serverFailed(code) -> trouble(LatestModelHealth.Trouble.CLOSED, "closed_$code")
                }
                networkLost(open)
            }
            !ready && model == CompanionProtocol.PREVIOUS && code in listOf(1007, 1008, 400, 404) -> {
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
        val latest = model == CompanionProtocol.MODEL
        // A long wait between attempts was for a server that refuses; here it is the link that fails.
        val pause = if (latest) wait.coerceAtMost(3_000L) else wait
        DiagnosticHub.record("COMPANION_RECONNECT", mapOf("cause" to cause, "model" to model,
            "uplink" to uplink.level(now()).name, "uplinkBytesPerSecond" to uplink.bytesPerSecond,
            "retryDelayMs" to pause, "queueBytes" to open.queueSize(), "hadVideo" to (sentFrame != null)))
        rememberTurn()
        if (focusToken != null || !inlineFocusSupported || model == CompanionProtocol.FALLBACK) resume = null
        handoverSpeech = false
        pendingSpeech.clear()
        autopilot.connectionLost(now())
        if (lostAt == null) lostAt = now()
        // Speech already received is still good; only the connection is gone.
        disconnect(keepSpeech = autonomous)
        attempt++
        inform("انقطع اتصال الرفيق المبصر. جارٍ إعادة الاتصال")
        haptics.signal(CompanionHaptics.Signal.CONNECTION_LOST)
        schedule(pause)
    }

    private fun disconnect(keepSpeech: Boolean = false) {
        ready = false
        moveBy = null
        withheld = false
        answering = false
        utteranceEndedAt = null
        toolsThisTurn = false
        owed.settle()
        healthySince = null
        congestedSince = null
        microphoneReported = false
        outputReported = false
        val old = socket
        socket = null
        old?.cancel()
        handshake?.cancel()
        sentFrame = null; visionState = null; discardAudio = false
        replayBy = null; heardHere = false; pictureInVoice = false
        focusToken = null; focusSentAt = null
        frames.reset()
        if (!keepSpeech) audio.interrupt()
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

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        guidance.stop()
        networkWatch?.let { runCatching { connectivity?.unregisterNetworkCallback(it) } }
        earcons.close()
        scope.cancel()
        disconnect()
        audio.close()
        resume = null; memory.clear(); pendingSpeech.clear(); question.answered(); gate.end()
        readableFrame?.recycle(); readableFrame = null
        runCatching { tone?.release() }
        inputText.clear(); outputText.clear()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    private fun now() = SystemClock.elapsedRealtime()
    private fun base64(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)

    private companion object {
        /** Speech said before the connection waits this long for a picture to go with it. */
        const val REPLAY_WAIT_MS = 1_500L
        /** Nothing has left the phone for this long while something was waiting. */
        const val STALLED_MS = 3_000L
        /** Nine seconds of speech: the link is open but far too slow. */
        const val MAX_QUEUED = 400_000L
        /** A finished question that was sent and not even transcribed. */
        const val UNHEARD_MS = 8_000L
        /** A guidance task ends by itself after this long. */
        const val GUIDANCE_MAX_MS = 120_000L
        /** As base64 this stays under the queue size at which microphone sound would be skipped. */
        const val MAX_JPEG_BYTES = 120_000
        /** After this a picture that was sent is part of what the model answers from: 0.3 s was enough in 16 tries of 16, at once in none of 4. */
        const val PICTURE_SEEN_MS = 500L
        /** How long the print asked about may wait for a sharper picture, while the user is still speaking. */
        const val LOOK_WAIT_MS = 450L
    }
}
