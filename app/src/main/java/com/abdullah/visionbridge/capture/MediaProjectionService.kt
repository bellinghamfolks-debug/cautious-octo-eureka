package com.abdullah.visionbridge.capture

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.app.ServiceCompat
import com.abdullah.visionbridge.R
import com.abdullah.visionbridge.VisionBridgeApp
import com.abdullah.visionbridge.accessibility.EvidenceShortcut
import com.abdullah.visionbridge.companion.SightCompanion
import com.abdullah.visionbridge.capture.vision.Viewport
import com.abdullah.visionbridge.data.diagnostics.DiagnosticHub
import com.abdullah.visionbridge.data.diagnostics.FrameStages
import com.abdullah.visionbridge.data.diagnostics.DiagnosticTrace
import com.abdullah.visionbridge.data.gemini.LiveTransportRouting
import com.abdullah.visionbridge.domain.model.AnalysisMode
import com.abdullah.visionbridge.domain.model.AppSettings
import com.abdullah.visionbridge.domain.model.CaptureProfile
import com.abdullah.visionbridge.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

// ESIGHT_FIXED_VIEWPORT_V370
// SMART_TARGET_INTERRUPTION_V380
class MediaProjectionService : Service() {
    private data class PendingFrame(
        val bitmap: Bitmap,
        val trace: DiagnosticTrace,
        val candidate: FrameBoundCoordinator.Candidate,
    )

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val processing = AtomicBoolean(false)
    private val frameSequence = AtomicLong(0L)
    private val frameChangeDetector = FrameChangeDetector()
    private val cameraViewport = SharedCameraViewport()
    private val sceneSharpness = SharpFrameGate()
    /** The cloud reader is sent the sharpest frame of a moment too: blur costs it letters. */
    private val readingSharpness = SharpFrameGate(maxWaitMs = 600L)
    /** What is being looked at, out of several frames, ready before it is asked for. */
    private val clearView = ClearView()

    /**
     * One tracker per mode, because a scene and a page tolerate very different amounts of residual
     * change. Switching mode leaves the other tracker without a reference, which is the right
     * answer: the first frame after a mode change genuinely is a new target.
     */
    private val textTargetTracker = VisualTargetTracker(
        maximumDissimilarity = TEXT_TARGET_DISSIMILARITY,
        maximumChromaDifference = TEXT_TARGET_CHROMA,
    )
    private val sceneTargetTracker = VisualTargetTracker(
        maximumDissimilarity = SCENE_TARGET_DISSIMILARITY,
        maximumChromaDifference = SCENE_TARGET_CHROMA,
    )

    // Observer-only trackers for Gemini Live. They never gate or cancel capture. A 64px/two-level
    // pyramid keeps motion compensation while avoiding the half-second tracking cost of the old
    // cloud path. Two agreeing frames are still required before a target replacement is believed.
    private val liveTextTargetTracker = VisualTargetTracker(
        maximumDissimilarity = LIVE_TEXT_TARGET_DISSIMILARITY,
        maximumChromaDifference = LIVE_TEXT_TARGET_CHROMA,
        framesToConfirm = 3,
        computationBudgetNanos = 50_000_000,
    )
    private val liveSceneTargetTracker = VisualTargetTracker(
        maximumDissimilarity = LIVE_SCENE_TARGET_DISSIMILARITY,
        maximumChromaDifference = LIVE_SCENE_TARGET_CHROMA,
        framesToConfirm = 4,
        computationBudgetNanos = 50_000_000,
    )
    private var lastSmartTargetTrackAtElapsedMs = 0L
    private val cloudDeparture = FocusDeparture(thresholdMs = 1700L)
    private val localDeparture = FocusDeparture()
    private val frameQueueLock = Any()

    private val container by lazy { (application as VisionBridgeApp).container }
    private val projectionManager by lazy { getSystemService(MediaProjectionManager::class.java) }
    private val notificationManager by lazy { getSystemService(NotificationManager::class.java) }

    @Volatile
    private var activeSettings = AppSettings()

    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var frameJob: Job? = null
    private var settingsJob: Job? = null
    private var pendingFrame: PendingFrame? = null
    private var lastFrameAt = 0L
    private var lastPreviewAt = 0L
    @Volatile private var companionCapture = false
    @Volatile private var companionSession: com.abdullah.visionbridge.companion.CompanionSession? = null
    private var companionSampleAt = -1000L
    private val frameClock = ProjectionFrameClock()
    @Volatile private var sharedContentVisible = true
    private var glassesMissingSince: Long? = null
    private var glassesViewRetired = false
    private var diagnosticSessionOpen = false
    private val reportedCaptureGaps = mutableMapOf<String, Long>()
    private var reportedCompanionSource = false
    private var unavailableFeedSince = 0L
    private var lastUnavailableFeedNoticeAt = 0L
    private var appliedCaptureWidth = 0
    private var appliedCaptureHeight = 0
    private var lastResizeAtElapsedMs = 0L
    private var lastSurfaceRecoveryAtElapsedMs = 0L

    /** Rebuilding the notification before it exists is a no-op that logs a warning; this avoids it. */
    private var foregroundStarted = false

    /** The live region of the mirrored screen, or null while the whole screen is the subject. */
    private var activeViewport: Viewport.Rect? = null
    private var lastViewportProbeAtElapsedMs = 0L

    private var screenHold: android.os.PowerManager.WakeLock? = null
    private var screenStateReceiver: android.content.BroadcastReceiver? = null
    @Volatile private var lastScreenOffAtElapsedMs = 0L

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            // Why Android ended the session, recorded before anything is released. Both automatic
            // stops in the 06 Dec 2026 bundle came 121.7 s after the start, behind a run of fully
            // black frames, which is what a screen timing out looks like; the log could not say so.
            val power = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
            val keyguard = getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
            val interactive = power?.isInteractive
            val locked = keyguard?.isKeyguardLocked
            val now = SystemClock.elapsedRealtime()
            val screenWentOff = interactive == false || locked == true ||
                (lastScreenOffAtElapsedMs > 0L && now - lastScreenOffAtElapsedMs < 5_000L)
            DiagnosticHub.record("PROJECTION_SYSTEM_STOPPED", mapOf(
                "screenInteractive" to interactive,
                "keyguardLocked" to locked,
                "sinceScreenOffMs" to lastScreenOffAtElapsedMs.takeIf { it > 0L }?.let { now - it },
                "screenHoldActive" to (screenHold?.isHeld == true),
                "likelyCause" to if (screenWentOff) "screen_off_or_locked" else "unknown_system_stop",
            ))
            val companionStopped = companionCapture
            releaseProjection(stopProjection = false, reason = "system_stopped_projection")
            if (!companionStopped) postResumeNotification(screenWentOff)
            // Said out loud, and said after the release so the stop-speech inside it cannot cut the
            // notice off. A device session shows the projection dying and then 216 seconds of
            // silence: the message went to a screen, and the person holding the glasses had no way
            // to learn that the app had stopped working. It is spoken on the engine's own scope,
            // which outlives this service.
            val message = when {
                companionStopped -> COMPANION_STOPPED_MESSAGE
                screenWentOff -> SCREEN_LOCK_STOPPED_MESSAGE
                else -> PROJECTION_STOPPED_MESSAGE
            }
            container.say(message)
            container.runtime.stopped(message)
            stopSelf()
        }

        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            sharedContentVisible = isVisible
            if (!isVisible) captureHandler?.post {
                if (!sharedContentVisible) {
                    companionSession?.noImage()
                    if (!companionCapture && mediaProjection != null) {
                        container.coordinator.onVisualTargetChanged(true)
                        container.liveTransport.onVisualTargetChanged(true)
                    }
                }
            }
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            DiagnosticHub.record(
                "CAPTURE_CONTENT_RESIZED",
                mapOf("width" to width, "height" to height, "sdk" to Build.VERSION.SDK_INT),
            )
            if (Build.VERSION.SDK_INT >= 34 && width > 0 && height > 0) {
                captureHandler?.post { resizeCapture(width, height) }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        captureThread = HandlerThread("vision-capture").also { it.start() }
        captureHandler = Handler(captureThread!!.looper)
        settingsJob = serviceScope.launch {
            container.settingsRepository.settings.collectLatest { newSettings ->
                captureHandler?.post { applyCaptureSettings(newSettings) }
            }
        }
        DiagnosticHub.record("CAPTURE_SERVICE_CREATED")
    }

    private fun applyCaptureSettings(newSettings: AppSettings) {
        if (newSettings != activeSettings) {
            DiagnosticHub.record("SETTINGS_CHANGED", settingsMap(newSettings))
        }
        DiagnosticHub.setEvidenceCapture(newSettings.captureFailureEvidence)
        val evidenceChanged =
            newSettings.captureFailureEvidence != activeSettings.captureFailureEvidence
        val viewportPolicyChanged =
            newSettings.viewportMode != activeSettings.viewportMode ||
                newSettings.mode != activeSettings.mode ||
                newSettings.onPhone != activeSettings.onPhone
        if (viewportPolicyChanged) {
            DiagnosticHub.record(
                "VIEWPORT_POLICY_CHANGED",
                mapOf(
                    "oldViewportMode" to activeSettings.viewportMode.name,
                    "newViewportMode" to newSettings.viewportMode.name,
                    "oldAnalysisMode" to activeSettings.mode.name,
                    "newAnalysisMode" to newSettings.mode.name,
                ),
            )
            resetFrameState()
        }
        if (!companionCapture && mediaProjection != null &&
            (viewportPolicyChanged || (activeSettings.speechEnabled && !newSettings.speechEnabled))) {
            container.coordinator.stopSpeech()
            container.phoneLane.stop()
            container.liveTransport.stop("capture_configuration_changed")
            container.runtime.clearDeliveryStatus()
        }
        val modelsChanged = newSettings.previousModels != activeSettings.previousModels
        val networkChoiceChanged = newSettings.onPhone != activeSettings.onPhone
        activeSettings = newSettings
        container.onPhone = newSettings.onPhone
        if (!newSettings.onPhone) container.notices.prepare()
        if (networkChoiceChanged && !newSettings.onPhone) { container.phoneVision.release(); container.phoneHeat.end() }
        if (networkChoiceChanged && newSettings.onPhone && mediaProjection != null) container.phoneHeat.watch()
        // A conversation that is open goes on where the user now wants it.
        if (networkChoiceChanged && companionCapture && companionSession != null) {
            companionSession?.close()
            companionSession = null
            startCompanionSession()
        }
        // Reading and describing open the next turn's session on the chosen model by themselves;
        // the companion holds one session open and has to be told.
        if (modelsChanged) companionSession?.modelsChanged()
        if (!companionCapture && mediaProjection != null) ModeControl.entered(currentMode())
        if (viewportPolicyChanged && !companionCapture && mediaProjection != null) {
            prewarmReadingVerification(newSettings)
        }
        // The notification action carries the state in its label, and that label is the
        // only readout a user gets who reaches the switch through the shade rather than
        // through the accessibility button.
        if ((evidenceChanged || viewportPolicyChanged) && foregroundStarted) startAsForeground()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        DiagnosticHub.record(
            "CAPTURE_SERVICE_COMMAND",
            mapOf("action" to intent?.action, "flags" to flags, "startId" to startId),
        )
        when (intent?.action) {
            ACTION_START -> {
                if (mediaProjection != null) return START_NOT_STICKY
                companionCapture = intent.getBooleanExtra(EXTRA_COMPANION, false)
                try { startAsForeground() } catch (_: SecurityException) {
                    container.runtime.stopped("تعذر بدء المشاركة. تحقق من أذونات الشاشة والميكروفون.")
                    stopSelf()
                    return START_NOT_STICKY
                }
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData = intent.parcelableIntentExtra(EXTRA_RESULT_DATA)
                if (resultCode == Activity.RESULT_OK && resultData != null) {
                    startProjection(resultCode, resultData)
                } else {
                    DiagnosticHub.record("PROJECTION_PERMISSION_REJECTED", mapOf("resultCode" to resultCode))
                    container.runtime.error("لم تمنح إذن مشاركة الشاشة")
                    stopSelf()
                }
            }
            ACTION_START_COMPANION -> {
                if (mediaProjection != null && !companionCapture) {
                    enterCompanion()
                } else if (mediaProjection == null) {
                    stopSelf()
                }
            }
            ACTION_MARK_PROBLEM -> {
                DiagnosticHub.markProblemAsync("تم تحديد لحظة المشكلة من إشعار VisionBridge")
                DiagnosticHub.record("PROBLEM_MARKED_FROM_NOTIFICATION")
                container.runtime.notice("تم تسجيل لحظة المشكلة في ملف التشخيص")
            }
            ACTION_TOGGLE_EVIDENCE -> if (!companionCapture) toggleEvidenceCapture()
            ACTION_REPEAT -> if (!companionCapture && mediaProjection != null) captureHandler?.post {
                if (activeSettings.mode == AnalysisMode.TEXT_READING) {
                    container.coordinator.onVisualTargetChanged(true)
                    container.liveTransport.onVisualTargetChanged(true)
                    if (activeSettings.onPhone) container.phoneLane.again(interrupt = true)
                    lastFrameAt = 0
                    container.runtime.notice("ستُعاد قراءة النص من الصورة التالية")
                }
            }
            ACTION_STOP -> {
                releaseProjection(stopProjection = true, reason = "user_stopped_capture")
                container.runtime.stopped()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * The on-device model is the largest allocation this process ever makes. Holding
     * it after capture ends is what gets a foreground service killed, so it is
     * unloaded on the way out rather than left for the garbage collector.
     */
    override fun onDestroy() {
        if (mediaProjection != null) releaseProjection(stopProjection = true, reason = "service_destroyed")
        settingsJob?.cancel()
        clearView.close()
        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null
        // Bounded, because releasing now waits for any read in flight and this runs on the main
        // thread: an unbounded wait here would be an ANR. If the reader is still busy the sessions
        // are left loaded — they are reused if capture restarts, and reclaimed with the process
        // otherwise, so nothing leaks by giving up.
        runBlocking {
            withTimeoutOrNull(RELEASE_ON_DESTROY_TIMEOUT_MS) {
                container.localOcrEngine.release("capture_service_destroyed")
            } ?: DiagnosticHub.record(
                "PPOCR_RELEASE_ON_DESTROY_TIMED_OUT",
                mapOf("timeoutMs" to RELEASE_ON_DESTROY_TIMEOUT_MS),
            )
        }
        DiagnosticHub.record("CAPTURE_SERVICE_DESTROYED")
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level < TRIM_MEMORY_RUNNING_LOW) return
        DiagnosticHub.record(
            "PPOCR_MEMORY_PRESSURE",
            mapOf("trimLevel" to level, "engineLoaded" to container.localOcrEngine.isLoaded),
        )
        // Release the sessions rather than be killed mid-sentence. The next frame reloads them,
        // which for four small models is a fraction of a second.
        serviceScope.launch { container.localOcrEngine.release("system_memory_pressure") }
    }

    private fun startProjection(resultCode: Int, resultData: Intent) {
        if (mediaProjection != null) {
            DiagnosticHub.record("PROJECTION_START_IGNORED", mapOf("reason" to "already_running"))
            return
        }
        runCatching {
            sharedContentVisible = true
            frameClock.reset()
            glassesMissingSince = null
            glassesViewRetired = false
            cameraViewport.reset()
            openCaptureDiagnostics()

            val projection = projectionManager.getMediaProjection(resultCode, resultData)
                ?: error("تعذر إنشاء جلسة MediaProjection")
            mediaProjection = projection
            projection.registerCallback(projectionCallback, captureHandler)
            holdScreenOn()

            val (width, height, density) = initialCaptureSize()
            val reader = createImageReader(width, height)
            imageReader = reader
            virtualDisplay = projection.createVirtualDisplay(
                "VisionBridgeCapture",
                width,
                height,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                captureHandler,
            ) ?: error("تعذر إنشاء سطح MediaProjection")

            appliedCaptureWidth = width
            appliedCaptureHeight = height
            resetFrameState()
            container.coordinator.reset()
            if (companionCapture) startCompanionSession()
            else {
                container.runtime.started()
                serviceScope.launch { container.liveTransport.preconnect(activeSettings) }
                prewarmReadingVerification(activeSettings)
                if (activeSettings.onPhone) serviceScope.launch { container.localOcrEngine.ensureLoaded(); container.phoneVision.prepare() }
            }
            if (activeSettings.onPhone) container.phoneHeat.watch()
            ModeControl.attach(modeSwitcher, currentMode())
            FloatingModeButton.show(this) { message -> container.say(message) }
            DiagnosticHub.record(
                "PROJECTION_STARTED",
                settingsMap(activeSettings) + mapOf(
                    "width" to width,
                    "height" to height,
                    "densityDpi" to density,
                    "imageReaderMaxImages" to 3,
                ),
            )
        }.onFailure { error ->
            DiagnosticHub.failure("START_PROJECTION", error, settingsMap(activeSettings))
            container.runtime.error(error.message ?: "تعذر بدء مشاركة الشاشة")
            releaseProjection(stopProjection = true, reason = "projection_start_failed")
            stopSelf()
        }
    }

    private fun openCaptureDiagnostics() {
        reportedCaptureGaps.clear()
        reportedCompanionSource = false
        runBlocking(Dispatchers.IO) {
            val mode = if (companionCapture) "SIGHT_COMPANION" else activeSettings.mode.name
            DiagnosticHub.startSession(settingsMap(activeSettings) + ("captureMode" to mode))
            DiagnosticHub.record("CAPTURE_MODE_OPENED", mapOf("captureMode" to mode,
                "speechEnabled" to activeSettings.speechEnabled, "onPhone" to activeSettings.onPhone))
        }
        diagnosticSessionOpen = true
    }

    private fun prewarmReadingVerification(settings: AppSettings) {
        if (settings.mode != AnalysisMode.TEXT_READING || !LiveTransportRouting.carriedByLive(settings)) return
        serviceScope.launch {
            val start = SystemClock.elapsedRealtime()
            val ready = container.localOcrEngine.ensureLoaded().isSuccess
            DiagnosticHub.record("LIVE_OCR_PREWARM", mapOf("ready" to ready,
                "elapsedMs" to SystemClock.elapsedRealtime() - start))
        }
    }

    private fun reportCaptureGap(reason: String) {
        val now = SystemClock.elapsedRealtime()
        val previous = reportedCaptureGaps[reason]
        if (previous != null && now - previous < 5000L) return
        reportedCaptureGaps[reason] = now
        DiagnosticHub.record("CAPTURE_INPUT_GAP", mapOf("reason" to reason,
            "captureMode" to if (companionCapture) "SIGHT_COMPANION" else activeSettings.mode.name))
    }

    /** Hands the running capture to the companion; true when the microphone could be opened. */
    private fun enterCompanion(): Boolean {
        if (mediaProjection == null || companionCapture) return false
        companionCapture = true
        return try {
            startAsForeground()
            captureHandler?.post {
                if (mediaProjection != null && companionSession == null) {
                    frameJob?.cancel()
                    synchronized(frameQueueLock) {
                        pendingFrame?.bitmap?.recycle()
                        pendingFrame = null
                    }
                    container.coordinator.stopSpeech()
                    container.phoneLane.stop()
                    container.liveTransport.stop("companion_handover")
                    if (diagnosticSessionOpen) {
                        diagnosticSessionOpen = false
                        runBlocking(Dispatchers.IO) { DiagnosticHub.endSession("companion_handover") }
                    }
                    openCaptureDiagnostics()
                    startCompanionSession()
                    ModeControl.entered(ModeControl.Mode.COMPANION)
                }
            }
            true
        } catch (_: SecurityException) {
            companionCapture = false
            container.runtime.notice(COMPANION_MICROPHONE_REFUSED)
            container.say(COMPANION_MICROPHONE_REFUSED)
            false
        }
    }

    /**
     * Returns the running capture from the companion to reading or description, on the same
     * screen-share permission: the companion is closed, the foreground service gives up the
     * microphone, and analysis starts again in [mode].
     */
    private fun leaveCompanion(mode: AnalysisMode) {
        if (!companionCapture) return
        captureHandler?.post {
            if (mediaProjection == null) return@post
            companionSession?.close()
            companionSession = null
            companionCapture = false
            if (diagnosticSessionOpen) {
                diagnosticSessionOpen = false
                runBlocking(Dispatchers.IO) { DiagnosticHub.endSession("companion_left") }
            }
            val settings = activeSettings.copy(mode = mode)
            activeSettings = settings
            runCatching { startAsForeground() }
            resetFrameState()
            container.coordinator.reset()
            openCaptureDiagnostics()
            holdScreenOn()
            container.runtime.started()
            container.runtime.setAnalysing(true)
            serviceScope.launch {
                container.settingsRepository.setMode(mode)
                container.liveTransport.preconnect(settings)
            }
            prewarmReadingVerification(settings)
            ModeControl.entered(if (mode == AnalysisMode.TEXT_READING) ModeControl.Mode.READING else ModeControl.Mode.DESCRIPTION)
        }
    }

    /** Carries out a press of the mode button or the accessibility shortcut. */
    private val modeSwitcher = object : ModeControl.Switcher {
        override fun switchTo(mode: ModeControl.Mode) {
            DiagnosticHub.record("MODE_SWITCH_REQUESTED", mapOf("to" to mode.name, "fromCompanion" to companionCapture))
            when (mode) {
                ModeControl.Mode.COMPANION -> if (!enterCompanion()) return
                ModeControl.Mode.READING, ModeControl.Mode.DESCRIPTION -> {
                    val target = if (mode == ModeControl.Mode.READING) AnalysisMode.TEXT_READING else AnalysisMode.SCENE_DESCRIPTION
                    if (companionCapture) {
                        leaveCompanion(target)
                    } else {
                        container.coordinator.stopSpeech()
                        container.phoneLane.stop()
                        container.liveTransport.stop("mode_switched")
                        container.runtime.setAnalysing(true)
                        serviceScope.launch { container.settingsRepository.setMode(target) }
                        ModeControl.entered(mode)
                    }
                }
            }
            container.runtime.notice(mode.announcement)
            container.say(mode.announcement)
        }

        override fun hush() {
            val companion = companionSession
            val message = if (companionCapture && companion != null) {
                if (companion.toggleMicrophone()) SpokenNotices.MICROPHONE_CLOSED else SpokenNotices.MICROPHONE_OPEN
            } else {
                // Stops what is being said and does not read the same view again.
                container.coordinator.stopSpeech()
                if (activeSettings.onPhone) container.phoneLane.hush() else container.liveTransport.silence()
                SpokenNotices.SILENCED
            }
            DiagnosticHub.record("MODE_BUTTON_HUSH", mapOf("companion" to companionCapture))
            container.runtime.notice(message)
            container.say(message)
        }
    }

    private fun startCompanionSession() {
        container.runtime.started(true)
        if (activeSettings.onPhone) {
            companionSession = com.abdullah.visionbridge.data.phone.PhoneCompanion(container.smallReader, container.phoneVision, container.phoneVoice, clearView,
                status = container.runtime::notice,
                pauseMs = { if (getSharedPreferences("sight_companion_preferences", MODE_PRIVATE).getString("pace", null) == "extra_patient") 2_600 else 1_400 },
                thinking = { com.abdullah.visionbridge.companion.CompanionEarcons.preview(com.abdullah.visionbridge.companion.CompanionEarcons.Tone.THINKING) },
                ready = { com.abdullah.visionbridge.companion.CompanionEarcons.preview(com.abdullah.visionbridge.companion.CompanionEarcons.Tone.READY) })
                .also { it.start() }
            return
        }
        // The companion is sent the print enlarged with the first question, so what finds it has to be ready.
        serviceScope.launch { container.localOcrEngine.ensureLoaded() }
        var lastAudibleNotice = -30_000L
        lateinit var session: SightCompanion
        session = SightCompanion(this, container.apiKeyStore, status = { message ->
            container.runtime.notice(message)
            if (message.startsWith("الرفيق ينتظر") || message.startsWith("انقطع")) {
                serviceScope.launch {
                    kotlinx.coroutines.delay(5_000)
                    val now = SystemClock.elapsedRealtime()
                    if (companionSession === session && container.runtime.state.value.status == message &&
                        now - lastAudibleNotice >= 30_000) {
                        lastAudibleNotice = now
                        container.say(message)
                    }
                }
            }
        }, readText = { image -> container.exactLines(image) },
            locateText = { image -> container.locateText(image) },
            legibility = container::legibility,
            views = clearView,
            voice = { com.abdullah.visionbridge.data.gemini.LiveVoices.resolve(activeSettings.liveVoice) },
            speechRate = { activeSettings.speechRate },
            previousModels = { activeSettings.previousModels },
            announce = { message ->
                container.runtime.notice(message)
                container.say(message)
            },
            chooseVoice = { chosen -> serviceScope.launch { container.settingsRepository.setLiveVoice(chosen) } },
            terminal = { reason ->
            Handler(mainLooper).post {
                if (companionSession === session) {
                    releaseProjection(true, "companion_unavailable")
                    container.runtime.stopped(reason)
                    container.say(reason)
                    stopSelf()
                }
            }
        })
        companionSession = session
        session.start()
    }

    private fun createImageReader(width: Int, height: Int): ImageReader =
        ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3).apply {
            setOnImageAvailableListener({ reader -> consumeLatestFrame(reader) }, captureHandler)
        }

    private fun consumeLatestFrame(reader: ImageReader) {
        val image = runCatching { reader.acquireLatestImage() }.getOrElse { error ->
            DiagnosticHub.failure("ACQUIRE_LATEST_IMAGE", error)
            return
        } ?: return
        if (reader !== imageReader || !sharedContentVisible) {
            image.close()
            reportCaptureGap(if (reader !== imageReader) "retired_surface" else "shared_window_hidden")
            return
        }
        val acquiredAtEpochMs = System.currentTimeMillis()
        val acquiredAtElapsedNanos = SystemClock.elapsedRealtimeNanos()
        val captured = frameClock.capturedAt(image.timestamp, System.nanoTime(), acquiredAtElapsedNanos,
            acquiredAtEpochMs * 1_000_000L)
        if (captured == null) { image.close(); reportCaptureGap("producer_timestamp_rejected"); return }
        val ageMs = acquiredAtElapsedNanos / 1_000_000L - captured
        val frameId = String.format(Locale.US, "F%09d", frameSequence.incrementAndGet())
        val trace = DiagnosticTrace(
            traceId = "T-$frameId-$acquiredAtElapsedNanos",
            frameId = frameId,
            capturedAtEpochMs = acquiredAtEpochMs - ageMs,
            capturedAtElapsedNanos = captured * 1_000_000L,
        )
        if (!companionCapture) DiagnosticHub.observeTrace(trace)
        if (companionCapture) {
            image.use {
                val session = companionSession ?: return
                val elapsed = SystemClock.elapsedRealtime()
                if (elapsed - companionSampleAt < 210L) return
                companionSampleAt = elapsed
                val source = runCatching { ImageFrameConverter.toBitmap(it) }.getOrNull() ?: run {
                    reportCaptureGap("bitmap_conversion_failed")
                    return
                }
                // The companion keeps no screen record, except in the comprehensive diagnostics the
                // user switched on for a field test: then its screen timeline is kept like the others.
                if (com.abdullah.visionbridge.data.diagnostics.DiagnosticProfile.comprehensive) {
                    DiagnosticHub.timelineFrame(source, frameId, mapOf("mode" to "COMPANION"))
                }
                if (repairIfDisplaced(source)) {
                    source.recycle()
                    session.obscuredView()
                    return
                }
                val view = cropToViewport(source, trace, privateSession = true)
                if (view == null) {
                    reportCaptureGap("camera_view_unavailable")
                    session.obscuredView()
                } else try {
                    if (!reportedCompanionSource) {
                        reportedCompanionSource = true
                        DiagnosticHub.record("COMPANION_CAPTURE_INPUT", mapOf("width" to view.width,
                            "height" to view.height, "ageMs" to ageMs))
                    }
                    clearView.offer(view, captured)
                    session.frame(view, captured)
                } finally { view.recycle() }
            }
            return
        }
        val imageTimestampNanos=image.timestamp
        val conversionStarted = SystemClock.elapsedRealtimeNanos()
        val bitmap = try {
            ImageFrameConverter.toBitmap(image)
        } catch (error: Throwable) {
            image.close()
            DiagnosticHub.failure("IMAGE_TO_BITMAP", error, trace.fields())
            container.runtime.error(error.message ?: "تعذر تجهيز لقطة الشاشة للتحليل")
            return
        }
        image.close()
        val conversionMs = (SystemClock.elapsedRealtimeNanos() - conversionStarted) / 1_000_000.0
        FrameStages.record(trace,"capture",acquiredAtElapsedNanos,extra=mapOf(
            "imageTimestampNanos" to imageTimestampNanos,"captureClockBasis" to if (imageTimestampNanos == 0L) "image_reader_acquisition" else "producer"))
        val settings = activeSettings
        // Capture scheduling is independent of speech; every cloud request owns one image.
        // One rule decides the lane, shared with the transport that would otherwise refuse the
        // frame after it arrived. Both cloud modes use the live transport.
        val cloudLive = LiveTransportRouting.carriedByLive(settings)
        val now = System.currentTimeMillis()

        DiagnosticHub.record(
            "FRAME_ACQUIRED",
            trace.fields(
                mapOf(
                    "width" to bitmap.width,
                    "height" to bitmap.height,
                    "allocationBytes" to bitmap.allocationByteCount,
                    "conversionMs" to conversionMs,
                    "mode" to settings.mode.name,
                    "captureProfile" to settings.captureProfile.name,
                ),
            ),
        )

        val minimumInterval = when {
            // SMART_TARGET_SCENE_OBSERVER_RATE_V381: sample locally for target switching at
            // ~4 Hz. GeminiLiveSession still enforces its own 1 FPS transport limit, so this
            // improves interruption reaction time without increasing model traffic.
            cloudLive && settings.mode == AnalysisMode.SCENE_DESCRIPTION -> 260L
            cloudLive -> 120L
            settings.mode == AnalysisMode.SCENE_DESCRIPTION -> SCENE_FRAME_INTERVAL_MS
            settings.captureProfile == CaptureProfile.FAST_TEXT -> FAST_FRAME_INTERVAL_MS
            else -> STABLE_FRAME_INTERVAL_MS
        }
        // The shortcut's stopped position. Checked before any measurement, so "stopped" costs
        // nothing and cannot be heard: no detection, no tracking, no model, no speech.
        if (!container.runtime.analysing.value) {
            recordDroppedFrame(bitmap, trace, "analysis_stopped_by_user", emptyMap())
            bitmap.recycle()
            return
        }

        // TEN_MINUTE_DIAGNOSTIC_TIMELINE_V382: this happens before the normal analysis throttle.
        // Therefore unchanged pages and frames later rejected by the detector remain represented
        // across the full ten-minute diagnostic window when the user explicitly enables images.
        DiagnosticHub.timelineFrame(
            bitmap = bitmap,
            frameId = trace.frameId,
            fields = trace.fields(
                mapOf(
                    "mode" to settings.mode.name,
                    "captureProfile" to settings.captureProfile.name,
                    "captureWidth" to bitmap.width,
                    "captureHeight" to bitmap.height,
                ),
            ),
        )

        val intervalSincePrevious = if (lastFrameAt == 0L) Long.MAX_VALUE else now - lastFrameAt
        if (intervalSincePrevious < minimumInterval) {
            recordDroppedFrame(
                bitmap,
                trace,
                "capture_interval_throttle",
                mapOf(
                    "minimumIntervalMs" to minimumInterval,
                    "actualIntervalMs" to intervalSincePrevious,
                ),
            )
            bitmap.recycle()
            return
        }

        if (repairIfDisplaced(bitmap)) { bitmap.recycle(); return }

        // Measure quality and focus on the same pixels that will reach either reader.
        val view = cropToViewport(bitmap, trace) ?: return
        if ((cloudLive || settings.onPhone) && settings.mode == AnalysisMode.TEXT_READING) clearView.offer(view, captured)
        val detectorStarted = SystemClock.elapsedRealtimeNanos()
        // Usability is cheap. QualityRetryPolicy handles stability/retries for both cloud and local
        // text, so an early detector acceptance cannot latch an unreadable stable target.
        val changeDecision=frameChangeDetector.evaluateFast(view,0.0,0.0)
        val detectorMs=(SystemClock.elapsedRealtimeNanos()-detectorStarted)/1_000_000.0
        FrameStages.record(trace,"changeDetection",detectorStarted)
        val changeThresholds=Pair(0.0,0.0)
        val changeFields = mapOf(
            "shouldAnalyze" to changeDecision.accepted,
            "decisionReason" to changeDecision.reason,
            "meanAbsoluteDifference" to changeDecision.meanAbsoluteDifference,
            "changedPixelRatio" to changeDecision.changedPixelRatio,
            "minimumMeanDifference" to changeThresholds.first,
            "minimumChangedRatio" to changeThresholds.second,
            "candidateMeanAbsoluteDifference" to changeDecision.candidateMeanAbsoluteDifference,
            "candidateChangedPixelRatio" to changeDecision.candidateChangedPixelRatio,
            "candidateStableElapsedMs" to changeDecision.candidateStableElapsedMs,
            "requiredStableMs" to 0L,
            "thresholdLogic" to "QUALITY_CANDIDATE_POLICY",
            "detectorMs" to detectorMs,
            "mode" to settings.mode.name,
            "captureProfile" to settings.captureProfile.name,
        )

        DiagnosticHub.record("FRAME_CHANGE_DECISION", trace.fields(changeFields))
        observeVisualFeedHealth(changeDecision, now, trace)

        if (!changeDecision.accepted) {
            // A frame the app calls unusable is exactly the frame worth keeping: "the mirror is
            // black" and "the room is dark" produce the same measurements and need opposite
            // repairs, and only the picture separates them.
            if (changeDecision.reason.startsWith("quality_")) {
                DiagnosticHub.evidence(
                    bitmap = view,
                    frameId = trace.frameId,
                    reason = changeDecision.reason,
                    fields = mapOf(
                        "captureWidth" to appliedCaptureWidth,
                        "captureHeight" to appliedCaptureHeight,
                        "sinceLastResizeMs" to
                            if (lastResizeAtElapsedMs > 0L) {
                                SystemClock.elapsedRealtime() - lastResizeAtElapsedMs
                            } else {
                                null
                            },
                    ),
                )
            }
            recordDroppedFrame(view, trace, "change_detector_rejected", changeFields)
            view.recycle()
            return
        }
        unavailableFeedSince = 0L
        glassesViewRetired = false
        container.coordinator.imageAvailable()
        lastFrameAt = now

        val scene = settings.mode == AnalysisMode.SCENE_DESCRIPTION

        if (settings.onPhone) {
            // The lane looks after itself: what is a new page, what was missed of this one, when to look again.
            try { container.phoneLane.frame(view, captured, settings, clearView) } finally { view.recycle() }
            return
        }

        if (cloudLive) {
            // Smart Target observes independently of the one-active/one-pending analysis lane.
            // A confirmed replacement invalidates output and cancels its request immediately.
            val smartNow = SystemClock.elapsedRealtime()
            val smartDue = lastSmartTargetTrackAtElapsedMs == 0L ||
                smartNow - lastSmartTargetTrackAtElapsedMs >= SMART_TARGET_TRACK_INTERVAL_MS
            val smartDecision = if (smartDue) {
                lastSmartTargetTrackAtElapsedMs = smartNow
                val smartTracker = if (scene) liveSceneTargetTracker else liveTextTargetTracker
                val smartStarted = SystemClock.elapsedRealtimeNanos()
                val decision = smartTracker.evaluate(
                    BitmapFrames.trackedFrame(
                        view,
                        baseSize = SMART_TARGET_BASE_SIZE,
                        depth = SMART_TARGET_PYRAMID_DEPTH,
                        center = !scene,
                    ),
                )
                val smartTrackingMs =
                    (SystemClock.elapsedRealtimeNanos() - smartStarted) / 1_000_000.0
                FrameStages.record(trace,"tracking",smartStarted)
                if (!scene && cloudDeparture.observe(decision.reason, smartNow)) {
                    container.coordinator.onVisualTargetChanged(settings.interruptSpeechOnVisualChange)
                    container.liveTransport.onVisualTargetChanged(settings.interruptSpeechOnVisualChange)
                }
                val policy = SmartTargetInterruptionPolicy.evaluate(decision, settings.mode)
                DiagnosticHub.record(
                    "SMART_TARGET_POLICY_DECISION",
                    trace.fields(
                        mapOf(
                            "lane" to "FRAME_BOUND_GEMINI",
                            "action" to policy.action.name,
                            "policyReason" to policy.reason,
                            "confidence" to policy.confidence,
                            "trackerReason" to decision.reason,
                            "targetChanged" to decision.targetChanged,
                            "targetTrackId" to decision.trackId,
                            "structuralDissimilarity" to decision.dissimilarity,
                            "unalignedDissimilarity" to decision.unalignedDissimilarity,
                            "chromaDifference" to decision.chromaDifference,
                            "alignmentCoverage" to decision.coverage,
                            "registrationMethod" to decision.method,
                            "motionTranslationX" to decision.translationX,
                            "motionTranslationY" to decision.translationY,
                            "motionScale" to decision.scale,
                            "motionRotationDegrees" to decision.rotationDegrees,
                            "consecutiveCandidateFrames" to decision.consecutiveCandidateFrames,
                            "trackingMs" to smartTrackingMs,
                            "observerOnly" to false,
                            "computationBudgetMs" to 50,
                        ),
                    ),
                )
                if (policy.action != SmartTargetInterruptionPolicy.Action.NONE) {
                    val interruptNow = settings.interruptSpeechOnVisualChange &&
                        policy.action == SmartTargetInterruptionPolicy.Action.IMMEDIATE
                    // The transport still hears the full decision, so a strong change sends the
                    // new view at once. Whether the voice stops is the policy's call: a reading is
                    // cut by a different page arriving, not by the camera moving.
                    container.coordinator.onVisualTargetChanged(
                        interruptNow,
                    )
                    container.liveTransport.onVisualTargetChanged(interruptNow)
                    DiagnosticHub.record(
                        "SMART_TARGET_TRANSITION_APPLIED",
                        trace.fields(
                            mapOf(
                                "lane" to "GEMINI_LIVE",
                                "action" to policy.action.name,
                                "interruptSettingEnabled" to settings.interruptSpeechOnVisualChange,
                                "speechInterruptedNow" to interruptNow,
                                "liveGenerationInvalidated" to true,
                                "latestFrameWillWin" to true,
                            ),
                        ),
                    )
                }
                decision
            } else {
                null
            }

            if (cloudDeparture.searching || smartDecision?.reason == "awaiting_target_consensus") {
                view.recycle()
                return
            }

            run {
                val gateForMode = if (scene) sceneSharpness else readingSharpness
                if (smartDecision?.targetChanged == true) gateForMode.reset()
                val sharpness = SharpFrameGate.sharpness(view)
                if (!gateForMode.admit(sharpness, SystemClock.elapsedRealtime())) {
                    recordDroppedFrame(view, trace, "blurred_waiting_for_sharper", mapOf("sharpness" to sharpness))
                    view.recycle()
                    return
                }
            }

            DiagnosticHub.record(
                "VISUAL_TARGET_DECISION",
                trace.fields(
                    mapOf(
                        "targetChanged" to (smartDecision?.targetChanged ?: false),
                        "decisionReason" to (smartDecision?.reason ?: "smart_target_observer_throttled"),
                        "targetTrackId" to smartDecision?.trackId,
                        "registrationMethod" to (smartDecision?.method ?: "SMART_OBSERVER_THROTTLED"),
                        "trackingMs" to 0.0,
                        "cloudLiveDirect" to true,
                        "liveTransport" to container.liveTransport.servingModel(),
                        "smartTargetObserver" to true,
                        "backpressure" to "LIVE_LATEST_FRAME_ONLY",
                    ),
                ),
            )
            val ticket = container.liveTransport.reserveFrame(settings)
            if (ticket == null) {
                // A page being read is followed: what passes the camera meanwhile is read next.
                if (!scene) container.liveTransport.watchPage(view, captured, settings, clearView)
                DiagnosticHub.record(
                    "FRAME_SKIPPED",
                    trace.fields(
                        mapOf(
                            "reason" to "live_turn_or_video_interval",
                            "cloudLiveDirect" to true,
                            "transport" to container.liveTransport.servingModel(),
                        ),
                    ),
                )
                view.recycle()
                return
            }

            DiagnosticHub.frame(
                bitmap = view,
                frameId = frameId,
                stage = "selected_input",
                metadata = trace.fields(
                    mapOf(
                        "mode" to settings.mode.name,
                        "captureProfile" to settings.captureProfile.name,
                        "targetChanged" to (smartDecision?.targetChanged ?: false),
                        "cloudLiveDirect" to true,
                        "liveTransport" to container.liveTransport.servingModel(),
                        "smartTargetObserver" to true,
                        "frameMeanAbsoluteDifference" to changeDecision.meanAbsoluteDifference,
                        "frameChangedPixelRatio" to changeDecision.changedPixelRatio,
                    ),
                ),
            )

            DiagnosticHub.record(
                "FRAME_SELECTED_FOR_ANALYSIS",
                trace.fields(
                    mapOf(
                        "cloudLiveDirect" to true,
                        "transport" to container.liveTransport.servingModel(),
                        "nativeAudio" to settings.speechEnabled,
                    ),
                ),
            )
            val submittedGeneration = container.runtime.turnGate.generation()
            serviceScope.launch {
                try {
                    val sent = container.liveTransport.submitFrame(view, trace, settings, ticket, submittedGeneration,
                        views = if (scene) null else clearView)
                    if (!sent && !companionCapture && mediaProjection != null &&
                        submittedGeneration == container.runtime.turnGate.generation()) {
                        container.runtime.liveStatus(streaming = false, exactText = false)
                        DiagnosticHub.record("LIVE_AWAITING_RECONNECT", trace.fields())
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    DiagnosticHub.failure("LIVE_SUBMISSION", error, trace.fields())
                } finally { view.recycle() }
            }
            return
        }

        val tracker = if (scene) sceneTargetTracker else textTargetTracker
        val trackingStarted = SystemClock.elapsedRealtimeNanos()
        val targetDecision = tracker.evaluate(BitmapFrames.trackedFrame(view))
        val trackingMs = (SystemClock.elapsedRealtimeNanos() - trackingStarted) / 1_000_000.0
        FrameStages.record(trace,"tracking",trackingStarted)
        if (localDeparture.observe(targetDecision.reason, SystemClock.elapsedRealtime())) {
            container.coordinator.onVisualTargetChanged(settings.interruptSpeechOnVisualChange)
        }
        if (localDeparture.searching) { view.recycle(); return }
        val visualTargetChanged = targetDecision.targetChanged
        DiagnosticHub.record(
            "VISUAL_TARGET_DECISION",
            trace.fields(
                mapOf(
                    "targetChanged" to visualTargetChanged,
                    "decisionReason" to targetDecision.reason,
                    "targetTrackId" to targetDecision.trackId,
                    // What is left after the frames have been registered onto each other, measured
                    // structurally rather than as a pixel difference. The unaligned figure is kept
                    // beside it because it is what the previous build decided on, so a bundle from
                    // the field shows directly how often the two disagree.
                    "structuralDissimilarity" to targetDecision.dissimilarity,
                    "unalignedDissimilarity" to targetDecision.unalignedDissimilarity,
                    "chromaDifference" to targetDecision.chromaDifference,
                    "alignmentCoverage" to targetDecision.coverage,
                    "registrationMethod" to targetDecision.method,
                    "motionTranslationX" to targetDecision.translationX,
                    "motionTranslationY" to targetDecision.translationY,
                    "motionScale" to targetDecision.scale,
                    "motionRotationDegrees" to targetDecision.rotationDegrees,
                    "motionProjective" to targetDecision.projective,
                    "featureInlierRatio" to targetDecision.featureInlierRatio,
                    "consecutiveCandidateFrames" to targetDecision.consecutiveCandidateFrames,
                    "maximumDissimilarity" to
                        if (scene) SCENE_TARGET_DISSIMILARITY else TEXT_TARGET_DISSIMILARITY,
                    "trackingMs" to trackingMs,
                ),
            ),
        )
        val localSmartPolicy = SmartTargetInterruptionPolicy.evaluate(targetDecision, settings.mode)
        DiagnosticHub.record(
            "SMART_TARGET_POLICY_DECISION",
            trace.fields(
                mapOf(
                    "lane" to "LOCAL_PPOCR",
                    "action" to localSmartPolicy.action.name,
                    "policyReason" to localSmartPolicy.reason,
                    "confidence" to localSmartPolicy.confidence,
                    "trackerReason" to targetDecision.reason,
                    "targetChanged" to visualTargetChanged,
                    "targetTrackId" to targetDecision.trackId,
                    "structuralDissimilarity" to targetDecision.dissimilarity,
                    "unalignedDissimilarity" to targetDecision.unalignedDissimilarity,
                    "chromaDifference" to targetDecision.chromaDifference,
                    "alignmentCoverage" to targetDecision.coverage,
                    "registrationMethod" to targetDecision.method,
                    "trackingMs" to trackingMs,
                ),
            ),
        )
        if (localSmartPolicy.action != SmartTargetInterruptionPolicy.Action.NONE) {
            val interruptNow = settings.interruptSpeechOnVisualChange &&
                localSmartPolicy.action == SmartTargetInterruptionPolicy.Action.IMMEDIATE
            container.coordinator.onVisualTargetChanged(interruptNow)
            DiagnosticHub.record(
                "SMART_TARGET_TRANSITION_APPLIED",
                trace.fields(
                    mapOf(
                        "lane" to "LOCAL_PPOCR",
                        "action" to localSmartPolicy.action.name,
                        "interruptSettingEnabled" to settings.interruptSpeechOnVisualChange,
                        "speechInterruptedNow" to true,
                    ),
                ),
            )
        }

        val candidate=container.coordinator.candidate(view,trace,settings,targetDecision)
        DiagnosticHub.frame(
            bitmap = view,
            frameId = frameId,
            stage = "selected_input",
            metadata = candidate.trace.fields(
                mapOf(
                    "mode" to settings.mode.name,
                    "captureProfile" to settings.captureProfile.name,
                    "targetChanged" to visualTargetChanged,
                    "frameMeanAbsoluteDifference" to changeDecision.meanAbsoluteDifference,
                    "frameChangedPixelRatio" to changeDecision.changedPixelRatio,
                ),
            ),
        )
        DiagnosticHub.record("FRAME_SELECTED_FOR_ANALYSIS", candidate.trace.fields())
        submitLatestFrame(PendingFrame(view, candidate.trace, candidate))
    }

    private fun observeVisualFeedHealth(
        decision: FrameChangeDetector.Decision,
        now: Long,
        trace: DiagnosticTrace,
    ) {
        val unavailable = decision.reason == "quality_almost_black" ||
            decision.reason == "quality_blank_low_contrast"
        if (!unavailable) {
            if (!decision.reason.startsWith("quality_")) unavailableFeedSince = 0L
            return
        }

        if (unavailableFeedSince == 0L) unavailableFeedSince = now
        val unavailableForMs = now - unavailableFeedSince
        if (unavailableForMs >= 450 && !glassesViewRetired) {
            glassesViewRetired = true
            container.coordinator.imageUnavailable()
            container.liveTransport.onVisualTargetChanged(true)
            if (activeSettings.onPhone) container.phoneLane.again(interrupt = true)
        }
        if (
            unavailableForMs < UNAVAILABLE_FEED_NOTICE_AFTER_MS ||
            now - lastUnavailableFeedNoticeAt < UNAVAILABLE_FEED_NOTICE_REPEAT_MS
        ) return

        lastUnavailableFeedNoticeAt = now
        // Recorded together because they are what separates the possible causes. Diagnostics from a
        // real session show the black period beginning within 0.3 s of a rotation and ending within
        // 0.4 s of the next one, twice, with every black frame in landscape and none in portrait —
        // a pattern no screen timeout produces. The display state and the capture geometry are kept
        // so the next bundle can tell a blank mirror from a genuinely dark scene without guessing.
        val interactive = runCatching {
            getSystemService(PowerManager::class.java)?.isInteractive
        }.getOrNull()
        val elapsed = SystemClock.elapsedRealtime()
        DiagnosticHub.record(
            "VISUAL_FEED_UNAVAILABLE_NOTICE_TRIGGERED",
            trace.fields(
                mapOf(
                    "decisionReason" to decision.reason,
                    "unavailableForMs" to unavailableForMs,
                    "displayInteractive" to interactive,
                    "captureWidth" to appliedCaptureWidth,
                    "captureHeight" to appliedCaptureHeight,
                    "landscapeCapture" to (appliedCaptureWidth > appliedCaptureHeight),
                    "sinceLastResizeMs" to
                        if (lastResizeAtElapsedMs > 0L) elapsed - lastResizeAtElapsedMs else null,
                ),
            ),
        )

        // Try to repair the capture before blaming anything the user can act on. A blank mirror and
        // a dark room look identical in pixels, but only one of them is fixable from here.
        val mayRecover = interactive != false &&
            elapsed - lastSurfaceRecoveryAtElapsedMs >= SURFACE_RECOVERY_COOLDOWN_MS
        if (mayRecover) {
            lastSurfaceRecoveryAtElapsedMs = elapsed
            captureHandler?.post { refreshCaptureSurfaceAfterBlackFeed() }
        }

        val message = when {
            interactive == false -> SCREEN_OFF_MESSAGE
            mayRecover -> VISUAL_FEED_RECOVERING_MESSAGE
            else -> VISUAL_FEED_UNAVAILABLE_MESSAGE
        }
        DiagnosticHub.record(
            "SYSTEM_NOTICE_PUBLISHED",
            mapOf("code" to "VISUAL_FEED_UNAVAILABLE", "text" to message),
        )
        container.runtime.notice(message)
        // The outage announcement is shared with the post-crop check and occurs only once.
    }

    private fun recordDroppedFrame(
        bitmap: Bitmap,
        trace: DiagnosticTrace,
        reason: String,
        extra: Map<String, Any?> = emptyMap(),
    ) {
        DiagnosticHub.record("FRAME_DROPPED", trace.fields(mapOf("reason" to reason) + extra))
        val now = System.currentTimeMillis()
        if (now - lastPreviewAt >= DROPPED_PREVIEW_INTERVAL_MS) {
            lastPreviewAt = now
            DiagnosticHub.preview(bitmap, trace.frameId, reason, trace.fields(extra))
        }
    }

    private fun submitLatestFrame(frame: PendingFrame) {
        val launchNow = synchronized(frameQueueLock) {
            if (processing.compareAndSet(false, true)) {
                DiagnosticHub.record("FRAME_QUEUE_BYPASSED", frame.trace.fields())
                true
            } else {
                pendingFrame?.let { old ->
                    fun ranked(f:PendingFrame)=PendingCandidatePolicy.Candidate(f.candidate.turn.visualGeneration,
                        f.candidate.turn.capturedAtNanos,f.candidate.quality)
                    val selection=PendingCandidatePolicy.choose(ranked(old),ranked(frame))
                    if(!selection.replace) {
                        DiagnosticHub.record("FRAME_SKIPPED",frame.trace.fields(mapOf("reason" to selection.reason)))
                        frame.bitmap.recycle()
                        return@synchronized false
                    }
                    DiagnosticHub.record(
                        "FRAME_DROPPED",
                        old.trace.fields(
                            mapOf(
                                "reason" to selection.reason,
                                "replacementFrameId" to frame.trace.frameId,
                            ),
                        ),
                    )
                    old.bitmap.recycle()
                }
                pendingFrame = frame
                DiagnosticHub.record("FRAME_QUEUED_AS_LATEST", frame.trace.fields())
                false
            }
        }
        if (launchNow) launchFrame(frame)
    }

    private fun launchFrame(frame: PendingFrame) {
        frameJob = serviceScope.launch {
            val dispatchStarted = SystemClock.elapsedRealtimeNanos()
            DiagnosticHub.record("ANALYSIS_DISPATCH_STARTED", frame.trace.fields(mapOf(
                "dispatchStartedAtElapsedNanos" to dispatchStarted)))
            try {
                withContext(frame.trace) {
                    container.coordinator.process(frame.bitmap, frame.candidate)
                }
                DiagnosticHub.record(
                    "ANALYSIS_DISPATCH_COMPLETED",
                    frame.trace.fields(
                        mapOf(
                            "dispatchDurationMs" to
                                (SystemClock.elapsedRealtimeNanos() - dispatchStarted) / 1_000_000.0,
                        ),
                    ),
                )
            } catch (error: kotlinx.coroutines.CancellationException) {
                val expected = frame.candidate.turn.visualGeneration != container.runtime.turnGate.generation() ||
                    !container.runtime.analysing.value
                DiagnosticHub.record("ANALYSIS_DISPATCH_CANCELLED",frame.trace.fields(mapOf(
                    "reason" to if(expected) "obsolete_or_stopped" else "unknown_owner", "expected" to expected)))
                if(!expected) DiagnosticHub.failure("ANALYSIS_DISPATCH_UNEXPECTED_CANCELLATION",error,frame.trace.fields())
                throw error
            } catch (error: Throwable) {
                DiagnosticHub.failure("ANALYSIS_DISPATCH", error, frame.trace.fields())
                throw error
            } finally {
                frame.bitmap.recycle()
                val next = synchronized(frameQueueLock) {
                    val offered=pendingFrame
                    pendingFrame=null
                    val fresh=offered?.takeIf { PendingCandidatePolicy.promotable(it.candidate.turn.visualGeneration,container.runtime.turnGate.generation()) }
                    if(offered!=null && fresh==null) {
                        DiagnosticHub.record("FRAME_SKIPPED",offered.trace.fields(mapOf("reason" to "obsolete_at_promotion")))
                        offered.bitmap.recycle()
                    }
                    if(fresh==null) processing.set(false)
                    fresh
                }
                if (next != null) launchFrame(next)
            }
        }
    }

    /**
     * Re-points the capture at a new content size.
     *
     * The system reports the same size two and three times in a row when the shared app rotates,
     * and each report used to tear down the ImageReader and re-attach the virtual display surface.
     * A device log shows three of these inside 200 ms, immediately followed by sixty seconds of
     * pure black frames. Repeating the work cannot help and can only race the capture thread, so a
     * report that does not actually change the size is now ignored.
     */
    private fun resizeCapture(width: Int, height: Int) {
        val display = virtualDisplay ?: return
        if (width == appliedCaptureWidth && height == appliedCaptureHeight) {
            DiagnosticHub.record(
                "CAPTURE_RESIZE_SKIPPED",
                mapOf("reason" to "size_unchanged", "width" to width, "height" to height),
            )
            return
        }
        applyCaptureSize(display, width, height)
        DiagnosticHub.record("CAPTURE_RESIZE_APPLIED", mapOf("width" to width, "height" to height))
    }

    private fun applyCaptureSize(display: VirtualDisplay, width: Int, height: Int) {
        frameClock.reset()
        val newReader = createImageReader(width, height)
        // Attach before publishing, so a failure here leaves the working reader in place.
        display.resize(width, height, resources.displayMetrics.densityDpi)
        display.setSurface(newReader.surface)
        val oldReader = imageReader
        imageReader = newReader
        oldReader?.setOnImageAvailableListener(null, null)
        oldReader?.close()
        appliedCaptureWidth = width
        appliedCaptureHeight = height
        lastResizeAtElapsedMs = SystemClock.elapsedRealtime()
        resetFrameState()
    }

    private var displacementCheckedAt = 0L
    private var displacedSince: Long? = null
    private var displacementRepairs = 0
    private var displacementRepairAt = 0L

    /**
     * Looks for a picture the system still draws for the orientation before the last rotation, and
     * makes it lay the mirror out again; see [DisplacedCapture]. True while the picture is displaced:
     * such a frame shows a strip of the glasses' view and must not be taken for a missing one.
     *
     * Runs on the capture thread. The one virtual display is kept throughout.
     */
    private fun repairIfDisplaced(frame: Bitmap): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - displacementCheckedAt < DISPLACEMENT_CHECK_MS) return displacedSince != null
        displacementCheckedAt = now
        val displaced = com.abdullah.visionbridge.capture.vision.DisplacedCapture.detect(
            BitmapFrames.aspectPlane(frame), frame.width, frame.height)
        if (!displaced) {
            displacedSince?.let { since ->
                DiagnosticHub.record("CAPTURE_DISPLACEMENT_REPAIRED", mapOf("repairs" to displacementRepairs,
                    "displacedMs" to now - since))
            }
            displacedSince = null
            displacementRepairs = 0
            return false
        }
        if (displacedSince == null) {
            displacedSince = now
            DiagnosticHub.record("CAPTURE_DISPLACED", mapOf("width" to frame.width, "height" to frame.height,
                "sinceLastResizeMs" to now - lastResizeAtElapsedMs))
        }
        val wait = if (displacementRepairs < 6) 600L else 5_000L
        if (now - displacementRepairAt >= wait) {
            displacementRepairAt = now
            captureHandler?.post { repairDisplacement() }
        }
        return true
    }

    /** Three ways to make the system compute the mirror's layout again, from the lightest to the heaviest. */
    private fun repairDisplacement() {
        val display = virtualDisplay ?: return
        val width = appliedCaptureWidth
        val height = appliedCaptureHeight
        if (width <= 0 || height <= 0) return
        val step = displacementRepairs++ % 3
        val density = resources.displayMetrics.densityDpi
        val done = runCatching {
            when (step) {
                // The same size is not a change to the system; another density is.
                0 -> {
                    display.resize(width, height, density - 1)
                    display.resize(width, height, density)
                }
                1 -> {
                    display.setSurface(null)
                    applyCaptureSize(display, width, height)
                }
                else -> {
                    display.resize(height, width, density)
                    captureHandler?.postDelayed({
                        if (virtualDisplay === display && appliedCaptureWidth == width) {
                            runCatching { applyCaptureSize(display, width, height) }
                                .onFailure { DiagnosticHub.failure("CAPTURE_DISPLACEMENT_REPAIR", it) }
                        }
                    }, 120)
                }
            }
        }
        done.exceptionOrNull()?.let { DiagnosticHub.failure("CAPTURE_DISPLACEMENT_REPAIR", it) }
        DiagnosticHub.record("CAPTURE_DISPLACEMENT_REPAIR", mapOf("step" to step, "accepted" to done.isSuccess,
            "width" to width, "height" to height))
    }

    /**
     * Re-points the capture at a fresh surface when the mirror has been black for too long.
     *
     * Whatever leaves the mirror blank — a surface that did not survive a rotation, or a
     * single-app capture whose window stopped rendering — sitting black for a minute is never the
     * right outcome for someone waiting to be told what is in front of them.
     *
     * This used to ask the projection for a second virtual display, and Android 14 answers that
     * with `SecurityException: Don't take multiple captures by invoking
     * MediaProjection#createVirtualDisplay multiple times on the same instance` and then stops the
     * projection outright. Three device sessions attempted it, all three died within 3 ms, and one
     * of them left the user with 216 seconds of nothing. One consent yields one virtual display for
     * its whole life; a new surface goes on the display we already hold.
     */
    private fun refreshCaptureSurfaceAfterBlackFeed() {
        val display = virtualDisplay ?: return
        val width = appliedCaptureWidth
        val height = appliedCaptureHeight
        if (width <= 0 || height <= 0) return

        DiagnosticHub.record(
            "CAPTURE_SURFACE_RECOVERY_STARTED",
            mapOf("width" to width, "height" to height),
        )
        // Built on the side and swapped in only once the display has accepted it. The previous
        // version reassigned the field first, so a failure left the capture pointing at a reader
        // with no producer — a repair that made things worse than not trying.
        val replacement = runCatching { createImageReader(width, height) }.getOrElse { error ->
            DiagnosticHub.failure("CAPTURE_SURFACE_RECOVERY", error)
            return
        }
        val attached = runCatching { display.setSurface(replacement.surface) }
        if (attached.isFailure) {
            runCatching { replacement.setOnImageAvailableListener(null, null) }
            runCatching { replacement.close() }
            DiagnosticHub.failure(
                "CAPTURE_SURFACE_RECOVERY",
                attached.exceptionOrNull() ?: IllegalStateException("setSurface failed"),
            )
            return
        }

        val oldReader = imageReader
        imageReader = replacement
        frameClock.reset()
        runCatching { oldReader?.setOnImageAvailableListener(null, null) }
        runCatching { oldReader?.close() }
        resetFrameState()
        DiagnosticHub.record(
            "CAPTURE_SURFACE_RECOVERY_COMPLETED",
            mapOf("width" to width, "height" to height),
        )
    }

    private fun currentMode(): ModeControl.Mode = when {
        companionCapture -> ModeControl.Mode.COMPANION
        activeSettings.mode == AnalysisMode.TEXT_READING -> ModeControl.Mode.READING
        else -> ModeControl.Mode.DESCRIPTION
    }

    private fun releaseProjection(stopProjection: Boolean, reason: String) {
        ModeControl.detach(modeSwitcher)
        FloatingModeButton.hide()
        companionSession?.close()
        companionSession = null
        val hadProjection = mediaProjection != null || virtualDisplay != null || imageReader != null
        frameJob?.cancel()
        frameJob = null
        synchronized(frameQueueLock) {
            pendingFrame?.let { pending ->
                DiagnosticHub.record(
                    "FRAME_DROPPED",
                    pending.trace.fields(mapOf("reason" to "projection_released")),
                )
                pending.bitmap.recycle()
            }
            pendingFrame = null
            processing.set(false)
        }
        imageReader?.setOnImageAvailableListener(null, null)
        imageReader?.close()
        imageReader = null
        virtualDisplay?.release()
        virtualDisplay = null
        mediaProjection?.let { projection ->
            runCatching { projection.unregisterCallback(projectionCallback) }
            if (stopProjection) runCatching { projection.stop() }
        }
        mediaProjection = null
        releaseScreenHold()
        // Once the projection is gone this service may no longer post a mediaProjection-typed
        // foreground notification, so nothing may rebuild it after this point.
        foregroundStarted = false
        resetFrameState()
        if (!companionCapture) {
            container.liveTransport.stop(reason)
            container.coordinator.stopSpeech()
        } else container.tts.stop()
        // The model is the largest thing this app ever holds; it goes with the session that needed it.
        if (activeSettings.onPhone) { container.phoneLane.stop(); container.phoneVision.release(); container.phoneHeat.end() }

        if (hadProjection) DiagnosticHub.record("PROJECTION_RELEASED", mapOf("reason" to reason))
        if (diagnosticSessionOpen) {
            diagnosticSessionOpen = false
            runCatching {
                runBlocking(Dispatchers.IO) { DiagnosticHub.endSession(reason) }
            }
        }
    }

    /**
     * Keeps the phone's screen on, dimmed, while the reader captures it.
     *
     * Android ends a MediaProjection session when the screen locks. With the phone held up to a
     * page or carried for the glasses nobody touches it, so the screen timed out after two minutes
     * and reading stopped mid-sentence (F000000423: 0.75 s of a 2 s clip played). A dim wake lock is
     * the only screen-on hold a service without a window of its own can take; the platform marks
     * it deprecated in favour of a window flag this service does not have.
     */
    @Suppress("DEPRECATION")
    private fun holdScreenOn() {
        // The keep-screen-on window serves every mode: the companion stopped with the screen just
        // as reading did, because it had been left out of the hold below along with the wake lock.
        keepScreenWindow()
        if (companionCapture || screenHold?.isHeld == true) return
        val power = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager ?: return
        screenHold = runCatching {
            power.newWakeLock(
                android.os.PowerManager.SCREEN_DIM_WAKE_LOCK or android.os.PowerManager.ON_AFTER_RELEASE,
                "VisionBridge:reading-capture",
            ).apply { setReferenceCounted(false); acquire(SCREEN_HOLD_LIMIT_MS) }
        }.getOrNull()
        if (screenStateReceiver == null) {
            val receiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action == Intent.ACTION_SCREEN_OFF) lastScreenOffAtElapsedMs = SystemClock.elapsedRealtime()
                    DiagnosticHub.record("SCREEN_STATE_CHANGED", mapOf("action" to intent.action))
                }
            }
            val filter = android.content.IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            runCatching { ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED) }
                .onSuccess { screenStateReceiver = receiver }
        }
        DiagnosticHub.record("SCREEN_HOLD_ACQUIRED", mapOf("held" to (screenHold?.isHeld == true)))
    }

    private fun keepScreenWindow() {
        ScreenKeeper.hold(this) { method ->
            if (method == ScreenKeeper.Method.UNAVAILABLE && !screenKeeperAdviceGiven) {
                screenKeeperAdviceGiven = true
                container.runtime.notice(SCREEN_KEEPER_ADVICE)
                // Spoken once a day, not every session: in build 85 it was read over the first
                // reading of the session, two sentences long, every time capture started.
                val prefs = getSharedPreferences(ADVICE_PREFS, MODE_PRIVATE)
                val today = System.currentTimeMillis() / 86_400_000L
                if (prefs.getLong(ADVICE_SPOKEN_DAY, -1L) != today) {
                    prefs.edit().putLong(ADVICE_SPOKEN_DAY, today).apply()
                    container.say(SCREEN_KEEPER_ADVICE)
                }
            }
        }
    }

    private fun releaseScreenHold() {
        ScreenKeeper.release()
        screenHold?.let { lock -> runCatching { if (lock.isHeld) lock.release() } }
        screenHold = null
        screenStateReceiver?.let { receiver -> runCatching { unregisterReceiver(receiver) } }
        screenStateReceiver = null
    }

    /**
     * After Android ends the session, one notification action reopens the consent prompt directly.
     * MediaProjection consent is single-use, so a fresh prompt is the only way back; this makes it
     * a single step from the notification shade instead of a hunt for the start button.
     */
    private fun postResumeNotification(screenWentOff: Boolean) {
        val resume = PendingIntent.getActivity(
            this, 7,
            Intent(this, MainActivity::class.java)
                .setAction(MainActivity.ACTION_RESUME_READING)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val text = if (screenWentOff) SCREEN_LOCK_STOPPED_MESSAGE else PROJECTION_STOPPED_MESSAGE
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("توقفت القراءة")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(resume)
            .addAction(android.R.drawable.ic_media_play, "استئناف القراءة", resume)
            .setAutoCancel(true)
            .build()
        runCatching { notificationManager.notify(RESUME_NOTIFICATION_ID, notification) }
        DiagnosticHub.record("RESUME_NOTIFICATION_POSTED", mapOf("screenWentOff" to screenWentOff))
    }

    private fun resetFrameState() {
        lastFrameAt = 0L
        lastPreviewAt = 0L
        unavailableFeedSince = 0L
        lastUnavailableFeedNoticeAt = 0L
        cloudDeparture.reset()
        localDeparture.reset()
        frameChangeDetector.reset()
        textTargetTracker.reset()
        sceneTargetTracker.reset()
        liveTextTargetTracker.reset()
        liveSceneTargetTracker.reset()
        lastSmartTargetTrackAtElapsedMs = 0L
        activeViewport = null
        lastViewportProbeAtElapsedMs = 0L
    }

    private fun initialCaptureSize(): Triple<Int, Int, Int> {
        val density = resources.displayMetrics.densityDpi
        val windowManager = getSystemService(WindowManager::class.java)
        return if (Build.VERSION.SDK_INT >= 30) {
            val bounds = windowManager.maximumWindowMetrics.bounds
            Triple(bounds.width().coerceAtLeast(1), bounds.height().coerceAtLeast(1), density)
        } else {
            @Suppress("DEPRECATION")
            val metrics = resources.displayMetrics
            Triple(metrics.widthPixels.coerceAtLeast(1), metrics.heightPixels.coerceAtLeast(1), density)
        }
    }

    /** Owns source; on success the caller owns the returned bitmap. */
    private fun cropToViewport(source: Bitmap, trace: DiagnosticTrace, privateSession: Boolean = false): Bitmap? {
        val started = SystemClock.elapsedRealtimeNanos()
        var selected: Bitmap? = null
        try {
            val region = cameraViewport.select(source, activeSettings,
                excludePhoneControls = !privateSession && activeSettings.mode == AnalysisMode.TEXT_READING)
            if (region == null) {
                val now = SystemClock.elapsedRealtime()
                val missing = glassesMissingSince ?: now.also { glassesMissingSince = it }
                // A frame refused for showing no camera picture used to leave no trace at all: the
                // build-93 bundle held 145 acquired frames, one decision and no reason.
                if (!privateSession) reportCaptureGap("no_camera_picture_on_screen")
                if (!privateSession && !glassesViewRetired && now - missing >= 450L) {
                    glassesViewRetired = true
                    container.coordinator.onVisualTargetChanged(true)
                    container.liveTransport.onVisualTargetChanged(true)
                    container.runtime.notice("بانتظار عودة صورة النظارة")
                }
                return null
            }
            glassesMissingSince = null
            activeViewport = region.bounds
            selected = region.crop(source)
            if (!privateSession) {
                DiagnosticHub.record("VIEWPORT_RESOLVED", trace.fields(region.bounds.fields() + mapOf(
                    "strategy" to region.strategy, "mode" to activeSettings.mode.name,
                    "sourceWidth" to source.width, "sourceHeight" to source.height,
                    "viewportMode" to activeSettings.viewportMode.name,
                    "unresolved" to region.strategy.contains("UNRESOLVED"))))
                FrameStages.record(trace, "preprocessing", started)
            }
            return selected
        } catch (error: RuntimeException) {
            if (!privateSession) DiagnosticHub.failure("VIEWPORT_CROP", error, trace.fields())
            return null
        } finally {
            if (selected !== source) source.recycle()
        }
    }

    private fun settingsMap(settings: AppSettings): Map<String, Any?> = mapOf(
        "mode" to settings.mode.name,
        // What serves each mode; "frameModel" is only the unused per-frame path.
        "modelSuite" to if (settings.previousModels) "PREVIOUS" else "LATEST",
        "liveModel" to if (!settings.previousModels) com.abdullah.visionbridge.data.gemini.LatestLive.MODEL
            else "build-97 choice; see LIVE_SOCKET_CONNECTING",
        "frameModel" to settings.model,
        "forceCellular" to settings.forceCellular,
        "speechEnabled" to settings.speechEnabled,
        "onPhone" to settings.onPhone,
        "describeAlongsideText" to settings.describeAlongsideText,
        "trustGateEnabled" to settings.trustGateEnabled,
        "captureProfile" to settings.captureProfile.name,
        "interruptSpeechOnVisualChange" to settings.interruptSpeechOnVisualChange,
        "smartTargetInterruptionEnabled" to settings.interruptSpeechOnVisualChange,
        "smartTargetPolicyVersion" to "V380",
        "sceneDescriptionStyle" to settings.sceneDescriptionStyle.name,
        "viewportMode" to settings.viewportMode.name,
        "liveAccuracyGuard" to true,
        "localGroundingPolicy" to if(settings.mode == AnalysisMode.TEXT_READING && LiveTransportRouting.carriedByLive(settings)) "LIVE_SAME_IMAGE_REQUIRED" else if(GroundingPolicy.required(settings)) "REQUIRED" else if(GroundingPolicy.advisory(settings)) "ADVISORY_NONBLOCKING" else "NONE",
        "legacyCloudFallbackAllowed" to false,
        "captureFailureEvidence" to settings.captureFailureEvidence,
        "speechRate" to settings.speechRate,
        "liveVoice" to settings.liveVoice,
        "versionCode" to com.abdullah.visionbridge.BuildConfig.VERSION_CODE,
        "comprehensiveDiagnostics" to com.abdullah.visionbridge.data.diagnostics.DiagnosticProfile.comprehensive,
    )

    private fun startAsForeground() {
        val openIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val problemIntent = PendingIntent.getService(
            this,
            2,
            markProblemIntent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            3,
            stopIntent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // The same switch as the accessibility button, on a surface that needs no setup. The shade
        // is reachable from inside eSight's shared view too, and it is already a place TalkBack
        // users navigate confidently.
        val evidenceIntent = PendingIntent.getService(
            this,
            4,
            toggleEvidenceIntent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val evidenceLabel = if (activeSettings.captureFailureEvidence) {
            R.string.notification_evidence_off
        } else {
            R.string.notification_evidence_on
        }
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(if (companionCapture) R.string.companion_notification else R.string.notification_text))
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, getString(R.string.notification_stop), stopIntent)
            .apply {
                if (!companionCapture) {
                    addAction(0, getString(evidenceLabel), evidenceIntent)
                    if (activeSettings.mode == AnalysisMode.TEXT_READING) {
                        addAction(0, getString(R.string.repeat_reading), PendingIntent.getService(
                            this@MediaProjectionService, 5, repeatIntent(this@MediaProjectionService),
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
                    }
                    addAction(0, getString(R.string.notification_mark_problem), problemIntent)
                }
            }
            .build()

        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification,
            if (Build.VERSION.SDK_INT >= 30 && companionCapture)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            else if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0,
        )
        foregroundStarted = true
    }

    /**
     * Flips failure-frame capture from the notification, with the same wording and the same spoken
     * confirmation as the accessibility button, because they are the same action.
     */
    private fun toggleEvidenceCapture() {
        val action = EvidenceShortcut.press(
            currentlyEnabled = activeSettings.captureFailureEvidence,
            framesAlreadyHeld = container.diagnostics.evidenceStore.frameCount(),
            captureRunning = container.runtime.state.value.isRunning,
        )
        DiagnosticHub.setEvidenceCapture(action.enable)
        if (action.markProblem) {
            DiagnosticHub.markProblemAsync("شُغّل حفظ اللقطات من إشعار VisionBridge")
        }
        DiagnosticHub.record(
            "EVIDENCE_SHORTCUT_PRESSED",
            mapOf(
                "source" to "notification",
                "applied" to true,
                "enabled" to action.enable,
                "captureRunning" to container.runtime.state.value.isRunning,
                "framesHeld" to container.diagnostics.evidenceStore.frameCount(),
            ),
        )
        container.say(action.announcement)
        container.runtime.notice(action.announcement)
        // Applied to the in-memory copy at once so the notification's label follows the press
        // rather than the DataStore write, and so a second press a moment later reads the state the
        // first one left rather than the one it replaced.
        activeSettings = activeSettings.copy(captureFailureEvidence = action.enable)
        if (foregroundStarted) startAsForeground()
        serviceScope.launch {
            container.settingsRepository.setCaptureFailureEvidence(action.enable)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        notificationManager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.notification_channel_description)
                setSound(null, null)
                enableVibration(false)
            }
        )
    }

    @Suppress("DEPRECATION")
    private fun Intent.parcelableIntentExtra(name: String): Intent? =
        if (Build.VERSION.SDK_INT >= 33) getParcelableExtra(name, Intent::class.java)
        else getParcelableExtra(name)

    companion object {
        /** Longest the main thread may wait for the reader before the service gives up on it. */
        private const val RELEASE_ON_DESTROY_TIMEOUT_MS = 1_500L

        private const val CHANNEL_ID = "screen_capture_analysis"
        private const val NOTIFICATION_ID = 4101
        private const val EXTRA_RESULT_CODE = "result_code"
        private const val EXTRA_RESULT_DATA = "result_data"
        private const val ACTION_START = "com.abdullah.visionbridge.START_CAPTURE"
        private const val ACTION_MARK_PROBLEM = "com.abdullah.visionbridge.MARK_DIAGNOSTIC_PROBLEM"
        private const val ACTION_TOGGLE_EVIDENCE = "com.abdullah.visionbridge.TOGGLE_EVIDENCE_CAPTURE"
        private const val ACTION_STOP = "com.abdullah.visionbridge.STOP_CAPTURE"

        private const val STABLE_FRAME_INTERVAL_MS = 400L
        private const val STABLE_FRAME_DURATION_MS = 900L
        private const val STABLE_MIN_MEAN_DIFFERENCE = 7.5
        private const val STABLE_MIN_CHANGED_RATIO = 0.06

        private const val FAST_FRAME_INTERVAL_MS = 160L
        private const val FAST_MIN_MEAN_DIFFERENCE = 2.2
        private const val FAST_MIN_CHANGED_RATIO = 0.018

        private const val SCENE_FRAME_INTERVAL_MS = 180L
        private const val SCENE_MIN_MEAN_DIFFERENCE = 2.4
        private const val SCENE_MIN_CHANGED_RATIO = 0.018

        /**
         * How much structure may remain unexplained after registration before the subject counts as
         * replaced. Measured as (1 − SSIM) / 2, so it is a fraction of content rather than a pixel
         * count: on constructed scenes the same page after motion lands under 0.10, a lighting
         * change under 0.15, and an entirely different page above 0.30.
         *
         * Text reading is the more forgiving of the two, because abandoning a page the user is
         * halfway through hearing is the expensive mistake. A scene description is a live statement
         * about what is in front of someone, so it is held to a tighter bound.
         *
         * Both sit inside a measured gap. Over 29 views of one page — translated, rotated, zoomed,
         * relit and noised — the worst score was 0.226; over 13 genuinely different subjects the
         * best was 0.299. The gap is only 0.073 wide, which is why the consensus rule matters as
         * much as the threshold: a single frame that lands on the wrong side of it changes nothing.
         */
        private const val TEXT_TARGET_DISSIMILARITY = 0.26
        private const val SCENE_TARGET_DISSIMILARITY = 0.24

        /**
         * Colour difference that counts as a new subject on its own, averaged over the two chroma
         * channels. Two labels can share a layout and differ only in hue, which the grayscale
         * signature this replaces could not see at all.
         */
        private const val TEXT_TARGET_CHROMA = 26.0
        private const val SCENE_TARGET_CHROMA = 18.0

        // The Live observer is smaller and slightly more conservative than the local full tracker.
        // It is not an analysis gate; it exists only to decide speech freshness.
        private const val LIVE_TEXT_TARGET_DISSIMILARITY = 0.38
        private const val LIVE_SCENE_TARGET_DISSIMILARITY = 0.28
        private const val LIVE_TEXT_TARGET_CHROMA = 40.0
        private const val LIVE_SCENE_TARGET_CHROMA = 24.0
        private const val SMART_TARGET_BASE_SIZE = 64
        private const val SMART_TARGET_PYRAMID_DEPTH = 2
        private const val SMART_TARGET_TRACK_INTERVAL_MS = 260L

        private const val DROPPED_PREVIEW_INTERVAL_MS = 1_000L

        private const val UNAVAILABLE_FEED_NOTICE_AFTER_MS = 1_500L
        private const val UNAVAILABLE_FEED_NOTICE_REPEAT_MS = 30_000L
        private const val VISUAL_FEED_UNAVAILABLE_MESSAGE =
            "لم تصل صورة واضحة من المشاركة. تأكد من أن الشاشة مضاءة ومعاينة الكاميرا أو بث النظارة ظاهر. " +
                "داخل تطبيق eSight، فعّل Share Your View."

        /**
         * Screen capture mirrors the phone display, so a display that has gone to sleep is captured
         * as a black frame. This is the common case in scene mode, where the user is looking through
         * the glasses and not touching the phone, and the screen times out.
         */
        /** Cooldown between capture-surface rebuilds, so a genuinely dark room is not thrashed. */
        private const val SURFACE_RECOVERY_COOLDOWN_MS = 20_000L

        /**
         * How often the live region is re-measured. The letterbox does not move while the user
         * stays inside one app, and re-deciding it every frame would let a dark moment in the
         * view move the geometry underneath the tracker.
         */
        private const val VIEWPORT_PROBE_INTERVAL_MS = 3_000L

        private const val VISUAL_FEED_RECOVERING_MESSAGE =
            "الصورة الواردة سوداء. يعيد VisionBridge تهيئة مشاركة الشاشة الآن. إن استمرت المشكلة، أوقف Share Your View ثم فعّله من جديد."

        private const val COMPANION_STOPPED_MESSAGE =
            "أوقف Android مشاركة الشاشة. لعودة الرفيق المبصر افتح التطبيق وابدأ من جديد."

        /** What this service can say aloud, fetched once in the user's Gemini voice. */
        internal val SPOKEN: List<String> get() = listOf(COMPANION_STOPPED_MESSAGE, PROJECTION_STOPPED_MESSAGE,
            SCREEN_LOCK_STOPPED_MESSAGE, COMPANION_MICROPHONE_REFUSED, SCREEN_KEEPER_ADVICE)

        private const val PROJECTION_STOPPED_MESSAGE =
            "أوقف Android مشاركة الشاشة، لذلك توقفت القراءة. افتح VisionBridge واضغط ابدأ الالتقاط للسماح بها من جديد."

        private const val SCREEN_LOCK_STOPPED_MESSAGE =
            "توقفت القراءة لأن شاشة الهاتف انطفأت أو قُفلت فأنهى Android مشاركة الشاشة. لاستئنافها اضغط استئناف القراءة في الإشعار، أو افتح VisionBridge واضغط ابدأ الالتقاط."

        /** Upper bound on the screen hold, so a lost release can never pin the screen on for good. */
        private const val SCREEN_HOLD_LIMIT_MS = 4 * 60 * 60 * 1000L
        private const val RESUME_NOTIFICATION_ID = 4107
        private const val DISPLACEMENT_CHECK_MS = 250L
        const val COMPANION_MICROPHONE_REFUSED = "تعذر فتح الميكروفون للرفيق من هنا. افتح VisionBridge واختر الرفيق من شاشته."
        /** Shown once per process and spoken once a day when nothing can keep the display on. */
        const val SCREEN_KEEPER_ADVICE = "حتى لا تنطفئ الشاشة وتتوقف القراءة، فعّل اختصار VisionBridge في إعدادات تسهيل الاستخدام، أو اسمح له بالظهور فوق التطبيقات."
        @Volatile private var screenKeeperAdviceGiven = false
        private const val ADVICE_PREFS = "screen_keeper_advice"
        private const val ADVICE_SPOKEN_DAY = "spoken_day"

        private const val SCREEN_OFF_MESSAGE =
            "شاشة الهاتف مطفأة، لذلك توقف وصول الصورة. شغّل الشاشة، ويفضل زيادة مهلة القفل التلقائي من إعدادات الهاتف."

        private const val EXTRA_COMPANION = "sight_companion"
        private const val ACTION_START_COMPANION = "com.abdullah.visionbridge.START_SIGHT_COMPANION"
        fun companionIntent(context: Context) = Intent(context, MediaProjectionService::class.java).setAction(ACTION_START_COMPANION)

        private const val ACTION_REPEAT = "com.abdullah.visionbridge.REPEAT_READING"

        fun repeatIntent(context: Context) = Intent(context, MediaProjectionService::class.java).setAction(ACTION_REPEAT)

        fun startIntent(context: Context, resultCode: Int, resultData: Intent, companion: Boolean = false) =
            Intent(context, MediaProjectionService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_COMPANION, companion)
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, resultData)
            }

        fun markProblemIntent(context: Context) = Intent(context, MediaProjectionService::class.java).apply {
            action = ACTION_MARK_PROBLEM
        }

        fun toggleEvidenceIntent(context: Context) =
            Intent(context, MediaProjectionService::class.java).apply {
                action = ACTION_TOGGLE_EVIDENCE
            }

        fun stopIntent(context: Context) = Intent(context, MediaProjectionService::class.java).apply {
            action = ACTION_STOP
        }
    }
}
