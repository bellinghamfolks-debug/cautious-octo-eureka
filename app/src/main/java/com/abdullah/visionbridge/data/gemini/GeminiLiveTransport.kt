package com.abdullah.visionbridge.data.gemini

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Base64
import com.abdullah.visionbridge.capture.CaptureRuntime
import com.abdullah.visionbridge.data.diagnostics.DiagnosticHub
import com.abdullah.visionbridge.data.diagnostics.DiagnosticProfile
import com.abdullah.visionbridge.data.diagnostics.LiveProtocolAudit
import com.abdullah.visionbridge.data.network.LiveConnector
import com.abdullah.visionbridge.data.network.UplinkMeter
import com.abdullah.visionbridge.data.paddleocr.TextBox
import com.abdullah.visionbridge.capture.BitmapFrames
import com.abdullah.visionbridge.capture.ClearView
import com.abdullah.visionbridge.capture.vision.RecentFrames
import com.abdullah.visionbridge.capture.SpokenNotices
import com.abdullah.visionbridge.data.diagnostics.WireLedger
import com.abdullah.visionbridge.data.diagnostics.DiagnosticTrace
import com.abdullah.visionbridge.data.speech.LiveAudioOutput
import com.abdullah.visionbridge.data.speech.LivePcmAudioPlayer
import com.abdullah.visionbridge.data.speech.ReadingPlayout
import com.abdullah.visionbridge.data.vision.TextGroundingGate
import com.abdullah.visionbridge.domain.model.AnalysisMode
import com.abdullah.visionbridge.domain.model.AnalysisResult
import com.abdullah.visionbridge.domain.model.AnalysisSource
import com.abdullah.visionbridge.domain.model.AnalysisTurn
import com.abdullah.visionbridge.domain.model.AppSettings
import com.abdullah.visionbridge.domain.repository.ApiKeyStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * One native-audio WebSocket per active mode.
 *
 * Reading and describing both stream Gemini's own voice. In reading the model looks at the glasses'
 * view and reads the print aloud, verbatim, in one continuous answer (see [CloudReading]); the phone
 * reads the same pixels in the background only to check the numbers it hears (see [NumberCheck]).
 */
class GeminiLiveTransport(
    private val runtime: CaptureRuntime,
    private val keys: ApiKeyStore,
    private val audioPlayer: LiveAudioOutput,
    private val opticalEvidence: suspend (
        Bitmap, (TextGroundingGate.Evidence) -> Unit,
    ) -> TextGroundingGate.Evidence,
    private val socketFactory: WebSocket.Factory? = null,
    /** The system voice, for the short number warning after a reading. */
    private val speakNotice: (String) -> Unit = {},
    /** Where the phone sees print in a picture; null when it cannot say. */
    private val locateText: suspend (Bitmap) -> List<TextBox>? = { null },
    /** How surely the phone reads the print at the places given; null when it cannot say. */
    legibility: suspend (Bitmap, List<TextBox>) -> Float? = { _, _ -> null },
) {
    private val printLook = PrintLook(locateText, legibility)

    private val gate = runtime.turnGate
    private val encoder = LiveFrameEncoder()
    private val submitMutex = Mutex()
    private val socketLock = Any()
    private val messageLock = Any()
    private val stateLock = Any()

    private val sockets: WebSocket.Factory by lazy { socketFactory ?: LiveConnector.hedged(LiveConnector.client()) }
    private val uplink = UplinkMeter()
    private var uploadJob: Job? = null
    /** When the phone had to give up on sending, and when the user was last told that the network is weak. */
    private val networkTroubles = ArrayDeque<Long>()
    private var networkToldAt = -60_000L
    /** What of the page in front of the camera has been read, and print of it that was missed. */
    private val pageWatch = PageWatch { encoder.encode(it, 1_800, 84) }
    private var watchJob: Job? = null
    @Volatile private var watchedAt = 0L
    @Volatile private var readingEndedAt = 0L
    /** When the user was last told that print lies outside the picture. */
    @Volatile private var cutSaidAt = -60_000L
    private val samePage = com.abdullah.visionbridge.capture.vision.SamePage()
    private val blankViews = BlankViews()
    /** The turn in flight asks about a view without print; the first print to appear takes its place. */
    @Volatile private var askingAboutNothing = false

    // region socket

    @Volatile private var socket: WebSocket? = null
    @Volatile private var setupReady: CompletableDeferred<Boolean>? = null
    @Volatile private var setupSucceeded = false

    /**
     * The configuration the open socket was set up with, as [socketProfile] spells it. The model,
     * the system instruction and the declared tools are fixed at the handshake, so switching
     * between reading and describing is a new socket rather than a different instruction.
     */
    @Volatile private var socketConfiguration: String? = null

    @Volatile private var lastSetupFailureAtElapsedMs = 0L
    @Volatile private var keyFingerprint: String? = null
    @Volatile private var transportSessionId = UUID.randomUUID().toString()
    @Volatile private var resumptionHandle: String? = null

    /**
     * Which configuration [resumptionHandle] belongs to. A handle replayed into a setup for another
     * model or mode does not resume anything; in the 2026-09-26 00:09 session it came back as
     * "(AUDIO, TEXT) is not supported" and then "session history not found" on every model.
     */
    @Volatile private var resumptionOwner: String? = null
    @Volatile private var suppressResumption = false

    /** Set when a refusal was correctable, so the corrected attempt does not wait out the interval. */
    @Volatile private var retryImmediately = false

    /**
     * Sockets this app closed itself.
     *
     * The server answers our own close with a close frame of its own, and reading that as a
     * verdict is how the 16:33 session came to log every deliberate model switch as a transport
     * error and throw away a good resumption handle each time.
     */
    private val closedByApp: MutableSet<WebSocket> = ConcurrentHashMap.newKeySet()

    /** Models that refused a spoken language code, re-opened without a speechConfig. */
    private val languageUnsupported: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // endregion

    // region model

    @Volatile private var activeModel = LiveTurnPolicy.PRIMARY_MODEL

    /** The model the open socket was set up with: [activeModel], or the reading model on trial. */
    @Volatile private var socketModel = LiveTurnPolicy.PRIMARY_MODEL

    /** Set once the newest model has failed to serve reading in this process; see [LiveTurnPolicy.READING_MODEL]. */
    private val readingModelRefused = AtomicBoolean(false)
    @Volatile private var onModelSinceElapsedMs = SystemClock.elapsedRealtime()

    /** The user's choice in settings; false means [LatestLive.MODEL] and no other model, ever. */
    @Volatile private var previousModels = false
    private val health = LatestModelHealth()
    /** The newest model refused an image inside a conversation turn; it goes by the live stream. */
    private var staleMessages = 0
    /** The turn whose answer came without sound and was asked for once more. */
    private var saidAgain: AnalysisTurn? = null
    private var voicelessAnswers = 0
    private fun onLatest() = !previousModels
    /** What is serving or about to serve, for the diagnostic record. */
    fun servingModel(): String = if (onLatest()) LatestLive.MODEL else socketModel

    /** Consecutive failures to hold a session open on [activeModel]; reset by `setupComplete`. */
    private val connectFailures = AtomicInteger(0)

    /** Models whose first answer this process has already recorded. */
    private val answeringModels: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // endregion

    // region turn

    @Volatile private var activeTurn: AnalysisTurn? = null
    @Volatile private var activeEpoch = 0L
    @Volatile private var activeMode = AnalysisMode.SCENE_DESCRIPTION
    @Volatile private var responseInFlight = false

    /**
     * Whether the last target change asked for the current answer to be cut off. A reading stays
     * true about the label it was taken from after the camera drifts, so it is allowed to finish
     * unless the change was strong enough to say otherwise.
     */
    @Volatile private var interruptRequested = false

    @Volatile private var firstAudioSeen = false
    @Volatile private var firstTextSeen = false
    @Volatile private var toolCallSeen = false
    @Volatile private var speechEnabled = true

    /** Whether the last finished reading turn found any text, which decides when to look again. */
    @Volatile private var lastAnswerHadText = false

    private var transcript = StringBuilder()

    /** One played cue of a reading; a long reading is carried by several. */
    private class Segment(val playout: ReadingPlayout) {
        var frames = 0
        var closed = false
        var ended = false
        var fullyPlayed = false
    }

    /** Everything about one reading turn: its audio, what it said, and the phone's check of it. */
    private class CloudTurn(val turn: AnalysisTurn) {
        val segments = mutableListOf<Segment>()
        var queuedFrames = 0L
        var packets = 0
        var soundAt = 0L
        var framesRefused = 0
        var inputEnded = false
        var playedOut = false
        var transcript = ""
        var foundText = false
        var reported: List<String>? = null
        var device: List<TextGroundingGate.OpticalLine> = emptyList()
        var deviceDone = false
        var warned = false
        /** What the reply's first words turned out to be; audio waits until this is known. */
        var opening = CloudReading.Opening.UNDECIDED
        val held = mutableListOf<Pair<ByteArray, Int>>()
        var heldFrames = 0
        /** A status reply kept quiet: none of its audio is played. */
        var suppressed = false
        /** The reply fell into repeating itself and stopped being played. */
        var looped = false
        /** How often this reading was asked for again because its end was not heard, and what was said before that. */
        var cutTimes = 0
        var before = ""
        var framesBefore = 0L
        /** What this turn was told the user had heard; see [CloudReading.repeatsWhatWasHeard]. */
        var quoted: String? = null
        /** The phone's detector found print in this view. */
        var printSeen = false
        var smallPrint = false
        /** How surely the phone read what was sent, and what it would have the user do about it. */
        var certainty: Float? = null
        var advice = SpokenNotices.COME_CLOSER
        /** The phone's reading of another frame of the same view. */
        var device2: List<TextGroundingGate.OpticalLine> = emptyList()
    }

    /**
     * A page that was read from a picture the phone could not read with certainty. While the camera stays on it,
     * it is looked at again, and when it has become clear it is read once more, or at once in place of the
     * answer to the blurred one while little of that was heard: on the field pictures a box that was
     * read with a line missing was perfectly sharp eight seconds later, and nobody looked.
     */
    private class Blurred(val certainty: Float, val generation: Long) { var looks = 0 }
    @Volatile private var blurred: Blurred? = null
    /** The request for a picture that is only to be looked at for that. */
    @Volatile private var lookingAgain = -1L

    private var reading: CloudTurn? = null

    /** What the user heard of the last reading, offered to the next turn; see [CloudReading]. */
    @Volatile private var continuation: Pair<CloudReading.Continuation, Long>? = null

    /**
     * When the camera first drifted during a reading without the change being strong enough to cut
     * it, and how many such changes there have been since. The reading carries on; only a camera
     * that keeps moving away ([READING_DRIFT_CHANGES] changes over [READING_DRIFT_GRACE_MS]) lets a
     * new view replace it. Build 85 replaced it after one change and six seconds: twice in the
     * bundle, on a label still in front of the camera, each time costing a restart and a repeat.
     */
    @Volatile private var driftedAtElapsedMs = 0L
    @Volatile private var driftChanges = 0

    /**
     * After the server marks a superseded generation `interrupted`, its `turnComplete` follows
     * ("interrupted > turn_complete" in the Live API's own description). It closes the old turn,
     * not the new one; build 85 took it for the new turn's end at 72.06 s and lost that answer.
     */
    @Volatile private var staleTurnCompletePending = false

    /** Answers on the current view that found nothing to read; see [LiveTurnPolicy.emptyRetryMs]. */
    @Volatile private var emptyAnswersOnView = 0

    /**
     * When «لا يوجد نص» and «النص صغير، قرّب» may be heard. «لا يوجد نص» once until something is
     * read again, and at most every [NO_TEXT_MIN_INTERVAL_MS]: in build 85 it was said ten times in
     * two minutes while the user looked at a floor and a room. «قرّب» is guidance the user acts
     * on, so it may come again after [CLOSER_MIN_INTERVAL_MS]: build 88 kept it to once, and in the
     * build-87 field bundle the second one, about a whole energy label too small to read, was
     * silenced — the user heard nothing and did not know to come closer.
     */
    private var closerSpokenAt = 0L
    private var noTextSpokenAt = 0L
    private var noTextSpokenSinceReading = false

    /** The server has not yet closed the generation last asked for. */
    @Volatile private var serverTurnOpen = false

    /** Something of the answer last asked for has arrived. */
    @Volatile private var answerBegun = false

    /**
     * What arrives after a request that replaced one not yet begun to be answered. The service then often
     * answers only the newer one and marks no boundary; its answer was thrown away for four seconds as the
     * old one's, and the connection with it. It is kept until it is clear that no boundary is coming.
     */
    private val heldForBoundary = mutableListOf<JSONObject>()
    private var mayBeOurs = false
    /**
     * How many turns the server has still to close before it answers the newest. Each request that takes the
     * place of an open one is owed a closing, and two in a second are owed two: with one waited for, on a real
     * phone, the answer to a blurred picture was taken for the answer to the clear one, which was then dropped.
     */
    private var closingsOwed = 0
    private var boundaryAwaitedSince = 0L
    private var firstHeldAt = 0L

    /**
     * Until when output on the socket still belongs to a reading that a newer turn superseded in
     * place. The server answers a new turn by interrupting the old generation; what arrives before
     * that boundary is the old page and is not played.
     */
    @Volatile private var staleOutputUntilElapsedMs = 0L

    private var opticalJob: Job? = null

    /** The last description of the current view, so the next one says only what is new. */
    private data class SceneMemory(val generation: Long, val text: String, val atMs: Long)
    @Volatile private var lastScene: SceneMemory? = null
    /** The sound of a reply to "what is new", kept until its first words say that something is; null when nothing is held. */
    private var sceneHeld: MutableList<Pair<ByteArray, Int>>? = null
    private var sceneUnchanged = false
    /** Replies in a row that had nothing new to say about this view, and when the last one ended. */
    @Volatile private var unchangedAnswers = 0
    @Volatile private var sceneAnsweredAt = 0L
    /** Print the on-device reader found in the current view, for describing it exactly. */
    @Volatile private var sceneLines: Pair<Long, List<String>>? = null
    private var sceneTextJob: Deferred<List<String>>? = null
    private var sceneTextStartedAt = 0L
    @Volatile private var wireWaiting = false
    private var lastProgressAt = 0L
    @Volatile private var draining: WebSocket? = null
    private var drainJob: Job? = null

    // endregion

    // region frames

    private var lastReservedAtElapsedMs = 0L
    @Volatile private var lastSentAtElapsedMs = 0L
    @Volatile private var sessionStartedAtElapsedMs = 0L
    @Volatile private var firstFrameSentThisSession = false

    /** The newest reserved frame; any older frame still waiting for the socket is dropped. */
    private val latestTicket = AtomicLong(0L)

    // endregion

    private val watchdogScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Cancelled when capture stops, so a turn the user ended is never scored as silence. */
    @Volatile private var watchdogJob: Job? = null

    fun supports(settings: AppSettings): Boolean = LiveTransportRouting.carriedByLive(settings)


    /**
     * Opens the socket before the first frame needs it.
     *
     * Straight to the pinned model: no catalogue request, no ranking. In the 16:33 session model
     * discovery sat on this path and the first connect began 4.4 s into the session.
     */
    suspend fun preconnect(settings: AppSettings) {
        if (sessionStartedAtElapsedMs == 0L) sessionStartedAtElapsedMs = SystemClock.elapsedRealtime()
        if (!supports(settings)) return
        runtime.liveStatus(streaming = false, exactText = false)
        val apiKey = keys.get()?.takeIf { it.isNotBlank() } ?: return
        val started = SystemClock.elapsedRealtimeNanos()
        audioPlayer.setSpeed(settings.speechRate)
        sessionVoice = LiveVoices.resolve(settings.liveVoice)
        previousModels = settings.previousModels
        val connected = ensureConnected(apiKey, settings.mode)
        DiagnosticHub.record(
            "LIVE_PRECONNECT_COMPLETED",
            mapOf(
                "connected" to connected,
                "durationMs" to (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000.0,
                "model" to socketModel,
                "mode" to settings.mode.name,
            ),
        )
    }

    /**
     * Admits a frame to the live lane and returns its ticket, or null when it should not be sent.
     *
     * The ticket is what makes the lane coalesce: frames admitted while the socket is still
     * connecting, or while an earlier frame waits its turn, queue behind one another, and only the
     * newest of them is sent when the socket is free.
     */
    fun reserveFrame(settings: AppSettings): Long? {
        if (!supports(settings) || draining != null) return null
        val lookingFirst = onLatest() && settings.mode == AnalysisMode.TEXT_READING
        val softAnswer = lookingFirst && responseInFlight && blurred?.let { it.generation == gate.generation() && it.looks < MOST_SECOND_LOOKS } == true &&
            softAnswerMayGiveWay()
        if (responseInFlight && !readingMaySupersede(settings) && !(lookingFirst && askingAboutNothing) && !softAnswer) return null
        if (settings.mode == AnalysisMode.SCENE_DESCRIPTION && audioPlayer.pendingMs() > 220L) return null
        val now = SystemClock.elapsedRealtime()
        synchronized(stateLock) {
            val currentGeneration = gate.generation()
            if (onLatest() && onItsWay?.let { it.generation == currentGeneration && now - it.since < ON_ITS_WAY_MS } == true) return null
            if (softAnswer) {
                if (now - lastReservedAtElapsedMs < SECOND_LOOK_MS) return null
                blurred?.let { it.looks++ }
                lastReservedAtElapsedMs = now
                return latestTicket.incrementAndGet().also { lookingAgain = it }
            }
            val sameGeneration = activeTurn?.visualGeneration == currentGeneration
            val lastSent = lastSentAtElapsedMs.takeIf { it > 0L }

            // A page that has been read is not read again while the camera stays on it. Only a
            // view that came back with nothing to read is looked at again, after a moment.
            // Print of it that was missed is not the same look.
            // With the phone looking first, only a page that was read is a reason not to look.
            val looked = lookingFirst && !lastAnswerHadText
            if (sameGeneration && settings.mode == AnalysisMode.TEXT_READING && lastSent != null && pageWatch.isEmpty && !looked &&
                !LiveTurnPolicy.resendsSameView(settings.mode, false, lastAnswerHadText, now - lastSent, emptyAnswersOnView)
            ) {
                val soft = blurred?.takeIf { lookingFirst && it.generation == currentGeneration && it.looks < MOST_SECOND_LOOKS } ?: return null
                if (audioPlayer.pendingMs() > 0L || now - lastReservedAtElapsedMs < SECOND_LOOK_MS) return null
                soft.looks++
                lastReservedAtElapsedMs = now
                return latestTicket.incrementAndGet().also { lookingAgain = it }
            }

            // A view that has been described rests, longer each time it had nothing new to show.
            if (sameGeneration && settings.mode == AnalysisMode.SCENE_DESCRIPTION && sceneAnsweredAt > 0L &&
                now - sceneAnsweredAt < SceneInstruction.restMs(unchangedAnswers)) return null

            if (lastReservedAtElapsedMs > 0L && now - lastReservedAtElapsedMs < if (lookingFirst) LOOK_INTERVAL_MS else LIVE_VIDEO_INTERVAL_MS) {
                return null
            }
            if (!LiveTurnPolicy.frameMaySend(now, lastSent)) return null
            lastReservedAtElapsedMs = now
            return latestTicket.incrementAndGet()
        }
    }

    /**
     * Whether a reading still in flight may be superseded by the view now in front of the camera:
     * only after the camera kept drifting away from it; see [driftedAtElapsedMs].
     * A strong change has already retired the reading by then; a weak one lets it finish a label.
     */
    private fun readingMaySupersede(settings: AppSettings): Boolean = drifted(settings)

    /** Nothing of the answer to a blurred picture has been heard, or only its first words. */
    private fun softAnswerMayGiveWay(): Boolean = reading?.let {
        it.opening != CloudReading.Opening.READING || it.soundAt == 0L || SystemClock.elapsedRealtime() - it.soundAt < SOFT_ANSWER_MS
    } == true

    private fun drifted(settings: AppSettings): Boolean {
        if (settings.mode != AnalysisMode.TEXT_READING || reading == null) return false
        val drifted = driftedAtElapsedMs.takeIf { it > 0L } ?: return false
        return driftChanges >= READING_DRIFT_CHANGES &&
            SystemClock.elapsedRealtime() - drifted >= READING_DRIFT_GRACE_MS
    }

    /**
     * true = handled by Live (sent, or dropped as superseded or obsolete).
     * false = the live session is unavailable. Wait for reconnection and a fresh frame.
     */
    suspend fun submitFrame(
        bitmap: Bitmap,
        trace: DiagnosticTrace,
        settings: AppSettings,
        ticket: Long,
        expectedGeneration: Long = gate.generation(),
        /** The last moment of video, for a sharper frame of this view. */
        views: ClearView? = null,
    ): Boolean {
        val mine = OnItsWay(expectedGeneration, SystemClock.elapsedRealtime())
        onItsWay = mine
        return try { submit(bitmap, trace, settings, ticket, expectedGeneration, views) }
            finally { if (onItsWay === mine) onItsWay = null }
    }

    /**
     * A picture of this view being looked at, encoded and sent. Until it is out no other of the same view
     * is taken: a newer one puts the older aside, and on real phones, where all that takes longer than the
     * pause between two looks, each was put aside by the next and nothing was sent for seconds.
     */
    private class OnItsWay(val generation: Long, val since: Long)
    @Volatile private var onItsWay: OnItsWay? = null

    private suspend fun submit(
        bitmap: Bitmap,
        trace: DiagnosticTrace,
        settings: AppSettings,
        ticket: Long,
        expectedGeneration: Long,
        views: ClearView?,
    ): Boolean = submitMutex.withLock {
        if (!supports(settings)) return@withLock false
        // Checked again after every wait: a frame that queued behind the handshake or behind the
        // previous frame is no longer worth sending once a newer one is waiting behind it.
        if (dropIfSuperseded(ticket, trace, "before_connect")) return@withLock true
        val apiKey = keys.get()?.takeIf { it.isNotBlank() } ?: return@withLock false

        return@withLock coroutineScope {
            audioPlayer.setSpeed(settings.speechRate)
            sessionVoice = LiveVoices.resolve(settings.liveVoice)
            previousModels = settings.previousModels
            val again = blurred?.takeIf { lookingAgain == ticket }
            // Print of the page just read that no picture had shown comes before another look at it.
            val waiting = if (onLatest() && settings.mode == AnalysisMode.TEXT_READING && again == null && !responseInFlight) pageWatch.take() else emptyList()
            var waitingSent = waiting.isEmpty()
            // Not lost when it could not go: it is read with the next request, if the page is still there.
            coroutineContext[Job]?.invokeOnCompletion { if (!waitingSent && gate.generation() == expectedGeneration) pageWatch.keep(waiting) }
            val spots = if (waiting.isNotEmpty()) null else if (onLatest() && settings.mode == AnalysisMode.TEXT_READING) {
                withTimeoutOrNull(LOOK_BUDGET_MS) { locateText(bitmap) }?.let { PrintLook.withoutSigns(bitmap, it) }
            } else null
            if (spots != null && again == null) {
                val now = SystemClock.elapsedRealtime()
                val printed = TextZoom.printed(spots)
                val wanted = synchronized(messageLock) {
                    // While nothing is being asked about, only print is worth interrupting for.
                    if (responseInFlight && printed == 0L && !readingMaySupersede(settings)) false
                    else blankViews.ask(printed, now, lastAnswerEmpty = emptyAnswersOnView > 0)
                }
                if (!wanted) {
                    // The connection is kept ready, so the first print to appear does not wait for one.
                    if (socket == null) watchdogScope.launch { submitMutex.withLock { if (socket == null) ensureConnected(apiKey, settings.mode) } }
                    DiagnosticHub.record("LIVE_VIEW_WITHOUT_NEW_PRINT", trace.fields(mapOf("spots" to spots.size, "printed" to printed)))
                    return@coroutineScope true
                }
            }
            val connection = async(Dispatchers.IO) { ensureConnected(apiKey, settings.mode) }
            // Made ready while the phone looks whether the print can be read; mostly it can.
            val ready = if (again == null && waiting.isEmpty()) async(Dispatchers.Default) { encodeForUplink(bitmap, settings, spots.orEmpty()) } else null
            // Print the phone reads with certainty goes at once. Only for the rest is a moment spent on a clearer picture.
            val look = if (spots.isNullOrEmpty()) null else printLook.at(bitmap, trace.capturedAtElapsedNanos / 1_000_000L, spots, views,
                if (again == null) CLEAR_WAIT_MS else 0L) { gate.generation() == expectedGeneration && ticket == latestTicket.get() }
            if (again != null && (look?.certainty ?: 0f) < maxOf(CLEAR_ENOUGH, again.certainty + CLEARER_BY)) {
                if (look != null && look.picture !== bitmap) look.picture.recycle()
                return@coroutineScope true
            }
            val smallPrint = look != null && TextZoom.smallPrint(look.spots, bitmap.width)
            val advice = look?.let { PrintLook.advice(it.picture, it.spots, it.certainty) }
            val points = if (onLatest() && settings.mode == AnalysisMode.TEXT_READING) async(Dispatchers.Default) { pointsOf(bitmap) } else null
            val remembered = continuation?.takeIf { SystemClock.elapsedRealtime() - it.second < CloudReading.CONTINUATION_MAX_AGE_MS }?.first
            // The same after a movement so strong that it counted as another view.
            val missed = waiting.ifEmpty {
                if (again == null && look != null && remembered?.finished == true && (look.certainty ?: 1f) >= PrintLook.UNCLEAR)
                    pageWatch.missed(look.picture, look.spots).orEmpty().sortedBy { it.down } else emptyList()
            }
            val encodedTask = async(Dispatchers.Default) {
                if (missed.isNotEmpty()) { ready?.cancel(); Pictures(missed.first().picture, missed.drop(1).map { it.picture }) }
                else if (ready != null && (look == null || look.picture === bitmap)) ready.await()
                else { ready?.cancel(); encodeForUplink(look?.picture ?: bitmap, settings, look?.spots.orEmpty()) }
            }
            val sceneText = if (settings.mode == AnalysisMode.SCENE_DESCRIPTION) sceneTextFor(bitmap, expectedGeneration) else null
            val connected = connection.await()
            val pictures = encodedTask.await()
            val encoded = pictures.view
            // The phone checks the numbers in what was sent, and in another frame when it was not sure of that one.
            val sent = look?.picture ?: bitmap
            if (sent !== bitmap) coroutineContext[Job]?.invokeOnCompletion { sent.recycle() }

            if (!connected) {
                DiagnosticHub.record("LIVE_FRAME_RETRY", trace.fields(mapOf("reason" to "setup_not_ready")))
                return@coroutineScope false
            }
            if (dropIfSuperseded(ticket, trace, "during_setup")) return@coroutineScope true

            // Spacing is measured from the last frame that actually went out.
            val wait = lastSentAtElapsedMs.takeIf { it > 0L }
                ?.let { it + LiveTurnPolicy.MIN_FRAME_SPACING_MS - SystemClock.elapsedRealtime() }
                ?: 0L
            if (wait > 0L) {
                delay(wait)
                if (dropIfSuperseded(ticket, trace, "during_spacing")) return@coroutineScope true
            }

            if (gate.generation() != expectedGeneration) {
                DiagnosticHub.record("LIVE_FRAME_DROPPED", trace.fields(mapOf("reason" to "obsolete_during_setup")))
                return@coroutineScope true
            }

            if (SystemClock.elapsedRealtimeNanos() - maxOf(trace.capturedAtElapsedNanos, (look?.seenAt ?: 0L) * 1_000_000L) > 3_000_000_000L) {
                DiagnosticHub.record("LIVE_FRAME_DROPPED", trace.fields(mapOf("reason" to "expired_before_send")))
                return@coroutineScope true
            }

            val model = socketModel
            val capture = AnalysisTurn(
                turnId = "LIVE-" + trace.traceId,
                traceId = trace.traceId,
                frameId = trace.frameId,
                visualGeneration = expectedGeneration,
                mode = settings.mode,
                capturedAt = trace.capturedAtEpochMs,
                capturedAtNanos = trace.capturedAtElapsedNanos,
                model = model,
                promptVersion = PROMPT_VERSION,
                sessionId = transportSessionId,
            )
            // Prepared before any lock: it may wait briefly for the device's read of the print.
            val here = points?.await()
            // Whether it is still the same page is for the phone to say; asked, the model went on with the old one.
            val page = if (remembered == null || here == null || missed.isNotEmpty()) null else samePage.compare(here)
            val offered = remembered?.takeIf {
                again == null && missed.isEmpty() && (page == null || page == com.abdullah.visionbridge.capture.vision.SamePage.Answer.SAME ||
                    (page == com.abdullah.visionbridge.capture.vision.SamePage.Answer.TOO_PLAIN && it.finished))
            }
            if (page != null) DiagnosticHub.record("LIVE_SAME_PAGE", trace.fields(mapOf("answer" to page.name, "points" to here?.size, "continued" to (offered != null))))
            val instruction = if (settings.mode == AnalysisMode.SCENE_DESCRIPTION) {
                sceneInstruction(settings, expectedGeneration, sceneText)
            } else if (missed.isNotEmpty()) CloudReading.missedPrint(missed.size)
            else CloudReading.instruction(offered, settings.describeAlongsideText, pictures.enlarged.size,
                newest = model == LatestLive.MODEL, other = again == null && remembered != null && offered == null, clearer = again != null,
                cut = if (look == null || offered != null || SystemClock.elapsedRealtime() - cutSaidAt < CUT_AGAIN_MS) emptySet()
                    else TextZoom.cutSides(look.spots, sent.width, sent.height))
            val submittedAt = SystemClock.elapsedRealtimeNanos()
            val bound = capture.copy(submittedAtNanos = submittedAt, imageHash = encoded.imageHash)

            val currentSocket = socket
            if (currentSocket == null) {
                gate.invalidate { runtime.clearVisualResult() }
                return@coroutineScope false
            }

            var beginning: Pair<Bitmap, List<TextBox>>? = null
            val went = synchronized(messageLock) {
                val readingMode = settings.mode == AnalysisMode.TEXT_READING
                val supersedesReading = responseInFlight && (readingMaySupersede(settings) ||
                    (askingAboutNothing && spots?.isNotEmpty() == true && reading != null) || (again != null && softAnswerMayGiveWay()))
                if (socket !== currentSocket || draining != null || (responseInFlight && !supersedesReading) ||
                    gate.generation() != expectedGeneration || ticket != latestTicket.get()) return@coroutineScope true
                if (!gate.activate(capture) { runtime.clearVisualResult() }) {
                    DiagnosticHub.record(
                        "LIVE_FRAME_DROPPED",
                        capture.fields() + mapOf("reason" to "turn_activation_rejected"),
                    )
                    return@coroutineScope true
                }
                if (!gate.bindSubmission(bound)) {
                    gate.invalidate {
                        runtime.clearVisualResult()
                        audioPlayer.interrupt("live_bind_failed")
                    }
                    return@coroutineScope false
                }
                if (supersedesReading) supersedeReading("drifted_reading_superseded")
                val superseding: Boolean
                val epoch: Long
                synchronized(stateLock) {
                    superseding = responseInFlight
                    interruptRequested = false
                    activeTurn = bound
                    activeEpoch = audioPlayer.currentEpoch()
                    epoch = activeEpoch
                    activeMode = settings.mode
                    speechEnabled = settings.speechEnabled
                    // What arrives next answers this frame. The model answers a burst of frames once,
                    // from the newest image, and never closes the turn it abandoned: in the 17:28
                    // session no superseded turn produced an `interrupted` or a turnComplete of its
                    // own, so waiting for that boundary threw away the only answer that came.
                    resetTurnOutputLocked()
                    responseInFlight = true
                    wireWaiting = true
                    driftedAtElapsedMs = 0L
                    driftChanges = 0
                    staleTurnCompletePending = false
                    reading = if (readingMode) CloudTurn(bound).also {
                        it.quoted = offered?.heardTail
                        it.printSeen = spots?.isNotEmpty() == true || missed.isNotEmpty()
                        it.smallPrint = smallPrint
                        it.certainty = look?.certainty
                        if (advice != null) it.advice = advice
                    } else null
                    sceneHeld = if (!readingMode && SceneInstruction.asksOnlyForNews(instruction)) mutableListOf() else null
                    sceneUnchanged = false
                    if (sceneHeld == null) { unchangedAnswers = 0; sceneAnsweredAt = 0L }
                }

                val base64Started = SystemClock.elapsedRealtimeNanos()
                val imageBase64 = Base64.encodeToString(encoded.bytes, Base64.NO_WRAP)
                val base64Ms = (SystemClock.elapsedRealtimeNanos() - base64Started) / 1_000_000.0

                // A generation still open on the socket is interrupted by this turn; its last
                // packets, until the server marks the boundary, are not this turn's.
                staleMessages = 0
                heldForBoundary.clear()
                mayBeOurs = serverTurnOpen && !answerBegun && onLatest()
                closingsOwed = if (serverTurnOpen) (if (staleOutputUntilElapsedMs > 0L) closingsOwed else 0) + 1 else 0
                answerBegun = false
                boundaryAwaitedSince = SystemClock.elapsedRealtime()
                firstHeldAt = 0L
                if (serverTurnOpen) staleOutputUntilElapsedMs = SystemClock.elapsedRealtime() +
                    if (mayBeOurs) UNBEGUN_BOUNDARY_MS else STALE_OUTPUT_WINDOW_MS
                val turnSent = currentSocket.send(LiveFrameMessages.pages(instruction,
                    listOf(imageBase64) + pictures.enlarged.map { Base64.encodeToString(it.bytes, Base64.NO_WRAP) }))
                if (!turnSent) {
                    DiagnosticHub.record(
                        "LIVE_FRAME_RETRY",
                        bound.fields() + mapOf(
                            "reason" to "websocket_send_failed",
                            "orderedImage" to true,
                            "turnSent" to turnSent,
                        ),
                    )
                    invalidateSocket("send_failed")
                    gate.invalidate {
                        runtime.clearVisualResult()
                        audioPlayer.interrupt("live_send_failed")
                    }
                    return@coroutineScope false
                }

                serverTurnOpen = true
                waitingSent = true
                saidAgain = null
                askingAboutNothing = spots != null && spots.isEmpty()
                blurred = look?.certainty?.takeIf { readingMode && again == null && it < PrintLook.CLEAR }?.let { Blurred(it, expectedGeneration) }
                if (readingMode && onLatest() && missed.isEmpty()) {
                    here?.let(samePage::begin)
                    // Of a page already read only its place is kept up to date; see [PageWatch.missed].
                    if (!(offered?.finished == true && page == com.abdullah.visionbridge.capture.vision.SamePage.Answer.SAME)) beginning = sent to look?.spots.orEmpty()
                }
                pictures.enlarged.forEachIndexed { index, part ->
                    DiagnosticHub.sentImage(part.bytes, settings.mode.name, mapOf("turnId" to bound.turnId, "model" to model,
                        "enlargedPart" to index + 1, "of" to pictures.enlarged.size, "width" to part.width, "height" to part.height))
                }
                DiagnosticHub.sentImage(encoded.bytes, settings.mode.name, mapOf("turnId" to bound.turnId,
                    "visualGeneration" to bound.visualGeneration, "model" to model, "width" to encoded.width,
                    "height" to encoded.height, "instruction" to DiagnosticHub.text(instruction)))
                val sentAt = SystemClock.elapsedRealtime()
                val previousSentAt = lastSentAtElapsedMs
                lastSentAtElapsedMs = sentAt
                val firstOfSession = !firstFrameSentThisSession
                firstFrameSentThisSession = true
                DiagnosticHub.record(
                    "LIVE_FRAME_SENT",
                    bound.fields() + mapOf(
                        "model" to model,
                        "ticket" to ticket,
                        "encodedBytes" to encoded.bytes.size,
                        "missedParts" to missed.size,
                        "enlargedParts" to pictures.enlarged.size,
                        "textSpots" to spots?.size,
                        "certainty" to look?.certainty,
                        "olderByMs" to look?.let { trace.capturedAtElapsedNanos / 1_000_000L - it.seenAt },
                        "becameClear" to (again != null),
                        "uplink" to uplink.level(sentAt).name,
                        "uplinkBytesPerSecond" to uplink.bytesPerSecond,
                        "outputWidth" to encoded.width,
                        "outputHeight" to encoded.height,
                        "quality" to encoded.quality,
                        "encodeTotalMs" to encoded.totalMs,
                        "base64Ms" to base64Ms,
                        "modelAudioPlayed" to
                            (LiveTurnPolicy.playsModelAudio(settings.mode) && settings.speechEnabled),
                        "readingTool" to usesTool(model, settings.mode),
                        "continuation" to (readingMode && instruction.contains("previous")),
                        "supersedingActiveResponse" to superseding,
                        "delivery" to "conversation_turn",
                        "firstFrameOfSession" to firstOfSession,
                        "sinceLastSentMs" to previousSentAt.takeIf { it > 0L }?.let { sentAt - it },
                        "sinceSessionStartMs" to
                            sessionStartedAtElapsedMs.takeIf { it > 0L }?.let { sentAt - it },
                        "epoch" to epoch,
                    ),
                )
                runtime.beginLiveFrame(model)
                watchFirstAnswer(bound, epoch, model)
                watchUpload(currentSocket, bound, encoded.bytes.size + pictures.enlarged.sumOf { it.bytes.size })
                reading?.let { cloud ->
                    // The phone reads the captured pixels themselves, not the JPEG made for the wire.
                    // A copy, because the caller recycles the frame when this returns.
                    val unsure = look != null && (smallPrint || (look.certainty ?: 1f) < SURE_OF_NUMBERS)
                    val area = if (unsure) TextZoom.whole(look!!.spots, sent.width, sent.height) else null
                    startNumberCheck(cloud, runCatching { sent.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()) { copy ->
                        if (area == null || look == null) null
                        else views?.sharpest(copy, look.seenAt, RecentFrames.Area(area.left, area.top, area.right, area.bottom), sharper = .6)?.firstOrNull()?.picture
                    }
                }
                true
            }
            beginning?.let { (picture, print) ->
                // A reading taken up where it was cut goes on below the last words heard. What this view shows above
                // the page's beginning is not part of that, and is read afterwards.
                val above = if (offered?.finished == false && page == com.abdullah.visionbridge.capture.vision.SamePage.Answer.SAME && print.isNotEmpty())
                    pageWatch.missed(picture, print)?.filter { it.down < 0 } else null
                when {
                    above != null -> pageWatch.keep(above)
                    print.isEmpty() -> pageWatch.forget()
                    else -> pageWatch.begin(picture, print)
                }
            }
            went
        }
    }

    /** Only a link measured as too slow costs the picture quality, and it never costs reading its size. */
    private fun encodeForUplink(bitmap: Bitmap, settings: AppSettings, spots: List<TextBox>): Pictures {
        val reading = settings.mode == AnalysisMode.TEXT_READING
        val level = uplink.level(SystemClock.elapsedRealtime())
        val parts = if (level == UplinkMeter.Level.GOOD) TextZoom.partsWithSurroundings(spots, bitmap.width, bitmap.height)
            else TextZoom.parts(spots, bitmap.width, bitmap.height).take(if (level == UplinkMeter.Level.POOR) 1 else TextZoom.MAX_PARTS)
        if (parts.isNotEmpty()) {
            // Print was read alike from JPEG of quality 90 and 80, on field pictures and on known print.
            // The print goes at its own size; the whole view only has to show what is around it.
            val quality = when (level) { UplinkMeter.Level.GOOD -> 84; UplinkMeter.Level.WEAK -> 80; UplinkMeter.Level.POOR -> 74 }
            return Pictures(encoder.encode(bitmap, 1_024, 72), parts.map { part ->
                val cut = Bitmap.createBitmap(bitmap, part.left, part.top, part.width, part.height)
                try { encoder.encode(cut, 1_800, quality) } finally { if (cut !== bitmap) cut.recycle() }
            })
        }
        return Pictures(when (level) {
            UplinkMeter.Level.GOOD -> encoder.encode(bitmap, settings)
            UplinkMeter.Level.WEAK -> if (reading) encoder.encode(bitmap, 1_800, 85) else encoder.encode(bitmap, 1_024, 74)
            UplinkMeter.Level.POOR -> if (reading) encoder.encode(bitmap, 1_800, 78) else encoder.encode(bitmap, 768, 70)
        })
    }

    private class Pictures(val view: LiveFrameEncoder.EncodedFrame, val enlarged: List<LiveFrameEncoder.EncodedFrame> = emptyList())

    private fun pointsOf(bitmap: Bitmap) = com.abdullah.visionbridge.capture.vision.SamePage.points(
        BitmapFrames.aspectPlane(bitmap, com.abdullah.visionbridge.capture.vision.SamePage.WIDTH))

    private fun pageSample(bitmap: Bitmap): FloatArray = BitmapFrames.aspectPlane(bitmap, 48).luma

    /**
     * A frame of a page that is being read aloud, or has been. Print on it that no picture sent has shown is
     * cut out and read next; see [PageWatch]. The caller keeps the bitmap.
     */
    fun watchPage(bitmap: Bitmap, capturedAtMs: Long, settings: AppSettings, views: ClearView? = null) {
        if (!onLatest() || settings.mode != AnalysisMode.TEXT_READING || watchJob?.isActive == true) return
        val now = SystemClock.elapsedRealtime()
        val generation = gate.generation()
        val due = synchronized(messageLock) {
            val cloud = reading
            when {
                activeTurn?.visualGeneration != generation -> false
                responseInFlight -> cloud?.opening == CloudReading.Opening.READING && now - watchedAt >= WATCH_EVERY_MS
                // After a while the user has what they wanted of it, and the battery is spared.
                else -> lastAnswerHadText && now - watchedAt >= if (now - readingEndedAt < WATCH_CLOSELY_MS) WATCH_EVERY_MS else WATCH_SELDOM_MS
            }
        }
        if (!due) return
        val sample = pageSample(bitmap)
        if (!pageWatch.worthALook(sample)) return
        val copy = runCatching { bitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: return
        watchedAt = now
        watchJob = watchdogScope.launch(Dispatchers.Default) {
            var picture: Bitmap? = null
            try {
                val spots = locateText(copy)?.let { PrintLook.withoutSigns(copy, it) } ?: return@launch
                if (spots.isEmpty()) return@launch
                val look = printLook.at(copy, capturedAtMs, spots, views, CLEAR_WAIT_MS) { gate.generation() == generation }
                if (look.picture !== copy) picture = look.picture
                // What cannot be read yet has not been read: it is looked at again.
                if ((look.certainty ?: 1f) < PrintLook.UNCLEAR || gate.generation() != generation) return@launch
                val missed = pageWatch.missed(look.picture, look.spots)
                if (missed != null) pageWatch.lookedThrough(sample)
                DiagnosticHub.record("LIVE_PAGE_WATCHED", activeTurn?.fields().orEmpty() + mapOf("samePage" to (missed != null),
                    "missed" to missed?.size, "spots" to look.spots.size, "certainty" to look.certainty, "ms" to SystemClock.elapsedRealtime() - now))
                if (!missed.isNullOrEmpty() && gate.generation() == generation) pageWatch.keep(missed)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                DiagnosticHub.failure("LIVE_PAGE_WATCH", error)
            } finally { copy.recycle(); picture?.recycle() }
        }
    }

    /**
     * Watches a request leave the phone. An upload that stops moving is given up in seconds and the
     * view sent again on a new connection; it used to be waited on for the whole answer deadline,
     * and the old connection kept the rest of it in the way of the next.
     */
    private fun watchUpload(open: WebSocket, turn: AnalysisTurn, bytes: Int) {
        uploadJob?.cancel()
        val started = SystemClock.elapsedRealtime()
        uplink.newConnection()
        uploadJob = watchdogScope.launch {
            while (true) {
                val now = SystemClock.elapsedRealtime()
                val queued = open.queueSize()
                uplink.sample(now, queued)
                if (queued == 0L) {
                    synchronized(messageLock) {
                        // The answer is due from now, and so is the end of the one it replaces.
                        if (activeTurn === turn) lastProgressAt = maxOf(lastProgressAt, now)
                        if (staleOutputUntilElapsedMs > 0L) {
                            staleOutputUntilElapsedMs = now + if (mayBeOurs) UNBEGUN_BOUNDARY_MS else STALE_OUTPUT_WINDOW_MS
                            boundaryAwaitedSince = now
                        }
                    }
                    DiagnosticHub.record("LIVE_UPLOADED", turn.fields() + mapOf("bytes" to bytes, "uploadMs" to now - started,
                        "uplink" to uplink.level(now).name, "uplinkBytesPerSecond" to uplink.bytesPerSecond))
                    return@launch
                }
                if (uplink.stalledMs(now) >= UPLOAD_STALLED_MS || now - started >= UPLOAD_LIMIT_MS) {
                    synchronized(messageLock) {
                        if (socket !== open) return@launch
                        DiagnosticHub.record("LIVE_UPLINK_STALLED", turn.fields() + mapOf("bytes" to bytes,
                            "waitedMs" to now - started, "stalledMs" to uplink.stalledMs(now), "uplinkBytesPerSecond" to uplink.bytesPerSecond))
                        networkTrouble("uplink_stalled")
                        lookAgain()
                        invalidateSocket("uplink_stalled")
                    }
                    return@launch
                }
                delay(60)
            }
        }
    }

    /** The view in front of the camera has not been answered; the next frame of it may go at once. */
    private fun lookAgain() = synchronized(stateLock) {
        lastAnswerHadText = false
        emptyAnswersOnView = 0
        lastReservedAtElapsedMs = 0L
        lastSentAtElapsedMs = 0L
    }

    /** Twice in a while is a weak network, and the user is told that rather than left in silence. */
    private fun networkTrouble(cause: String) {
        val now = SystemClock.elapsedRealtime()
        networkTroubles.addLast(now)
        while (networkTroubles.isNotEmpty() && now - networkTroubles.first() > 45_000L) networkTroubles.removeFirst()
        val tell = networkTroubles.size >= 2 && now - networkToldAt >= 45_000L
        DiagnosticHub.record("LIVE_NETWORK_TROUBLE", mapOf("cause" to cause, "recent" to networkTroubles.size, "spoken" to tell))
        if (!tell) return
        networkToldAt = now
        runtime.notice(SpokenNotices.WEAK_NETWORK)
        speakNotice(SpokenNotices.WEAK_NETWORK)
    }

    /**
     * Retires the reading in flight so a newer turn can take its place on the same socket: what was
     * heard becomes the next turn's starting point and the rest of its audio is dropped.
     */
    private fun supersedeReading(reason: String) {
        val cloud = reading ?: return
        rememberContinuation(cloud, finished = false, reason = reason)
        cloud.transcript = transcript.toString().trim()
        endReadingInput(cloud, generatedFully = false)
        opticalJob?.cancel()
        audioPlayer.interrupt(reason)
        synchronized(stateLock) {
            activeEpoch = audioPlayer.currentEpoch()
            activeTurn = null
            reading = null
            responseInFlight = false
            wireWaiting = false
            driftedAtElapsedMs = 0L
            resetTurnOutputLocked()
        }
    }

    /**
     * Reads the print in a description frame on the device, in parallel with encoding and sending.
     * One read at a time, at most every [SCENE_TEXT_INTERVAL_MS] for the same view, on a copy of the
     * frame because the caller recycles it. Its lines also serve the next frames of the same view.
     */
    private fun sceneTextFor(bitmap: Bitmap, generation: Long): Deferred<List<String>>? {
        val now = SystemClock.elapsedRealtime()
        val running = sceneTextJob
        if (running?.isActive == true) return null
        if (sceneLines?.first == generation && now - sceneTextStartedAt < SCENE_TEXT_INTERVAL_MS) return null
        val copy = runCatching { bitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: return null
        sceneTextStartedAt = now
        return watchdogScope.async(Dispatchers.Default) {
            try {
                val evidence = opticalEvidence(copy) {}
                TextGroundingGate.liveReading(evidence).lines().map(String::trim).filter(String::isNotEmpty)
                    .also { lines -> sceneLines = generation to lines }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyList()
            } finally {
                copy.recycle()
            }
        }.also { sceneTextJob = it }
    }

    /** The description request for [generation]: new or changed only, with the view's exact print. */
    private suspend fun sceneInstruction(settings: AppSettings, generation: Long, reading: Deferred<List<String>>?): String {
        val fresh = reading?.let { withTimeoutOrNull(SCENE_TEXT_WAIT_MS) { it.await() } }
        val lines = fresh ?: sceneLines?.takeIf { it.first == generation }?.second.orEmpty()
        val now = SystemClock.elapsedRealtime()
        val previous = lastScene?.takeIf { it.generation == generation && now - it.atMs < SCENE_MEMORY_MS }?.text
        DiagnosticHub.record("LIVE_SCENE_CONTEXT", mapOf(
            "visualGeneration" to generation, "onlyWhatIsNew" to (previous != null),
            "groundedLines" to lines.size, "groundedFromThisFrame" to (fresh != null)))
        return SceneInstruction.build(settings.sceneDescriptionStyle, previous, lines)
    }

    /** Keeps what was said about this view; "same scene" adds nothing, a new view starts over. */
    private fun rememberScene(turn: AnalysisTurn, said: String) {
        val text = said.trim()
        if (text.isEmpty()) return
        val current = lastScene?.takeIf { it.generation == turn.visualGeneration }
        val merged = when {
            current == null -> text
            SceneInstruction.unchanged(text, final = true) == true -> current.text
            else -> "${current.text} $text".takeLast(SceneInstruction.MAX_PREVIOUS_CHARACTERS)
        }
        lastScene = SceneMemory(turn.visualGeneration, merged, SystemClock.elapsedRealtime())
    }

    private fun dropIfSuperseded(ticket: Long, trace: DiagnosticTrace, stage: String): Boolean {
        val latest = latestTicket.get()
        if (LiveTurnPolicy.isNewest(ticket, latest)) return false
        DiagnosticHub.record(
            "LIVE_FRAME_DROPPED",
            trace.fields(
                mapOf(
                    "reason" to "superseded_by_newer_frame",
                    "stage" to stage,
                    "ticket" to ticket,
                    "latestTicket" to latest,
                ),
            ),
        )
        return true
    }

    /** Clears what the previous turn produced. Called with [stateLock] held. */
    private fun resetTurnOutputLocked() {
        firstAudioSeen = false
        firstTextSeen = false
        toolCallSeen = false
        transcript = StringBuilder()
    }

    /**
     * Frees the lane when a turn produces nothing, and reopens a socket that keeps doing so.
     *
     * Never a verdict on the model. A quiet turn is a slow turn; a run of them is a quiet socket.
     * Striking the model off for it is what cost the 16:33 session gemini-3.8-live at 9.19 s, 0.6 s
     * after that model had answered through the reading tool.
     */
    private fun watchFirstAnswer(turn: AnalysisTurn, epoch: Long, model: String) {
        watchdogJob?.cancel()
        lastProgressAt = SystemClock.elapsedRealtime()
        watchdogJob = watchdogScope.launch {
            val patience = if (model == LatestLive.MODEL) LATEST_ANSWER_DEADLINE_MS else LiveTurnPolicy.FIRST_ANSWER_DEADLINE_MS
            while (true) {
                delay(if (model == LatestLive.MODEL) 500L else patience)
                synchronized(messageLock) {
                    if (activeEpoch != epoch || activeTurn !== turn || !responseInFlight || !wireWaiting) return@launch
                    val answered = LiveTurnPolicy.answered(firstAudioSeen, firstTextSeen, toolCallSeen)
                    // Still on its way out of the phone: that wait is watchUpload's.
                    if (model == LatestLive.MODEL && (socket?.queueSize() ?: 0L) > 0L) return@synchronized
                    // Stopped in the middle of a page: what was heard is kept and the page taken up from there.
                    val stalled = reading?.takeIf { it.turn === turn && answered && model == LatestLive.MODEL && it.packets > 0 }
                    if (stalled != null && SystemClock.elapsedRealtime() - lastProgressAt >= STALLED_ANSWER_MS && audioPlayer.pendingMs() == 0L) {
                        DiagnosticHub.record("LIVE_ANSWER_STALLED", turn.fields() + mapOf("said" to DiagnosticHub.text(transcript.toString().trim())))
                        supersedeReading("answer_stalled")
                        lookAgain()
                        return@launch
                    }
                    val deadline = if (answered) 12_000L else patience
                    if (SystemClock.elapsedRealtime() - lastProgressAt >= deadline) {
                        DiagnosticHub.record(if (answered) "LIVE_TURN_BOUNDARY_TIMEOUT" else "LIVE_TURN_SILENT",
                            turn.fields() + mapOf("model" to model, "deadlineMs" to deadline, "ruledOut" to false))
                        if (!answered) {
                            refuseReadingModel(model, "silent_turn")
                            trouble(LatestModelHealth.Trouble.SILENT, "silent_turn")
                        }
                        dropResumption()
                        if (model == LatestLive.MODEL && !answered) lookAgain()
                        invalidateSocket("incomplete_live_turn")
                        return@launch
                    }
                }
            }
        }
    }

    /** Records that the turn in flight was answered, on whichever channel. */
    private fun markAnswered(channel: String) {
        val model = socketModel
        health.answered()
        if (channel == "audio") { voicelessAnswers = 0; networkTroubles.clear() }
        if (answeringModels.add(model)) {
            DiagnosticHub.record("LIVE_MODEL_ANSWERED", mapOf("model" to model, "channel" to channel))
        }
    }

    /** A confirmed replacement starts a new reading visit, including when the user returns to A. */
    fun onVisualTargetChanged(interruptSpeech: Boolean) = synchronized(messageLock) {
        latestTicket.incrementAndGet()
        if (!LiveTurnPolicy.honoursTargetChange(firstFrameSentThisSession)) return@synchronized
        val cloud = reading
        if (cloud != null && responseInFlight) {
            if (!interruptSpeech) {
                // A slight movement: the label still says what it said, so the reading goes on.
                if (driftedAtElapsedMs == 0L) driftedAtElapsedMs = SystemClock.elapsedRealtime()
                driftChanges++
                lastReservedAtElapsedMs = 0L
                DiagnosticHub.record("LIVE_READING_DRIFT", cloud.turn.fields() + mapOf(
                    "graceMs" to READING_DRIFT_GRACE_MS, "changes" to driftChanges))
                return@synchronized
            }
            watchdogJob?.cancel()
            pageWatch.drop()
            DiagnosticHub.record("LIVE_VISUAL_TURN_RETIRED", cloud.turn.fields() + mapOf(
                "packets" to cloud.packets, "spoken" to transcript.toString().trim()))
            supersedeReading("visual_target_changed")
            synchronized(stateLock) {
                interruptRequested = true
                lastAnswerHadText = false
                emptyAnswersOnView = 0
                lastReservedAtElapsedMs = 0L
            }
            return@synchronized
        }
        watchdogJob?.cancel()
        opticalJob?.cancel()
        activeTurn?.let { DiagnosticHub.record("LIVE_VISUAL_TURN_RETIRED", it.fields()) }
        if (interruptSpeech) pageWatch.drop() else finishReadbackAudio(generatedFully = false)
        synchronized(stateLock) {
            activeTurn = null
            responseInFlight = false
            wireWaiting = false
            reading = null
            interruptRequested = interruptSpeech
            lastAnswerHadText = false
            emptyAnswersOnView = 0
            lastReservedAtElapsedMs = 0L
            resetTurnOutputLocked()
        }
        if (interruptSpeech) audioPlayer.interrupt("visual_target_changed")
        // No socket is drained any more. A retired answer is superseded in place by the next turn:
        // the server marks it interrupted, then closes it, and both messages are consumed before
        // the new answer is played (see handleServerMessage). Describing used to wait 650 ms for
        // the old answer to end and then reopen the socket; in the build-87 bundle that was a new
        // handshake, with its history lost, on almost every change of view.
    }

    /**
     * The user asked for silence (a long press on the mode button). What is being said stops, and
     * the view in front of the camera counts as answered, so it is not read again until it changes.
     */
    fun silence() = synchronized(messageLock) {
        val cloud = reading
        if (cloud != null && responseInFlight) {
            cloud.transcript = transcript.toString().trim()
            rememberContinuation(cloud, finished = false, reason = "user_silenced")
            endReadingInput(cloud, generatedFully = false)
        }
        watchdogJob?.cancel()
        opticalJob?.cancel()
        pageWatch.forget()
        audioPlayer.interrupt("user_silenced")
        synchronized(stateLock) {
            activeEpoch = audioPlayer.currentEpoch()
            activeTurn = null
            reading = null
            responseInFlight = false
            wireWaiting = false
            lastAnswerHadText = true
            emptyAnswersOnView = 0
            resetTurnOutputLocked()
        }
        DiagnosticHub.record("LIVE_USER_SILENCED", mapOf("mode" to activeMode.name))
    }

    fun stop(reason: String = "capture_stopped") = synchronized(messageLock) {
        latestTicket.incrementAndGet()
        watchdogJob?.cancel()
        watchdogJob = null
        uploadJob?.cancel()
        pageWatch.forget()
        blankViews.reset()
        askingAboutNothing = false
        voicelessAnswers = 0
        synchronized(stateLock) {
            lastReservedAtElapsedMs = 0L
            activeTurn = null
            responseInFlight = false
            interruptRequested = false
            lastAnswerHadText = false
            resetTurnOutputLocked()
        }
        continuation = null
        driftedAtElapsedMs = 0L
        driftChanges = 0
        serverTurnOpen = false
        staleOutputUntilElapsedMs = 0L
        staleTurnCompletePending = false
        emptyAnswersOnView = 0
        noTextSpokenAt = 0L
        noTextSpokenSinceReading = false
        closerSpokenAt = 0L
        lastSentAtElapsedMs = 0L
        sessionStartedAtElapsedMs = 0L
        firstFrameSentThisSession = false
        audioPlayer.stopSession(reason)
        opticalJob?.cancel()
        reading = null
        wireWaiting = false
        drainJob?.cancel()
        draining = null
        invalidateSocket(reason)
        resumptionHandle = null
        resumptionOwner = null
    }

    // region connection

    /** Which model the next connection uses; see [LiveTurnPolicy.nextModel]. */
    private fun chooseModelLocked(now: Long): String {
        val next = LiveTurnPolicy.nextModel(
            current = activeModel,
            consecutiveConnectFailures = connectFailures.get(),
            onCurrentSinceMs = onModelSinceElapsedMs,
            nowMs = now,
        )
        if (next != activeModel) {
            DiagnosticHub.record(
                "LIVE_MODEL_SWITCHED",
                mapOf(
                    "from" to activeModel,
                    "to" to next,
                    "reason" to if (connectFailures.get() >= LiveTurnPolicy.CONNECT_FAILURES_BEFORE_SWITCH) {
                        "connect_failures"
                    } else {
                        "return_to_primary"
                    },
                    "connectFailures" to connectFailures.get(),
                ),
            )
            closeSocketLocked("live_model_changed")
            resumptionHandle = null
            resumptionOwner = null
            activeModel = next
            onModelSinceElapsedMs = now
            connectFailures.set(0)
        }
        return next
    }

    private suspend fun ensureConnected(apiKey: String, mode: AnalysisMode): Boolean {
        val fingerprint = fingerprint(apiKey)
        val ready: CompletableDeferred<Boolean>
        val model: String
        synchronized(socketLock) {
            val now = SystemClock.elapsedRealtime()
            model = if (onLatest()) LatestLive.MODEL
                else chooseModelLocked(now).let { pinned -> if (mode == AnalysisMode.TEXT_READING && !readingModelRefused.get()) LiveTurnPolicy.READING_MODEL else pinned }
            val profile = socketProfile(model, mode)
            if (socket != null && socketConfiguration != null && socketConfiguration != profile) {
                DiagnosticHub.record(
                    "LIVE_SOCKET_PROFILE_SWITCHED",
                    mapOf("from" to socketConfiguration, "to" to profile),
                )
                closeSocketLocked("session_configuration_changed")
            }
            val existing = setupReady
            if (socket != null && setupSucceeded && keyFingerprint == fingerprint && existing != null) {
                return true
            }
            // A handshake that finished and failed is discarded rather than awaited again, at most
            // once per retry interval unless the server named a correction.
            if (existing != null && existing.isCompleted && existing.getCompleted() != true) {
                val earned = retryImmediately
                retryImmediately = false
                if (!earned && now - lastSetupFailureAtElapsedMs < LiveTurnPolicy.SETUP_RETRY_INTERVAL_MS) {
                    return false
                }
                closeSocketLocked("retry_live_setup")
            }
            val current = setupReady
            if (socket != null && keyFingerprint == fingerprint && current != null) {
                ready = current
            } else {
                closeSocketLocked("replace_live_session")
                val deferred = CompletableDeferred<Boolean>()
                ready = deferred
                setupReady = deferred
                setupSucceeded = false
                socketConfiguration = profile
                socketModel = model
                keyFingerprint = fingerprint
                transportSessionId = UUID.randomUUID().toString()
                val attempt = Attempt(mode)
                val request = Request.Builder().url(LIVE_ENDPOINT).header("x-goog-api-key", apiKey).build()
                socket = sockets.newWebSocket(request, listener(fingerprint, model, mode, deferred, attempt))
                DiagnosticHub.record(
                    "LIVE_SOCKET_CONNECTING",
                    mapOf(
                        "model" to model,
                        "mode" to mode.name,
                        "transportSessionId" to transportSessionId,
                        "connectFailures" to connectFailures.get(),
                    ),
                )
                currentAttempt = attempt
            }
        }
        val patience = if (model == LatestLive.MODEL) LATEST_SETUP_TIMEOUT_MS else LIVE_SETUP_TIMEOUT_MS
        val connected = withTimeoutOrNull(patience) { ready.await() } == true
        if (!connected) {
            if (!ready.isCompleted) {
                ready.complete(false)
                if (model == LatestLive.MODEL) synchronized(messageLock) { networkTrouble("setup_timeout") }
            }
            synchronized(socketLock) { lastSetupFailureAtElapsedMs = SystemClock.elapsedRealtime() }
            refuseReadingModel(model, "setup_failed")
            // The server's close frame, when there was one, already judged this attempt.
            currentAttempt?.failed(1)
            DiagnosticHub.record(
                "LIVE_SETUP_FAILED",
                mapOf(
                    "model" to model,
                    "timeoutMs" to patience,
                    "transportSessionId" to transportSessionId,
                    "connectFailures" to connectFailures.get(),
                ),
            )
        }
        return connected
    }

    /** One connection attempt, judged at most once whichever of its failure signals comes first. */
    private inner class Attempt(val mode: AnalysisMode) {
        private val judged = AtomicBoolean(false)
        /** The server accepted the setup; a later close is about the conversation, not the setup. */
        @Volatile var established = false
        @Volatile var setup: JSONObject? = null

        fun failed(weight: Int) {
            if (judged.compareAndSet(false, true)) connectFailures.addAndGet(weight)
        }

        /** The failure was a correction the server asked for, not a strike against the model. */
        fun excused() {
            judged.set(true)
        }
    }

    @Volatile private var currentAttempt: Attempt? = null

    private fun listener(
        expectedFingerprint: String,
        model: String,
        mode: AnalysisMode,
        ready: CompletableDeferred<Boolean>,
        attempt: Attempt,
    ): WebSocketListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            val message = setupMessage(model, mode)
            attempt.setup = message
            suppressResumption = false
            DiagnosticHub.record("LIVE_SETUP_SENT", mapOf("model" to model, "mode" to mode.name,
                "leftOut" to corrections(model, mode).omitted().joinToString(",").ifEmpty { null }) +
                LiveProtocolAudit.setup(message))
            if (!webSocket.send(message.toString()) && !ready.isCompleted) ready.complete(false)
            DiagnosticHub.record(
                "LIVE_SOCKET_OPEN",
                mapOf("httpCode" to response.code, "protocol" to response.protocol.toString(), "model" to model),
            )
        }

        override fun onMessage(webSocket: WebSocket, text: String) = synchronized(messageLock) {
            if (isCurrent(webSocket, expectedFingerprint)) handleServerMessage(text, ready, attempt)
        }

        /**
         * Gemini Live answers in binary frames. Without this override OkHttp hands every server
         * message to the no-op default and the session is deaf while looking healthy.
         */
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = synchronized(messageLock) {
            if (isCurrent(webSocket, expectedFingerprint)) {
                handleServerMessage(bytes.string(Charsets.UTF_8), ready, attempt)
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (!ready.isCompleted) ready.complete(false)
            val byApp = closedByApp.remove(webSocket)
            if (!byApp) attempt.failed(1)
            if (!byApp && model == LatestLive.MODEL && response != null) {
                when (LiveRefusal.of(response.code, "")) {
                    LiveRefusal.KEY -> trouble(LatestModelHealth.Trouble.KEY, "http_${response.code}")
                    LiveRefusal.QUOTA -> trouble(LatestModelHealth.Trouble.QUOTA, "http_${response.code}")
                    LiveRefusal.MODEL_UNAVAILABLE -> trouble(LatestModelHealth.Trouble.UNAVAILABLE, "http_${response.code}")
                    else -> if (LiveRefusal.serverFailed(response.code)) trouble(LatestModelHealth.Trouble.CLOSED, "http_${response.code}")
                }
            }
            clearSocketIfCurrent(webSocket)
            DiagnosticHub.record(
                "LIVE_SOCKET_FAILURE",
                mapOf(
                    "httpCode" to response?.code,
                    "errorType" to t.javaClass.simpleName,
                    "model" to model,
                    "closedByApp" to byApp,
                ),
            )
        }

        /**
         * The server's verdict, read the moment it is sent rather than when the setup deadline
         * expires — the refusal is spelled out in the close frame at a few hundred milliseconds.
         */
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            val byApp = webSocket in closedByApp
            DiagnosticHub.record(
                "LIVE_SOCKET_CLOSING",
                mapOf("code" to code, "reason" to reason, "model" to model, "closedByApp" to byApp),
            )
            if (!byApp) interpretClose(model, code, reason, attempt)
            if (!ready.isCompleted) ready.complete(false)
            webSocket.close(NORMAL_CLOSE_CODE, null)
            clearSocketIfCurrent(webSocket)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (!ready.isCompleted) ready.complete(false)
            closedByApp.remove(webSocket)
            clearSocketIfCurrent(webSocket)
            DiagnosticHub.record("LIVE_SOCKET_CLOSED", mapOf("code" to code, "reason" to reason, "model" to model))
        }
    }

    /** Messages from a socket that has been replaced belong to a session nobody is listening to. */
    private fun isCurrent(webSocket: WebSocket, expectedFingerprint: String): Boolean =
        synchronized(socketLock) { socket === webSocket && keyFingerprint == expectedFingerprint }

    /**
     * Acts on what the server said when it closed a session this app did not close.
     *
     * A correction — a language the model will not speak, a resumption handle it no longer holds —
     * is applied and retried at once without counting against the model. A refusal counts enough
     * to move to the other pinned model. Anything else is one failure among the three allowed.
     */
    private fun interpretClose(model: String, code: Int, reason: String, attempt: Attempt) {
        if (model == LatestLive.MODEL) { interpretLatestClose(model, code, reason, attempt); return }
        val verdict = LiveCloseVerdict.of(code, reason)
        if (verdict.provesIncapable || !setupSucceeded) refuseReadingModel(model, "closed_$code")
        when {
            reason.contains("client inactivity", ignoreCase = true) -> {
                attempt.excused()
                dropResumption()
                retryImmediately = true
            }
            verdict == LiveCloseVerdict.LANGUAGE_UNSUPPORTED && languageUnsupported.add(model) -> {
                attempt.excused()
                dropResumption()
                retryImmediately = true
                DiagnosticHub.record(
                    "LIVE_SETUP_CORRECTION",
                    mapOf("model" to model, "verdict" to verdict.name, "code" to code),
                )
            }
            verdict == LiveCloseVerdict.STALE_RESUMPTION -> {
                attempt.excused()
                dropResumption()
                retryImmediately = true
                DiagnosticHub.record(
                    "LIVE_SETUP_CORRECTION",
                    mapOf("model" to model, "verdict" to verdict.name, "code" to code),
                )
            }
            verdict.provesIncapable -> {
                attempt.failed(LiveTurnPolicy.CONNECT_FAILURES_BEFORE_SWITCH)
                dropResumption()
                retryImmediately = true
                DiagnosticHub.record(
                    "LIVE_MODEL_REFUSED",
                    mapOf("model" to model, "verdict" to verdict.name, "code" to code, "reason" to reason),
                )
            }
            else -> {
                attempt.failed(1)
                dropResumption()
                DiagnosticHub.record(
                    "LIVE_TRANSPORT_ERROR",
                    mapOf(
                        "model" to model,
                        "verdict" to verdict.name,
                        "code" to code,
                        "connectFailures" to connectFailures.get(),
                    ),
                )
            }
        }
    }

    /**
     * Gives up the newest model for reading in this process, and goes back to the pinned pair. It
     * is on trial: it has never been measured reading on this account, and a model that cannot hold
     * a reading session must not cost the user more than one attempt.
     */
    private fun refuseReadingModel(model: String, reason: String) {
        if (model != LiveTurnPolicy.READING_MODEL || model in answeringModels) return
        if (!readingModelRefused.compareAndSet(false, true)) return
        retryImmediately = true
        DiagnosticHub.record("LIVE_READING_MODEL_REFUSED", mapOf("model" to model, "reason" to reason,
            "fallback" to activeModel))
    }

    /**
     * The newest model closed a session. It is never exchanged for another: a refused setup is
     * sent again plainer, everything else is simply tried again, and a model that goes on not
     * answering is said aloud so the user can choose; see [LatestModelHealth].
     */
    private fun interpretLatestClose(model: String, code: Int, reason: String, attempt: Attempt) {
        if (attempt.established) {
            dropResumption()
            retryImmediately = true
            if (!reason.contains("inactivity", ignoreCase = true) && responseInFlight && wireWaiting) {
                when (LiveRefusal.of(code, reason)) {
                    LiveRefusal.QUOTA -> trouble(LatestModelHealth.Trouble.QUOTA, reason)
                    LiveRefusal.KEY -> trouble(LatestModelHealth.Trouble.KEY, reason)
                    else -> {
                        trouble(LatestModelHealth.Trouble.CLOSED, "closed_$code")
                    }
                }
            }
            return
        }
        val resumed = attempt.setup?.optJSONObject("setup")?.optJSONObject("sessionResumption")?.has("handle") == true
        dropResumption()
        val refusal = LiveRefusal.of(code, reason)
        // A handle the server will not take is the commonest refusal and costs nothing to drop.
        if (resumed && refusal != LiveRefusal.KEY && refusal != LiveRefusal.QUOTA) {
            attempt.excused()
            retryImmediately = true
            DiagnosticHub.record("LIVE_SETUP_CORRECTION", mapOf("model" to model, "leftOut" to "resumption handle",
                "code" to code, "reason" to reason))
            return
        }
        when (refusal) {
            LiveRefusal.KEY -> trouble(LatestModelHealth.Trouble.KEY, reason)
            LiveRefusal.QUOTA -> trouble(LatestModelHealth.Trouble.QUOTA, reason)
            LiveRefusal.MODEL_UNAVAILABLE -> trouble(LatestModelHealth.Trouble.UNAVAILABLE, reason)
            LiveRefusal.TRANSPORT -> {
                attempt.failed(1)
                if (LiveRefusal.serverFailed(code)) trouble(LatestModelHealth.Trouble.CLOSED, "closed_$code")
            }
            LiveRefusal.SETUP -> {
                val left = corrections(model, activeSetupMode(attempt)).refuse(reason, attempt.setup)
                DiagnosticHub.record("LIVE_SETUP_CORRECTION", mapOf("model" to model, "leftOut" to left,
                    "code" to code, "reason" to reason))
                if (left != null) { attempt.excused(); retryImmediately = true }
                else trouble(LatestModelHealth.Trouble.SETUP_REFUSED, reason)
            }
        }
    }

    private fun activeSetupMode(attempt: Attempt): AnalysisMode = attempt.mode

    private fun usesTool(model: String, mode: AnalysisMode) =
        model != LatestLive.MODEL && LiveTurnPolicy.declaresReadingTool(mode)

    /** Only the newest model's setup is corrected; the previous models keep their own rules. */
    private fun corrections(model: String, mode: AnalysisMode): LiveSetupCorrections =
        if (model == LatestLive.MODEL) LiveSetupCorrections.of(mode.name) else LiveSetupCorrections()

    /** Notes that the newest model did not serve, and says so when it keeps happening. */
    private fun trouble(kind: LatestModelHealth.Trouble, detail: String) {
        if (!onLatest()) return
        val notice = health.trouble(kind, SystemClock.elapsedRealtime())
        DiagnosticHub.record("LIVE_MODEL_TROUBLE", mapOf("model" to LatestLive.MODEL, "kind" to kind.name,
            "detail" to detail, "spoken" to (notice != null)))
        if (notice == null) return
        runtime.notice(notice)
        speakNotice(notice)
    }

    private fun dropResumption() {
        resumptionHandle = null
        resumptionOwner = null
        suppressResumption = true
    }

    // endregion

    // region server messages

    private fun handleServerMessage(raw: String, ready: CompletableDeferred<Boolean>, attempt: Attempt) {
        val root = runCatching { JSONObject(raw) }.getOrElse {
            DiagnosticHub.record("LIVE_JSON_PARSE_FAILURE", mapOf("characters" to raw.length))
            return
        }

        if (root.has("setupComplete")) {
            setupSucceeded = true
            connectFailures.set(0)
            attempt.excused()
            attempt.established = true
            corrections(socketModel, activeSetupMode(attempt)).accepted()
            if (!ready.isCompleted) ready.complete(true)
            DiagnosticHub.record(
                "LIVE_SETUP_COMPLETE",
                mapOf("model" to socketModel, "transportSessionId" to transportSessionId),
            )
        }
        audit.observe(root, mapOf("mode" to activeMode.name, "model" to socketModel, "turnId" to activeTurn?.turnId))
        if (root.has("error")) {
            DiagnosticHub.record(
                "LIVE_API_ERROR",
                mapOf("error" to root.optJSONObject("error")?.optString("message")),
            )
        }

        root.optJSONObject("sessionResumptionUpdate")?.let { update ->
            val resumable = update.optBoolean("resumable", false)
            val handle = update.optString("newHandle").takeIf { it.isNotBlank() }
            // A handle issued mid-generation is documented to lose data when resumed from, and the
            // server marks those as not resumable. Only a handle it vouches for is kept.
            if (resumable && handle != null) {
                resumptionHandle = handle
                resumptionOwner = socketConfiguration
            }
            DiagnosticHub.record(
                "LIVE_SESSION_RESUMPTION_UPDATE",
                mapOf(
                    "resumable" to resumable,
                    "hasHandle" to (handle != null),
                    "transportSessionId" to transportSessionId,
                ),
            )
        }

        root.optJSONObject("goAway")?.let { goAway ->
            DiagnosticHub.record(
                "LIVE_GO_AWAY",
                mapOf(
                    "timeLeft" to goAway.optString("timeLeft"),
                    "hasResumptionHandle" to !resumptionHandle.isNullOrBlank(),
                    "willReconnectOnNextFrame" to true,
                ),
            )
            // The warning is the moment to move; by the close frame the handover is already late.
            synchronized(socketLock) {
                setupSucceeded = false
                setupReady = null
            }
            retryImmediately = true
        }

        root.optJSONObject("toolCall")?.let { lastProgressAt = SystemClock.elapsedRealtime(); handleToolCall(it) }

        root.optJSONObject("toolCallCancellation")?.let { cancellation ->
            DiagnosticHub.record(
                "LIVE_TOOL_CALL_CANCELLED",
                mapOf("ids" to cancellation.optJSONArray("ids")?.length()),
            )
        }

        val server = root.optJSONObject("serverContent") ?: return
        val owner = activeTurn?.turnId
        val channel = if (activeMode == AnalysisMode.TEXT_READING) "reading-voice" else "description-voice"
        audioDisposition = null
        val disposition = routeServerContent(server)
        if (DiagnosticProfile.comprehensive) tapWire(server, channel, owner, audioDisposition ?: disposition)
    }

    /** Accounts for every message from the model, including the ones that were thrown away. */
    private fun tapWire(server: JSONObject, channel: String, turnId: String?, disposition: String) {
        val audio = mutableListOf<Pair<ByteArray, Int>>()
        server.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
            for (index in 0 until parts.length()) {
                val inline = parts.optJSONObject(index)?.optJSONObject("inlineData") ?: continue
                val mime = inline.optString("mimeType")
                if (!mime.startsWith("audio/pcm")) continue
                runCatching { Base64.decode(inline.optString("data"), Base64.DEFAULT) }.getOrNull()
                    ?.takeIf { it.size >= 32 }?.let { audio += it to sampleRateFromMime(mime) }
            }
        }
        DiagnosticHub.wire(wire, channel, turnId, disposition, audio,
            server.optJSONObject("outputTranscription")?.optString("text").orEmpty(),
            LiveProtocolAudit.flags(server))
    }

    private val wire = WireLedger { DiagnosticHub.record("LIVE_WIRE", it + ("model" to socketModel)) }
    private val audit = LiveProtocolAudit { type, fields -> DiagnosticHub.record(type, fields) }
    /** What [handleAudio] did with the sound of the message being handled. */
    private var audioDisposition: String? = null

    /** Handles one message and says what became of it. */
    private fun routeServerContent(server: JSONObject): String {
        if (draining != null) {
            if (server.optBoolean("turnComplete")) {
                drainJob?.cancel()
                draining = null
                serverTurnOpen = false
            }
            return "dropped_draining"
        }
        val wasInterrupted = server.optBoolean("interrupted", false)
        val turnClosed = server.optBoolean("turnComplete", false)
        val boundary = wasInterrupted || turnClosed
        if (server.has("modelTurn") || server.has("outputTranscription")) answerBegun = true
        if (staleTurnCompletePending && turnClosed) {
            staleTurnCompletePending = false
            DiagnosticHub.record("LIVE_SUPERSEDED_TURN_CLOSED", activeTurn?.fields().orEmpty())
            return "superseded_turn_closed"
        }
        if (staleOutputUntilElapsedMs > 0L) {
            val expired = SystemClock.elapsedRealtime() > staleOutputUntilElapsedMs && (socket?.queueSize() ?: 0L) == 0L
            if (boundary || expired) {
                staleOutputUntilElapsedMs = 0L
                // The old turn's turnComplete follows its interruption; it is not this turn's end.
                if (wasInterrupted && !turnClosed) staleTurnCompletePending = true
                DiagnosticHub.record("LIVE_SUPERSEDED_BOUNDARY", mapOf("seen" to boundary, "expired" to expired,
                    "interrupted" to wasInterrupted, "turnComplete" to turnClosed, "owed" to closingsOwed))
                if (boundary && --closingsOwed > 0) {
                    heldForBoundary.clear()
                    firstHeldAt = 0L
                    boundaryAwaitedSince = SystemClock.elapsedRealtime()
                    staleOutputUntilElapsedMs = boundaryAwaitedSince + if (mayBeOurs) UNBEGUN_BOUNDARY_MS else STALE_OUTPUT_WINDOW_MS
                    return "superseded_boundary"
                }
                closingsOwed = 0
                if (boundary) {
                    // A whole short answer, held to its end: it was this request's after all, unless it began
                    // sooner than any answer to it could have.
                    val whole = heldForBoundary.toList().takeIf { mayBeOurs && !wasInterrupted && it.isNotEmpty() &&
                        firstHeldAt - boundaryAwaitedSince >= SOONEST_ANSWER_MS }
                    heldForBoundary.clear()
                    if (whole == null) return "superseded_boundary"
                    whole.forEach(::routeServerContent)
                    return routeServerContent(server)
                }
                if (mayBeOurs) {
                    val held = heldForBoundary.toList()
                    heldForBoundary.clear()
                    DiagnosticHub.record("LIVE_UNMARKED_ANSWER_KEPT", activeTurn?.fields().orEmpty() + mapOf("messages" to held.size))
                    held.forEach(::routeServerContent)
                    return routeServerContent(server)
                }
                if (socketModel == LatestLive.MODEL && staleMessages > 0) {
                    // It is still giving the old answer, so the new request never reached it. In the
                    // build-98 field test the rest of the old page was then played as the new one.
                    lookAgain()
                    invalidateSocket("superseded_answer_went_on")
                    return "dropped_as_superseded"
                }
            } else {
                // The superseded page's last packets; the new turn's answer comes after the boundary.
                if (mayBeOurs) {
                    if (firstHeldAt == 0L) firstHeldAt = SystemClock.elapsedRealtime()
                    heldForBoundary += server
                    return "held_for_boundary"
                }
                staleMessages++
                return "dropped_as_superseded"
            }
        }
        // Output of the new turn means the old one's closing message is no longer coming.
        if (staleTurnCompletePending && (server.has("modelTurn") || server.has("outputTranscription"))) {
            staleTurnCompletePending = false
        }
        if (wasInterrupted || LiveTurnEnd.endsTurn(server)) serverTurnOpen = false
        if (!responseInFlight || !wireWaiting) return "dropped_no_turn_waiting"
        lastProgressAt = SystemClock.elapsedRealtime()
        if (server.optBoolean("interrupted", false) && reading != null) {
            val cloud = reading
            DiagnosticHub.record("LIVE_TURN_INTERRUPTED", activeTurn?.fields().orEmpty() + mapOf(
                "epoch" to activeEpoch, "cloudReading" to true, "packets" to cloud?.packets))
            if (cloud != null) {
                cloud.transcript = transcript.toString().trim()
                cloud.foundText = CloudReading.foundText(cloud.transcript, cloud.reported)
                rememberContinuation(cloud, finished = false, reason = "server_interrupted")
                endReadingInput(cloud, generatedFully = false)
                finishReading(cloud.foundText)
            }
            return "interrupted"
        }
        if (server.optBoolean("interrupted", false)) {
            onVisualTargetChanged(true)
            if (server.optBoolean("turnComplete")) { drainJob?.cancel(); draining = null }
            DiagnosticHub.record(
                "LIVE_TURN_INTERRUPTED",
                activeTurn?.fields().orEmpty() + mapOf("epoch" to activeEpoch),
            )
            // Anything carried in the same message belongs to the generation that was cut off.
            return "interrupted"
        }

        // The words first: whether a reply's audio is played can depend on its opening words, and
        // they often travel in the same message as the audio they describe.
        server.optJSONObject("outputTranscription")?.optString("text").orEmpty().let { delta ->
            if (delta.isNotEmpty()) publishTranscript(delta)
        }

        server.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { handleAudio(it) }

        // generationComplete is not the end of the audio. The native voice keeps streaming the
        // last packets of a phrase after it, and ending the cue here dropped them: five of the
        // thirty-one clips in the 06 Dec 2026 bundle stop mid-word at about 0.75 s ("سعة المجم…",
        // "النقي…", "Capacity…", "77", "NIVEA") while Android reported them fully played. The cue
        // closes at turnComplete, after which the server sends nothing more for it.
        if (server.optBoolean("generationComplete")) reading?.let { cloud ->
            DiagnosticHub.record("LIVE_READING_GENERATION_COMPLETE", cloud.turn.fields() + mapOf(
                "packets" to cloud.packets, "cues" to cloud.segments.size))
        }
        if (LiveTurnEnd.endsTurn(server)) completeTurn()
        else if (LiveTurnEnd.endsUtteranceOnly(server)) awaitMoreOfTheTurn()
        return "accepted"
    }

    /**
     * One sentence of the answer is over and the server says more may follow. It normally closes
     * the turn itself; if it says nothing more for a while the turn is over all the same, so the
     * next picture is not kept waiting for the whole silence watchdog.
     */
    private fun awaitMoreOfTheTurn() {
        val turn = activeTurn ?: return
        val epoch = activeEpoch
        val heardAt = lastProgressAt
        DiagnosticHub.record("LIVE_UTTERANCE_COMPLETE", turn.fields() + mapOf("model" to socketModel))
        watchdogScope.launch {
            delay(LiveTurnEnd.QUIET_AFTER_UTTERANCE_MS)
            synchronized(messageLock) {
                if (activeTurn !== turn || activeEpoch != epoch || !responseInFlight || !wireWaiting ||
                    lastProgressAt != heardAt || !LiveTurnPolicy.answered(firstAudioSeen, firstTextSeen, toolCallSeen)) return@launch
                DiagnosticHub.record("LIVE_TURN_CLOSED_BY_QUIET", turn.fields() + mapOf("model" to socketModel))
                completeTurn()
            }
        }
    }

    private fun handleAudio(parts: JSONArray) {
        for (index in 0 until parts.length()) {
            val inline = parts.optJSONObject(index)?.optJSONObject("inlineData") ?: continue
            val mime = inline.optString("mimeType")
            val data = inline.optString("data")
            if (!mime.startsWith("audio/pcm") || data.isBlank()) continue
            val bytes = runCatching { Base64.decode(data, Base64.DEFAULT) }.getOrNull() ?: continue
            // Some native sessions send a two-byte placeholder instead of real audio.
            if (bytes.size < 2 || bytes.size % 2 != 0 || (!firstAudioSeen && bytes.size < 32)) continue

            val cloud = reading
            val turn: AnalysisTurn
            val epoch: Long
            val first: Boolean
            synchronized(stateLock) {
                audioDisposition = "dropped_turn_gone"
                val current = activeTurn ?: return
                if (!answerable(current)) return
                if (cloud != null && (cloud.turn !== current || cloud.inputEnded)) return
                audioDisposition = "accepted"
                turn = current
                epoch = activeEpoch
                first = !firstAudioSeen
                firstAudioSeen = true
            }
            if (first) {
                markAnswered("audio")
                val now = SystemClock.elapsedRealtimeNanos()
                val submitToFirstAudioMs = turn.submittedAtNanos?.let { (now - it) / 1_000_000.0 }
                submitToFirstAudioMs?.let { runtime.liveStatus(firstAnswerMs = it) }
                DiagnosticHub.record(
                    "LIVE_FIRST_AUDIO_PACKET",
                    turn.fields() + mapOf(
                        "receivedAtElapsedNanos" to now,
                        "submitToFirstAudioMs" to submitToFirstAudioMs,
                        "captureToFirstAudioMs" to captureAge(turn),
                        "scheduledForPlayback" to speechEnabled,
                        "cloudReading" to (cloud != null),
                        "model" to socketModel,
                        "epoch" to epoch,
                    ),
                )
            }
            if (!speechEnabled) { audioDisposition = "dropped_speech_off"; continue }
            val rate = sampleRateFromMime(mime)
            if (cloud == null) {
                val held = sceneHeld
                if (sceneUnchanged) audioDisposition = "dropped_same_scene"
                else if (held == null) audioPlayer.enqueue(epoch, bytes, rate)
                else {
                    held += bytes to rate
                    audioDisposition = "held_for_opening"
                    settleScene(final = held.sumOf { it.first.size } / 2 >= rate * OPENING_HOLD_MAX_MS / 1000)
                }
            } else routeReadingAudio(turn, cloud, epoch, bytes, rate)
        }
    }

    /** Lets a description be heard once its first words show that it has something new to say. */
    private fun settleScene(final: Boolean) {
        val held = sceneHeld ?: return
        val unchanged = SceneInstruction.unchanged(transcript.toString(), final) ?: return
        sceneHeld = null
        sceneUnchanged = unchanged
        if (unchanged) DiagnosticHub.record("LIVE_SAME_SCENE_NOT_SPOKEN", activeTurn?.fields().orEmpty())
        else held.forEach { (bytes, rate) -> audioPlayer.enqueue(activeEpoch, bytes, rate) }
    }

    /** Holds a reply's audio until its opening words say whether it is a reading or a status. */
    private fun routeReadingAudio(turn: AnalysisTurn, cloud: CloudTurn, epoch: Long, bytes: ByteArray, rate: Int) {
        if (cloud.suppressed || cloud.looped) {
            audioDisposition = if (cloud.looped) "dropped_loop" else "dropped_status_phrase"
            return
        }
        if (cloud.opening == CloudReading.Opening.UNDECIDED) {
            cloud.held += bytes to rate
            cloud.heldFrames += bytes.size / 2
            settleOpening(cloud, final = cloud.heldFrames >= rate * OPENING_HOLD_MAX_MS / 1000)
            audioDisposition = if (cloud.suppressed) "dropped_status_phrase" else "held_for_opening"
            return
        }
        enqueueReading(turn, cloud, epoch, bytes, rate)
    }

    /**
     * Decides, from the reply's first words, whether it is heard: a reading always is; «نفس النص»
     * never is; «لا يوجد نص» and «قرّب» are heard once until something is read again.
     */
    private fun settleOpening(cloud: CloudTurn, final: Boolean) {
        if (cloud.opening != CloudReading.Opening.UNDECIDED) return
        val kind = CloudReading.opening(transcript.toString(), final)
        if (kind == CloudReading.Opening.UNDECIDED) return
        cloud.opening = kind
        val now = SystemClock.elapsedRealtime()
        val heard = when (kind) {
            CloudReading.Opening.READING -> {
                noTextSpokenSinceReading = false
                true
            }
            // Not while the phone sees print there: the view is looked at once more before the user is told.
            CloudReading.Opening.NO_TEXT ->
                (!(cloud.printSeen && emptyAnswersOnView == 0) && !noTextSpokenSinceReading && now - noTextSpokenAt >= NO_TEXT_MIN_INTERVAL_MS).also {
                    if (it) { noTextSpokenSinceReading = true; noTextSpokenAt = now }
                }
            CloudReading.Opening.COME_CLOSER -> (now - closerSpokenAt >= CLOSER_MIN_INTERVAL_MS).also {
                if (it) closerSpokenAt = now
            }
            CloudReading.Opening.SAME_TEXT -> false
            CloudReading.Opening.UNDECIDED -> false
        }
        DiagnosticHub.record(if (heard) "LIVE_READING_OPENING" else "LIVE_READING_STATUS_SUPPRESSED",
            cloud.turn.fields() + mapOf("opening" to kind.name, "heldMs" to cloud.heldFrames * 1000L / LivePcmAudioPlayer.DEFAULT_SAMPLE_RATE_HZ,
                "decidedBy" to if (final) "limit" else "words"))
        val held = cloud.held.toList()
        cloud.held.clear()
        if (!heard) {
            cloud.suppressed = true
            return
        }
        // The model only ever says to come closer; when the phone sees that something else is wrong, that is said.
        if (kind == CloudReading.Opening.COME_CLOSER && cloud.advice != SpokenNotices.COME_CLOSER) {
            cloud.suppressed = true
            if (speechEnabled) speakNotice(cloud.advice)
            return
        }
        if (!speechEnabled) return
        held.forEach { (bytes, rate) -> enqueueReading(cloud.turn, cloud, activeEpoch, bytes, rate) }
    }

    /**
     * Plays one packet of the reading voice and keeps the evidence receipt for it.
     *
     * The player tracks a reading cue for at most thirty seconds of audio, which a page read in one
     * stream easily exceeds, so a long reading is carried by consecutive cues. Each one is a played-
     * sample receipt (and, with the diagnostics option on, a clip of exactly what played).
     */
    private fun enqueueReading(turn: AnalysisTurn, cloud: CloudTurn, epoch: Long, bytes: ByteArray, rate: Int) {
        val frames = bytes.size / 2
        var segment = cloud.segments.lastOrNull()?.takeIf { !it.closed && it.frames + frames <= rate * CUE_MAX_SECONDS }
        if (segment == null) {
            cloud.segments.lastOrNull()?.let { closeSegment(it, generatedFully = true) }
            segment = openSegment(turn, cloud)
        }
        if (audioPlayer.enqueueReading(epoch, bytes, rate, segment.playout)) {
            segment.frames += frames
            cloud.queuedFrames += frames
            if (cloud.packets == 0) cloud.soundAt = SystemClock.elapsedRealtime()
            if (cloud.packets++ == 0) DiagnosticHub.record("LIVE_READING_FIRST_PCM_QUEUED",
                turn.fields() + mapOf("cueId" to segment.playout.id, "source" to "GEMINI_PCM"))
        } else {
            cloud.framesRefused += frames
            audioDisposition = "refused_by_player"
        }
    }

    private fun openSegment(turn: AnalysisTurn, cloud: CloudTurn): Segment {
        val id = UUID.randomUUID().toString()
        lateinit var segment: Segment
        segment = Segment(ReadingPlayout(
            id = id,
            trace = turn.fields() + mapOf("segment" to cloud.segments.size),
            requestedAtNanos = turn.submittedAtNanos ?: SystemClock.elapsedRealtimeNanos(),
            finished = { fullyPlayed ->
                synchronized(messageLock) {
                    segment.fullyPlayed = fullyPlayed
                    segment.ended = true
                    if (fullyPlayed && cloud.inputEnded && cloud.segments.all { it.ended }) onReadingPlayed(cloud)
                }
            },
        ))
        cloud.segments += segment
        return segment
    }

    private fun closeSegment(segment: Segment, generatedFully: Boolean) {
        if (segment.closed) return
        segment.closed = true
        if (segment.frames == 0) segment.ended = true
        else audioPlayer.finishReading(activeEpoch, segment.playout.id, generatedFully)
    }

    /** Ends the reading's audio input; whatever was queued keeps playing. */
    private fun endReadingInput(cloud: CloudTurn, generatedFully: Boolean) {
        if (cloud.inputEnded) return
        cloud.inputEnded = true
        cloud.segments.forEach { closeSegment(it, generatedFully) }
        if (cloud.segments.all { it.ended }) onReadingPlayed(cloud)
    }

    /** How much of a reading's audio has been played so far, from 0 to 1. */
    private fun playedFraction(cloud: CloudTurn): Double {
        if (cloud.queuedFrames <= 0) return 0.0
        val played = cloud.segments.sumOf { segment ->
            when {
                segment.fullyPlayed -> segment.frames
                else -> audioPlayer.playedFrames(segment.playout.id) ?: 0
            }.toLong()
        }
        return (played.toDouble() / cloud.queuedFrames).coerceIn(0.0, 1.0)
    }

    /** What the user heard of [cloud], for the next turn to continue from. */
    private fun continuationOf(cloud: CloudTurn, finished: Boolean): CloudReading.Continuation? {
        val said = transcriptOf(cloud)
        if (said.isBlank() || !(cloud.foundText || CloudReading.foundText(said, cloud.reported))) return null
        val fraction = if (finished) 1.0 else playedFraction(cloud)
        val tail = CloudReading.withoutEnd(CloudReading.withoutNotices(CloudReading.heardTail(CloudReading.withoutLoop(said), fraction)))
        if (tail.isBlank()) return null
        return CloudReading.Continuation(tail, finished && fraction >= 1.0 || CloudReading.heardAllThePrint(said, fraction))
    }

    private fun transcriptOf(cloud: CloudTurn): String =
        listOf(cloud.before, if (activeTurn === cloud.turn) transcript.toString() else cloud.transcript)
            .filter(String::isNotBlank).joinToString("\n")

    private fun rememberContinuation(cloud: CloudTurn, finished: Boolean, reason: String) {
        val next = continuationOf(cloud, finished) ?: return
        continuation = next to SystemClock.elapsedRealtime()
        DiagnosticHub.record("LIVE_READING_CONTINUATION", cloud.turn.fields() + mapOf(
            "reason" to reason, "finished" to next.finished, "heardCharacters" to next.heardTail.length,
            "heardTail" to next.heardTail,
            "playedFraction" to (if (finished) 1.0 else playedFraction(cloud))))
    }

    /** The whole reading reached the speaker; this is the moment to say what the phone disagrees with. */
    private fun onReadingPlayed(cloud: CloudTurn) {
        if (cloud.playedOut) return
        cloud.playedOut = true
        maybeWarnNumbers(cloud)
    }

    /**
     * Takes the page's own characters out of a function call, and answers the call.
     *
     * Any call counts as an answer, including one with no lines: that is the model saying it
     * looked and found nothing legible, which is an answer the watchdog must not mistake for
     * silence.
     */
    private fun handleToolCall(toolCall: JSONObject) {
        val calls = toolCall.optJSONArray("functionCalls") ?: return
        for (index in 0 until calls.length()) {
            val call = calls.optJSONObject(index) ?: continue
            val name = call.optString("name")
            val id = call.optString("id").takeIf { it.isNotBlank() }
            // Every call is answered, recognised or not; an unanswered call is a risk to the turn.
            socket?.send(LiveReadingTool.acknowledgement(id, name))
            if (name != LiveReadingTool.NAME) {
                DiagnosticHub.record("LIVE_TOOL_CALL_UNKNOWN", mapOf("name" to name))
                continue
            }
            val args = call.optJSONObject("args")
            val text = LiveReadingTool.textFrom(args)
            val cloud = reading
            val fresh = cloud != null && activeTurn === cloud.turn && answerable(cloud.turn)
            if (fresh) toolCallSeen = true
            DiagnosticHub.record(
                "LIVE_TOOL_TEXT_REPORTED",
                (activeTurn?.fields() ?: emptyMap()) + mapOf(
                    "model" to socketModel,
                    "characters" to text.length,
                    "lines" to (args?.optJSONArray(LiveReadingTool.LINES)?.length() ?: 0),
                    "unreadable" to (args?.optBoolean(LiveReadingTool.UNREADABLE) ?: false),
                    "numbers" to NumberCheck.numbers(text).size,
                    "hasId" to (id != null),
                    "stale" to !fresh,
                ),
            )
            if (!fresh || cloud == null) continue
            markAnswered("tool")
            cloud.reported = text.lines().map(String::trim).filter(String::isNotEmpty)
            if (text.isNotBlank()) {
                runtime.result(AnalysisResult(text = text, source = AnalysisSource.GEMINI,
                    language = languageOf(text), turn = cloud.turn))
                runtime.liveStatus(exactText = true)
            }
            maybeWarnNumbers(cloud)
        }
    }

    /**
     * Reads the same pixels on the phone, in the background, only to check the numbers Gemini says.
     * The phone never speaks the page; it raises its hand only when it is sure a number differs.
     */
    private fun startNumberCheck(cloud: CloudTurn, frame: Bitmap?, otherFrame: (Bitmap) -> Bitmap? = { null }) {
        opticalJob?.cancel()
        if (frame == null) return
        opticalJob = watchdogScope.launch {
            val started = SystemClock.elapsedRealtime()
            // Found now, while the moment is still kept; read after the first.
            val other = runCatching { otherFrame(frame) }.getOrNull()
            val evidence = try {
                withTimeoutOrNull(NUMBER_CHECK_BUDGET_MS) { opticalEvidence(frame) {} }.also {
                    if (other != null) cloud.device2 = withTimeoutOrNull(NUMBER_CHECK_BUDGET_MS) { opticalEvidence(other) {} }?.recognizedLines.orEmpty()
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            } finally {
                frame.recycle()
                other?.recycle()
            }
            synchronized(messageLock) {
                DiagnosticHub.record("LIVE_NUMBER_CHECK_READ", cloud.turn.fields() + mapOf(
                    "elapsedMs" to SystemClock.elapsedRealtime() - started,
                    "completed" to (evidence != null),
                    "deviceLines" to (evidence?.recognizedLines?.size ?: 0)))
                cloud.device = evidence?.recognizedLines.orEmpty()
                cloud.deviceDone = true
                maybeWarnNumbers(cloud)
            }
        }
    }

    /** Speaks a number warning once, after the reading has played, when both readings are in. */
    private fun maybeWarnNumbers(cloud: CloudTurn) {
        if (cloud.warned || !cloud.deviceDone || !cloud.playedOut) return
        val reported = cloud.reported ?: return
        cloud.warned = true
        val found = NumberCheck.contradictions(reported, cloud.device, cloud.device2)
        DiagnosticHub.record("LIVE_NUMBER_CHECK", cloud.turn.fields() + mapOf(
            "cloudNumbers" to reported.sumOf { NumberCheck.numbers(it).size },
            "deviceLines" to cloud.device.size, "secondFrameLines" to cloud.device2.size, "contradictions" to found.size))
        val unsure = (cloud.smallPrint || (cloud.certainty ?: 1f) < PrintLook.UNCLEAR) && onLatest() &&
            NumberCheck.unconfirmed(reported, cloud.device + cloud.device2).isNotEmpty()
        // Numbers first: a wrong word is mostly noticed, a wrong number is not.
        val shared = if (!onLatest() || cloud.smallPrint.not() || (cloud.certainty ?: 1f) >= PrintLook.UNCLEAR) null
            else NumberCheck.sharedWords(reported.joinToString("\n"), cloud.device + cloud.device2)
        if (shared != null) DiagnosticHub.record("LIVE_WORDS_SHARED", cloud.turn.fields() + mapOf("share" to shared))
        val warning = NumberCheck.warning(found) ?: if (unsure) SpokenNotices.SMALL_NUMBERS
            else if (shared != null && shared < NumberCheck.FEW_SHARED) SpokenNotices.SMALL_WORDS else return
        if (!speechEnabled || gate.generation() != cloud.turn.visualGeneration) return
        speakNotice(warning)
    }

    private fun publishTranscript(delta: String) {
        if (delta.isBlank()) return
        val turn: AnalysisTurn
        val fullText: String
        val first: Boolean
        synchronized(stateLock) {
            val current = activeTurn ?: return
            if (!answerable(current)) return
            transcript.append(delta)
            fullText = transcript.toString().trim()
            reading?.takeIf { it.turn === current }?.transcript = fullText
            turn = current
            first = !firstTextSeen && fullText.isNotBlank()
            if (first) firstTextSeen = true
        }
        if (fullText.isBlank()) return
        if (first) {
            markAnswered("transcript")
            recordFirstText(turn, "transcript")
        }
        if (reading == null) settleScene(final = false)
        reading?.takeIf { it.turn === turn }?.let { cloud ->
            settleOpening(cloud, final = false)
            if (!cloud.looped && CloudReading.loopStart(fullText) >= 0) stopLoop(cloud)
            else if (cloud.quoted?.let { CloudReading.repeatsWhatWasHeard(fullText, it) } == true) {
                DiagnosticHub.record("LIVE_OLD_TEXT_REPEATED", turn.fields() + mapOf("said" to DiagnosticHub.text(fullText)))
                watchdogJob?.cancel()
                supersedeReading("old_text_repeated")
                continuation = null
                lookAgain()
                return
            }
        }
        // A reading's exact characters come from the tool; until they do, the transcript shows
        // the user's helper what is being said.
        if (reading?.reported == null) {
            runtime.result(
                AnalysisResult(
                    text = fullText,
                    source = AnalysisSource.GEMINI,
                    language = languageOf(fullText),
                    turn = turn,
                )
            )
        }
        DiagnosticHub.record(
            "LIVE_OUTPUT_TRANSCRIPTION",
            turn.fields() + mapOf("characters" to fullText.length, "deltaCharacters" to delta.length,
                "deltaText" to DiagnosticHub.text(delta)),
        )
    }

    /**
     * Stops playing a reply that has fallen into repeating itself, and frees the lane. The server
     * may go on generating the loop; nothing more of it is played, and its closing message is
     * absorbed by the next turn's boundary.
     */
    private fun stopLoop(cloud: CloudTurn) {
        cloud.looped = true
        cloud.transcript = CloudReading.withoutLoop(transcript.toString()).trim()
        cloud.foundText = true
        DiagnosticHub.record("LIVE_READING_LOOP_STOPPED", cloud.turn.fields() + mapOf(
            "spoken" to transcript.toString().trim()))
        watchdogJob?.cancel()
        endReadingInput(cloud, generatedFully = true)
        rememberContinuation(cloud, finished = true, reason = "loop_stopped")
        finishReading(true)
    }

    private fun completeTurn() {
        val turn = activeTurn ?: return
        watchdogJob?.cancel()
        wireWaiting = false
        serverTurnOpen = false
        val cloud = reading
        val unanswered = !LiveTurnPolicy.answered(firstAudioSeen, firstTextSeen, toolCallSeen)
        audioPlayer.answerArrived(activeEpoch)
        if (!answerable(turn)) {
            cloud?.let { endReadingInput(it, generatedFully = false) }
            finishReading(false)
            return
        }
        if (askForTheVoice(turn, cloud, unanswered)) return
        if (cloud != null && askForTheEnd(turn, cloud)) return
        if (cloud == null) {
            if (activeMode == AnalysisMode.SCENE_DESCRIPTION) {
                settleScene(final = true)
                unchangedAnswers = if (SceneInstruction.unchanged(transcript.toString(), final = true) == true) unchangedAnswers + 1 else 0
                sceneAnsweredAt = SystemClock.elapsedRealtime()
                rememberScene(turn, transcript.toString())
            }
            responseInFlight = false
        } else if (cloud.packets == 0 && cloud.held.isEmpty() && !firstTextSeen && !toolCallSeen &&
            turn.submittedAtNanos?.let { SystemClock.elapsedRealtimeNanos() - it < STALE_BOUNDARY_NANOS } == true
        ) {
            // A boundary with nothing before it, moments after the turn went out: the superseded
            // generation closing late, not this turn's answer. Keep waiting for the real one.
            wireWaiting = true
            serverTurnOpen = true
            watchFirstAnswer(turn, activeEpoch, socketModel)
            DiagnosticHub.record("LIVE_LATE_BOUNDARY_IGNORED", turn.fields())
            return
        } else {
            val said = listOf(cloud.before, transcript.toString()).filter(String::isNotBlank).joinToString("\n")
            settleOpening(cloud, final = true)
            if (socketModel == LatestLive.MODEL) {
                // No tool on this model: what it said is what is checked against the phone's reading.
                cloud.reported = said.lines().map(String::trim).filter(String::isNotEmpty)
                // A status that came without sound is heard all the same, in the same voice.
                if (speechEnabled && !cloud.suppressed && cloud.packets == 0) when (cloud.opening) {
                    CloudReading.Opening.NO_TEXT -> speakNotice(SpokenNotices.NO_TEXT)
                    CloudReading.Opening.COME_CLOSER -> speakNotice(cloud.advice)
                    else -> Unit
                }
            }
            cloud.before = ""
            cloud.transcript = said.trim()
            cloud.foundText = CloudReading.foundText(said, cloud.reported)
            endReadingInput(cloud, generatedFully = true)
            if (cloud.foundText) {
                emptyAnswersOnView = 0
            } else {
                emptyAnswersOnView++
                // Nothing on this view to continue from: a later turn must not be told to carry on
                // a page that is no longer in front of the camera.
                continuation = null
            }
            DiagnosticHub.record("LIVE_READING_SPOKEN", turn.fields() + mapOf(
                "model" to socketModel, "packets" to cloud.packets,
                "audioMs" to cloud.segments.sumOf { it.frames.toLong() } * 1000 / LivePcmAudioPlayer.DEFAULT_SAMPLE_RATE_HZ,
                "cues" to cloud.segments.size, "framesRefusedByPlayer" to cloud.framesRefused,
                "foundText" to cloud.foundText, "reportedLines" to cloud.reported?.size,
                "opening" to cloud.opening.name, "suppressed" to cloud.suppressed,
                "emptyAnswersOnView" to emptyAnswersOnView,
                // Kept in the diagnostic bundle so a playback clip can be matched to what was said.
                // Same content class as the recognized text already recorded.
                "text" to said.trim()))
            if (cloud.opening == CloudReading.Opening.READING && cloud.foundText) rememberContinuation(cloud, finished = true, reason = "turn_complete")
            finishReading(cloud.foundText)
        }
        if (unanswered) trouble(LatestModelHealth.Trouble.EMPTY, "turn_without_output")
        DiagnosticHub.record("LIVE_TURN_COMPLETE", turn.fields() + mapOf("mode" to activeMode.name,
            "model" to socketModel, "withoutOutput" to unanswered,
            "spoken" to DiagnosticHub.text(transcript.toString().trim())))
    }

    /**
     * The newest model sometimes answers in writing only. What it wrote is not what the user hears,
     * so it is asked, on the same session, to say it; if that fails too, the view is looked at again
     * on a new one. Returns true while the turn goes on. Status phrases have kept clips of their own.
     */
    private fun askForTheVoice(turn: AnalysisTurn, cloud: CloudTurn?, unanswered: Boolean): Boolean {
        if (socketModel != LatestLive.MODEL || !speechEnabled || firstAudioSeen) return false
        val written = transcript.toString()
        if (cloud != null) {
            if (cloud.suppressed || cloud.looped) return false
            val kind = CloudReading.opening(written, final = true)
            if (!unanswered && kind != CloudReading.Opening.READING) return false
        } else if (!unanswered && (written.isBlank() || SceneInstruction.unchanged(written, final = true) == true)) return false
        // Just after sending, an empty end belongs to the answer this turn replaced.
        if (unanswered && turn.submittedAtNanos?.let { SystemClock.elapsedRealtimeNanos() - it < STALE_BOUNDARY_NANOS } == true) return false
        val again = saidAgain !== turn
        DiagnosticHub.record("LIVE_ANSWER_WITHOUT_SOUND", turn.fields() + mapOf("model" to socketModel,
            "askedAgain" to again, "written" to DiagnosticHub.text(written.trim())))
        if (again && socket?.send(LiveFrameMessages.turn(if (cloud != null) CloudReading.sayItAloud(written) else
                "No sound reached the user. Say the description of the last image aloud now, in Arabic.")) == true) {
            saidAgain = turn
            synchronized(stateLock) { resetTurnOutputLocked() }
            cloud?.let { it.opening = CloudReading.Opening.UNDECIDED; it.transcript = "" }
            wireWaiting = true
            serverTurnOpen = true
            watchFirstAnswer(turn, activeEpoch, socketModel)
            return true
        }
        if (++voicelessAnswers > 2) return false
        trouble(LatestModelHealth.Trouble.EMPTY, "answer_without_sound")
        lookAgain()
        invalidateSocket("answer_without_sound")
        return true
    }

    /**
     * The newest model can stop the sound of a reading before its end and call it finished; see
     * [CloudReading.END]. The same session is asked to say the end again, in the same voice, and what
     * it says joins the reading.
     */
    private fun askForTheEnd(turn: AnalysisTurn, cloud: CloudTurn): Boolean {
        if (socketModel != LatestLive.MODEL || !speechEnabled || cloud.suppressed || cloud.looped || cloud.packets == 0) return false
        if (cloud.opening != CloudReading.Opening.READING) return false
        val soundMs = (cloud.queuedFrames - cloud.framesBefore) * 1_000 / LivePcmAudioPlayer.DEFAULT_SAMPLE_RATE_HZ
        val said = transcript.toString().trim()
        if (!CloudReading.wasCut(said, soundMs)) return false
        val short = soundMs < CloudReading.SHORT_READING_MS
        // A long text goes on for as long as each answer brings more of it.
        if (cloud.cutTimes >= if (short) 2 else 4) return false
        DiagnosticHub.record("LIVE_READING_CUT", turn.fields() + mapOf("soundMs" to soundMs, "times" to cloud.cutTimes + 1,
            "said" to DiagnosticHub.text(said)))
        if (socket?.send(LiveFrameMessages.turn(CloudReading.sayAgain(soundMs, said))) != true) return false
        cloud.cutTimes++
        cloud.framesBefore = cloud.queuedFrames
        if (!short) cloud.before = listOf(cloud.before, CloudReading.withoutEnd(said)).filter(String::isNotBlank).joinToString("\n")
        synchronized(stateLock) { resetTurnOutputLocked() }
        wireWaiting = true
        serverTurnOpen = true
        watchFirstAnswer(turn, activeEpoch, socketModel)
        return true
    }

    private fun finishReading(delivered: Boolean) {
        wireWaiting = false
        lastAnswerHadText = delivered
        if (delivered) blankViews.readSomething()
        askingAboutNothing = false
        responseInFlight = false
        driftedAtElapsedMs = 0L
        driftChanges = 0
        readingEndedAt = SystemClock.elapsedRealtime()
        if (transcript.contains(CloudReading.CUT_BEGINS)) cutSaidAt = readingEndedAt
    }

    /** The reading's audio stops being fed; the cues already queued finish or are cut by the player. */
    private fun finishReadbackAudio(generatedFully: Boolean) {
        reading?.let { endReadingInput(it, generatedFully) }
    }

    /**
     * New output must still belong to the turn it answers. A reading is checked against the
     * transport's own turn rather than the visual generation: a slight head movement starts a new
     * generation, and the label still says what it said when the frame was taken.
     */
    private fun answerable(turn: AnalysisTurn): Boolean =
        if (reading?.turn === turn) activeTurn === turn else gate.rejection(turn) == null

    private fun captureAge(turn: AnalysisTurn): Long =
        (SystemClock.elapsedRealtimeNanos() - turn.capturedAtNanos) / 1_000_000

    private fun recordFirstText(turn: AnalysisTurn, channel: String) {
        val now = SystemClock.elapsedRealtimeNanos()
        val elapsed = turn.submittedAtNanos?.let { (now - it) / 1_000_000.0 }
        DiagnosticHub.record(
            "LIVE_FIRST_TEXT",
            turn.fields() + mapOf(
                "receivedAtElapsedNanos" to now,
                "submitToFirstTextMs" to elapsed,
                "channel" to channel,
                "epoch" to activeEpoch,
            ),
        )
    }

    // endregion

    // region messages to the server

    private fun setupMessage(model: String, mode: AnalysisMode): JSONObject {
        val profile = socketProfile(model, mode)
        val resumption = JSONObject()
        // Only ever offered back to the exact configuration that issued it.
        if (resumptionOwner == profile && !suppressResumption) {
            resumptionHandle?.takeIf { it.isNotBlank() }?.let { resumption.put("handle", it) }
        }
        val generationConfig = JSONObject()
            .put("responseModalities", JSONArray().put(RESPONSE_MODALITY))
            // HIGH is the level Google names for reading dense text and small detail out of video
            // frames; without it the frame is tokenised at an undocumented default.
            .put("mediaResolution", MEDIA_RESOLUTION)
            .put("temperature", 0)
        // The newest model's thinking counts against this limit: on a bottle of small print it thought for
        // 6,800 of the 8,192 tokens and the voice stopped after 36 seconds, a third of the way down.
        if (model != LatestLive.MODEL) generationConfig.put("maxOutputTokens", MAX_OUTPUT_TOKENS)
        val speech = JSONObject()
        // The newest model picks the spoken language itself; the instruction asks for Arabic.
        if (mode != AnalysisMode.TEXT_READING && model !in languageUnsupported && model != LatestLive.MODEL) speech.put("languageCode", SPOKEN_LANGUAGE)
        sessionVoice?.let { voice ->
            speech.put("voiceConfig", JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", voice)))
        }
        if (speech.length() > 0) generationConfig.put("speechConfig", speech)
        val tool = usesTool(model, mode)
        val latest = model == LatestLive.MODEL
        val setup = JSONObject()
            .put("model", "models/$model")
            .put("generationConfig", generationConfig)
            .put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(
                        JSONObject().put(
                            "text",
                            when {
                                mode != AnalysisMode.TEXT_READING -> SYSTEM_INSTRUCTION
                                latest -> CloudReading.VOICE_ONLY_INSTRUCTION
                                else -> CloudReading.SYSTEM_INSTRUCTION
                            } + if (latest) LatestLive.CLOUD_RULES else "",
                        ),
                    ),
                ),
            )
            // A sibling of generationConfig. An audio-and-video session's context is capped at
            // about two minutes without it; the window exempts the system instruction.
            .put(
                "contextWindowCompression",
                JSONObject()
                    .put("triggerTokens", LiveTurnPolicy.compressionTriggerTokens(mode))
                    .put("slidingWindow", JSONObject().put("targetTokens", LiveTurnPolicy.compressionTargetTokens(mode))),
            )
            // The description's text, and the words of a reading, which say where a moved camera resumes.
            .put("outputAudioTranscription", JSONObject())
        // Must be present or the server never sends a resumption update at all. The newest model is not
        // asked to resume: neither mode reads from a session's memory, and after a connection was lost
        // the server still counted the old one as present and refused the handle with the session.
        if (!latest) setup.put("sessionResumption", resumption)
        if (tool) setup.put("tools", LiveReadingTool.declaration())
        return corrections(model, mode).apply(JSONObject().put("setup", setup))
    }

    /** Everything fixed at the handshake: a change to any of it is a new socket. */
    private fun socketProfile(model: String, mode: AnalysisMode): String = "$model/${mode.name}/${sessionVoice.orEmpty()}"

    /**
     * The voice the next session is set up with: the one chosen in settings for reading, describing
     * and the companion alike. It is part of [socketProfile], so choosing another voice opens a new
     * session rather than leaving the old voice in place.
     */
    @Volatile private var sessionVoice: String? = null

    // endregion

    private fun languageOf(text: String): String =
        if (text.any { it in '؀'..'ۿ' }) "mixed" else "en"

    private fun sampleRateFromMime(mimeType: String): Int =
        SAMPLE_RATE_REGEX.find(mimeType)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?.takeIf { it in 8_000..96_000 }
            ?: LivePcmAudioPlayer.DEFAULT_SAMPLE_RATE_HZ

    /** Closes the open socket as the app's own decision. Called with [socketLock] held. */
    private fun closeSocketLocked(reason: String) {
        socket?.let { open ->
            closedByApp.add(open)
            // A polite close waits for everything queued to leave first: a stalled upload would go on
            // filling the link in front of the connection that replaces it.
            if (open.queueSize() > 0L) open.cancel() else open.close(NORMAL_CLOSE_CODE, reason)
        }
        socket = null
        setupReady = null
        setupSucceeded = false
        socketConfiguration = null
        wire.flush()
        forgetServerTurn()
    }

    /**
     * A new socket has no generation of its own in flight. Build 87 kept "a turn is still open"
     * across reconnects, so the first turn on every new socket was treated as superseding one that
     * no longer existed, and its first four seconds of audio were dropped as the old answer's: in
     * the field bundle descriptions were heard only from their end, and three turns whose whole
     * answer fell in that window were scored silent and the socket reopened again.
     */
    private fun forgetServerTurn() {
        serverTurnOpen = false
        staleOutputUntilElapsedMs = 0L
        staleTurnCompletePending = false
    }

    private fun invalidateSocket(reason: String) {
        finishReadbackAudio(generatedFully = false)
        synchronized(socketLock) {
            closeSocketLocked(reason)
            keyFingerprint = null
        }
        synchronized(stateLock) { responseInFlight = false; wireWaiting = false; draining = null }
        DiagnosticHub.record("LIVE_SOCKET_INVALIDATED", mapOf("reason" to reason))
    }

    private fun clearSocketIfCurrent(webSocket: WebSocket): Unit = synchronized(messageLock) {
        val wasCurrent: Boolean
        synchronized(socketLock) {
            wasCurrent = socket === webSocket
            if (wasCurrent) {
                if (responseInFlight || draining === webSocket) dropResumption()
                socket = null
                setupReady = null
                setupSucceeded = false
                socketConfiguration = null
                keyFingerprint = null
                forgetServerTurn()
            }
        }
        if (wasCurrent) {
            finishReadbackAudio(generatedFully = false)
            synchronized(stateLock) { responseInFlight = false; wireWaiting = false; draining = null }
        }
    }

    private fun fingerprint(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .take(6)
            .joinToString("") { "%02x".format(it) }

    companion object {
        const val PROMPT_VERSION = "live-cloud-reading-v1"

        /** The only modality this account's Live models answer; see [LiveTurnPolicy.playsModelAudio]. */
        private const val RESPONSE_MODALITY = "AUDIO"
        private const val MEDIA_RESOLUTION = "MEDIA_RESOLUTION_HIGH"

        /**
         * Generous on purpose: the reported text is generated as ordinary output tokens, and a tight
         * ceiling truncates the page — build 48 lost every scene response to exactly that.
         */
        private const val MAX_OUTPUT_TOKENS = 8192

        private const val LIVE_ENDPOINT =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

        /** A drifting camera may replace a reading only after this long and this many weak changes. */
        private const val READING_DRIFT_GRACE_MS = 10_000L
        private const val READING_DRIFT_CHANGES = 3

        /** A reply's audio waits at most this long for its first words to say what it is. */
        private const val OPENING_HOLD_MAX_MS = 2_000

        /** «قرّب» may be heard again after this long. */
        private const val CLOSER_MIN_INTERVAL_MS = 8_000L

        /** «لا يوجد نص» is heard at most this often. */
        private const val NO_TEXT_MIN_INTERVAL_MS = 20_000L

        /** How long output may still belong to a reading superseded in place, absent a boundary. */
        private const val STALE_OUTPUT_WINDOW_MS = 4_000L

        /** A turnComplete with no output this soon after sending closes the superseded generation. */
        private const val STALE_BOUNDARY_NANOS = 2_000_000_000L

        /** The player tracks a reading cue for at most 30 s of audio; a long reading opens the next cue first. */
        private const val CUE_MAX_SECONDS = 28

        /** The phone's background read for the number check stops here; a page longer than that is not checked. */
        private const val NUMBER_CHECK_BUDGET_MS = 30_000L

        /** A description waits at most this long for the device's read of its print. */
        private const val SCENE_TEXT_WAIT_MS = 700L
        private const val SCENE_TEXT_INTERVAL_MS = 4_000L
        /** A remembered description older than this is not "the same view" any more. */
        private const val SCENE_MEMORY_MS = 60_000L

        /** A first handshake can be slow; four seconds abandoned a model mid-handshake on 2026-09-25. */
        private const val LIVE_SETUP_TIMEOUT_MS = 8_000L

        /** Room for the later of the racing connections; see LiveConnector. */
        private const val LATEST_SETUP_TIMEOUT_MS = 12_000L

        /** Counted from when the request has left the phone. The slowest good answer in the build-98 field test took 5 s. */
        private const val LATEST_ANSWER_DEADLINE_MS = 7_000L

        /** How often the phone looks for print, and how long it may take over it. */
        private const val LOOK_INTERVAL_MS = 450L
        private const val LOOK_BUDGET_MS = 600L
        private const val CLEAR_WAIT_MS = 600L
        /** A page read from a blurred picture is looked at again this often, this many times, and read again when it is this much clearer. */
        private const val SECOND_LOOK_MS = 1_100L
        private const val MOST_SECOND_LOOKS = 12
        private const val CLEARER_BY = .12f
        /** How often a page is looked through for print that was missed: while it is read and just after, and later. */
        private const val WATCH_EVERY_MS = 1_200L
        private const val WATCH_SELDOM_MS = 3_000L
        private const val WATCH_CLOSELY_MS = 20_000L
        private const val CUT_AGAIN_MS = 15_000L
        private const val CLEAR_ENOUGH = .86f
        /** After this much of it was heard, an answer to a blurred picture is let finish, and the page read again after it. */
        private const val SOFT_ANSWER_MS = 4_000L
        private const val SURE_OF_NUMBERS = .92f
        private const val UNBEGUN_BOUNDARY_MS = 1_500L
        private const val SOONEST_ANSWER_MS = 450L
        private const val ON_ITS_WAY_MS = 2_000L
        private const val STALLED_ANSWER_MS = 6_000L

        /** An upload that has not moved for this long is given up. */
        private const val UPLOAD_STALLED_MS = 3_000L
        private const val UPLOAD_LIMIT_MS = 15_000L
        private const val LIVE_VIDEO_INTERVAL_MS = 1_000L
        private const val NORMAL_CLOSE_CODE = 1000
        private val SAMPLE_RATE_REGEX = Regex("rate=(\\d+)", RegexOption.IGNORE_CASE)

        /** BCP-47 tag for the spoken answer. Both pinned models accept it. */
        private const val SPOKEN_LANGUAGE = "ar-XA"

        private const val SYSTEM_INSTRUCTION =
            "You are VisionBridge, a real-time visual accessibility assistant for a blind or " +
                "low-vision user who speaks Arabic. Always speak Arabic, including every " +
                "description, every explanation and every status remark. The one exception is " +
                "text you are transcribing from the image: read that exactly as written, in its " +
                "own script, without translating it. " +
                "Respond with useful content immediately and without a preamble. " +
                "Use only what is visibly supported by the current image. Never invent text, " +
                "identity, distance, or hidden details. Spoken output must be concise and clear."

    }
}
