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
    val liveTransport by lazy {
        GeminiLiveTransport(runtime, apiKeyStore, liveAudio, opticalEvidence = { image, onLine ->
            localOcrEngine.ensureLoaded().getOrThrow()
            suspend fun recognize(preview: Boolean): TextGroundingGate.Evidence {
                val rows = mutableListOf<TextGroundingGate.OpticalLine>()
                val result = localOcrEngine.read(image, quality = LocalReadingQuality.FAST, livePreview = preview) { row, confidence, boxes ->
                    if (confidence.isFinite() && confidence >= .74f && row.isNotBlank()) {
                        rows += TextGroundingGate.OpticalLine(row, confidence)
                        // The first pass can speak progressively. A detailed pass replaces its
                        // evidence only after it finishes so OCR order cannot change mid-phrase.
                        if (preview) onLine(TextGroundingGate.Evidence("", 0f, boxes, rows.toList()))
                    }
                }
                return TextGroundingGate.Evidence("", 0f, result.detectedBoxCount, rows.toList())
            }
            val preview = recognize(true)
            val previewText = TextGroundingGate.liveReading(preview, "")
            if (TextGroundingGate.literalTokens(previewText).size >= 3) preview
            else {
                val detailed = recognize(false)
                val rows = (preview.recognizedLines + detailed.recognizedLines)
                    .groupBy { TextGroundingGate.literalTokens(it.text) }
                    .values.map { matches -> matches.maxBy { it.confidence } }
                TextGroundingGate.Evidence("", 0f, maxOf(preview.detectedBoxes, detailed.detectedBoxes), rows)
            }
        })
    }
    val coordinator = FrameBoundCoordinator(FrameTurnTransport(CellularNetworkManager(appContext)),
        localOcrEngine,apiKeyStore,tts,runtime,PaddleOcrEngine(appContext,advisoryProfile=true))
}
