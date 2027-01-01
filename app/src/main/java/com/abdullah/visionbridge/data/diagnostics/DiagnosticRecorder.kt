package com.abdullah.visionbridge.data.diagnostics

import android.content.Context
import android.os.Build
import android.os.SystemClock
import com.abdullah.visionbridge.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Continuous diagnostic flight recorder; images remain opt-in only. */
// DENSE_DIAGNOSTIC_EVIDENCE_V381
// TEN_MINUTE_DIAGNOSTIC_TIMELINE_V382
class DiagnosticRecorder(context: Context) {
    data class StorageStatus(
        val sessionCount: Int,
        val totalBytes: Long,
        val imageCount: Int,
        val currentSessionId: String?,
    )

    private data class TraceStats(
        val sessionId: String,
        val traceId: String,
        var frameId: String = "",
        var capturedAtEpochMs: Long = 0L,
        var eventCount: Int = 0,
        var firstLocalMs: Double? = null,
        var firstCloudRequestMs: Double? = null,
        var firstCloudChunkMs: Double? = null,
        var firstDisplayedMs: Double? = null,
        var maxLocalChars: Int = 0,
        var maxModelChars: Int = 0,
        var maxDisplayedChars: Int = 0,
        var cancellationCount: Int = 0,
        var fingerprintCount: Int = 0,
        val dropReasons: MutableSet<String> = linkedSetOf(),
        val qualityClasses: MutableSet<String> = linkedSetOf(),
        val findingCodes: MutableSet<String> = linkedSetOf(),
    )

    private val appContext = context.applicationContext
    private val root = File(appContext.filesDir, "diagnostic_black_box").apply { mkdirs() }
    private val sessions = File(root, "sessions").apply { mkdirs() }
    /** Frames kept for named failures, when the user has asked for them. Empty unless switched on. */
    val evidenceStore = EvidenceStore(File(root, "evidence"))
    internal val ownLogcat = OwnLogcat(File(root, "logcat"))

    private val mutex = Mutex()
    private val processId = UUID.randomUUID().toString()

    @Volatile private var sessionId: String? = null
    @Volatile private var sessionDir: File? = null
    @Volatile private var eventSequence = 0L

    private var eventStream: FileOutputStream? = null
    private var eventWriter: BufferedWriter? = null
    private var lastDurableSyncNanos = 0L
    private var eventsSinceDurableSync = 0

    /** Guarded by [mutex], like every other write path here. */
    private val findingBudget = FindingBudget()

    init {
        runCatching { purgeLegacyImagesWithoutLock() }
    }

    suspend fun startSession(settings: Map<String, Any?>): String = withContext(Dispatchers.IO) {
        mutex.withLock {
            closeWriterLocked()
            val id = "${timestamp()}_${UUID.randomUUID()}"
            val dir = File(sessions, id).apply { mkdirs() }
            sessionId = id
            evidenceStore.currentSessionId = id
            sessionDir = dir
            eventSequence = 0L
            findingBudget.reset()
            writeDeviceFileLocked(dir, id, settings)
            openWriterLocked()
            appendLocked("SESSION_START", mapOf("settings" to settings), forceDurable = true)
            appendLocked(
                "AUTOMATIC_DIAGNOSTICS_ACTIVE",
                mapOf(
                    "requiresManualProblemMarker" to false,
                    "continuousRecording" to true,
                    "storesImages" to false,
                    "visualEvidence" to "aggregate_metrics_and_one_way_hash",
                    "retentionDays" to RETENTION_DAYS,
                    "maximumRawBytes" to MAX_TOTAL_BYTES,
                ),
                forceDurable = true,
            )
            val retention = pruneRetainedSessionsLocked()
            if (retention.isNotEmpty()) appendLocked("RETENTION_APPLIED", retention, forceDurable = true)
            id
        }
    }

    suspend fun endSession(reason: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureSessionLocked()
            appendFindingBudgetSummaryLocked()
            appendLocked("SESSION_END", mapOf("reason" to reason), forceDurable = true)
            durableSyncLocked()
        }
    }

    suspend fun record(type: String, fields: Map<String, Any?> = emptyMap()) = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureSessionLocked()
            appendLocked(type, fields)
        }
    }

    suspend fun markProblem(note: String = "") = record(
        "USER_MARKED_PROBLEM",
        mapOf(
            "note" to note.take(MAX_NOTE_CHARS),
            "optionalMarker" to true,
            "automaticRecordingAlreadyActive" to true,
        ),
    )

    suspend fun recordFailure(stage: String, error: Throwable, fields: Map<String, Any?> = emptyMap()) {
        record(
            "FAILURE",
            fields + mapOf(
                "stage" to stage,
                "exception" to error::class.java.name,
                "message" to (error.message ?: ""),
                "stackTrace" to error.stackTraceToString().take(MAX_STACK_CHARS),
            ),
        )
    }

    fun recordFatalBlocking(error: Throwable) {
        runCatching {
            runBlocking(Dispatchers.IO) {
                recordFailure("UNCAUGHT_EXCEPTION", error)
                flush()
            }
        }
    }

    suspend fun flush() = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (sessionDir != null) durableSyncLocked()
        }
    }

    /** Called through the diagnostic actor after its evidence barrier. */
    suspend fun clearHistory() = withContext(Dispatchers.IO) {
        mutex.withLock {
            ownLogcat.clear()
            closeWriterLocked()
            sessionId = null
            sessionDir = null
            eventSequence = 0L
            findingBudget.reset()
            check(sessions.deleteRecursively()) { "تعذر حذف بعض سجلات التشخيص" }
            check(sessions.mkdirs() || sessions.isDirectory)
            val exports = File(appContext.cacheDir, "diagnostic_exports")
            check(!exports.exists() || exports.deleteRecursively()) { "تعذر حذف ملفات التشخيص المصدّرة" }
        }
    }

    suspend fun export(): File = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureSessionLocked()
            appendLocked(
                "EXPORT_STARTED",
                mapOf(
                    "automaticRecording" to true,
                    "includesImages" to (evidenceStore.frameCount() > 0),
                    "imageCount" to evidenceStore.frameCount(),
                    "manualMarkerRequired" to false,
                ),
                forceDurable = true,
            )
            durableSyncLocked()
            purgeLegacyImagesLocked()

            val exportDir = File(appContext.cacheDir, "diagnostic_exports").apply { mkdirs() }
            exportDir.listFiles()?.filter { it.isFile }?.forEach { it.delete() }
            val output = File(
                exportDir,
                if (evidenceStore.frameCount() > 0) {
                    "VisionBridge-automatic-diagnostics-${timestamp()}-WITH-${evidenceStore.frameCount()}-FRAMES.zip"
                } else {
                    "VisionBridge-automatic-diagnostics-${timestamp()}-NO-IMAGES.zip"
                },
            )
            // A growing segment is not playable until it is finished; the bundle gets finished ones.
            evidenceStore.finishOpenSegments()
            evidenceStore.closeAudioStreams()
            val audioStarted = SystemClock.elapsedRealtime()
            val compacted = evidenceStore.compactAudio()
            appendLocked("EXPORT_AUDIO_COMPACTED", mapOf("files" to compacted,
                "elapsedMs" to SystemClock.elapsedRealtime() - audioStarted))
            val selection=EvidenceExportSelection.select(
                evidenceStore.files().map { EvidenceExportSelection.Item(
                    it.relativeTo(evidenceStore.directory).invariantSeparatorsPath,it.length(),it.lastModified()) },
                EvidenceVideoPlan.EVIDENCE_BYTE_CAP)
            val evidencePaths=selection.included.map { it.path }.filter(EvidenceExportSelection::isMedia)
            val soundPaths = evidencePaths.filter { it.endsWith(".wav") || it.endsWith(".m4a") }
            val playbackPaths = soundPaths.filter { it.substringAfterLast('/').startsWith("reading-") }
            val microphoneIncluded = soundPaths.any { DiagnosticHub.MICROPHONE_CHANNEL in it }
            val companionIncluded = evidencePaths.any { "companion" in it.substringAfterLast('/') }
            val evidenceReferences=mutableListOf<String>()
            sessionFiles().forEach { session -> forEachEvent(session) { e ->
                if(e.optString("type")=="EVIDENCE_FRAME_CAPTURED") evidenceReferences+=e.optString("file")
            } }
            val absent=evidenceStore.absentReferences()
            val evidenceAudit=EvidenceArchiveAudit.check(evidencePaths - soundPaths.toSet(),evidenceReferences,
                accountedFor=absent.keys+selection.omitted.map { it.path })
            val summary = buildSummaryLocked()
            val findings = buildAutomaticFindingsLocked()
            val traceAnalysis = buildTraceAnalysisLocked()
            val verdict = buildSessionVerdictLocked()
            val evidenceBytes=selection.included.sumOf { it.bytes }
            // Newest first, so when the bundle has to stop somewhere it stops at the oldest history.
            val sessionBudget=EvidenceVideoPlan.EXPORT_BYTE_LIMIT-evidenceBytes-SUMMARY_RESERVE_BYTES
            val omittedSessions=mutableListOf<String>()
            val counter=CountingOutputStream(FileOutputStream(output))

            ZipOutputStream(counter).use { zip ->
                zip.setLevel(Deflater.BEST_COMPRESSION)
                sessionFiles().sortedByDescending { it.name }.forEachIndexed { position, session ->
                    val files=session.walkTopDown().filter { it.isFile && !isImageFile(it) }.toList()
                    val estimate=files.sumOf { it.length() }/TEXT_COMPRESSION_ESTIMATE
                    if (position > 0 && counter.count + estimate > sessionBudget) {
                        omittedSessions += session.name
                        return@forEachIndexed
                    }
                    files.forEach { file ->
                        val relative = file.relativeTo(root).path.replace(File.separatorChar, '/')
                        zip.putNextEntry(ZipEntry(relative))
                        file.inputStream().use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
                }
                ownLogcat.files().forEach { log ->
                    zip.putNextEntry(ZipEntry("logcat/${log.name}"))
                    log.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
                // Evidence, when the user switched capture on. Video and JPEG are already
                // compressed; deflating them again costs time and saves nothing.
                selection.included.forEach { item ->
                    val source = File(evidenceStore.directory, item.path)
                    zip.putNextEntry(if (EvidenceExportSelection.isMedia(item.path)) StoredZipEntry.of("evidence/${item.path}", source)
                        else ZipEntry("evidence/${item.path}"))
                    source.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
                writeZipText(zip, "00_VERDICT_AR.txt", (if(!evidenceAudit.valid)
                    "فشل التحقق من اكتمال الصور: راجع EVIDENCE_INTEGRITY.json؛ لا تعتمد على اكتمال هذه الحزمة.\n" else "")+renderVerdictText(verdict))
                writeZipText(zip,"EVIDENCE_INTEGRITY.json",JSONObject(mapOf(
                    "valid" to evidenceAudit.valid,"exportedFiles" to evidencePaths.size,
                    "referencedFiles" to evidenceReferences.size,"missingReferences" to evidenceAudit.missing,
                    "collidingReferences" to evidenceAudit.colliding,
                    "accountedAbsentReferences" to evidenceAudit.accounted.size,
                    "absentReasons" to JSONObject(absent.values.groupingBy { it }.eachCount() as Map<*, *>),
                    "omittedForSize" to selection.omitted.map { it.path })).toString(2))
                writeZipText(zip, "00_session_verdict.json", verdict.toString(2))
                writeZipText(zip, "diagnostic_summary.json", summary.toString(2))
                writeZipText(zip, "automatic_findings.json", findings.toString(2))
                writeZipText(zip, "trace_analysis.json", traceAnalysis.toString(2))
                val playbackNote = if (playbackPaths.isEmpty()) "" else
                    "\n\nصوت القراءة: توجد ${playbackPaths.size} عينة WAV في evidence/. اربطها بحدث " +
                        "READING_PLAYBACK_EVIDENCE_SAVED. الملف ينتهي عند آخر عينة أكدها مؤشر تشغيل أندرويد. " +
                        "لا يقيس علو الصوت عند الأذن."
                val comprehensiveNote = if (soundPaths.size == playbackPaths.size) "" else
                    "\n\nتشخيص شامل: توجد ${soundPaths.size - playbackPaths.size} ملفات صوت مفهرسة في audio.jsonl. " +
                        "القنوات المنتهية بـ voice هي كل ما وصل من النموذج حتى لو لم يُشغَّل، وقنوات heard هي ما كُتب فعلًا إلى السماعة. " +
                        "مصير كل رسالة في LIVE_WIRE وCOMPANION_WIRE مع النموذج الذي أرسلها. استهلاك كل جواب في LIVE_USAGE. " +
                        "ما سلّمه التطبيق للتسجيل وما حُفظ وما ضاع وسببه في EVIDENCE_INTEGRITY وفي كل PROCESS_HEARTBEAT. " +
                        if (microphoneIncluded) "يتضمن تسجيل الميكروفون: صوت المستخدم ومن حوله." else "لا يتضمن صوت الميكروفون."
                writeZipText(zip, "README_AR.txt",
                    readmeFor(evidenceStore.frameCount(), evidenceStore.manifest()["evidenceFormat"] as? String) + playbackNote + comprehensiveNote)
                writeZipText(
                    zip,
                    "export_manifest.json",
                    JSONObject().apply {
                        put("schemaVersion", SCHEMA_VERSION)
                        put("exportedAtEpochMs", System.currentTimeMillis())
                        put("automaticContinuousRecording", true)
                        put("manualProblemMarkerRequired", false)
                        put("includesImages", evidenceStore.frameCount() > 0)
                        put("includesThumbnails", false)
                        put("includesPixelGrids", false)
                        put("includesVisualFingerprints", true)
                        put("visualFingerprintsReconstructable", false)
                        put("includesRecognizedText", true)
                        put("includesModelOutput", true)
                        put("includesQueueAndCancellationTimeline", true)
                        put("includesNetworkTiming", true)
                        put("includesSpeechTiming", true)
                        put("includesReadingPlaybackAudio", playbackPaths.isNotEmpty())
                        put("readingPlaybackClipCount", playbackPaths.size)
                        put("readingPlaybackAudioSource", "app_pcm_confirmed_by_android_playback_head")
                        put("includesMicrophoneAudio", microphoneIncluded)
                        put("comprehensiveAudioFileCount", soundPaths.size - playbackPaths.size)
                        put("includesAutomaticFindings", true)
                        put("includesPerTraceAnalysis", true)
                        put("includesModeCoverage", true)
                        put("companionDiagnosticsContainAudioOrTranscripts", companionIncluded || DiagnosticProfile.keepsText)
                        put("includesSessionVerdict", true)
                        // The truth about images, whichever way it falls. A bundle that carries
                        // screen frames must never look like one that does not.
                        evidenceStore.manifest().forEach { (key, value) -> put(key, value) }
                        put("evidenceFileCount",evidencePaths.size)
                        put("evidenceBytes",evidenceBytes)
                        put("evidenceFilesOmittedForSize",selection.omitted.size)
                        put("evidenceIntegrityValid",evidenceAudit.valid)
                        put("sessionCount", sessionFiles().size)
                        put("sessionsOmittedForSize", JSONArray(omittedSessions))
                        put("exportByteLimit", EvidenceVideoPlan.EXPORT_BYTE_LIMIT)
                        put("retentionDays", RETENTION_DAYS)
                        put("maximumRawBytes", MAX_TOTAL_BYTES)
                        put(
                            "privacyWarning",
                            (if (evidenceStore.frameCount() > 0) {
                                "Contains recognized text, model output, app settings, timing data and opt-in screen evidence frames, stored as compressed video. Excludes API keys and authorization headers."
                            } else {
                                "Contains recognized text, model output, app settings and timing data. It contains no screen images and excludes API keys and authorization headers."
                            }) + (if (playbackPaths.isNotEmpty()) " Includes opt-in reading playback audio." else "") +
                                (if (soundPaths.size > playbackPaths.size) " Comprehensive test: includes everything the model said, the exact images sent, and conversation text." else "") +
                                (if (microphoneIncluded) " Includes MICROPHONE recordings of the user and people nearby." else ""),
                        )
                    }.toString(2),
                )
            }
            File(exportDir, "${output.name}.sha256.txt").writeText(
                "${sha256(output)}  ${output.name}\n",
            )
            output
        }
    }

    suspend fun storageStatus(): StorageStatus = withContext(Dispatchers.IO) {
        mutex.withLock {
            purgeLegacyImagesLocked()
            val all = sessionFiles()
            StorageStatus(
                sessionCount = all.size,
                totalBytes = all.sumOf(::directoryBytes),
                imageCount = evidenceStore.frameCount(),
                currentSessionId = sessionId,
            )
        }
    }

    suspend fun clear() = withContext(Dispatchers.IO) {
        mutex.withLock {
            closeWriterLocked()
            sessions.deleteRecursively()
            sessions.mkdirs()
            sessionId = null
            sessionDir = null
            eventSequence = 0L
        }
    }

    private fun ensureSessionLocked() {
        if (sessionDir != null) {
            if (eventWriter == null) openWriterLocked()
            return
        }
        val id = "automatic_${timestamp()}_${UUID.randomUUID()}"
        val dir = File(sessions, id).apply { mkdirs() }
        sessionId = id
            evidenceStore.currentSessionId = id
        sessionDir = dir
        eventSequence = 0L
        writeDeviceFileLocked(dir, id, emptyMap())
        openWriterLocked()
        appendLocked(
            "AUTOMATIC_SESSION_RECOVERED",
            mapOf(
                "reason" to "event_arrived_before_capture_session_start",
                "storesImages" to false,
            ),
            forceDurable = true,
        )
    }

    private fun writeDeviceFileLocked(dir: File, id: String, settings: Map<String, Any?>) {
        writeJsonDurably(
            File(dir, "device.json"),
            JSONObject().apply {
                put("schemaVersion", SCHEMA_VERSION)
                put("sessionId", id)
                put("processId", processId)
                put("applicationId", BuildConfig.APPLICATION_ID)
                put("appVersion", BuildConfig.VERSION_NAME)
                put("versionCode", BuildConfig.VERSION_CODE)
                put("manufacturer", Build.MANUFACTURER)
                put("model", Build.MODEL)
                put("device", Build.DEVICE)
                put("sdk", Build.VERSION.SDK_INT)
                put("abi", Build.SUPPORTED_ABIS.joinToString(","))
                put("startedAtEpochMs", System.currentTimeMillis())
                put("startedAtElapsedRealtimeNanos", SystemClock.elapsedRealtimeNanos())
                put("automaticDiagnostics", true)
                put("storesImages", false)
                put("settings", JSONObject(settings))
            },
        )
    }

    private fun appendLocked(
        type: String,
        fields: Map<String, Any?>,
        forceDurable: Boolean = false,
        deriveFindings: Boolean = true,
    ) {
        if (eventWriter == null) openWriterLocked()
        val event = JSONObject().apply {
            put("schemaVersion", SCHEMA_VERSION)
            put("sequence", ++eventSequence)
            put("sessionId", sessionId)
            put("processId", processId)
            put("type", type)
            put("epochMs", System.currentTimeMillis())
            put("elapsedRealtimeNanos", SystemClock.elapsedRealtimeNanos())
            put("thread", Thread.currentThread().name)
            fields.forEach { (key, value) -> put(key, jsonValue(value)) }
        }
        eventWriter?.append(event.toString())?.append('\n')
        eventWriter?.flush()
        eventsSinceDurableSync++
        val now = SystemClock.elapsedRealtimeNanos()
        if (
            forceDurable ||
            eventsSinceDurableSync >= MAX_EVENTS_BETWEEN_FSYNC ||
            now - lastDurableSyncNanos >= MAX_NANOS_BETWEEN_FSYNC
        ) {
            durableSyncLocked()
        }

        if (deriveFindings && type != "AUTO_DIAGNOSTIC_FINDING") {
            deriveFindings(type, fields).forEach { finding ->
                // The same observation repeated two thousand times is one observation. What is left
                // out is counted and reported once at the end rather than dropped silently.
                if (!findingBudget.admit(findingKey(finding), findingSeverity(finding), findingValue(finding))) {
                    return@forEach
                }
                appendLocked(
                    type = "AUTO_DIAGNOSTIC_FINDING",
                    fields = finding + mapOf(
                        "relatedType" to type,
                        "relatedTraceId" to fields["traceId"],
                        "relatedFrameId" to fields["frameId"],
                    ),
                    deriveFindings = false,
                )
            }
        }
    }

    /** What makes two findings the same observation: the code plus whichever stage it names. */
    private fun findingKey(finding: Map<String, Any?>): String {
        val details = finding["details"] as? Map<*, *>
        val discriminator = details?.get("timingField")
            ?: details?.get("reason")
            ?: details?.get("stage")
            ?: details?.get("engineEvent")
        return "${finding["code"]}|${discriminator ?: ""}"
    }

    private fun findingSeverity(finding: Map<String, Any?>): String =
        finding["severity"]?.toString() ?: "warning"

    private fun findingValue(finding: Map<String, Any?>): Double? {
        val details = finding["details"] as? Map<*, *> ?: return null
        return (details["valueMs"] as? Number)?.toDouble()
            ?: (details["durationMs"] as? Number)?.toDouble()
    }

    /**
     * The one line that replaces the repetition, written before the session closes so it lands in
     * the same file as the findings it accounts for.
     */
    private fun appendFindingBudgetSummaryLocked() {
        val suppressions = findingBudget.suppressions()
        if (suppressions.isEmpty()) return
        appendLocked(
            type = "AUTO_FINDING_REPETITION_SUPPRESSED",
            fields = mapOf(
                "totalSuppressed" to findingBudget.totalSuppressed(),
                "distinctKinds" to suppressions.size,
                "warningBurst" to FindingBudget.WARNING_BURST,
                "criticalBurst" to FindingBudget.CRITICAL_BURST,
                "escalationFactor" to FindingBudget.ESCALATION,
                "kinds" to suppressions.map { suppression ->
                    mapOf(
                        "key" to suppression.key,
                        "suppressedCount" to suppression.suppressedCount,
                        "worstValue" to suppression.worstValue,
                    )
                },
            ),
            forceDurable = true,
            deriveFindings = false,
        )
    }

    private fun deriveFindings(type: String, fields: Map<String, Any?>): List<Map<String, Any?>> {
        val output = mutableListOf<Map<String, Any?>>()
        val timingCandidates = DiagnosticEventPolicy.latencyFields(type).mapNotNull { key ->
            (fields[key] as? Number)?.toDouble()?.let { key to it }
        }
        val slowest = timingCandidates.maxByOrNull { it.second }
        if (slowest != null && slowest.second >= SLOW_STAGE_MS) {
            output += finding(
                code = if (slowest.second >= CRITICAL_STAGE_MS) {
                    "CRITICAL_PIPELINE_STALL"
                } else {
                    "SLOW_PIPELINE_STAGE"
                },
                severity = if (slowest.second >= CRITICAL_STAGE_MS) "critical" else "warning",
                explanation = "تجاوزت مرحلة ${slowest.first} الحد الزمني المتوقع",
                details = mapOf("timingField" to slowest.first, "valueMs" to slowest.second),
            )
        }

        if (type == "FAILURE") {
            output += finding(
                code = "APP_STAGE_FAILURE",
                severity = "critical",
                explanation = "سجل التطبيق استثناءً في إحدى مراحل المعالجة",
                details = mapOf(
                    "stage" to fields["stage"],
                    "exception" to fields["exception"],
                    "message" to fields["message"],
                ),
            )
        }

        // A truncated answer is indistinguishable from a short one everywhere downstream: it is
        // spoken, it is recorded as read, and the user hears a confident fragment of a sentence.
        // The finish reason is the only thing that tells them apart, so it is read here rather
        // than left for a human to notice in the raw log.
        if (type == "MODEL_FINISH_REASON" && fields["truncated"] == true) {
            val reasoning = (fields["reasoningTokens"] as? Number)?.toInt()
            val answer = (fields["answerTokens"] as? Number)?.toInt()
            val ceiling = (fields["maxOutputTokens"] as? Number)?.toInt()
            output += finding(
                code = "MODEL_OUTPUT_TRUNCATED",
                severity = "critical",
                explanation = "قُطعت إجابة النموذج قبل أن تكتمل لأن سقف الرموز نفد" +
                    if (reasoning != null && answer != null && ceiling != null) {
                        "، إذ أنفق $reasoning رمزاً في التفكير و$answer في الإجابة من سقف $ceiling"
                    } else {
                        ""
                    },
                details = mapOf(
                    "reason" to fields["finishReason"],
                    "maxOutputTokens" to ceiling,
                    "reasoningTokens" to reasoning,
                    "answerTokens" to answer,
                ),
            )
        }

        if ((type.contains("CANCELLED") || type.contains("CANCELED")) && !DiagnosticEventPolicy.expectedCancellation(type,fields)) {
            output += finding(
                code = "ANALYSIS_CANCELLED",
                severity = "warning",
                explanation = "أُلغي تحليل قبل اكتمال النتيجة",
                details = mapOf("reason" to fields["reason"]),
            )
        }

        if (
            type in OCR_COMPLETION_EVENTS &&
            (fields["blank"] == true || ((fields["textLength"] as? Number)?.toInt() ?: 0) == 0)
        ) {
            output += finding(
                code = "LOCAL_OCR_RETURNED_BLANK",
                severity = "warning",
                explanation = "انتهى محرك قراءة محلي دون استخراج نص",
                details = mapOf("engineEvent" to type, "durationMs" to fields["durationMs"]),
            )
        }

        if (type.endsWith("VISUAL_FINGERPRINT")) {
            val quality = fields["qualityClass"]?.toString().orEmpty()
            if (quality.isNotBlank() && quality != "usable") {
                output += finding(
                    code = "VISUAL_INPUT_${quality.uppercase(Locale.US)}",
                    severity = "warning",
                    explanation = "تشير القياسات البصرية إلى أن اللقطة غير مناسبة للقراءة",
                    details = mapOf(
                        "qualityClass" to quality,
                        "focusVariance" to fields["laplacianFocusVariance"],
                        "dynamicRange" to fields["dynamicRangeP95P05"],
                        "darkPixelRatio" to fields["darkPixelRatio"],
                        "brightPixelRatio" to fields["brightPixelRatio"],
                    ),
                )
            }
            if (fields["likelySmoothOcclusion"] == true) {
                output += finding(
                    code = "LIKELY_FINGER_OR_SMOOTH_OCCLUSION",
                    severity = "warning",
                    explanation = "اللقطة تبدو محجوبة بسطح أملس أو إصبع أو اهتزاز شديد",
                    details = mapOf(
                        "focusVariance" to fields["laplacianFocusVariance"],
                        "edgeDensity" to fields["combinedEdgeDensity"],
                    ),
                )
            }
        }

        val reason = fields["reason"]?.toString().orEmpty()
        if (type in DROP_EVENTS && reason.isNotBlank() && reason !in EXPECTED_DROP_REASONS && !DiagnosticEventPolicy.expectedReplacement(reason)) {
            output += finding(
                code = "UNEXPECTED_FRAME_OR_QUEUE_DROP",
                severity = "warning",
                explanation = "فُقد إطار أو طلب لسبب غير اعتيادي",
                details = mapOf("reason" to reason),
            )
        }
        return output
    }

    private fun finding(
        code: String,
        severity: String,
        explanation: String,
        details: Map<String, Any?>,
    ): Map<String, Any?> = mapOf(
        "code" to code,
        "severity" to severity,
        "explanationArabic" to explanation,
        "details" to details,
    )

    private fun openWriterLocked() {
        val dir = sessionDir ?: return
        val file = File(dir, "events.jsonl")
        eventStream = FileOutputStream(file, true)
        eventWriter = BufferedWriter(
            OutputStreamWriter(eventStream, Charsets.UTF_8),
            WRITER_BUFFER_CHARS,
        )
        lastDurableSyncNanos = SystemClock.elapsedRealtimeNanos()
        eventsSinceDurableSync = 0
    }

    private fun durableSyncLocked() {
        eventWriter?.flush()
        eventStream?.fd?.sync()
        lastDurableSyncNanos = SystemClock.elapsedRealtimeNanos()
        eventsSinceDurableSync = 0
    }

    private fun closeWriterLocked() {
        runCatching { durableSyncLocked() }
        runCatching { eventWriter?.close() }
        runCatching { eventStream?.close() }
        eventWriter = null
        eventStream = null
        eventsSinceDurableSync = 0
    }

    private fun buildSummaryLocked(): JSONObject {
        val sessionSummaries = JSONArray()
        val globalCounts = linkedMapOf<String, Int>()
        var globalEvents = 0
        var globalFindings = 0
        var globalFingerprints = 0

        sessionFiles().forEach { session ->
            val counts = linkedMapOf<String, Int>()
            val liveCoverage = LiveDiagnosticCoverage()
            var eventCount = 0
            var findingCount = 0
            var fingerprintCount = 0
            var firstEpoch: Long? = null
            var lastEpoch: Long? = null
            forEachEvent(session) { event ->
                eventCount++
                liveCoverage.record(event)
                val type = event.optString("type", "UNKNOWN")
                counts[type] = (counts[type] ?: 0) + 1
                globalCounts[type] = (globalCounts[type] ?: 0) + 1
                if (type == "AUTO_DIAGNOSTIC_FINDING") findingCount++
                if (type.endsWith("VISUAL_FINGERPRINT")) fingerprintCount++
                val epoch = event.optLong("epochMs", 0L)
                if (epoch > 0L) {
                    if (firstEpoch == null) firstEpoch = epoch
                    lastEpoch = epoch
                }
            }
            globalEvents += eventCount
            globalFindings += findingCount
            globalFingerprints += fingerprintCount
            sessionSummaries.put(
                JSONObject().apply {
                    put("sessionId", session.name)
                    put("eventCount", eventCount)
                    put("automaticFindingCount", findingCount)
                    put("visualFingerprintCount", fingerprintCount)
                    put("imageCount", evidenceStore.frameCountForSession(session.name))
                    put("firstEpochMs", firstEpoch ?: JSONObject.NULL)
                    put("lastEpochMs", lastEpoch ?: JSONObject.NULL)
                    put("bytes", directoryBytes(session))
                    put("eventTypeCounts", JSONObject(counts as Map<*, *>))
                    put("captureCoverage", liveCoverage.summary())
                },
            )
        }

        return JSONObject().apply {
            put("schemaVersion", SCHEMA_VERSION)
            put("generatedAtEpochMs", System.currentTimeMillis())
            put("automaticContinuousRecording", true)
            put("manualMarkerRequired", false)
            put("containsImages", evidenceStore.frameCount() > 0)
            put("evidenceFrameCount", evidenceStore.frameCount())
            put("sessionCount", sessionSummaries.length())
            put("eventCount", globalEvents)
            put("automaticFindingCount", globalFindings)
            put("visualFingerprintCount", globalFingerprints)
            put("eventTypeCounts", JSONObject(globalCounts as Map<*, *>))
            put("sessions", sessionSummaries)
        }
    }

    /**
     * Runs the outcome rules over each session and returns a ranked diagnosis.
     *
     * This is the part of the bundle meant to be read first. Everything else records what happened;
     * this says what went wrong, in one sentence per failure, with the numbers that justify it.
     */
    private fun buildSessionVerdictLocked(): JSONObject {
        val sessions = JSONArray()
        val worst = linkedMapOf<String, Int>()
        sessionFiles().forEach { session ->
            val events = ArrayList<SessionVerdict.Event>()
            forEachEvent(session) { event ->
                val fields = HashMap<String, Any?>(event.length())
                for (key in event.keys()) {
                    val value = event.get(key)
                    fields[key] = if (value == JSONObject.NULL) null else value
                }
                events.add(SessionVerdict.Event(event.optString("type"), fields))
            }
            val verdict = SessionVerdict.analyse(events)
            verdict.forEach { finding -> worst[finding.code] = (worst[finding.code] ?: 0) + 1 }
            sessions.put(
                JSONObject().apply {
                    put("sessionId", session.name)
                    put("eventCount", events.size)
                    put(
                        "findings",
                        JSONArray().apply {
                            verdict.forEach { finding ->
                                put(
                                    JSONObject().apply {
                                        put("code", finding.code)
                                        put("severity", finding.severity.name)
                                        put("headline", finding.headline)
                                        put("measurement", finding.measurement)
                                        put("evidence", JSONArray(finding.evidence))
                                    },
                                )
                            }
                        },
                    )
                },
            )
        }
        return JSONObject().apply {
            put("schemaVersion", SCHEMA_VERSION)
            put("generatedAtEpochMs", System.currentTimeMillis())
            put("readThisFirst", VERDICT_PREAMBLE)
            put("findingCodeCounts", JSONObject(worst as Map<*, *>))
            put("sessions", sessions)
        }
    }

    /** The same verdict as plain text, so it can be read without a JSON viewer. */
    private fun renderVerdictText(verdict: JSONObject): String = buildString {
        appendLine("VisionBridge — تشخيص الجلسات")
        appendLine(VERDICT_PREAMBLE)
        appendLine()
        val sessions = verdict.optJSONArray("sessions") ?: JSONArray()
        for (index in 0 until sessions.length()) {
            val session = sessions.getJSONObject(index)
            appendLine("=".repeat(70))
            appendLine("${session.optString("sessionId")}  (${session.optInt("eventCount")} حدثاً)")
            val findings = session.optJSONArray("findings") ?: JSONArray()
            if (findings.length() == 0) {
                appendLine("  لا عطل معروف في هذه الجلسة.")
                continue
            }
            for (order in 0 until findings.length()) {
                val finding = findings.getJSONObject(order)
                appendLine("  ${order + 1}. [${finding.optString("severity")}] ${finding.optString("code")}")
                appendLine("     ${finding.optString("headline")}")
                appendLine("     ${finding.optString("measurement")}")
            }
        }
    }

    private fun buildAutomaticFindingsLocked(): JSONObject {
        val findings = JSONArray()
        val codeCounts = linkedMapOf<String, Int>()
        val severityCounts = linkedMapOf<String, Int>()
        sessionFiles().forEach { session ->
            forEachEvent(session) { event ->
                if (event.optString("type") == "AUTO_DIAGNOSTIC_FINDING") {
                    val code = event.optString("code", "UNKNOWN")
                    val severity = event.optString("severity", "unknown")
                    codeCounts[code] = (codeCounts[code] ?: 0) + 1
                    severityCounts[severity] = (severityCounts[severity] ?: 0) + 1
                    findings.put(
                        JSONObject(event.toString()).apply {
                            put("sourceSessionId", session.name)
                        },
                    )
                }
            }
        }
        return JSONObject().apply {
            put("schemaVersion", SCHEMA_VERSION)
            put("generatedAtEpochMs", System.currentTimeMillis())
            put("findingCount", findings.length())
            put("codeCounts", JSONObject(codeCounts as Map<*, *>))
            put("severityCounts", JSONObject(severityCounts as Map<*, *>))
            put("findings", findings)
        }
    }

    private fun buildTraceAnalysisLocked(): JSONObject {
        val traces = linkedMapOf<String, TraceStats>()
        sessionFiles().forEach { session ->
            forEachEvent(session) { event ->
                val traceId = event.optString("traceId", event.optString("frameId", ""))
                if (traceId.isNotBlank()) {
                    val key = "${session.name}:$traceId"
                    val stats = traces.getOrPut(key) { TraceStats(session.name, traceId) }
                    updateTraceStats(stats, event)
                }
            }
        }

        val traceArray = JSONArray()
        traces.values
            .sortedWith(compareBy<TraceStats> { it.capturedAtEpochMs }.thenBy { it.traceId })
            .forEach { stats -> traceArray.put(traceJson(stats)) }
        return JSONObject().apply {
            put("schemaVersion", SCHEMA_VERSION)
            put("generatedAtEpochMs", System.currentTimeMillis())
            put("traceCount", traceArray.length())
            put("traces", traceArray)
        }
    }

    private fun updateTraceStats(stats: TraceStats, event: JSONObject) {
        stats.eventCount++
        if (stats.frameId.isBlank()) stats.frameId = event.optString("frameId", "")
        if (stats.capturedAtEpochMs == 0L) {
            stats.capturedAtEpochMs = event.optLong("capturedAtEpochMs", 0L)
        }
        val type = event.optString("type")
        val since = event.optDoubleOrNull("sinceCaptureMs")
        val textLength = when {
            event.has("textLength") -> event.optInt("textLength", 0)
            event.has("text") -> event.optString("text").length
            else -> 0
        }
        when (type) {
            "MLKIT_PROCESS_COMPLETED",
            "TESSERACT_PROCESS_COMPLETED",
            "LOCAL_OCR_COMPLETED",
            "INSTANT_LOCAL_OCR_PUBLISHED" -> {
                stats.maxLocalChars = maxOf(stats.maxLocalChars, textLength)
                stats.firstLocalMs = minNullable(stats.firstLocalMs, since)
            }
            "GEMINI_ANALYSIS_REQUESTED" ->
                stats.firstCloudRequestMs = minNullable(stats.firstCloudRequestMs, since)
            "MODEL_TEXT_CHUNK_EMITTED" ->
                stats.firstCloudChunkMs = minNullable(stats.firstCloudChunkMs, since)
            "MODEL_FINAL_TEXT_AVAILABLE" ->
                stats.maxModelChars = maxOf(stats.maxModelChars, textLength)
            "TEXT_DISPLAYED" -> {
                stats.maxDisplayedChars = maxOf(stats.maxDisplayedChars, textLength)
                stats.firstDisplayedMs = minNullable(stats.firstDisplayedMs, since)
            }
        }
        if (type.contains("CANCELLED") || type.contains("CANCELED")) stats.cancellationCount++
        if (type in DROP_EVENTS) {
            val reason = event.optString("reason")
            if (reason.isNotBlank()) stats.dropReasons += reason
        }
        if (type.endsWith("VISUAL_FINGERPRINT")) {
            stats.fingerprintCount++
            val quality = event.optString("qualityClass")
            if (quality.isNotBlank()) stats.qualityClasses += quality
        }
        if (type == "AUTO_DIAGNOSTIC_FINDING") {
            val code = event.optString("code")
            if (code.isNotBlank()) stats.findingCodes += code
        }
    }

    private fun traceJson(stats: TraceStats): JSONObject {
        val strongestEvidence = maxOf(stats.maxLocalChars, stats.maxModelChars)
        val suspected = mutableListOf<String>()
        if (strongestEvidence > 0 && stats.maxDisplayedChars == 0) suspected += "no_text_displayed"
        if (
            strongestEvidence >= INCOMPLETE_EVIDENCE_MIN_CHARS &&
            stats.maxDisplayedChars < strongestEvidence * INCOMPLETE_DISPLAY_RATIO
        ) {
            suspected += "displayed_text_much_shorter_than_extracted_text"
        }
        if ((stats.firstDisplayedMs ?: 0.0) >= SLOW_STAGE_MS) suspected += "slow_first_useful_response"
        if ((stats.firstCloudChunkMs ?: 0.0) >= CLOUD_STALL_MS) suspected += "slow_first_cloud_chunk"
        if (stats.cancellationCount >= 2) suspected += "repeated_cancellation"
        if (stats.qualityClasses.any { it != "usable" }) suspected += "poor_visual_input"

        return JSONObject().apply {
            put("sessionId", stats.sessionId)
            put("traceId", stats.traceId)
            put("frameId", stats.frameId)
            put("capturedAtEpochMs", stats.capturedAtEpochMs)
            put("eventCount", stats.eventCount)
            put("fingerprintCount", stats.fingerprintCount)
            put(
                "timingsMs",
                JSONObject().apply {
                    putNullable("firstLocal", stats.firstLocalMs)
                    putNullable("firstCloudRequest", stats.firstCloudRequestMs)
                    putNullable("firstCloudChunk", stats.firstCloudChunkMs)
                    putNullable("firstDisplayed", stats.firstDisplayedMs)
                },
            )
            put(
                "textLengths",
                JSONObject().apply {
                    put("maxLocal", stats.maxLocalChars)
                    put("maxModel", stats.maxModelChars)
                    put("maxDisplayed", stats.maxDisplayedChars)
                },
            )
            put("cancellationCount", stats.cancellationCount)
            put("dropReasons", JSONArray(stats.dropReasons.toList()))
            put("qualityClasses", JSONArray(stats.qualityClasses.toList()))
            put("automaticFindingCodes", JSONArray(stats.findingCodes.toList()))
            put("suspectedIssues", JSONArray(suspected))
        }
    }

    private fun pruneRetainedSessionsLocked(): Map<String, Any?> {
        purgeLegacyImagesLocked()
        val retained = sessionFiles().sortedBy { it.lastModified() }.toMutableList()
        val deleted = mutableListOf<Map<String, Any?>>()
        val cutoff = System.currentTimeMillis() -
            RETENTION_DAYS.toLong() * 24L * 60L * 60L * 1_000L

        retained.toList().forEach { candidate ->
            if (candidate != sessionDir && candidate.lastModified() < cutoff) {
                val bytes = directoryBytes(candidate)
                if (candidate.deleteRecursively()) {
                    retained.remove(candidate)
                    deleted += mapOf(
                        "sessionId" to candidate.name,
                        "bytes" to bytes,
                        "reason" to "age_limit",
                    )
                }
            }
        }

        var total = retained.sumOf(::directoryBytes)
        retained.toList().forEach { candidate ->
            if (total > MAX_TOTAL_BYTES && candidate != sessionDir) {
                val bytes = directoryBytes(candidate)
                if (candidate.deleteRecursively()) {
                    total -= bytes
                    deleted += mapOf(
                        "sessionId" to candidate.name,
                        "bytes" to bytes,
                        "reason" to "size_limit",
                    )
                }
            }
        }
        return if (deleted.isEmpty()) {
            emptyMap()
        } else {
            mapOf(
                "deletedSessions" to deleted,
                "retainedBytes" to total,
                "eventLogsWereRolledByPolicy" to true,
            )
        }
    }

    private fun purgeLegacyImagesWithoutLock() {
        sessionFiles().forEach { session ->
            File(session, "frames").deleteRecursively()
            File(session, "previews").deleteRecursively()
            session.walkTopDown()
                .filter { it.isFile && isImageFile(it) }
                .forEach { it.delete() }
        }
    }

    private fun purgeLegacyImagesLocked() = purgeLegacyImagesWithoutLock()

    private fun sessionFiles(): List<File> =
        sessions.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }.orEmpty()

    private fun forEachEvent(session: File, action: (JSONObject) -> Unit) {
        val file = File(session, "events.jsonl")
        if (!file.isFile) return
        file.forEachLine { line ->
            val event = runCatching { JSONObject(line) }.getOrNull()
            if (event != null) action(event)
        }
    }

    private fun isImageFile(file: File): Boolean {
        if (file.parentFile?.name in setOf("frames", "previews")) return true
        return file.extension.lowercase(Locale.US) in IMAGE_EXTENSIONS
    }

    private fun writeJsonDurably(file: File, json: JSONObject) {
        FileOutputStream(file).use { stream ->
            stream.write(json.toString(2).toByteArray(Charsets.UTF_8))
            stream.flush()
            stream.fd.sync()
        }
    }

    private fun writeZipText(zip: ZipOutputStream, path: String, text: String) {
        zip.putNextEntry(ZipEntry(path))
        zip.write(text.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    private fun directoryBytes(file: File): Long =
        if (file.isFile) file.length() else file.listFiles()?.sumOf(::directoryBytes) ?: 0L

    private fun jsonValue(value: Any?): Any = when (value) {
        null -> JSONObject.NULL
        is Map<*, *> -> JSONObject(
            value.mapKeys { it.key.toString() }.mapValues { jsonValue(it.value) },
        )
        is Iterable<*> -> JSONArray(value.map(::jsonValue))
        is Array<*> -> JSONArray(value.map(::jsonValue))
        is Number, is Boolean, is String -> value
        else -> value.toString()
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun JSONObject.optDoubleOrNull(name: String): Double? =
        if (has(name) && !isNull(name)) {
            optDouble(name).takeIf { !it.isNaN() }
        } else {
            null
        }

    private fun JSONObject.putNullable(name: String, value: Double?) {
        put(name, value ?: JSONObject.NULL)
    }

    private fun minNullable(current: Double?, candidate: Double?): Double? = when {
        candidate == null -> current
        current == null -> candidate
        else -> minOf(current, candidate)
    }

    private fun timestamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())

    private companion object {
        const val SCHEMA_VERSION = 3
        /** Room for the verdict, summaries and trace analysis, which are written after the sessions. */
        const val SUMMARY_RESERVE_BYTES = 1_500_000L
        /** Event logs deflate about tenfold; eight keeps the estimate on the safe side. */
        const val TEXT_COMPRESSION_ESTIMATE = 8L
        const val RETENTION_DAYS = 14
        const val MAX_TOTAL_BYTES = 256L * 1024L * 1024L
        const val MAX_STACK_CHARS = 80_000
        const val MAX_NOTE_CHARS = 4_000
        const val WRITER_BUFFER_CHARS = 64 * 1024
        const val MAX_EVENTS_BETWEEN_FSYNC = 24
        const val MAX_NANOS_BETWEEN_FSYNC = 1_000_000_000L
        const val SLOW_STAGE_MS = 2_000.0
        const val CRITICAL_STAGE_MS = 20_000.0
        const val CLOUD_STALL_MS = 10_000.0
        const val INCOMPLETE_EVIDENCE_MIN_CHARS = 60
        const val INCOMPLETE_DISPLAY_RATIO = 0.45

        val TIMING_FIELDS = listOf(
            "sinceCaptureMs",
            "durationMs",
            "dispatchDurationMs",
            "fingerprintSinceCaptureMs",
            "responseHeadersSinceCaptureMs",
            "firstEventSinceCaptureMs",
            "totalDurationMs",
        )
        val OCR_COMPLETION_EVENTS = setOf(
            "MLKIT_PROCESS_COMPLETED",
            "TESSERACT_PROCESS_COMPLETED",
            "LOCAL_OCR_COMPLETED",
        )
        val DROP_EVENTS = setOf("FRAME_DROPPED", "CLOUD_FRAME_DROPPED")
        val EXPECTED_DROP_REASONS = setOf(
            "capture_interval_throttle",
            "pending_snapshot_interval",
            "minimum_cloud_launch_interval",
            "below_fast_change_thresholds",
            "below_stable_change_thresholds",
            "waiting_for_target_settling",
            // Not analysing an unchanged screen is the single biggest thing keeping a page from
            // being re-read. Reporting it as an anomaly buried one real session under 468 warnings
            // about the pipeline working exactly as designed.
            "change_detector_rejected",
        )
        val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "heic", "bmp", "gif")

        /**
         * The archive's own readme, told the truth about whether it carries screen frames.
         *
         * The privacy promise printed inside the bundle has to match the bundle. A file that says
         * "no screen images" while carrying forty of them would be worse than not offering capture
         * at all.
         */
        fun readmeFor(evidenceFrames: Int, format: String? = null): String = if (evidenceFrames == 0) {
            README_AR
        } else {
            val video = format == null || format.endsWith("mp4_segments")
            README_AR
                .replace(
                    "- الحزمة لا تحتوي أي صورة أو معاينة أو شبكة بكسلات.",
                    "- الحزمة تحتوي $evidenceFrames لقطة تشخيص بصرية، حفظتها بنفسك بتفعيل خيار " +
                        "«حفظ تشخيص بصري لمدة 10 دقائق». تشمل لقطة كل ثانية وكل صورة دخلت التحليل. مجلد evidence/.",
                )
                .replace(
                    "- لا توجد صور شاشة.",
                    if (video) {
                        "- توجد $evidenceFrames لقطة تشخيص في مجلد evidence/، محفوظة فيديو مضغوطاً " +
                            "(H.265 أو H.264) بدقة 960 بكسل على الضلع الأطول، بحد أقصى 24 ميجابايت للصور " +
                            "و30 ميجابايت للحزمة كلها. ملفات timeline-NNNN.mp4 هي الخط الزمني، صورة كل ثانية " +
                            "حتى عشر دقائق، وملفات inputs-NNNN.mp4 كل صورة دخلت القراءة أو الوصف. كل حدث " +
                            "EVIDENCE_FRAME_CAPTURED يشير إلى لقطته بصيغة ملف.mp4#t=الثانية، والملف frames.jsonl " +
                            "في مجلد كل جلسة يسرد كل لقطة وسببها ووقتها. لاستخراج اللقطات صوراً: " +
                            "ffmpeg -i inputs-0001.mp4 -vsync 0 frame_%04d.png. إيقاف الحفظ من إشعار " +
                            "VisionBridge أو من الإعدادات يوقف حفظ لقطات جديدة ويُبقي المحفوظ؛ " +
                            "«حذف اللقطات المحفوظة» في الإعدادات يمسحها فتعود الحزم بلا صور."
                    } else {
                        "- توجد $evidenceFrames لقطة تشخيص في مجلد evidence/ بصيغة JPEG مصغّرة، لأن الجهاز " +
                            "لم يشغّل أي مرمّز فيديو. اللقطات المسماة timeline_1s تكوّن الخط الزمني. إيقاف " +
                            "الحفظ يُبقي المحفوظ؛ «حذف اللقطات المحفوظة» في الإعدادات يمسحها."
                    },
                )
        }

        /** Explains, inside the bundle itself, what the verdict is and is not. */
        const val VERDICT_PREAMBLE =
            "قائمة مرتّبة بالأسوأ أولاً. كل سطر عطل معروف، ومعه الأرقام التي أثبتته. " +
                "غياب أي عطل لا يعني أن كل شيء سليم — يعني أن لا شيء من الأعطال المعروفة ظهر."

        val README_AR = """
            حزمة التشخيص التلقائي الشامل لتطبيق VisionBridge

            التسجيل:
            - يبدأ تلقائياً، ولا يحتاج الضغط على «حدثت مشكلة الآن».
            - الحزمة لا تحتوي أي صورة أو معاينة أو شبكة بكسلات.

            بديل الصور:
            - بصمة تغيّر أحادية الاتجاه لا يمكن تحويلها إلى صورة.
            - قياسات السطوع والتباين والحدة والحواف والضبابية والانسداد المحتمل
              والأشرطة السوداء ومناطق أعلى ووسط وأسفل الشاشة.
            - هندسة كتل وأسطر OCR كنسب موضعية، مع ثقة Tesseract.

            الملفات:
            - 00_VERDICT_AR.txt: ابدأ من هنا. تشخيص مرتّب بالأسوأ أولاً لكل جلسة، ومعه أرقامه.
            - 00_session_verdict.json: نفس التشخيص بصيغة يقرأها البرنامج.
            - sessions/*/device.json: معلومات الجهاز والإصدار والإعدادات.
            - sessions/*/events.jsonl: الخط الزمني الخام الكامل والمرتب.
            - diagnostic_summary.json: بدايات الالتقاط والإرسال والاستجابة والتحقق والنطق وأحداث الرفيق لكل جلسة.
              عدّاد صفر يعني أن السجل لم يرصد تلك المرحلة. تقدم مؤشر الصوت يتأكد من معالجة أندرويد للصوت ولا يقيس علوه عند الأذن.
              سجلات الرفيق تحفظ توقيتات وحالة الاتصال والصوت فقط. لا تحفظ صوت المحادثة أو نصها.
            - automatic_findings.json: الأعطال المكتشفة تلقائياً.
            - trace_analysis.json: تحليل كل لقطة من الالتقاط حتى النص المعروض.
            - export_manifest.json: وصف الحزمة وسياسة الخصوصية.

            الخصوصية:
            - لا توجد صور شاشة.
            - قد توجد النصوص المقروءة ونتائج Gemini لمعرفة النقص.
            - لا تُحفظ مفاتيح Gemini أو ترويسات التفويض.

            الاحتفاظ:
            - آخر 14 يوماً بحد أقصى 256 ميجابايت من البيانات النصية.
        """.trimIndent()
    }
}
