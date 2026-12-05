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
            val reliable = StringBuilder()
            val observed = localOcrEngine.read(image, quality = LocalReadingQuality.FAST) { line, confidence, boxes ->
                if (confidence.isFinite() && confidence >= .80f && line.isNotBlank()) {
                    if (reliable.isNotEmpty()) reliable.append('\n')
                    reliable.append(line)
                    onLine(TextGroundingGate.Evidence(reliable.toString(), .80f, boxes))
                }
            }
            TextGroundingGate.Evidence(reliable.toString(), .80f, observed.detectedBoxCount)
        })
    }
    val coordinator = FrameBoundCoordinator(FrameTurnTransport(CellularNetworkManager(appContext)),
        localOcrEngine,apiKeyStore,tts,runtime,PaddleOcrEngine(appContext,advisoryProfile=true))
}
