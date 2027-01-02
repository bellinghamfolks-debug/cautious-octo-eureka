package com.abdullah.visionbridge.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.abdullah.visionbridge.capture.MediaProjectionService
import com.abdullah.visionbridge.data.diagnostics.DiagnosticHub
import com.abdullah.visionbridge.ui.theme.VisionBridgeTheme
import java.io.File

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()
    private val projectionManager by lazy { getSystemService(MediaProjectionManager::class.java) }
    private var startCaptureAfterNotificationPermission = false

    private var pendingCompanion = false
    private var requestingCapture = false

    private val microphonePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startApprovedCapture() else {
            requestingCapture = false
            pendingCompanion = false
            Toast.makeText(this, "يحتاج الرفيق المبصر إلى إذن الميكروفون للمحادثة.", Toast.LENGTH_LONG).show()
        }
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val companion = pendingCompanion
        pendingCompanion = false
        requestingCapture = false
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            DiagnosticHub.record("SCREEN_CAPTURE_PERMISSION_GRANTED")
            ContextCompat.startForegroundService(
                this@MainActivity,
                MediaProjectionService.startIntent(this@MainActivity, result.resultCode, data, companion),
            )
        } else {
            DiagnosticHub.record("SCREEN_CAPTURE_PERMISSION_DENIED", mapOf("resultCode" to result.resultCode))
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        DiagnosticHub.record("NOTIFICATION_PERMISSION_RESULT", mapOf("granted" to granted))
        if (startCaptureAfterNotificationPermission) {
            startCaptureAfterNotificationPermission = false
            launchProjectionConsent()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingCompanion = savedInstanceState?.getBoolean("pendingCompanion") ?: false
        requestingCapture = savedInstanceState?.getBoolean("requestingCapture") ?: false
        startCaptureAfterNotificationPermission = savedInstanceState?.getBoolean("awaitNotifications") ?: false
        DiagnosticHub.record(
            "MAIN_ACTIVITY_CREATED",
            mapOf(
                "automaticDiagnostics" to true,
                "manualProblemMarkerRequired" to false,
                "storesImages" to false,
            ),
        )
        if (savedInstanceState == null) resumeReadingIfAsked(intent)
        setContent {
            val state = viewModel.uiState.collectAsStateWithLifecycle().value
            androidx.compose.runtime.LaunchedEffect(state.capture.companionActive, state.capture.isRunning, state.settings.onPhone) {
                volumeControlStream = when {
                    // The phone's own voice is media; only the conversation over the network is a call.
                    state.capture.companionActive && !state.settings.onPhone -> android.media.AudioManager.STREAM_VOICE_CALL
                    state.capture.isRunning -> android.media.AudioManager.STREAM_MUSIC
                    else -> android.media.AudioManager.USE_DEFAULT_STREAM_TYPE
                }
                if (state.capture.isRunning) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            }
            var showSettings by rememberSaveable { mutableStateOf(false) }
            VisionBridgeTheme {
                if (showSettings) {
                    VerifiedSettingsScreen(
                        state = state,
                        onSaveApiKey = viewModel::saveApiKey,
                        onDeleteApiKey = viewModel::deleteApiKey,
                        onSpeechChange = viewModel::setSpeechEnabled,
                        onCaptureProfileChange = viewModel::setCaptureProfile,
                        onInterruptSpeechChange = viewModel::setInterruptSpeechOnVisualChange,
                        onSceneDescriptionStyleChange = viewModel::setSceneDescriptionStyle,
                        onSpeechRateChange = viewModel::setSpeechRate,
                        onLiveVoiceChange = viewModel::setLiveVoice,
                        onPreviousModelsChange = viewModel::setPreviousModels,
                        onPreviewVoice = viewModel::previewVoice,
                        onPhoneChange = viewModel::setOnPhone,
                        phoneModel = viewModel.phoneModel.state.collectAsStateWithLifecycle().value,
                        onFetchPhoneModel = viewModel.phoneModel::fetch,
                        onRemovePhoneModel = viewModel::removePhoneModel,
                        arabicVoiceOnPhone = androidx.compose.runtime.produceState<Boolean?>(null, state.settings.onPhone) {
                            while (true) { value = viewModel.arabicVoiceOnPhone(); kotlinx.coroutines.delay(2_000) }
                        }.value,
                        onOpenVoiceSettings = {
                            runCatching { startActivity(android.content.Intent("com.android.settings.TTS_SETTINGS").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        },
                        onDescribeAlongsideTextChange = viewModel::setDescribeAlongsideText,
                        onViewportModeChange = viewModel::setViewportMode,
                        onCaptureFailureEvidenceChange = viewModel::setCaptureFailureEvidence,
                        readingAudioEvidence = DiagnosticHub.readingAudioEvidence.collectAsStateWithLifecycle().value,
                        onReadingAudioEvidenceChange = DiagnosticHub::setReadingAudioEvidence,
                        comprehensiveDiagnostics = DiagnosticHub.comprehensive.collectAsStateWithLifecycle().value,
                        onComprehensiveDiagnosticsChange = { DiagnosticHub.setComprehensive(it) },
                        comprehensiveMicrophone = DiagnosticHub.comprehensiveMicrophone.collectAsStateWithLifecycle().value,
                        onComprehensiveMicrophoneChange = { DiagnosticHub.setComprehensive(true, microphone = it) },
                        onDiscardReadingAudio = viewModel::discardReadingAudio,
                        onDiscardEvidenceFrames = viewModel::discardEvidenceFrames,
                        onOpenAccessibilityShortcutSettings = {
                            this@MainActivity.openAccessibilityShortcutSettings()
                        },
                        onClearDiagnosticHistory = viewModel::clearDiagnosticHistory,
                        onExportDiagnostics = {
                            viewModel.exportDiagnostics { files -> this@MainActivity.shareDiagnosticFiles(files) }
                        },
                        onExportCompactDiagnostics = {
                            viewModel.exportDiagnostics(compact = true) { files -> this@MainActivity.shareDiagnosticFiles(files) }
                        },
                        onBack = { showSettings = false },
                        onMessageConsumed = viewModel::clearMessage,
                    )
                } else {
                    MainScreen(
                        state = state,
                        onModeChange = viewModel::setMode,
                        onOpenSettings = { showSettings = true },
                        onStartCapture = { beginCapture(false) },
                        onStartCompanion = { beginCapture(true) },
                        onRepeatReading = { startService(MediaProjectionService.repeatIntent(this@MainActivity)) },
                        onStopCapture = {
                            DiagnosticHub.record("USER_STOP_CAPTURE")
                            this@MainActivity.startService(
                                MediaProjectionService.stopIntent(this@MainActivity)
                            )
                        },
                        onMessageConsumed = viewModel::clearMessage,
                    )
                }
            }
        }
    }

    private fun openAccessibilityShortcutSettings() {
        val opened = runCatching {
            startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.isSuccess
        DiagnosticHub.record("ACCESSIBILITY_SETTINGS_OPENED", mapOf("opened" to opened))
        if (!opened) {
            Toast.makeText(
                this,
                "تعذر فتح إعدادات إمكانية الوصول على هذا الجهاز. افتحها يدويًا ثم فعّل خدمة VisionBridge.",
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    /** One file goes through the usual share; several parts go together in one share. */
    private fun shareDiagnosticFiles(files: List<File>) {
        if (files.size == 1) return shareDiagnosticFile(files.single())
        runCatching {
            val uris = ArrayList(files.map { FileProvider.getUriForFile(this, "$packageName.diagnostics", it) })
            val share = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "application/zip"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                putExtra(Intent.EXTRA_SUBJECT, "VisionBridge diagnostics (${files.size} parts)")
                putExtra(Intent.EXTRA_TEXT, "ملف تشخيص VisionBridge مقسّم إلى ${files.size} أجزاء؛ كل جزء أقل من 28 ميجا ويُفتح وحده. الجزء الأول فيه السجل كاملًا.")
                clipData = ClipData.newRawUri("VisionBridge diagnostics", uris.first()).apply {
                    uris.drop(1).forEach { addItem(ClipData.Item(it)) }
                }
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            DiagnosticHub.record("DIAGNOSTIC_SHARE_SHEET_OPENED", mapOf("parts" to files.size,
                "fileBytes" to files.sumOf { it.length() }))
            startActivity(Intent.createChooser(share, "مشاركة أجزاء ملف التشخيص"))
        }.onFailure { error ->
            DiagnosticHub.failure("DIAGNOSTIC_SHARE", error)
            Toast.makeText(this, error.message ?: "تعذرت مشاركة ملف التشخيص", Toast.LENGTH_LONG).show()
        }
    }

    private fun shareDiagnosticFile(file: File) {
        val evidenceCount = DiagnosticHub.evidenceFrameCount()
        val includesImages = evidenceCount > 0
        runCatching {
            val uri = FileProvider.getUriForFile(
                this@MainActivity,
                "$packageName.diagnostics",
                file,
            )
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "VisionBridge diagnostics")
                putExtra(
                    Intent.EXTRA_TEXT,
                    if (includesImages) {
                        "ملف تشخيص VisionBridge ويحتوي $evidenceCount لقطة فشل محفوظة بإذن المستخدم، إضافة إلى الخط الزمني ونتائج OCR وGemini وحالة النطق والتوقيتات."
                    } else {
                        "ملف تشخيص VisionBridge من دون صور. يتضمن الخط الزمني ونتائج OCR وGemini وحالة النطق والتوقيتات."
                    },
                )
                clipData = ClipData.newRawUri("VisionBridge diagnostics", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            DiagnosticHub.record(
                "DIAGNOSTIC_SHARE_SHEET_OPENED",
                mapOf(
                    "fileName" to file.name,
                    "fileBytes" to file.length(),
                    "includesImages" to includesImages,
                    "evidenceFrameCount" to evidenceCount,
                    "automaticContinuousRecording" to true,
                    "manualProblemMarkerRequired" to false,
                ),
            )
            this@MainActivity.startActivity(
                Intent.createChooser(share, "مشاركة ملف تشخيص VisionBridge")
            )
        }.onFailure { error ->
            DiagnosticHub.failure("DIAGNOSTIC_SHARE", error)
            Toast.makeText(
                this@MainActivity,
                error.message ?: "تعذرت مشاركة ملف التشخيص",
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        resumeReadingIfAsked(intent)
    }

    /** The "resume reading" notification action: straight to the consent prompt, reading mode. */
    private fun resumeReadingIfAsked(intent: Intent?) {
        if (intent?.action != ACTION_RESUME_READING) return
        intent.action = null
        DiagnosticHub.record("USER_RESUME_FROM_NOTIFICATION")
        if (!viewModel.uiState.value.capture.isRunning) beginCapture(companion = false)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("pendingCompanion", pendingCompanion)
        outState.putBoolean("requestingCapture", requestingCapture)
        outState.putBoolean("awaitNotifications", startCaptureAfterNotificationPermission)
        super.onSaveInstanceState(outState)
    }

    private fun beginCapture(companion: Boolean) {
        if (requestingCapture) return
        viewModel.prepareCapture(companion) {
            if (requestingCapture) return@prepareCapture
            requestingCapture = true
            pendingCompanion = companion
            if (companion && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
            } else startApprovedCapture()
        }
    }

    private fun startApprovedCapture() {
        if (pendingCompanion && viewModel.uiState.value.capture.isRunning) {
            pendingCompanion = false
            requestingCapture = false
            ContextCompat.startForegroundService(this, MediaProjectionService.companionIntent(this))
        } else requestCapture()
    }

    private fun requestCapture() {
        DiagnosticHub.record("USER_REQUEST_CAPTURE")
        if (
            Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                this@MainActivity,
                Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            startCaptureAfterNotificationPermission = true
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            launchProjectionConsent()
        }
    }

    private fun launchProjectionConsent() {
        DiagnosticHub.record("SCREEN_CAPTURE_PERMISSION_PROMPT_OPENED")
        projectionLauncher.launch(projectionManager.createScreenCaptureIntent())
    }

    companion object {
        const val ACTION_RESUME_READING = "com.abdullah.visionbridge.RESUME_READING"
    }
}
