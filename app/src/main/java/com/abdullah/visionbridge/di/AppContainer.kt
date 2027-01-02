package com.abdullah.visionbridge.di

import android.content.Context
import com.abdullah.visionbridge.capture.CaptureRuntime
import com.abdullah.visionbridge.capture.FrameBoundCoordinator
import com.abdullah.visionbridge.data.diagnostics.DiagnosticHub
import com.abdullah.visionbridge.data.diagnostics.DiagnosticRecorder
import com.abdullah.visionbridge.data.gemini.FrameTurnTransport
import com.abdullah.visionbridge.data.gemini.GeminiLiveTransport
import com.abdullah.visionbridge.data.network.CellularNetworkManager
import com.abdullah.visionbridge.data.paddleocr.PaddleOcrEngine
import com.abdullah.visionbridge.data.security.AndroidKeystoreApiKeyStore
import com.abdullah.visionbridge.data.settings.SettingsRepositoryImpl
import com.abdullah.visionbridge.data.speech.BilingualTtsEngine
import com.abdullah.visionbridge.data.speech.LivePcmAudioPlayer
import com.abdullah.visionbridge.data.vision.TextGroundingGate
import com.abdullah.visionbridge.domain.model.LocalReadingQuality
import com.abdullah.visionbridge.domain.repository.ApiKeyStore
import com.abdullah.visionbridge.domain.repository.SettingsRepository

class AppContainer(context: Context) {
    private val appContext = context.applicationContext
    val runtime = CaptureRuntime()
    val diagnostics = DiagnosticRecorder(appContext).also(DiagnosticHub::initialize)
    val settingsRepository: SettingsRepository = SettingsRepositoryImpl(appContext)
    val apiKeyStore: ApiKeyStore = AndroidKeystoreApiKeyStore(appContext)
    val localOcrEngine = PaddleOcrEngine(appContext)
    val tts = BilingualTtsEngine(appContext,runtime.turnGate)
    private val liveAudio by lazy { LivePcmAudioPlayer() }
    /**
     * The on-device reader's legible lines of [image], published as they are read. The one way any
     * part of the app reads print exactly: the cloud reading's number check, a description's printed text and the
     * companion's read_text_exactly all go through it.
     */
    suspend fun readOptical(image: android.graphics.Bitmap, onLine: (TextGroundingGate.Evidence) -> Unit = {}): TextGroundingGate.Evidence {
        localOcrEngine.ensureLoaded().getOrThrow()
        val rows = mutableListOf<TextGroundingGate.OpticalLine>()
        fun evidence(boxes: Int) = TextGroundingGate.Evidence("", 0f, boxes, rows.toList())
        val result = localOcrEngine.read(
            image, quality = LocalReadingQuality.FAST, livePreview = true,
            onDetected = { boxes -> onLine(evidence(boxes)) },
        ) { row, confidence, boxes ->
            if (confidence.isFinite() && confidence >= .74f && row.isNotBlank()) {
                rows += TextGroundingGate.OpticalLine(row, confidence, localOcrEngine.lastLineHeightPx)
                onLine(evidence(boxes))
            }
        }
        return evidence(result.detectedBoxCount).copy(unreadableLines = result.unreadableLines)
    }

    /** Where the print is in [image]; null when the phone's reader cannot say. */
    suspend fun locateText(image: android.graphics.Bitmap) = localOcrEngine.locateText(image)

    /** How surely the phone reads the print at those places; null when its reader cannot say. */
    suspend fun legibility(image: android.graphics.Bitmap, spots: List<com.abdullah.visionbridge.data.paddleocr.TextBox>) =
        localOcrEngine.legibility(image, spots)

    /** The exact printed lines of [image] that pass the live reader's legibility rule. */
    suspend fun exactLines(image: android.graphics.Bitmap): List<String> =
        TextGroundingGate.liveReading(readOptical(image)).lines().map(String::trim).filter(String::isNotEmpty)

    /** Set by the capture service: whether the user works without the network now. */
    @Volatile var onPhone = false
        set(value) {
            field = value
            tts.offlineOnly = value
            if (value && tts.onNoOfflineVoice == null) tts.onNoOfflineVoice = { _ -> noOfflineVoice() }
        }

    private var toldNoVoice = -60_000L
    /** Nothing can be said, so it is shown, for TalkBack to read, and felt. */
    private fun noOfflineVoice() {
        runtime.notice(NO_OFFLINE_VOICE)
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - toldNoVoice < 20_000) return
        toldNoVoice = now
        @Suppress("DEPRECATION") val shaker = appContext.getSystemService(android.os.Vibrator::class.java)
        runCatching { shaker?.vibrate(android.os.VibrationEffect.createWaveform(longArrayOf(0, 180, 120, 180, 120, 400), -1)) }
    }

    val phoneModel by lazy { com.abdullah.visionbridge.data.phone.PhoneModel(appContext) }
    val phoneVision by lazy { com.abdullah.visionbridge.data.phone.PhoneVision(appContext, phoneModel) }
    val phoneVoice by lazy { com.abdullah.visionbridge.data.phone.TtsPhoneVoice(tts) { noticeChoice.speed } }
    val smallReader = object : com.abdullah.visionbridge.data.phone.SmallReader {
        override suspend fun locate(picture: android.graphics.Bitmap) = locateText(picture)
        override suspend fun legibility(picture: android.graphics.Bitmap, spots: List<com.abdullah.visionbridge.data.paddleocr.TextBox>) =
            localOcrEngine.legibility(picture, spots)
        override suspend fun read(picture: android.graphics.Bitmap): TextGroundingGate.Evidence {
            localOcrEngine.ensureLoaded().getOrThrow()
            val rows = mutableListOf<TextGroundingGate.OpticalLine>()
            val result = localOcrEngine.read(picture, LocalReadingQuality.MAXIMUM, livePreview = true) { row, confidence, _ ->
                if (confidence.isFinite() && row.isNotBlank()) rows += TextGroundingGate.OpticalLine(row, confidence, localOcrEngine.lastLineHeightPx, localOcrEngine.lastLinePlace)
            }
            return TextGroundingGate.Evidence(result.text, result.confidence, result.detectedBoxCount, rows, result.unreadableLines)
        }
    }
    internal val phoneHeat by lazy { com.abdullah.visionbridge.data.phone.PhoneHeat(appContext) { heat ->
        if (heat == com.abdullah.visionbridge.data.phone.Heat.TOO_HOT) phoneVision.release()
    } }
    val phoneLane by lazy {
        com.abdullah.visionbridge.data.phone.PhoneLane(
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default),
            smallReader, phoneVision, phoneVoice, heat = { phoneHeat.now },
            show = { text, working -> if (text.isNotEmpty()) runtime.notice(text); runtime.processing(working) })
    }

    /** Says one of the app's own sentences: without the network in the phone's voice, in turn with everything else. */
    fun say(notice: String) { if (onPhone) phoneVoice.announce(notice) else notices.say(notice) }

    /** Plays a short sample of a Gemini voice for the settings screen. */
    val voicePreview by lazy { com.abdullah.visionbridge.data.gemini.VoicePreview(apiKeyStore) }

    @Volatile private var noticeChoice = com.abdullah.visionbridge.data.gemini.NoticeVoice.Choice(null, 1f, false)

    /** The app's own sentences in the chosen Gemini voice; the phone's voice only until they are kept. */
    val notices by lazy {
        com.abdullah.visionbridge.data.gemini.NoticeVoice(
            keys = apiKeyStore,
            folder = java.io.File(appContext.noBackupFilesDir, "notice-voice"),
            sentences = com.abdullah.visionbridge.capture.SpokenNotices.ALL,
            choice = { noticeChoice },
            phoneVoice = { text -> tts.speakUrgentNotice(text) },
        )
    }

    /** Follows the voice, speed and model chosen in settings; a new voice fetches its own sentences. */
    suspend fun followNoticeVoice() = settingsRepository.settings.collect { settings ->
        onPhone = settings.onPhone
        val next = com.abdullah.visionbridge.data.gemini.NoticeVoice.Choice(settings.liveVoice, settings.speechRate, settings.previousModels)
        val otherVoice = next.copy(speed = noticeChoice.speed) != noticeChoice
        noticeChoice = next
        if (otherVoice && !settings.onPhone) notices.prepare(afterMs = 4_000)
    }

    val liveTransport by lazy {
        GeminiLiveTransport(
            runtime, apiKeyStore, liveAudio,
            opticalEvidence = { image, onLine -> readOptical(image, onLine) },
            speakNotice = { notice -> notices.say(notice) },
            locateText = ::locateText,
            legibility = ::legibility,
        )
    }
    val coordinator = FrameBoundCoordinator(FrameTurnTransport(CellularNetworkManager(appContext)),
        localOcrEngine,apiKeyStore,tts,runtime,PaddleOcrEngine(appContext,advisoryProfile=true),
        announce = ::say)

    companion object { const val NO_OFFLINE_VOICE = "لا يوجد في الهاتف صوت يعمل بدون إنترنت. ثبّت الصوت العربي من الإعدادات." }
}
