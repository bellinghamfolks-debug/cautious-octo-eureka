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

    /** The exact printed lines of [image] that pass the live reader's legibility rule. */
    suspend fun exactLines(image: android.graphics.Bitmap): List<String> =
        TextGroundingGate.liveReading(readOptical(image)).lines().map(String::trim).filter(String::isNotEmpty)

    /** Plays a short sample of a Gemini voice for the settings screen. */
    val voicePreview by lazy { com.abdullah.visionbridge.data.gemini.VoicePreview(apiKeyStore) }

    val liveTransport by lazy {
        GeminiLiveTransport(
            runtime, apiKeyStore, liveAudio,
            opticalEvidence = { image, onLine -> readOptical(image, onLine) },
            speakNotice = { warning -> tts.speakUrgentNotice(warning) },
        )
    }
    val coordinator = FrameBoundCoordinator(FrameTurnTransport(CellularNetworkManager(appContext)),
        localOcrEngine,apiKeyStore,tts,runtime,PaddleOcrEngine(appContext,advisoryProfile=true))
}
