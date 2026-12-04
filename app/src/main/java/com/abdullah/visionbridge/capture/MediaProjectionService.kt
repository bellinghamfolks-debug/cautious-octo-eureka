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
import androidx.core.app.ServiceCompat
import com.abdullah.visionbridge.R
import com.abdullah.visionbridge.VisionBridgeApp
import com.abdullah.visionbridge.accessibility.EvidenceShortcut
import com.abdullah.visionbridge.capture.vision.EsightViewportCalibration
import com.abdullah.visionbridge.capture.vision.EsightShareLayout
import com.abdullah.visionbridge.companion.SightCompanion
import com.abdullah.visionbridge.capture.vision.Viewport
import com.abdullah.visionbridge.data.diagnostics.DiagnosticHub
import com.abdullah.visionbridge.data.diagnostics.FrameStages
import com.abdullah.visionbridge.data.diagnostics.DiagnosticTrace
import com.abdullah.visionbridge.data.gemini.LiveTransportRouting
import com.abdullah.visionbridge.domain.model.AnalysisMode
import com.abdullah.visionbridge.domain.model.AppSettings
import com.abdullah.visionbridge.domain.model.CaptureProfile
import com.abdullah.visionbridge.domain.model.ViewportMode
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
    private val viewportResolver=com.abdullah.visionbridge.capture.vision.ViewportSessionResolver()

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
        framesToConfirm = SMART_TARGET_CONFIRM_FRAMES,
        computationBudgetNanos = 50_000_000,
    )
    private val liveSceneTargetTracker = VisualTargetTracker(
        maximumDissimilarity = LIVE_SCENE_TARGET_DISSIMILARITY,
        maximumChromaDifference = LIVE_SCENE_TARGET_CHROMA,
        framesToConfirm = SMART_TARGET_CONFIRM_FRAMES,
        computationBudgetNanos = 50_000_000,
    )
    private var lastSmartTargetTrackAtElapsedMs = 0L
    private val cloudDeparture = FocusDeparture()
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
    @Volatile private var companionSession: SightCompanion? = null
    private var companionSampleAt = -1000L
    private val frameClock = ProjectionFrameClock()
    @Volatile private var sharedContentVisible = true
    private var glassesLayoutSeen = false
    private var glassesMissingSince: Long? = null
    private var glassesViewRetired = false
    private var diagnosticSessionOpen = false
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

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            DiagnosticHub.record("PROJECTION_SYSTEM_STOPPED")
            releaseProjection(stopProjection = false, reason = "system_stopped_projection")
            // Said out loud, and said after the release so the stop-speech inside it cannot cut the
            // notice off. A device session shows the projection dying and then 216 seconds of
            // silence: the message went to a screen, and the person holding the glasses had no way
            // to learn that the app had stopped working. It is spoken on the engine's own scope,
            // which outlives this service.
            val message = if (companionCapture) "أوقف Android مشاركة الشاشة. لعودة الرفيق المبصر افتح التطبيق وابدأ من جديد." else PROJECTION_STOPPED_MESSAGE
            container.tts.speakUrgentNotice(message)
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
                if (newSettings != activeSettings) {
                    DiagnosticHub.record("SETTINGS_CHANGED", settingsMap(newSettings))
                }
                DiagnosticHub.setEvidenceCapture(newSettings.captureFailureEvidence)
                val evidenceChanged =
                    newSettings.captureFailureEvidence != activeSettings.captureFailureEvidence
                val viewportPolicyChanged =
                    newSettings.viewportMode != activeSettings.viewportMode ||
                        newSettings.mode != activeSettings.mode ||
                        newSettings.useLocalOcr != activeSettings.useLocalOcr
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
                    activeViewport = null
                    lastViewportProbeAtElapsedMs = 0L
                    liveTextTargetTracker.reset()
                    liveSceneTargetTracker.reset()
                    lastSmartTargetTrackAtElapsedMs = 0L
                }
                activeSettings = newSettings
                // The notification action carries the state in its label, and that label is the
                // only readout a user gets who reaches the switch through the shade rather than
                // through the accessibility button.
                if ((evidenceChanged || viewportPolicyChanged) && foregroundStarted) startAsForeground()
            }
        }
        DiagnosticHub.record("CAPTURE_SERVICE_CREATED")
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
                    companionCapture = true
                    try {
                        startAsForeground()
                        captureHandler?.post {
                            if (mediaProjection != null && companionSession == null) {
                                frameJob?.cancel()
                                synchronized(frameQueueLock) {
                                    pendingFrame?.bitmap?.recycle()
                                    pendingFrame = null
                                }
                                container.coordinator.stopSpeech()
                                container.liveTransport.stop("companion_handover")
                                if (diagnosticSessionOpen) {
                                    diagnosticSessionOpen = false
                                    runBlocking(Dispatchers.IO) { DiagnosticHub.endSession("companion_handover") }
                                }
                                startCompanionSession()
                            }
                        }
                    } catch (_: SecurityException) {
                        companionCapture = false
                        container.runtime.notice("تعذر فتح الميكروفون. افتح الرفيق من شاشة التطبيق.")
                    }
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
        releaseProjection(stopProjection = true, reason = "service_destroyed")
        settingsJob?.cancel()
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
            glassesLayoutSeen = false
            glassesMissingSince = null
            glassesViewRetired = false
            viewportResolver.reset()
            if (!companionCapture) {
                runBlocking(Dispatchers.IO) { DiagnosticHub.startSession(settingsMap(activeSettings)) }
                diagnosticSessionOpen = true
            }

            val projection = projectionManager.getMediaProjection(resultCode, resultData)
                ?: error("تعذر إنشاء جلسة MediaProjection")
            mediaProjection = projection
            projection.registerCallback(projectionCallback, captureHandler)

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
            }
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

    private fun startCompanionSession() {
        container.runtime.started(true)
        var lastAudibleNotice = -30_000L
        lateinit var session: SightCompanion
        session = SightCompanion(this, container.apiKeyStore, status = { message ->
            container.runtime.notice(message)
            val missing = message.startsWith("الرفيق ينتظر") || message.startsWith("انقطع")
            val now = SystemClock.elapsedRealtime()
            if (missing && now - lastAudibleNotice >= 30_000) {
                lastAudibleNotice = now
                container.tts.speakUrgentNotice(message)
            }
        }, terminal = { reason ->
            Handler(mainLooper).post {
                if (companionSession === session) {
                    releaseProjection(true, "companion_unavailable")
                    container.runtime.stopped(reason)
                    container.tts.speakUrgentNotice(reason)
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
        val acquiredAtEpochMs = System.currentTimeMillis()
        val acquiredAtElapsedNanos = SystemClock.elapsedRealtimeNanos()
        val frameId = String.format(Locale.US, "F%09d", frameSequence.incrementAndGet())
        val trace = DiagnosticTrace(
            traceId = "T-$frameId-$acquiredAtElapsedNanos",
            frameId = frameId,
            capturedAtEpochMs = acquiredAtEpochMs,
            capturedAtElapsedNanos = acquiredAtElapsedNanos,
        )
        if (!companionCapture) DiagnosticHub.observeTrace(trace)

        val image = runCatching { reader.acquireLatestImage() }.getOrElse { error ->
            DiagnosticHub.failure("ACQUIRE_LATEST_IMAGE", error, trace.fields())
            return
        } ?: return

        if (reader !== imageReader) { image.close(); return }
        if (!sharedContentVisible) { image.close(); return }
        if (companionCapture) {
            image.use {
                val session = companionSession ?: return
                val elapsed = SystemClock.elapsedRealtime()
                if (elapsed - companionSampleAt < 210L) return
                companionSampleAt = elapsed
                val captured = frameClock.capturedAt(it.timestamp, System.nanoTime(),
                    SystemClock.elapsedRealtimeNanos()) ?: return
                val source = runCatching { ImageFrameConverter.toBitmap(it) }.getOrNull() ?: return
                val view = cropToViewport(source, trace, privateSession = true)
                if (view == null) session.noImage()
                else try { session.frame(view, captured) } finally { view.recycle() }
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
            "imageTimestampNanos" to imageTimestampNanos,"captureClockBasis" to "image_reader_acquisition"))
        val settings = activeSettings
        // Capture scheduling is independent of speech; every cloud request owns one image.
        // One rule decides the lane, shared with the transport that would otherwise refuse the
        // frame after it arrived — see LiveTransportRouting for why reading is not on Live.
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

        // Measure quality and focus on the same pixels that will reach either reader.
        val view = cropToViewport(bitmap, trace) ?: return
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
                    ),
                )
                val smartTrackingMs =
                    (SystemClock.elapsedRealtimeNanos() - smartStarted) / 1_000_000.0
                FrameStages.record(trace,"tracking",smartStarted)
                if (cloudDeparture.observe(decision.reason, smartNow)) {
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

            if (cloudDeparture.searching) {
                view.recycle()
                return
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
                        "liveTransport" to "GEMINI_3_8_WEBSOCKET",
                        "smartTargetObserver" to true,
                        "backpressure" to "LIVE_1FPS_WITH_SSE_FALLBACK",
                    ),
                ),
            )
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
                        "liveTransport" to "GEMINI_3_8_WEBSOCKET",
                        "smartTargetObserver" to true,
                        "frameMeanAbsoluteDifference" to changeDecision.meanAbsoluteDifference,
                        "frameChangedPixelRatio" to changeDecision.changedPixelRatio,
                    ),
                ),
            )

            if (!container.liveTransport.supports(settings)) {
                DiagnosticHub.record(
                    "LIVE_FALLBACK_TO_FRAME_SSE",
                    trace.fields(mapOf("reason" to "configuration_requires_sse")),
                )
                // The screen says which lane answered, so a slower reading is explained rather
                // than merely felt.
                container.runtime.liveStatus(streaming = false, exactText = false)
                val candidate = container.coordinator.candidate(view, trace, settings, smartDecision)
                submitLatestFrame(PendingFrame(view, candidate.trace, candidate))
                return
            }

            val ticket = container.liveTransport.reserveFrame(settings)
            if (ticket == null) {
                DiagnosticHub.record(
                    "FRAME_SKIPPED",
                    trace.fields(
                        mapOf(
                            "reason" to "live_turn_or_video_interval",
                            "cloudLiveDirect" to true,
                            "transport" to "GEMINI_3_8_WEBSOCKET",
                        ),
                    ),
                )
                view.recycle()
                return
            }

            DiagnosticHub.record(
                "FRAME_SELECTED_FOR_ANALYSIS",
                trace.fields(
                    mapOf(
                        "cloudLiveDirect" to true,
                        "transport" to "GEMINI_3_8_WEBSOCKET",
                        "nativeAudio" to settings.speechEnabled,
                    ),
                ),
            )
            val submittedGeneration = container.runtime.turnGate.generation()
            serviceScope.launch {
                val handledByLive = try {
                    container.liveTransport.submitFrame(view, trace, settings, ticket)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    view.recycle()
                    throw cancelled
                } catch (error: Throwable) {
                    DiagnosticHub.failure("LIVE_SUBMISSION", error, trace.fields())
                    false
                }
                if (handledByLive || submittedGeneration != container.runtime.turnGate.generation() ||
                    mediaProjection == null || companionCapture) {
                    view.recycle()
                } else {
                    DiagnosticHub.record(
                        "LIVE_FALLBACK_TO_FRAME_SSE",
                        trace.fields(mapOf("reason" to "live_transport_unavailable")),
                    )
                    container.runtime.liveStatus(streaming = false, exactText = false)
                    val candidate = container.coordinator.candidate(view, trace, settings, smartDecision)
                    submitLatestFrame(PendingFrame(view, candidate.trace, candidate))
                }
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
        DiagnosticHub.record("CAPTURE_RESIZE_APPLIED", mapOf("width" to width, "height" to height))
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
        runCatching { oldReader?.setOnImageAvailableListener(null, null) }
        runCatching { oldReader?.close() }
        resetFrameState()
        DiagnosticHub.record(
            "CAPTURE_SURFACE_RECOVERY_COMPLETED",
            mapOf("width" to width, "height" to height),
        )
    }

    private fun releaseProjection(stopProjection: Boolean, reason: String) {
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
        // Once the projection is gone this service may no longer post a mediaProjection-typed
        // foreground notification, so nothing may rebuild it after this point.
        foregroundStarted = false
        resetFrameState()
        if (!companionCapture) {
            container.liveTransport.stop(reason)
            container.coordinator.stopSpeech()
        } else container.tts.stop()

        if (hadProjection) DiagnosticHub.record("PROJECTION_RELEASED", mapOf("reason" to reason))
        if (diagnosticSessionOpen) {
            diagnosticSessionOpen = false
            runCatching {
                runBlocking(Dispatchers.IO) { DiagnosticHub.endSession(reason) }
            }
        }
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

    /**
     * Narrows a mirrored screen down to the live camera image inside it.
     *
     * Returns the source unchanged when there is nothing inert to trim, which is the normal answer
     * for an ordinary phone screen. When a crop is applied the source is recycled here, because
     * from this point on nothing may refer to the screen again — the whole point is that the rest
     * of the pipeline never sees the surrounding app.
     *
     * The measurement is throttled rather than repeated per frame: the letterbox does not move
     * while the user stays inside one app, and re-deciding it on every frame would let a moment of
     * darkness in the view change the geometry underneath the tracker.
     */
    /**
     * Crops the mirrored screen using the policy the user actually selected.
     *
     * ESIGHT_TEXT_SAFE deliberately does not inspect the photographed content at all while reading
     * text. The real Share Your View geometry is stable even when the camera points at a dark room,
     * a white page or a dense energy label, so content must never be allowed to move the crop.
     */
    private fun cropToViewport(source: Bitmap, trace: DiagnosticTrace, privateSession: Boolean = false): Bitmap? {
        val started = SystemClock.elapsedRealtimeNanos()
        val plane = BitmapFrames.aspectPlane(source, 320)
        val glasses = EsightShareLayout.detect(plane, source.width, source.height)
        if (glasses != null) {
            glassesLayoutSeen = true
            glassesMissingSince = null
            activeViewport = glasses.camera
            if (!privateSession) DiagnosticHub.record("VIEWPORT_RESOLVED", trace.fields(glasses.camera.fields() +
                mapOf("strategy" to "ESIGHT_CONTROL_LANDMARKS", "unresolved" to false)))
            return try { GlassesFrame.crop(source, glasses) } finally { source.recycle() }
        }
        if (glassesLayoutSeen) {
            val now = SystemClock.elapsedRealtime()
            val missing = glassesMissingSince ?: now.also { glassesMissingSince = it }
            if (!privateSession && !glassesViewRetired && now - missing >= 450L) {
                glassesViewRetired = true
                container.coordinator.onVisualTargetChanged(true)
                container.liveTransport.onVisualTargetChanged(true)
                container.runtime.notice("بانتظار عودة صورة النظارة")
            }
            source.recycle()
            return null
        }
        val resolution = viewportResolver.resolve(
            plane, source.width, source.height,
            activeSettings.viewportMode, activeSettings.mode,
        )
        val applied = resolution.rect
        activeViewport = applied
        val calibration = EsightViewportCalibration.decide(
            activeSettings.viewportMode, activeSettings.mode, source.width, source.height,
        )
        if (!privateSession) DiagnosticHub.record("VIEWPORT_RESOLVED", trace.fields(applied.fields() + calibration.fields + mapOf(
            "strategy" to resolution.strategy,
            "viewportMode" to activeSettings.viewportMode.name,
            "sourceWidth" to source.width,
            "sourceHeight" to source.height,
            "mode" to activeSettings.mode.name,
            "viewportMs" to (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000.0,
            "unresolved" to resolution.strategy.contains("UNRESOLVED"),
        )))
        val left = (applied.left * source.width).toInt().coerceIn(0, source.width - 1)
        val top = (applied.top * source.height).toInt().coerceIn(0, source.height - 1)
        val rightExclusive = (applied.right * source.width).toInt().coerceIn(left + 1, source.width)
        val bottomExclusive = (applied.bottom * source.height).toInt().coerceIn(top + 1, source.height)
        val width = rightExclusive - left
        val height = bottomExclusive - top
        if (left == 0 && top == 0 && width == source.width && height == source.height) {
            if (!privateSession) FrameStages.record(trace,"preprocessing",started)
            return source
        }

        return runCatching {
            Bitmap.createBitmap(source, left, top, width, height).also { cropped ->
                if (cropped !== source) source.recycle()
            }
        }.getOrElse {
            if (!privateSession) DiagnosticHub.failure(
                "VIEWPORT_CROP",
                it,
                trace.fields(
                    mapOf(
                        "viewportMode" to activeSettings.viewportMode.name,
                        "analysisMode" to activeSettings.mode.name,
                        "leftPx" to left,
                        "topPx" to top,
                        "widthPx" to width,
                        "heightPx" to height,
                    ),
                ),
            )
            source.recycle()
            null
        }.also { if (!privateSession) FrameStages.record(trace,"preprocessing",started) }
    }

    private fun settingsMap(settings: AppSettings): Map<String, Any?> = mapOf(
        "mode" to settings.mode.name,
        "model" to settings.model,
        "forceCellular" to settings.forceCellular,
        "speechEnabled" to settings.speechEnabled,
        "useLocalOcr" to settings.useLocalOcr,
        "describeAlongsideText" to settings.describeAlongsideText,
        "trustGateEnabled" to settings.trustGateEnabled,
        "captureProfile" to settings.captureProfile.name,
        "interruptSpeechOnVisualChange" to settings.interruptSpeechOnVisualChange,
        "smartTargetInterruptionEnabled" to settings.interruptSpeechOnVisualChange,
        "smartTargetPolicyVersion" to "V380",
        "sceneDescriptionStyle" to settings.sceneDescriptionStyle.name,
        "viewportMode" to settings.viewportMode.name,
        "liveAccuracyGuard" to true,
        "localGroundingPolicy" to if(GroundingPolicy.required(settings)) "REQUIRED" else if(GroundingPolicy.advisory(settings)) "ADVISORY_NONBLOCKING" else "NONE",
        "legacyCloudFallbackAllowed" to false,
        "captureFailureEvidence" to settings.captureFailureEvidence,
        "speechRate" to settings.speechRate,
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
        container.tts.speakUrgentNotice(action.announcement)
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
        private const val LIVE_TEXT_TARGET_DISSIMILARITY = 0.30
        private const val LIVE_SCENE_TARGET_DISSIMILARITY = 0.28
        private const val LIVE_TEXT_TARGET_CHROMA = 32.0
        private const val LIVE_SCENE_TARGET_CHROMA = 24.0
        private const val SMART_TARGET_CONFIRM_FRAMES = 2
        private const val SMART_TARGET_BASE_SIZE = 64
        private const val SMART_TARGET_PYRAMID_DEPTH = 2
        private const val SMART_TARGET_TRACK_INTERVAL_MS = 260L

        private const val DROPPED_PREVIEW_INTERVAL_MS = 1_000L

        private const val UNAVAILABLE_FEED_NOTICE_AFTER_MS = 1_500L
        private const val UNAVAILABLE_FEED_NOTICE_REPEAT_MS = 30_000L
        private const val VISUAL_FEED_UNAVAILABLE_MESSAGE =
            "لا تصل صورة قابلة للتحليل. تأكد من أن شاشة الهاتف مضاءة وأن بث eSight ظاهر عليها. " +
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

        private const val PROJECTION_STOPPED_MESSAGE =
            "أوقف Android مشاركة الشاشة، لذلك توقفت القراءة. افتح VisionBridge واضغط ابدأ الالتقاط للسماح بها من جديد."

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
