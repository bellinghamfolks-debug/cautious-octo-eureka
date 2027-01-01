package com.abdullah.visionbridge.data.diagnostics

import android.graphics.Bitmap
import android.os.SystemClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Process-wide ordered diagnostic actor.
 *
 * The recorder is always active once the application container is created. Visual evidence is stored
 * as aggregate fingerprints when evidence capture is disabled. When explicitly enabled, bounded
 * local bitmap copies are encoded into compressed video segments by the evidence worker. Export remains a queue barrier for
 * accepted evidence and events; capacity drops are recorded explicitly.
 */
// DENSE_DIAGNOSTIC_EVIDENCE_V381
// TEN_MINUTE_DIAGNOSTIC_TIMELINE_V382
// TEN_MINUTE_DIAGNOSTIC_TIMELINE_HARDENING_V382
// EVERY_ANALYSIS_INPUT_EVIDENCE_V383
// COMPRESSED_VIDEO_EVIDENCE_V316
object DiagnosticHub {
    private const val FATAL_FLUSH_TIMEOUT_MS = 2_000L
    // The 10-minute timeline is the primary visual record. Selected-input snapshots are
    // supplemental and deliberately sparse so they cannot consume the timeline budget.
    private const val DENSE_SELECTED_EVIDENCE_INTERVAL_MS = 5_000L
    private const val TIMELINE_EVIDENCE_INTERVAL_MS = 1_000L
    private val TIMELINE_EVIDENCE_WINDOW_MS: Long get() = DiagnosticProfile.windowMs

    /**
     * Ten seconds. Frequent enough that a stall of any consequence is bracketed by two beats, rare
     * enough that a long session adds a few hundred events rather than a few thousand.
     */
    private const val HEARTBEAT_INTERVAL_MS = 10_000L

    private sealed interface Command {
        data class Record(val type: String, val fields: Map<String, Any?>) : Command
        data class Failure(
            val stage: String,
            val error: Throwable,
            val fields: Map<String, Any?>,
        ) : Command
        data class StartSession(
            val settings: Map<String, Any?>,
            val completion: CompletableDeferred<String>,
        ) : Command
        data class EndSession(
            val reason: String,
            val completion: CompletableDeferred<Unit>,
        ) : Command
        data class MarkProblem(
            val note: String,
            val nearestTrace: DiagnosticTrace?,
            val completion: CompletableDeferred<Unit>?,
        ) : Command
        data class ClearHistory(val completion: CompletableDeferred<Unit>) : Command
        data class Export(val completion: CompletableDeferred<File>) : Command
        data class Status(val completion: CompletableDeferred<DiagnosticRecorder.StorageStatus>) : Command
        data class Flush(val completion: CompletableDeferred<Unit>) : Command
        data class Fatal(val error: Throwable, val completion: CompletableDeferred<Unit>) : Command
        data class SaveReadingPlayback(
            val permit: EvidenceStore.PlaybackPermit, val cueId: String, val pcm: ByteArray,
            val playedFrames: Int, val rate: Int, val fields: Map<String, Any?>,
        ) : Command
        data class ClearReadingPlayback(val completion: CompletableDeferred<Unit>) : Command
        data class AppendAudio(val channel: String, val pcm: ByteArray, val rate: Int, val epochMs: Long,
                               val elapsedMs: Long, val fields: Map<String, Any?>) : Command
        data class SaveSentImage(val jpeg: ByteArray, val mode: String, val epochMs: Long, val elapsedNanos: Long,
                                 val fields: Map<String, Any?>) : Command
        data object CloseAudio : Command
    }

    private val commands = Channel<Command>(Channel.UNLIMITED)
    /** What the writer was given and what it kept; see [EvidenceTally]. */
    private val tally = EvidenceTally()
    // Twelve: build 85 skipped nine clips, among them every long reading, at six.
    private val playbackWrites = java.util.concurrent.Semaphore(12)
    private val readingAudioEnabled = MutableStateFlow(false)
    val readingAudioEvidence = readingAudioEnabled.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private sealed interface EvidenceTask {
        data class Capture(val bitmap: Bitmap,val frameId: String,val reason: String,
                           val fields: Map<String,Any?>,val epoch: Long,val queuedAt: Long):EvidenceTask
        data class Barrier(val completion: CompletableDeferred<Unit>):EvidenceTask
        /** Closes the growing video segments, so what was captured is playable on disk. */
        data object Finish:EvidenceTask
    }
    private val evidenceTasks=Channel<EvidenceTask>(3)
    private val evidenceSlots=java.util.concurrent.Semaphore(2)
    private val evidenceEpoch=AtomicLong(0)
    private val evidenceWriteLock=Any()

    init {
        scope.launch {
            for(task in evidenceTasks) when(task) {
                is EvidenceTask.Barrier -> task.completion.complete(Unit)
                is EvidenceTask.Finish -> runCatching { synchronized(evidenceWriteLock) { evidence?.finishOpenSegments() } }
                is EvidenceTask.Capture -> try {
                    synchronized(evidenceWriteLock) {
                        if(task.epoch==evidenceEpoch.get()) {
                            val start=SystemClock.elapsedRealtimeNanos()
                            val name=evidence?.capture(task.bitmap,task.frameId,task.reason,capturedWhileEnabled=true,sessionId=task.fields["evidenceSessionId"].toString())
                            val skippedBecause=if(name==null) evidence?.lastSkipReason() else null
                            record(if(name==null) "EVIDENCE_FRAME_SKIPPED" else "EVIDENCE_FRAME_CAPTURED",
                                task.fields+mapOf("frameId" to task.frameId,"reason" to task.reason,
                                    "file" to name,"skipReason" to skippedBecause,"evidenceQueueMs" to (start-task.queuedAt)/1e6,
                                    "evidenceWriteMs" to (SystemClock.elapsedRealtimeNanos()-start)/1e6))
                        } else record("EVIDENCE_FRAME_SKIPPED",task.fields+mapOf("frameId" to task.frameId,
                            "reason" to "explicit_discard_invalidated_pending_write"))
                    }
                } catch(error:Exception) {
                    record("EVIDENCE_WRITE_FAILED",task.fields+mapOf("errorType" to error.javaClass.simpleName))
                } finally { task.bitmap.recycle();evidenceSlots.release() }
            }
        }
    }
    private val latestTrace = AtomicReference<DiagnosticTrace?>(null)
    private val lastDenseEvidenceAtElapsedMs = AtomicLong(0L)
    private val timelineWindowStartedAtElapsedMs = AtomicLong(0L)
    // Absolute one-second slots avoid cumulative drift from encoding time.
    private val lastTimelineEvidenceSecond = AtomicLong(-1L)
    private val timelineCompletionRecorded = AtomicLong(0L)

    @Volatile
    private var recorder: DiagnosticRecorder? = null

    init {
        scope.launch {
            for (command in commands) handle(command)
        }
        scope.launch { beatWhileAlive() }
    }

    /**
     * A steady pulse, so a hole in the timeline can be read.
     *
     * A bundle once contained 216 seconds during which the app recorded nothing at all, and there
     * was no way to tell a frozen process from an idle one — the difference between a bug and a
     * user putting the phone down. A beat that should have arrived and did not is proof the process
     * was not being scheduled; the wall clock and the monotonic clock are both carried so a clock
     * change cannot be mistaken for either.
     */
    private suspend fun beatWhileAlive() {
        var lastWallMs = System.currentTimeMillis()
        var lastElapsedMs = SystemClock.elapsedRealtime()
        while (currentCoroutineContext().isActive) {
            delay(HEARTBEAT_INTERVAL_MS)
            val wallMs = System.currentTimeMillis()
            val elapsedMs = SystemClock.elapsedRealtime()
            val sinceElapsed = elapsedMs - lastElapsedMs
            record(
                "PROCESS_HEARTBEAT",
                mapOf(
                    "intervalMs" to HEARTBEAT_INTERVAL_MS,
                    "sinceLastBeatElapsedMs" to sinceElapsed,
                    "sinceLastBeatWallMs" to (wallMs - lastWallMs),
                    // Zero on a healthy pulse. Anything above it counts the beats that never ran.
                    "missedBeats" to
                        ((sinceElapsed - HEARTBEAT_INTERVAL_MS) / HEARTBEAT_INTERVAL_MS)
                            .coerceAtLeast(0L),
                ) + vitals?.snapshot().orEmpty() + ("evidence" to tally.summary().toString()),
            )
            lastWallMs = wallMs
            lastElapsedMs = elapsedMs
        }
    }

    @Volatile
    private var evidence: EvidenceStore? = null

    fun initialize(value: DiagnosticRecorder) {
        recorder = value
        evidence = value.evidenceStore
        record(
            "DIAGNOSTIC_HUB_INITIALIZED",
            mapOf(
                "automaticRecording" to true,
                "requiresProblemButton" to false,
                "storesImagesByDefault" to false,
                "optInDenseImageEvidence" to true,
                "visualEvidence" to "aggregate_fingerprint_plus_opt_in_dense_frames",
            ),
        )
    }

    /**
     * Turns failure-frame capture on or off. Off is the only default.
     *
     * Switching off stops capture and keeps what was already captured. It used to delete it, which
     * was defensible while the switch lived on a settings screen and meant "I do not want images in
     * my bundle" — but the switch is now a shortcut pressed from inside the app being captured, and
     * the whole workflow is *on, reproduce the failure, off, export*. Deleting on the third step
     * would throw away the only thing the first two were for. What keeps this safe is unchanged:
     * nothing is captured unless the user switched it on, the count is declared in the manifest and
     * in the archive name, and [discardEvidence] deletes on demand.
     */
    fun setEvidenceCapture(requested: Boolean) {
        screenEvidenceRequested = requested
        val store = evidence ?: return
        // The comprehensive profile keeps screen evidence on whatever the per-mode switch says.
        val enabled = requested || DiagnosticProfile.comprehensive
        if (store.enabled == enabled) return
        store.enabled = enabled
        if (!enabled) evidenceTasks.trySend(EvidenceTask.Finish)
        timelineWindowStartedAtElapsedMs.set(0L)
        lastTimelineEvidenceSecond.set(-1L)
        timelineCompletionRecorded.set(0L)
        lastDenseEvidenceAtElapsedMs.set(0L)
        record(
            "EVIDENCE_CAPTURE_SETTING",
            mapOf(
                "enabled" to enabled,
                "framesHeld" to store.frameCount(),
                "captureMode" to "ten_minute_compressed_video_timeline_plus_every_input",
                "timelineIntervalMs" to TIMELINE_EVIDENCE_INTERVAL_MS,
                "timelineWindowMs" to TIMELINE_EVIDENCE_WINDOW_MS,
                "selectedInputCapturePolicy" to "bounded_async_with_explicit_skips",
            ),
        )
    }

    /** Deletes every stored failure frame. The user's own answer to changing their mind. */
    fun discardEvidence() {
        val store = evidence ?: return
        synchronized(evidenceWriteLock) {
            evidenceEpoch.incrementAndGet()
            val held = store.frameCount()
            store.clear(recordAsDiscarded = true)
            record("EVIDENCE_FRAMES_DISCARDED", mapOf("framesDeleted" to held))
        }
    }

    /** How many failure frames are currently held, for anything that has to say so out loud. */
    fun evidenceFrameCount(): Int = evidence?.frameCount() ?: 0

    // region comprehensive diagnostics

    @Volatile private var screenEvidenceRequested = false
    private val comprehensiveState = MutableStateFlow(false)
    private val microphoneState = MutableStateFlow(false)
    val comprehensive = comprehensiveState.asStateFlow()
    val comprehensiveMicrophone = microphoneState.asStateFlow()
    @Volatile private var vitals: DeviceVitals? = null
    @Volatile private var profileStore: android.content.SharedPreferences? = null

    /** Restores the user's choice; called once at start-up. */
    fun restoreProfile(context: android.content.Context) {
        val prefs = context.getSharedPreferences("diagnostic_profile", android.content.Context.MODE_PRIVATE)
        profileStore = prefs
        val source = DeviceVitals(context)
        vitals = source
        // Off the main thread: an ANR's trace is read from disk here.
        scope.launch { source.previousExits().forEach { record("PREVIOUS_PROCESS_EXIT", it) } }
        applyProfile(prefs.getBoolean("comprehensive", false), prefs.getBoolean("microphone", false), persist = false)
    }

    /**
     * Switches the comprehensive profile (see [DiagnosticProfile]). It turns on screen and audio
     * evidence with it; the microphone needs [microphone] as well, and only applies with it on.
     */
    fun setComprehensive(enabled: Boolean, microphone: Boolean = microphoneState.value) =
        applyProfile(enabled, microphone, persist = true)

    private fun applyProfile(enabled: Boolean, microphone: Boolean, persist: Boolean) {
        DiagnosticProfile.comprehensive = enabled
        DiagnosticProfile.microphone = enabled && microphone
        comprehensiveState.value = enabled
        microphoneState.value = enabled && microphone
        if (persist) profileStore?.edit()?.putBoolean("comprehensive", enabled)
            ?.putBoolean("microphone", enabled && microphone)?.apply()
        evidence?.let { store ->
            // Off again, screen capture returns to what the user's own switch says.
            if (enabled) store.enabled = true
            else { commands.trySend(Command.CloseAudio); setEvidenceCapture(screenEvidenceRequested) }
        }
        recorder?.ownLogcat?.let { log -> scope.launch { if (enabled) log.start() else log.stop() } }
        record("COMPREHENSIVE_DIAGNOSTICS_SETTING", mapOf("enabled" to enabled, "microphone" to (enabled && microphone),
            "windowMs" to DiagnosticProfile.windowMs, "evidenceByteCap" to DiagnosticProfile.evidenceByteCap,
            "exportByteLimit" to DiagnosticProfile.exportByteLimit))
    }

    /** Sound for the comprehensive bundle: a mode's voice, the companion's voice or its microphone. */
    fun audio(channel: String, pcm: ByteArray, rate: Int, fields: Map<String, Any?> = emptyMap()) {
        if (!DiagnosticProfile.comprehensive) return
        if (channel == MICROPHONE_CHANNEL && !DiagnosticProfile.microphone) return
        commands.trySend(Command.AppendAudio(channel, pcm, rate, System.currentTimeMillis(),
            android.os.SystemClock.elapsedRealtime(), fields))
    }

    /**
     * One message from the model: its sound as received — before any decision to drop it — and what
     * became of it. [audio] holds the message's PCM parts.
     */
    internal fun wire(ledger: WireLedger, channel: String, turnId: String?, disposition: String,
                      audio: List<Pair<ByteArray, Int>>, text: String, flags: List<String>) {
        if (!DiagnosticProfile.comprehensive) return
        audio.forEach { (pcm, rate) -> audio(channel, pcm, rate, mapOf("turnId" to turnId)) }
        ledger.add(SystemClock.elapsedRealtime(), turnId, disposition, audio.sumOf { it.first.size }, text, flags)
    }

    /** What was actually written to the speaker, a slice at a time. */
    fun heard(channel: String, pcm: ByteArray, offset: Int, length: Int, rate: Int) {
        if (!DiagnosticProfile.comprehensive || length <= 0) return
        audio(channel, pcm.copyOfRange(offset, offset + length), rate)
    }

    /** The exact image a mode sent to Gemini, for the comprehensive bundle. */
    fun sentImage(jpeg: ByteArray, mode: String, fields: Map<String, Any?> = emptyMap()) {
        if (!DiagnosticProfile.comprehensive) return
        commands.trySend(Command.SaveSentImage(jpeg, mode, System.currentTimeMillis(),
            SystemClock.elapsedRealtimeNanos(), fields))
    }

    /** [text] when the comprehensive profile keeps text, otherwise nothing. */
    fun text(text: String?): String? = if (DiagnosticProfile.keepsText) text else null

    const val MICROPHONE_CHANNEL = "companion-mic"

    // endregion

    /** This choice is process-local and independent of consent to capture screen frames. */
    fun setReadingAudioEvidence(enabled: Boolean) {
        evidence?.setPlaybackCapture(enabled)
        readingAudioEnabled.value = enabled
        record("READING_PLAYBACK_EVIDENCE_SETTING", mapOf("enabled" to enabled, "includesMicrophone" to false))
    }

    fun readingEvidencePermit(): EvidenceStore.PlaybackPermit? = evidence?.playbackPermit()

    fun saveReadingPlayback(
        permit: EvidenceStore.PlaybackPermit?, cueId: String, pcm: ByteArray,
        playedFrames: Int, rate: Int, fields: Map<String, Any?>,
    ) {
        if (permit == null || readingEvidencePermit() != permit) return
        if (!playbackWrites.tryAcquire()) {
            record("READING_PLAYBACK_EVIDENCE_SKIPPED", mapOf("cueId" to cueId, "reason" to "writer_capacity"))
            return
        }
        if (!commands.trySend(Command.SaveReadingPlayback(permit, cueId, pcm, playedFrames, rate, fields)).isSuccess) {
            playbackWrites.release()
        }
    }

    suspend fun clearReadingPlayback() {
        val completion = CompletableDeferred<Unit>()
        commands.send(Command.ClearReadingPlayback(completion))
        completion.await()
    }

    /**
     * Keeps the frame behind a named failure, when the user has switched capture on.
     *
     * Called where a bitmap is still in hand and something has demonstrably gone wrong. Without
     * this, a page that was not read cannot be told apart from a page that was read and discarded,
     * and those two need opposite repairs.
     */
    fun evidence(bitmap: Bitmap, frameId: String, reason: String, fields: Map<String, Any?> = emptyMap()) {
        val store = evidence ?: return
        if (!store.enabled) return
        if(!evidenceSlots.tryAcquire()) {
            record("EVIDENCE_FRAME_SKIPPED",fields+mapOf("frameId" to frameId,"reason" to "writer_capacity"))
            return
        }
        val epoch=evidenceEpoch.get()
        val started=SystemClock.elapsedRealtimeNanos()
        val snapshot=try { evidenceSnapshot(bitmap) } catch(error:Exception) { null }
        if(snapshot==null) { evidenceSlots.release();record("EVIDENCE_FRAME_SKIPPED",fields+mapOf("reason" to "snapshot_failed"));return }
        val task=EvidenceTask.Capture(snapshot,frameId,reason,fields+mapOf("evidenceSessionId" to store.currentSessionId,
            "sourceWidth" to bitmap.width,"sourceHeight" to bitmap.height,
            "evidenceSnapshotCopyMs" to (SystemClock.elapsedRealtimeNanos()-started)/1e6),epoch,started)
        if(!evidenceTasks.trySend(task).isSuccess) {
            snapshot.recycle();evidenceSlots.release()
            record("EVIDENCE_FRAME_SKIPPED",fields+mapOf("frameId" to frameId,"reason" to "writer_queue_full"))
        }
    }

    /**
     * The copy the evidence worker owns, already at the size it will be encoded at. Copying a
     * full-resolution frame only to shrink it on the worker cost memory and time on the capture
     * path for pixels that were never kept.
     */
    private fun evidenceSnapshot(bitmap: Bitmap): Bitmap {
        val longEdge = maxOf(bitmap.width, bitmap.height)
        if (longEdge <= EvidenceVideoPlan.LONG_EDGE_PX) return bitmap.copy(Bitmap.Config.ARGB_8888, false)
        val factor = EvidenceVideoPlan.LONG_EDGE_PX.toDouble() / longEdge
        val scaled = Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * factor).toInt().coerceAtLeast(1),
            (bitmap.height * factor).toInt().coerceAtLeast(1),
            true,
        )
        return if (scaled === bitmap) bitmap.copy(Bitmap.Config.ARGB_8888, false) else scaled
    }

    /**
     * Keeps one real screen frame per second for ten minutes while image evidence is enabled.
     * This runs before change-detection throttling, so a static page is still represented across
     * the whole diagnostic window rather than by a single accepted analysis frame.
     */
    fun timelineFrame(
        bitmap: Bitmap,
        frameId: String,
        fields: Map<String, Any?> = emptyMap(),
    ) {
        val store = evidence ?: return
        if (!store.enabled) return
        val now = SystemClock.elapsedRealtime()
        var windowStart = timelineWindowStartedAtElapsedMs.get()
        if (windowStart == 0L) {
            if (timelineWindowStartedAtElapsedMs.compareAndSet(0L, now)) {
                windowStart = now
                record(
                    "EVIDENCE_TIMELINE_STARTED",
                    mapOf(
                        "configuredWindowMs" to TIMELINE_EVIDENCE_WINDOW_MS,
                        "intervalMs" to TIMELINE_EVIDENCE_INTERVAL_MS,
                        "targetFrames" to TIMELINE_EVIDENCE_WINDOW_MS / TIMELINE_EVIDENCE_INTERVAL_MS,
                    ),
                )
            } else {
                windowStart = timelineWindowStartedAtElapsedMs.get()
            }
        }
        val elapsed = (now - windowStart).coerceAtLeast(0L)
        if (elapsed >= TIMELINE_EVIDENCE_WINDOW_MS) {
            if (timelineCompletionRecorded.compareAndSet(0L, 1L)) {
                record(
                    "EVIDENCE_TIMELINE_COMPLETED",
                    mapOf(
                        "elapsedMs" to elapsed,
                        "framesHeld" to store.frameCount(),
                        "targetFrames" to TIMELINE_EVIDENCE_WINDOW_MS / TIMELINE_EVIDENCE_INTERVAL_MS,
                        "coverageWindowSeconds" to TIMELINE_EVIDENCE_WINDOW_MS / 1_000,
                    ),
                )
            }
            return
        }

        // Save at most once in each absolute second of the ten-minute window. Compression time can
        // delay a frame inside its slot, but it cannot push every later frame progressively later.
        val timelineSecond = elapsed / TIMELINE_EVIDENCE_INTERVAL_MS
        while (true) {
            val previousSecond = lastTimelineEvidenceSecond.get()
            if (previousSecond >= timelineSecond) return
            if (lastTimelineEvidenceSecond.compareAndSet(previousSecond, timelineSecond)) {
                val missedSeconds = (timelineSecond - previousSecond - 1L).coerceAtLeast(0L)
                if (missedSeconds > 0L && previousSecond >= 0L) {
                    record(
                        "EVIDENCE_TIMELINE_SLOT_GAP",
                        mapOf(
                            "previousSecond" to previousSecond,
                            "currentSecond" to timelineSecond,
                            "missedSeconds" to missedSeconds,
                        ),
                    )
                }
                break
            }
        }

        evidence(
            bitmap = bitmap,
            frameId = frameId,
            reason = "timeline_1s",
            fields = fields + mapOf(
                "evidenceRole" to "timeline",
                "timelineElapsedMs" to elapsed,
                "timelineSecond" to timelineSecond,
                "timelineIntervalMs" to TIMELINE_EVIDENCE_INTERVAL_MS,
                "timelineWindowMs" to TIMELINE_EVIDENCE_WINDOW_MS,
            ),
        )
    }

    fun observeTrace(trace: DiagnosticTrace) {
        latestTrace.set(trace)
    }

    fun record(type: String, fields: Map<String, Any?> = emptyMap()) {
        // Stamped here, where it happened. The writer shares its queue with images and sound, and
        // an event stamped when written could carry a time seconds after the fact.
        commands.trySend(Command.Record(type, stamp() + fields))
    }

    private fun stamp(): Map<String, Any?> = mapOf("epochMs" to System.currentTimeMillis(),
        "elapsedRealtimeNanos" to SystemClock.elapsedRealtimeNanos(), "thread" to Thread.currentThread().name)

    fun failure(stage: String, error: Throwable, fields: Map<String, Any?> = emptyMap()) {
        commands.trySend(Command.Failure(stage, error, stamp() + fields))
    }

    /**
     * Records the selected visual input without retaining the image itself.
     *
     * Existing callers keep passing the live bitmap, but it is sampled synchronously into aggregate
     * measurements and a one-way hash. The bitmap is never copied, encoded, or owned by diagnostics.
     */
    fun frame(
        bitmap: Bitmap,
        frameId: String,
        stage: String,
        metadata: Map<String, Any?> = emptyMap(),
    ) {
        recordVisualFingerprint(
            bitmap = bitmap,
            frameId = frameId,
            role = "selected_input",
            reason = stage,
            eventType = "FRAME_VISUAL_FINGERPRINT",
            metadata = metadata,
        )
        captureExactAnalysisInputEvidence(bitmap, frameId, stage, metadata)
    }

    /** Save every selected OCR/Gemini visual input while opt-in diagnostics are enabled. */
    private fun captureExactAnalysisInputEvidence(
        bitmap: Bitmap,
        frameId: String,
        stage: String,
        metadata: Map<String, Any?>,
    ) {
        val store = evidence ?: return
        if (!store.enabled) return
        // The comprehensive profile already keeps the very bytes sent to the cloud (sent-*.jpg);
        // a second, re-encoded copy would only make the bundle larger.
        if (DiagnosticProfile.comprehensive && metadata["cloudLiveDirect"] == true) return
        val safeStage = stage.replace(Regex("[^A-Za-z0-9_-]"), "_").take(20)
        evidence(
            bitmap = bitmap,
            frameId = frameId,
            reason = "analysis_input_$safeStage",
            fields = metadata + mapOf(
                "evidenceRole" to "analysis_input",
                "sourceStage" to stage,
                "analysisInputCapturePolicy" to "bounded_async_with_explicit_skips",
                "analysisInputThrottled" to true,
            ),
        )
    }

    /** Records a representative rejected frame as metrics only, never as a preview image. */
    fun preview(
        bitmap: Bitmap,
        frameId: String,
        reason: String,
        metadata: Map<String, Any?> = emptyMap(),
    ) {
        recordVisualFingerprint(
            bitmap = bitmap,
            frameId = frameId,
            role = "rejected_or_throttled",
            reason = reason,
            eventType = "DROPPED_FRAME_VISUAL_FINGERPRINT",
            metadata = metadata,
        )
    }

    private fun recordVisualFingerprint(
        bitmap: Bitmap,
        frameId: String,
        role: String,
        reason: String,
        eventType: String,
        metadata: Map<String, Any?>,
    ) {
        val started = SystemClock.elapsedRealtimeNanos()
        runCatching {
            VisualFingerprintAnalyzer.analyze(
                bitmap = bitmap,
                role = role,
                frameId = frameId,
                reason = reason,
            )
        }.onSuccess { fingerprint ->
            val completed = SystemClock.elapsedRealtimeNanos()
            record(
                eventType,
                metadata + fingerprint + mapOf(
                    "fingerprintComputationMs" to (completed - started) / 1_000_000.0,
                    "fingerprintCompletedElapsedNanos" to completed,
                    "fingerprintSinceCaptureMs" to sinceCaptureFromMetadata(metadata, completed),
                ),
            )
        }.onFailure { error ->
            failure(
                "VISUAL_FINGERPRINT",
                error,
                metadata + mapOf(
                    "frameId" to frameId,
                    "role" to role,
                    "reason" to reason,
                    "storesImage" to false,
                ),
            )
        }
    }

    suspend fun startSession(settings: Map<String, Any?>): String {
        val completion = CompletableDeferred<String>()
        commands.send(Command.StartSession(settings, completion))
        return completion.await()
    }

    suspend fun endSession(reason: String) {
        val completion = CompletableDeferred<Unit>()
        commands.send(Command.CloseAudio)
        commands.send(Command.EndSession(reason, completion))
        completion.await()
    }

    /** Optional manual label. Automatic recording and anomaly detection do not depend on this. */
    suspend fun markProblem(note: String = "") {
        val completion = CompletableDeferred<Unit>()
        commands.send(Command.MarkProblem(note, latestTrace.get(), completion))
        completion.await()
    }

    fun markProblemAsync(note: String = "") {
        commands.trySend(Command.MarkProblem(note, latestTrace.get(), null))
    }

    suspend fun clearHistory() {
        val barrier = CompletableDeferred<Unit>()
        evidenceTasks.send(EvidenceTask.Barrier(barrier))
        barrier.await()
        val completion = CompletableDeferred<Unit>()
        commands.send(Command.ClearHistory(completion))
        completion.await()
    }

    suspend fun export(): File {
        val barrier=CompletableDeferred<Unit>()
        evidenceTasks.send(EvidenceTask.Barrier(barrier))
        barrier.await()
        val completion = CompletableDeferred<File>()
        commands.send(Command.Export(completion))
        return completion.await()
    }

    suspend fun storageStatus(): DiagnosticRecorder.StorageStatus {
        val completion = CompletableDeferred<DiagnosticRecorder.StorageStatus>()
        commands.send(Command.Status(completion))
        return completion.await()
    }

    suspend fun flush() {
        val completion = CompletableDeferred<Unit>()
        commands.send(Command.Flush(completion))
        completion.await()
    }

    fun recordFatalBlocking(error: Throwable) {
        val target = recorder ?: return
        val completion = CompletableDeferred<Unit>()
        val accepted = commands.trySend(Command.Fatal(error, completion)).isSuccess
        if (!accepted) {
            target.recordFatalBlocking(error)
            return
        }
        runBlocking(Dispatchers.IO) {
            val completed = withTimeoutOrNull(FATAL_FLUSH_TIMEOUT_MS) {
                completion.await()
                true
            } ?: false
            if (!completed) target.recordFatalBlocking(error)
        }
    }

    fun sinceCaptureMs(capturedAtElapsedNanos: Long): Double =
        (SystemClock.elapsedRealtimeNanos() - capturedAtElapsedNanos)
            .coerceAtLeast(0L) / 1_000_000.0

    private suspend fun handle(command: Command) {
        val target = recorder
        if (target == null) {
            completeWithoutRecorder(command)
            return
        }

        when (command) {
            is Command.Record -> {
                tally.offered("events")
                (command.fields["elapsedRealtimeNanos"] as? Long)?.let {
                    tally.delay((SystemClock.elapsedRealtimeNanos() - it) / 1_000_000L)
                }
                runCatching { target.record(command.type, command.fields) }
                    .onSuccess { tally.kept("events") }
                    .onFailure { tally.lost("events", "${command.type}:${it.javaClass.simpleName}") }
            }
            is Command.SaveReadingPlayback -> try {
                val path = runCatching {
                    target.evidenceStore.savePlayback(command.permit, command.cueId, command.pcm,
                        command.playedFrames, command.rate)
                }.getOrNull()
                runCatching {
                    if (path == null) {
                        target.record("READING_PLAYBACK_EVIDENCE_SKIPPED", mapOf("cueId" to command.cueId,
                            "reason" to "disabled_full_or_unavailable"))
                    } else {
                        target.record("READING_PLAYBACK_EVIDENCE_SAVED", command.fields + ("file" to "evidence/$path"))
                    }
                }
            } finally { playbackWrites.release() }
            is Command.AppendAudio -> {
                val kind = "audioBytes:${command.channel}"
                val bytes = command.pcm.size.toLong()
                tally.offered(kind, bytes)
                runCatching {
                    target.evidenceStore.appendAudio(command.channel, command.pcm, command.rate, command.epochMs,
                        command.elapsedMs, command.fields)
                }.onSuccess { kept ->
                    if (kept) tally.kept(kind, bytes)
                    else tally.lost(kind, target.evidenceStore.lastAudioLoss, bytes)
                }.onFailure { tally.lost(kind, it.javaClass.simpleName, bytes) }
            }
            is Command.SaveSentImage -> runCatching {
                tally.offered("sentImages")
                val path = target.evidenceStore.saveSentImage(command.jpeg, command.mode, command.epochMs, command.fields)
                if (path != null) tally.kept("sentImages") else tally.lost("sentImages", "no_room_or_write_failed")
                target.record(if (path != null) "SENT_IMAGE_SAVED" else "SENT_IMAGE_SKIPPED",
                    command.fields + mapOf("epochMs" to command.epochMs, "elapsedRealtimeNanos" to command.elapsedNanos,"mode" to command.mode, "bytes" to command.jpeg.size, "file" to path?.let { "evidence/$it" }))
            }
            Command.CloseAudio -> runCatching { target.evidenceStore.closeAudioStreams() }
            is Command.ClearReadingPlayback -> complete(command.completion) {
                target.evidenceStore.clearPlayback()
                target.record("READING_PLAYBACK_EVIDENCE_DISCARDED")
            }
            is Command.Failure -> runCatching {
                target.recordFailure(command.stage, command.error, command.fields)
            }
            is Command.StartSession -> complete(command.completion) {
                VisualFingerprintAnalyzer.reset()
                lastDenseEvidenceAtElapsedMs.set(0L)
                timelineWindowStartedAtElapsedMs.set(0L)
                lastTimelineEvidenceSecond.set(-1L)
                timelineCompletionRecorded.set(0L)
                target.evidenceStore.beginSessionWindow()
                tally.reset()
                target.startSession(command.settings)
            }
            is Command.EndSession -> complete(command.completion) {
                target.record("EVIDENCE_INTEGRITY", tally.summary())
                target.endSession(command.reason)
            }
            is Command.MarkProblem -> {
                val fields = command.nearestTrace?.fields(
                    mapOf(
                        "note" to command.note,
                        "nearestTraceId" to command.nearestTrace.traceId,
                        "nearestFrameId" to command.nearestTrace.frameId,
                        "markerAgeFromNearestCaptureMs" to sinceCaptureMs(
                            command.nearestTrace.capturedAtElapsedNanos
                        ),
                        "manualMarkerOptional" to true,
                    ),
                ) ?: mapOf(
                    "note" to command.note,
                    "nearestTraceAvailable" to false,
                    "manualMarkerOptional" to true,
                )
                val result = runCatching { target.record("USER_MARKED_PROBLEM", fields) }
                command.completion?.let { completion ->
                    val failure = result.exceptionOrNull()
                    if (failure == null) completion.complete(Unit)
                    else completion.completeExceptionally(failure)
                }
            }
            is Command.ClearHistory -> complete(command.completion) {
                synchronized(evidenceWriteLock) {
                    evidenceEpoch.incrementAndGet()
                    target.evidenceStore.clear()
                }
                latestTrace.set(null)
                VisualFingerprintAnalyzer.reset()
                lastDenseEvidenceAtElapsedMs.set(0L)
                timelineWindowStartedAtElapsedMs.set(0L)
                lastTimelineEvidenceSecond.set(-1L)
                timelineCompletionRecorded.set(0L)
                target.clearHistory()
            }
            is Command.Export -> complete(command.completion) { target.export() }
            is Command.Status -> complete(command.completion) { target.storageStatus() }
            is Command.Flush -> complete(command.completion) { target.flush() }
            is Command.Fatal -> complete(command.completion) {
                target.recordFailure("UNCAUGHT_EXCEPTION", command.error)
                target.flush()
            }
        }
    }

    private fun completeWithoutRecorder(command: Command) {
        val error = IllegalStateException("Diagnostic recorder is not initialized")
        when (command) {
            is Command.StartSession -> command.completion.completeExceptionally(error)
            is Command.EndSession -> command.completion.completeExceptionally(error)
            is Command.ClearHistory -> command.completion.completeExceptionally(error)
            is Command.ClearReadingPlayback -> command.completion.completeExceptionally(error)
            is Command.SaveReadingPlayback -> playbackWrites.release()
            is Command.AppendAudio, is Command.SaveSentImage, Command.CloseAudio -> Unit
            is Command.Export -> command.completion.completeExceptionally(error)
            is Command.Status -> command.completion.completeExceptionally(error)
            is Command.Flush -> command.completion.complete(Unit)
            is Command.Fatal -> command.completion.completeExceptionally(error)
            is Command.MarkProblem -> command.completion?.completeExceptionally(error)
            else -> Unit
        }
    }

    private suspend fun <T> complete(
        deferred: CompletableDeferred<T>,
        operation: suspend () -> T,
    ) {
        try {
            deferred.complete(operation())
        } catch (error: Throwable) {
            deferred.completeExceptionally(error)
        }
    }

    private fun sinceCaptureFromMetadata(
        metadata: Map<String, Any?>,
        nowNanos: Long,
    ): Double? {
        val captured = (metadata["capturedAtElapsedNanos"] as? Number)?.toLong() ?: return null
        return (nowNanos - captured).coerceAtLeast(0L) / 1_000_000.0
    }
}

/** One immutable trace identity follows the same visual frame through every coroutine layer. */
data class DiagnosticTrace(
    val traceId: String,
    val frameId: String,
    val capturedAtEpochMs: Long,
    val capturedAtElapsedNanos: Long,
    val turn: com.abdullah.visionbridge.domain.model.AnalysisTurn? = null,
    val section: String? = null,
    val acceptedContentHash:String? = null,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<DiagnosticTrace>

    fun fields(extra: Map<String, Any?> = emptyMap()): Map<String, Any?> = mapOf(
        "turnId" to (turn?.turnId ?: traceId),
        "traceId" to traceId,
        "frameId" to frameId,
        "capturedAtEpochMs" to capturedAtEpochMs,
        "capturedAtElapsedNanos" to capturedAtElapsedNanos,
        "sinceCaptureMs" to DiagnosticHub.sinceCaptureMs(capturedAtElapsedNanos),
    ) + (turn?.fields() ?: emptyMap()) + mapOf("contentSection" to section, "acceptedContentHash" to acceptedContentHash) + extra
}
