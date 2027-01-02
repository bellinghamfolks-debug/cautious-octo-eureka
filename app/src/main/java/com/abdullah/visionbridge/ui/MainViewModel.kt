package com.abdullah.visionbridge.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.abdullah.visionbridge.VisionBridgeApp
import com.abdullah.visionbridge.data.diagnostics.DiagnosticHub
import com.abdullah.visionbridge.domain.model.AnalysisMode
import com.abdullah.visionbridge.domain.model.AppSettings
import com.abdullah.visionbridge.domain.model.CaptureProfile
import com.abdullah.visionbridge.domain.model.CaptureState
import com.abdullah.visionbridge.domain.model.SceneDescriptionStyle
import com.abdullah.visionbridge.domain.model.ViewportMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val container = (application as VisionBridgeApp).container
    private val keyState = MutableStateFlow(false)
    private val message = MutableStateFlow<String?>(null)

    val uiState: StateFlow<MainUiState> = combine(
        container.settingsRepository.settings,
        container.runtime.state,
        keyState,
        message,
    ) { settings, capture, hasKey, transientMessage ->
        MainUiState(settings, capture, hasKey, transientMessage)
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        MainUiState(),
    )

    init { refreshKeyState() }

    fun setCaptureFailureEvidence(enabled: Boolean) = viewModelScope.launch {
        container.settingsRepository.setCaptureFailureEvidence(enabled)
    }

    fun discardReadingAudio() {
        viewModelScope.launch {
            message.value = runCatching { DiagnosticHub.clearReadingPlayback() }
                .fold({ "حُذفت عينات صوت القراءة." }, { "تعذر حذف بعض عينات صوت القراءة." })
        }
    }

    fun discardEvidenceFrames() {
        val held = DiagnosticHub.evidenceFrameCount()
        DiagnosticHub.discardEvidence()
        message.value = if (held == 0) {
            "لا توجد لقطات محفوظة."
        } else {
            "حُذفت $held لقطة. ملف التشخيص القادم لن يحتوي أي صورة."
        }
    }

    val phoneModel get() = container.phoneModel
    suspend fun arabicVoiceOnPhone(): Boolean? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { container.tts.canSpeak("ar") }
    fun removePhoneModel() { container.phoneVision.release(); container.phoneModel.remove() }
    fun setOnPhone(enabled: Boolean) = viewModelScope.launch {
        container.settingsRepository.setOnPhone(enabled)
        // Cloud reading still needs the local optical validator. Mode changes must not unload it
        // while a frame-bound request is using its evidence.
        message.value = if (enabled) {
            "ستتم قراءة النص على الجهاز، ووصف المشهد عبر Gemini."
        } else {
            "يستخرج التطبيق النص على جهازك، وينطقه Gemini بصوته. لا تُرسل الصورة."
        }
    }

    fun setDescribeAlongsideText(enabled: Boolean) = viewModelScope.launch {
        container.settingsRepository.setDescribeAlongsideText(enabled)
        message.value = if (enabled) {
            "بعد كل قراءة Live قد تسمع جملة وصفية واحدة إذا كان الوصف مؤكداً."
        } else {
            "سيُقرأ النص وحده دون وصف."
        }
    }

    fun setViewportMode(mode: ViewportMode) = viewModelScope.launch {
        container.settingsRepository.setViewportMode(mode)
        message.value = when (mode) {
            ViewportMode.AUTO -> "القص: تلقائي."
            ViewportMode.ESIGHT_FIXED -> "القص: نافذة eSight الثابتة لكل الأوضاع."
            ViewportMode.ESIGHT_TEXT_SAFE -> "القص: eSight نص آمن. القراءة تستخدم نافذة النظارة الثابتة."
        }
    }

    fun saveApiKey(value: String) = viewModelScope.launch {
        runCatching { container.apiKeyStore.save(value) }
            .onSuccess {
                keyState.value = true
                message.value = "تم حفظ Gemini API Key وتشفيره على هذا الجهاز"
            }
            .onFailure { message.value = it.message ?: "تعذر حفظ Gemini API Key" }
    }

    fun deleteApiKey() = viewModelScope.launch {
        container.apiKeyStore.clear()
        keyState.value = false
        message.value = "تم حذف Gemini API Key"
    }

    fun setMode(mode: AnalysisMode) = viewModelScope.launch {
        container.settingsRepository.setMode(mode)
        message.value = when (mode) {
            AnalysisMode.TEXT_READING -> "تم تفعيل قراءة النص"
            AnalysisMode.SCENE_DESCRIPTION -> "تم تفعيل وصف المشهد"
        }
        DiagnosticHub.record("MODE_SELECTED", mapOf("mode" to mode.name))
    }
    fun setSpeechEnabled(enabled: Boolean) = viewModelScope.launch { container.settingsRepository.setSpeechEnabled(enabled) }
    fun setCaptureProfile(profile: CaptureProfile) = viewModelScope.launch { container.settingsRepository.setCaptureProfile(profile) }
    fun setInterruptSpeechOnVisualChange(enabled: Boolean) = viewModelScope.launch {
        container.settingsRepository.setInterruptSpeechOnVisualChange(enabled)
        message.value = if (enabled) {
            "تم تفعيل الانتقال الذكي بين الأهداف. لن يقطع الكلام إلا عند انتقال قوي ومؤكد."
        } else {
            "تم تعطيل القطع الذكي. سيستمر اكتشاف الأهداف الجديدة من دون قطع الكلام الجاري فوراً."
        }
    }
    fun setSceneDescriptionStyle(style: SceneDescriptionStyle) = viewModelScope.launch {
        container.settingsRepository.setSceneDescriptionStyle(style)
    }
    fun setSpeechRate(rate: Float) = viewModelScope.launch { container.settingsRepository.setSpeechRate(rate) }

    fun setPreviousModels(enabled: Boolean) = viewModelScope.launch {
        container.settingsRepository.setPreviousModels(enabled)
        message.value = if (enabled) "تعمل الآن النماذج السابقة في كل الأوضاع." else "يعمل الآن أحدث نموذج في كل الأوضاع."
    }

    fun setLiveVoice(voice: String) = viewModelScope.launch {
        container.settingsRepository.setLiveVoice(voice)
        val name = com.abdullah.visionbridge.data.gemini.LiveVoices.resolve(voice) ?: "الافتراضي"
        message.value = "تم اختيار الصوت $name للقراءة والوصف والرفيق."
    }

    /** Plays the voice's sample at the current speech rate; the result is announced. */
    fun previewVoice(voice: String) = viewModelScope.launch {
        message.value = "جارٍ تحميل معاينة الصوت…"
        val settings = container.settingsRepository.settings.first()
        message.value = when (container.voicePreview.play(voice, settings.speechRate, settings.previousModels)) {
            com.abdullah.visionbridge.data.gemini.VoicePreview.Result.PLAYED -> null
            com.abdullah.visionbridge.data.gemini.VoicePreview.Result.NO_KEY -> "أضف مفتاح Gemini أولًا لسماع المعاينة."
            com.abdullah.visionbridge.data.gemini.VoicePreview.Result.FAILED -> "تعذّر تشغيل المعاينة. تحقق من الإنترنت وحاول مرة أخرى."
        }
    }

    fun markDiagnosticProblem(note: String) = viewModelScope.launch {
        runCatching {
            DiagnosticHub.markProblem(note)
            DiagnosticHub.storageStatus()
        }.onSuccess { status ->
            val megabytes = status.totalBytes.toDouble() / (1024.0 * 1024.0)
            val images = DiagnosticHub.evidenceFrameCount()
            message.value = "تم تحديد لحظة المشكلة. ${status.sessionCount} جلسة، ${String.format(Locale.US, "%.1f", megabytes)} MB، لقطات محفوظة: $images"
        }.onFailure { message.value = it.message ?: "تعذر تحديد لحظة المشكلة" }
    }

    /**
     * Prepares the bundle for sending. Over 28 MB it is split into numbered parts that each open
     * on their own; [compact] instead makes one file under 28 MB with what matters most.
     */
    fun exportDiagnostics(compact: Boolean = false, onReady: (List<File>) -> Unit) = viewModelScope.launch {
        val evidenceCount = DiagnosticHub.evidenceFrameCount()
        val includesImages = evidenceCount > 0
        message.value = if (includesImages) {
            "جارٍ تجهيز ملف التشخيص ومعه $evidenceCount لقطة محفوظة"
        } else {
            "جارٍ تجهيز ملف التشخيص من دون صور"
        }
        runCatching {
            DiagnosticHub.record(
                "AUTOMATIC_DIAGNOSTIC_EXPORT_REQUESTED",
                mapOf(
                    "manualProblemMarkerRequired" to false,
                    "includesImages" to includesImages,
                    "evidenceFrameCount" to evidenceCount,
                ),
            )
            val full = DiagnosticHub.export()
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val outDir = full.parentFile ?: error("مجلد التصدير غير متاح")
                if (compact) listOf(com.abdullah.visionbridge.data.diagnostics.DiagnosticExportParts.compact(full, outDir))
                else com.abdullah.visionbridge.data.diagnostics.DiagnosticExportParts.split(full, outDir)
            }
        }.onSuccess { files ->
            val megabytes = files.sumOf { it.length() }.toDouble() / (1024.0 * 1024.0)
            val size = String.format(Locale.US, "%.1f", megabytes)
            message.value = when {
                compact -> "تم تجهيز الملف المختصر: $size MB"
                files.size > 1 -> "الملف كبير، فقسّمته إلى ${files.size} أجزاء أقل من 28 MB لكل منها، المجموع $size MB. أرسلها كلها."
                includesImages -> "تم تجهيز ملف التشخيص ومعه $evidenceCount لقطة: $size MB"
                else -> "تم تجهيز ملف التشخيص من دون صور: $size MB"
            }
            DiagnosticHub.record("DIAGNOSTIC_EXPORT_PREPARED", mapOf("compact" to compact, "files" to files.size,
                "bytes" to files.sumOf { it.length() }))
            onReady(files)
        }.onFailure { message.value = it.message ?: "تعذر إنشاء ملف التشخيص" }
    }

    fun clearDiagnosticHistory() = viewModelScope.launch {
        if (uiState.value.capture.isRunning) {
            message.value = "أوقف القراءة أولًا ثم احذف التشخيص السابق"
            return@launch
        }
        message.value = "جارٍ حذف التشخيص السابق"
        runCatching { DiagnosticHub.clearHistory() }
            .onSuccess { message.value = "تم حذف جميع سجلات التشخيص والصور وملفات المشاركة المحفوظة داخل التطبيق" }
            .onFailure { message.value = it.message ?: "تعذر حذف التشخيص بالكامل؛ يمكنك إعادة المحاولة" }
    }

    fun prepareCapture(companion: Boolean = false, onReady: () -> Unit) = viewModelScope.launch {
        val settings = container.settingsRepository.settings.first()
        val hasKey = container.apiKeyStore.hasKey()
        keyState.value = hasKey
        val problem = com.abdullah.visionbridge.domain.model.AnalysisReadiness.error(settings, hasKey, companion)
        if (problem != null) {
            message.value = problem
            container.runtime.error(problem)
            DiagnosticHub.record("CAPTURE_BLOCKED", mapOf("reason" to "missing_api_key", "mode" to settings.mode.name))
            container.tts.speakFeedback(problem)
        } else onReady()
    }

    fun clearMessage() { message.value = null }

    private fun refreshKeyState() = viewModelScope.launch {
        keyState.value = container.apiKeyStore.hasKey()
    }
}

data class MainUiState(
    val settings: AppSettings = AppSettings(),
    val capture: CaptureState = CaptureState(),
    val hasApiKey: Boolean = false,
    val message: String? = null,
)
