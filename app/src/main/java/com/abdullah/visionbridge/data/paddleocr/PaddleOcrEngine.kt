package com.abdullah.visionbridge.data.paddleocr

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import com.abdullah.visionbridge.data.diagnostics.DiagnosticHub
import com.abdullah.visionbridge.domain.model.LocalReadingQuality
import ai.onnxruntime.OrtException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.FloatBuffer

/**
 * Runs PP-OCRv5 detection, orientation and the two recognizers through ONNX Runtime.
 *
 * Everything is Java-side: ONNX Runtime ships an Android AAR with a complete API, so this needs no
 * JNI bridge of its own and no CMake. That is a deliberate simplification over the engine it
 * replaces, which carried a hand-written C++ layer that had to be kept in step with an upstream
 * project's fastest-moving header.
 *
 * The pipeline is bounded and finite by construction, which is the property the previous engine
 * lacked: detection is one pass, and recognition is one pass per detected line. There is no
 * autoregressive decoding, so there is nothing that can run for minutes, loop, or refuse to be
 * cancelled between tokens.
 */
class PaddleOcrEngine(
    private val context: Context,
    private val advisoryProfile: Boolean = false,
) {
    class NotPackagedException : IllegalStateException(
        "هذه النسخة لا تتضمن ملفات PP-OCRv5. ثبّت APK الكامل الصادر من البناء الرسمي."
    )

    class LoadFailedException(cause: Throwable) : IllegalStateException(
        "تعذر تشغيل PP-OCRv5 على هذا الجهاز.",
        cause,
    )

    class DictionaryMissingException(model: String) : IllegalStateException(
        "ملف PP-OCRv5 ($model) لا يتضمن قاموس المحارف المطلوب لفك النتائج."
    )

    private class Sessions(
        val environment: OrtEnvironment,
        val detection: OrtSession,
        val orientation: OrtSession,
        val arabic: OrtSession,
        val latin: OrtSession,
        val arabicDictionary: List<String>,
        val latinDictionary: List<String>,
        /**
         * Whether the Arabic head can also spell Latin, decided by reading its own dictionary
         * rather than assumed. The whole line-selection rule rests on this asymmetry, so it is
         * checked against the model that is actually loaded.
         */
        val arabicHeadIsMultilingual: Boolean,
    ) {
        fun close() {
            runCatching { detection.close() }
            runCatching { orientation.close() }
            runCatching { arabic.close() }
            runCatching { latin.close() }
        }
    }

    @Volatile
    private var xnnpackEnabled = false

    private val lifecycleMutex = Mutex()
    private val inferenceMutex = Mutex()

    /** Resolution controller and the measurement that feeds it, both owned by the read path. */
    private var scaleController: AdaptiveReadingScale? = null
    private var scaleControllerSource = 0

    @Volatile
    private var lastTextHeight: Float? = null

    @Volatile
    private var sessions: Sessions? = null

    val isLoaded: Boolean get() = sessions != null

    val isPackaged: Boolean get() = BundledOcrModels.allPresent(context)

    /** Loads the reader now if it has never been loaded on this phone with this version of its choices. */
    suspend fun prepareOnce() {
        val known = context.getSharedPreferences(RUNTIME_PREFERENCES, Context.MODE_PRIVATE).getString(RUNTIME_PROFILE_KEY, null)
        if (known == null && sessions == null) ensureLoaded()
    }

    suspend fun ensureLoaded(): Result<Unit> = lifecycleMutex.withLock {
        if (sessions != null) return@withLock Result.success(Unit)
        if (!BundledOcrModels.allPresent(context)) {
            return@withLock Result.failure(NotPackagedException())
        }

        withContext(Dispatchers.IO) {
            runCatching {
                val started = SystemClock.elapsedRealtimeNanos()
                val environment = OrtEnvironment.getEnvironment()
                val measured = if (advisoryProfile) {
                    OrtRuntimeProfile(xnnpack = true, threads = 2).let { OrtRuntimeChoice(it, it) }
                } else chooseRuntime(environment)
                // A GPU that timed well but will not open the real models falls back to the CPU.
                val choice = runCatching {
                    sessionOptions(measured.detector).close()
                    sessionOptions(measured.recognizer).close()
                    measured
                }.getOrElse {
                    val fallback = OrtRuntimeProfile(OrtRuntimeProfile.Accelerator.XNNPACK, inferenceThreadCount())
                    DiagnosticHub.record("PPOCR_RUNTIME_FALLBACK", mapOf("wanted" to measured.key, "reason" to (it::class.simpleName ?: "failed")))
                    OrtRuntimeChoice(fallback, fallback)
                }
                // NNAPI runs fixed shapes only, opened on demand (NpuModels); the regular sessions
                // stay on the CPU beside it, for any shape the AI processor will not take.
                val host = OrtRuntimeProfile(OrtRuntimeProfile.Accelerator.CPU, choice.detector.threads)
                val detectorOnNpu = choice.detector.accelerator == OrtRuntimeProfile.Accelerator.NNAPI
                val recognizerOnNpu = choice.recognizer.accelerator == OrtRuntimeProfile.Accelerator.NNAPI
                val detectorOptions = sessionOptions(if (detectorOnNpu) host else choice.detector)
                val recognizerOptions = sessionOptions(if (recognizerOnNpu) host else choice.recognizer)
                npu?.close()
                npu = if ((detectorOnNpu || recognizerOnNpu) && BundledOcrModels.npuPresent(context)) {
                    val accelerator = if (detectorOnNpu) choice.detector else choice.recognizer
                    NpuModels(environment, { dimensions -> sessionOptions(accelerator, dimensions) },
                        detectorModel = if (detectorOnNpu) BundledOcrModels.read(context, BundledOcrModels.DETECTION_NPU) else null,
                        arabicModel = if (recognizerOnNpu) BundledOcrModels.read(context, BundledOcrModels.ARABIC_RECOGNITION_NPU) else null,
                        latinModel = if (recognizerOnNpu) BundledOcrModels.read(context, BundledOcrModels.ENGLISH_RECOGNITION_NPU) else null)
                } else null
                xnnpackEnabled = choice.detector.xnnpack
                activeChoice = choice
                cleanReads = 0

                // Sessions are tracked as they open so that a failure part-way through — a
                // corrupt asset, a model without its dictionary — does not strand the ones already
                // holding native memory.
                val opened = mutableListOf<OrtSession>()
                fun session(name: String): OrtSession =
                    environment.createSession(BundledOcrModels.read(context, name),
                        if (name == BundledOcrModels.DETECTION) detectorOptions else recognizerOptions)
                        .also(opened::add)

                val loaded = try {
                    val arabic = session(BundledOcrModels.ARABIC_RECOGNITION)
                    val latin = session(BundledOcrModels.ENGLISH_RECOGNITION)
                    val arabicDictionary =
                        dictionaryOf(arabic, BundledOcrModels.ARABIC_RECOGNITION)
                    val latinDictionary =
                        dictionaryOf(latin, BundledOcrModels.ENGLISH_RECOGNITION)
                    val multilingual = containsLatinLetters(arabicDictionary)
                    if (!multilingual) {
                        // The bundled models are pinned by checksum, so this cannot happen in a
                        // build that fetched what it was told to. If it ever does, the
                        // line-selection rule has lost its footing and that must be visible rather
                        // than silently absorbed.
                        DiagnosticHub.record(
                            "PPOCR_ARABIC_HEAD_NOT_MULTILINGUAL",
                            mapOf("arabicDictionarySize" to arabicDictionary.size),
                        )
                    }

                    Sessions(
                        environment = environment,
                        detection = session(BundledOcrModels.DETECTION),
                        orientation = session(BundledOcrModels.ORIENTATION),
                        arabic = arabic,
                        latin = latin,
                        arabicDictionary = arabicDictionary,
                        latinDictionary = latinDictionary,
                        arabicHeadIsMultilingual = multilingual,
                    )
                } catch (error: Throwable) {
                    opened.forEach { runCatching(it::close) }
                    throw error
                }

                sessions = loaded

                DiagnosticHub.record(
                    "PPOCR_LOAD_COMPLETED",
                    mapOf(
                        "durationMs" to (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000.0,
                        "arabicDictionarySize" to loaded.arabicDictionary.size,
                        "latinDictionarySize" to loaded.latinDictionary.size,
                        "arabicHeadIsMultilingual" to loaded.arabicHeadIsMultilingual,
                        "latinHeadCarriesArabic" to containsArabicLetters(loaded.latinDictionary),
                        "threads" to choice.detector.threads,
                        "runtimeProfile" to choice.key,
                        "advisoryProfile" to advisoryProfile,
                        "xnnpack" to xnnpackEnabled,
                    ),
                )
            }.recoverCatching { error ->
                DiagnosticHub.failure("PPOCR_LOAD", error)
                sessions = null
                scaleController = null
                lastTextHeight = null
                throw when (error) {
                    is NotPackagedException, is DictionaryMissingException -> error
                    else -> LoadFailedException(error)
                }
            }
        }
    }

    /**
     * Reads a recognition head's character list out of the model itself.
     *
     * RapidOCR's ONNX exports carry the dictionary in the model's metadata under `character`, which
     * removes the failure this pipeline previously had to defend against: a dictionary from one
     * model paired with the weights of another decodes to fluent nonsense rather than to an error,
     * because every class index still maps to some character. A dictionary that travels inside the
     * model cannot be paired with the wrong one.
     */
    private fun dictionaryOf(session: OrtSession, name: String): List<String> {
        val metadata = runCatching { session.metadata.customMetadata }.getOrNull().orEmpty()
        val raw = metadata[DICTIONARY_METADATA_KEY] ?: throw DictionaryMissingException(name)
        return RecognitionDictionary.parse(raw)
    }

    private fun containsLatinLetters(dictionary: List<String>): Boolean =
        dictionary.any { entry -> entry.any { it in 'a'..'z' || it in 'A'..'Z' } }

    private fun containsArabicLetters(dictionary: List<String>): Boolean =
        dictionary.any { entry -> entry.any { it in '\u0600'..'\u06FF' } }

    /**
     * Frees the native sessions.
     *
     * The inference lock is taken as well as the lifecycle lock, because closing an OrtSession frees
     * native memory: a read still walking those sessions would not throw, it would fault the
     * process. Every caller of this is reachable while a page is being read — memory pressure, the
     * service being destroyed, and the user simply turning the local switch off mid-read.
     *
     * Lock order is lifecycle then inference everywhere, and a read never asks for the lifecycle
     * lock, so this cannot deadlock.
     */
    suspend fun release(reason: String) {
        lifecycleMutex.withLock {
            inferenceMutex.withLock {
                val current = sessions ?: return@withLock
                sessions = null
                scaleController = null
                lastTextHeight = null
                withContext(Dispatchers.IO) {
                    current.close()
                    npu?.close()
                    npu = null
                    // A clean release is not a crash: the GPU start counter starts over.
                    context.getSharedPreferences(RUNTIME_PREFERENCES, Context.MODE_PRIVATE).edit()
                        .putInt(RUNTIME_GPU_UNCLEAN_KEY, 0).apply()
                    DiagnosticHub.record("PPOCR_RELEASED", mapOf("reason" to reason))
                }
            }
        }
    }

    /**
     * Reads every text line in [bitmap] and returns the page in visual reading order.
     *
     * @param subjectScale how much the subject grew since the previous frame, from the visual
     *   tracker. Used to anticipate a zoom so the resolution follows a moving hand rather than
     *   trailing it by a frame.
     */
    /**
     * Where the print is, without reading it: one detector pass, about a fifth of a second. Null when
     * the models are not loaded or another reading goes on holding them, which says nothing about the
     * picture. A moment is given for that other reading to let go: it is usually the check of the last
     * page's numbers, just cancelled because the view changed.
     */
    suspend fun locateText(bitmap: Bitmap): List<TextBox>? = whenFree { active -> detect(active, bitmap, LIVE_FULL_EDGE).boxes }

    /**
     * How surely the reader reads the print at [boxes], from 0 to 1: the middle one of a few lines, the small
     * ones among them. Null when the reader is busy or there is no line to try. See PrintLook.
     */
    suspend fun legibility(bitmap: Bitmap, boxes: List<TextBox>): Float? {
        val lines = linesToTry(boxes)
        if (lines.isEmpty()) return null
        return whenFree { active ->
            // Somebody is waiting for this: no turning of lines, and the second head only for what the first is not sure of.
            val crops = lines.mapNotNull { cropFor(bitmap, it, LEGIBILITY_CROP_WIDTH, null) }
            try {
                val tensors = crops.map { OcrImagePreprocessor.toRecognitionTensor(it) }
                val sure = recognizeBatch(active, tensors, active.arabic, active.arabicDictionary, OcrScript.ARABIC).map { it?.confidence ?: 0f }.toFloatArray()
                val rest = sure.indices.filter { sure[it] < LEGIBLE }
                if (rest.size * 2 > sure.size) recognizeBatch(active, rest.map { tensors[it] }, active.latin, active.latinDictionary, OcrScript.LATIN)
                    .forEachIndexed { slot, read -> sure[rest[slot]] = maxOf(sure[rest[slot]], read?.confidence ?: 0f) }
                sure.sort()
                if (sure.isEmpty()) 0f else sure[sure.size / 2]
            } finally { crops.forEach { it.recycle() } }
        }
    }

    private suspend fun <T> whenFree(work: (Sessions) -> T): T? {
        val active = sessions ?: return null
        if (!inferenceMutex.tryLock()) {
            val until = SystemClock.elapsedRealtime() + LOCATE_WAIT_MS
            var held = false
            while (!held && SystemClock.elapsedRealtime() < until) {
                kotlinx.coroutines.delay(15)
                held = inferenceMutex.tryLock()
            }
            if (!held) return null
        }
        return try {
            withContext(Dispatchers.Default) { terminable { work(active) } }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } finally { inferenceMutex.unlock() }
    }

    suspend fun read(
        bitmap: Bitmap,
        quality: LocalReadingQuality = LocalReadingQuality.AUTO,
        subjectScale: Double = 1.0,
        livePreview: Boolean = false,
        onDetected: ((Int) -> Unit)? = null,
        onRecognizedLine: ((String, Float, Int) -> Unit)? = null,
    ): PaddleOcrResult = inferenceMutex.withLock {
        val active = sessions ?: throw NotPackagedException()

        withContext(Dispatchers.Default) { terminable {
            val started = SystemClock.elapsedRealtimeNanos()
            var page = bitmap
            try {
            // The live reader reads the whole viewport in one pass. It used to alternate a 704-pixel
            // preview with a 960-pixel pass over the densest cluster of small boxes; the cluster
            // was rarely where the page starts, so the chemistry page was read from its middle and
            // the refrigerator label's headings were skipped, and every second turn paid for the
            // larger detector before saying anything.
            val scale = when {
                advisoryProfile -> AdaptiveReadingScale.Decision(640, 640, "advisory_bounded", null, null)
                livePreview -> liveScale(page)
                else -> resolutionFor(bitmap, quality, subjectScale)
            }
            var detection = detect(active, page, scale.detectionLongEdge, oriented = livePreview)
            currentCoroutineContext().ensureActive()
            var boxes = detection.boxes
            val frame = detection.frame ?: PageFrame.upright(page.width, page.height)
            if (livePreview) onDetected?.invoke(boxes.size)

            // Deskew the page, then detect again. Straightening each crop instead pads a wide strip
            // vertically until the text is a sliver of the crop's height, which reads worse than
            // the tilt did: on a page tilted four degrees it produced no readable lines at all,
            // while deskewing the page and re-detecting read every line exactly. The live reader
            // gets the same result without a second pass: its boxes are already in page coordinates
            // and every crop is cut straight along its own line.
            val skew = if (livePreview) null else LineSkew.estimate(TextLineOrdering.groupIntoLines(boxes).map(::bounds))
            val deskew = skew?.degrees ?: 0f
            if (deskew != 0f && !advisoryProfile) {
                val straight = OcrImagePreprocessor.rotate(page, deskew)
                if (straight !== page) {
                    page = straight
                    detection = detect(active, page, scale.detectionLongEdge)
                    boxes = detection.boxes
                }
            }
            val detectMs = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000.0
            DiagnosticHub.record(
                "PPOCR_DETECTION_COMPLETED",
                mapOf(
                    "durationMs" to detectMs,
                    "boxCount" to boxes.size,
                    "sourceWidth" to bitmap.width,
                    "sourceHeight" to bitmap.height,
                    "analyzedWidth" to page.width,
                    "analyzedHeight" to page.height,
                    "deskewDegrees" to deskew,
                    // The controller's reasoning, so a bundle shows why this resolution was used
                    // rather than only which one.
                    "adaptiveResolution" to quality.adaptive,
                    "resolutionReason" to scale.reason,
                    "measuredTextHeight" to scale.estimatedTextHeight,
                    "idealLongEdge" to scale.idealLongEdge,
                    "subjectScale" to subjectScale,
                    // Recorded alongside the correction so a bundle can be argued with rather than
                    // guessed at: two page reads in the field were rotated by nearly 24 degrees and
                    // the events gave no way to tell a genuine tilt from a coincidental column.
                    "skewMeasuredDegrees" to skew?.measuredDegrees,
                    "skewCorrelation" to skew?.correlation,
                    "skewLineCount" to skew?.lineCount,
                    "skewAnchor" to skew?.anchor,
                    "pageAngleDegrees" to Math.toDegrees(frame.angle.toDouble()),
                    "quality" to quality.name,
                    "detectionLongEdge" to scale.detectionLongEdge,
                    "xnnpack" to xnnpackEnabled,
                    "runtimeProfile" to activeChoice?.key,
                ) + detection.census.fields() + CpuPlacement.snapshot(),
            )
            if (boxes.isEmpty()) {
                lastTextHeight = null
                return@terminable PaddleOcrResult("", 0f, 0)
            }

            // The measurement that drives the next frame's resolution, straight from the boxes
            // this pass produced. Median, so one oversized heading cannot move it.
            lastTextHeight = boxes
                .map { (it.bottom - it.top).toFloat() }
                .filter { it > 0f }
                .sorted()
                .let { heights -> if (heights.isEmpty()) null else heights[heights.size / 2] }

            val recognitionStarted = SystemClock.elapsedRealtimeNanos()
            // Merge before recognizing. Letterspaced type arrives as one blob per glyph, and a
            // recognizer shown a single letter has nothing to condition on.
            // Skew is measured from a line's own boxes before they are merged, because merging
            // collapses the very arrangement the angle is read from.
            val layout = if (livePreview) TextLayout.readingLayout(boxes, frame) else null
            val grouped = layout?.let { sidesInReadingOrder(active, page, it, frame) }
                ?: TextLineOrdering.groupIntoLines(boxes).map(TextLineOrdering::mergeAdjacent)
            DiagnosticHub.record(
                "PPOCR_BOXES_MERGED",
                mapOf(
                    "detectedBoxes" to boxes.size,
                    "cropsAfterMerge" to grouped.sumOf { it.size },
                    "lines" to grouped.size,
                ),
            )
            var cropsRead = 0
            var capped = false
            if (livePreview && !advisoryProfile) {
                val planned = mutableListOf<List<TextBox>>()
                for (unit in grouped) {
                    if (cropsRead >= MAX_CROPS_PER_FRAME) { capped = true; break }
                    planned += unit
                    cropsRead += unit.size
                }
                val unreadable = IntArray(1)
                val lines = readLive(active, page, planned, LIVE_RECOGNITION_MAX_WIDTH, frame, unreadable) { recognized, unit ->
                    val heights = unit.map { it.height }.sorted()
                    lastLineHeightPx = heights[heights.size / 2]
                    if (onRecognizedLine == null) return@readLive
                    if (recognized.size == unit.size && recognized.all { it.confidence >= .76f }) {
                        onRecognizedLine(recognized.joinToString(" ") { it.text.trim() },
                            recognized.minOf { it.confidence }, boxes.size)
                    } else {
                        // Keep individually legible segments when a neighboring region is blurry.
                        // A gap is never filled by joining the snippets into a sentence.
                        recognized.forEach { onRecognizedLine(it.text.trim(), it.confidence, boxes.size) }
                    }
                }
                if (capped) DiagnosticHub.record("PPOCR_FRAME_CROP_LIMIT_REACHED",
                    mapOf("limit" to MAX_CROPS_PER_FRAME, "cropsOffered" to grouped.sumOf { it.size }))
                val text = PageAssembler.assemble(lines)
                DiagnosticHub.record(
                    "PPOCR_RECOGNITION_COMPLETED",
                    mapOf(
                        "durationMs" to (SystemClock.elapsedRealtimeNanos() - recognitionStarted) / 1_000_000.0,
                        "lineCount" to lines.size,
                        "characters" to text.length,
                        "meanConfidence" to PageAssembler.meanConfidence(lines),
                        "batched" to true,
                        "unreadableLines" to unreadable[0],
                    ),
                )
                return@terminable PaddleOcrResult(text, PageAssembler.meanConfidence(lines), lines.size, boxes.size, unreadable[0])
            }
            val lines = grouped.mapNotNull { line ->
                // Cancellation is cooperative. Everything below this point is plain function calls
                // into ONNX Runtime with no suspension, so without an explicit check a stopped
                // capture, a changed setting or the lane's timeout could not interrupt a page part
                // way through — the exact "refuses to be cancelled" behaviour this engine replaced.
                currentCoroutineContext().ensureActive()
                if (cropsRead >= if(advisoryProfile) 2 else MAX_CROPS_PER_FRAME) {
                    capped = true
                    return@mapNotNull null
                }
                val selected = if(advisoryProfile) line.take((2-cropsRead).coerceAtLeast(0)) else line
                cropsRead += selected.size
                val recognized = readLine(active, page, selected, scale.recognitionMaxWidth, if (livePreview) frame else null)
                if (recognized != null && onRecognizedLine != null) {
                    currentCoroutineContext().ensureActive()
                    if (recognized.size == selected.size && recognized.all { it.confidence >= .76f }) {
                        onRecognizedLine(recognized.joinToString(" ") { it.text.trim() },
                            recognized.minOf { it.confidence }, boxes.size)
                    } else if (livePreview) {
                        // Keep individually legible segments when a neighboring region is blurry.
                        // A gap is never filled by joining the snippets into a sentence.
                        recognized.forEach { onRecognizedLine(it.text.trim(), it.confidence, boxes.size) }
                    }
                }
                recognized
            }
            if (capped) {
                DiagnosticHub.record(
                    "PPOCR_FRAME_CROP_LIMIT_REACHED",
                    mapOf("limit" to if(advisoryProfile) 2 else MAX_CROPS_PER_FRAME, "cropsOffered" to grouped.sumOf { it.size }),
                )
            }
            val text = PageAssembler.assemble(lines)
            DiagnosticHub.record(
                "PPOCR_RECOGNITION_COMPLETED",
                mapOf(
                    "durationMs" to
                        (SystemClock.elapsedRealtimeNanos() - recognitionStarted) / 1_000_000.0,
                    "lineCount" to lines.size,
                    "characters" to text.length,
                    "meanConfidence" to PageAssembler.meanConfidence(lines),
                ),
            )
            PaddleOcrResult(text, PageAssembler.meanConfidence(lines), lines.size, boxes.size)
            } finally {
                // Includes no-box returns, model failures and cancellation during recognition.
                // The caller still owns the original bitmap.
                if (page !== bitmap) page.recycle()
            }
        } }.also { readCompleted() }
    }

    @Volatile
    private var runOptions: OrtSession.RunOptions? = null

    /**
     * Runs [block] so that cancelling it also aborts the model run in progress. Cancellation was
     * cooperative only, between crops, and a detection already running finished first: on the phone
     * in the build-79 bundle that is 2 to 3 s during which the frame of the new target the user had
     * turned to waited for the old one's detection.
     */
    private suspend fun <T> terminable(block: suspend CoroutineScope.() -> T): T = coroutineScope {
        val options = OrtSession.RunOptions()
        runOptions = options
        var finished = false
        val terminator = launch {
            try {
                awaitCancellation()
            } finally {
                if (!finished) runCatching { options.setTerminate(true) }
            }
        }
        try {
            block()
        } catch (error: OrtException) {
            // A terminated run surfaces as a runtime error; it is the cancellation, not a fault.
            ensureActive()
            throw error
        } finally {
            finished = true
            terminator.cancel()
            runOptions = null
            options.close()
        }
    }

    /**
     * One live detection size, chosen from the text the previous frame showed.
     *
     * Small print needs the larger detector: on the chemistry page 960 pixels found every line
     * where 704 lost a third of them. Large print does not, and the larger pass costs the device
     * well over a second, so a page whose median line was tall enough at the last frame is
     * detected at the smaller size.
     */
    private fun liveScale(page: Bitmap): AdaptiveReadingScale.Decision {
        val longEdge = maxOf(page.width, page.height).coerceAtLeast(1)
        val measured = lastTextHeight
        val large = measured != null && measured * LIVE_SMALL_EDGE / longEdge >= LIVE_LARGE_TEXT_MAP_PIXELS
        return if (large) AdaptiveReadingScale.Decision(LIVE_SMALL_EDGE, 960, "live_large_print", measured, null)
            else AdaptiveReadingScale.Decision(LIVE_FULL_EDGE, 960, "live_full_frame", measured, null)
    }

    /** The rectangle enclosing a whole line, which is what page skew is measured from. */
    private fun bounds(line: List<TextBox>): TextBox = TextBox(
        left = line.minOf { it.left },
        top = line.minOf { it.top },
        right = line.maxOf { it.right },
        bottom = line.maxOf { it.bottom },
        confidence = line.maxOf { it.confidence },
    )

    /**
     * The resolution to detect at, solved from the size of the text rather than chosen from a menu.
     *
     * On the first frame of a subject there is no measurement yet, so a projection-profile probe
     * over a small working plane estimates the line height directly from the image. That is what
     * stops a distant sign from spending several frames climbing the ladder before it is legible.
     */
    private fun resolutionFor(
        bitmap: Bitmap,
        quality: LocalReadingQuality,
        subjectScale: Double,
    ): AdaptiveReadingScale.Decision {
        if (!quality.adaptive) {
            return AdaptiveReadingScale.Decision(
                detectionLongEdge = quality.detectionLongEdge,
                recognitionMaxWidth = quality.recognitionMaxWidth,
                reason = "fixed_by_user",
                estimatedTextHeight = null,
                idealLongEdge = null,
            )
        }
        val sourceLongEdge = maxOf(bitmap.width, bitmap.height)
        val controller = adaptiveScale(sourceLongEdge)
        val measured = lastTextHeight ?: probeTextHeight(bitmap, sourceLongEdge)
        return controller.next(measured, subjectScale)
    }

    /** One controller per capture geometry; a resize starts the solve again from the middle. */
    private fun adaptiveScale(sourceLongEdge: Int): AdaptiveReadingScale {
        val existing = scaleController
        if (existing != null && scaleControllerSource == sourceLongEdge) return existing
        val fresh = AdaptiveReadingScale(sourceLongEdge)
        scaleController = fresh
        scaleControllerSource = sourceLongEdge
        return fresh
    }

    /** Estimates the text height from the image itself, for the frames no measurement covers. */
    private fun probeTextHeight(bitmap: Bitmap, sourceLongEdge: Int): Float? {
        val plane = runCatching { OcrImagePreprocessor.probePlane(bitmap, PROBE_LONG_EDGE) }
            .getOrNull() ?: return null
        val estimate = TextScaleProbe.estimate(
            plane = plane,
            sourceScale = sourceLongEdge.toFloat() / maxOf(plane.width, plane.height),
        ) ?: return null
        DiagnosticHub.record(
            "PPOCR_TEXT_SCALE_PROBED",
            mapOf(
                "textHeightPixels" to estimate.textHeightPixels,
                "lineCount" to estimate.lineCount,
                "confidence" to estimate.confidence,
            ),
        )
        return estimate.textHeightPixels
    }

    private fun detect(
        active: Sessions,
        bitmap: Bitmap,
        detectionLongEdge: Int,
        oriented: Boolean = false,
    ): DbPostProcessor.Detection {
        val input = OcrImagePreprocessor.prepareForDetection(bitmap, detectionLongEdge)
        val tensor = input.tensor
        return runTensor(
            active.environment,
            npu?.detector(tensor.width, tensor.height) ?: active.detection,
            tensor.data,
            longArrayOf(1, 3, tensor.height.toLong(), tensor.width.toLong()),
        ) { output, shape ->
            // DB emits [1, 1, H, W]; the last two dimensions are the probability map.
            val mapHeight = shape[shape.size - 2].toInt()
            val mapWidth = shape[shape.size - 1].toInt()
            val scaleX = input.scaleX * (tensor.width.toFloat() / mapWidth)
            val scaleY = input.scaleY * (tensor.height.toFloat() / mapHeight)
            if (oriented) DbPostProcessor.extractOriented(output, mapWidth, mapHeight, scaleX, scaleY, bitmap.width, bitmap.height)
            else DbPostProcessor.extract(output, mapWidth, mapHeight, scaleX, scaleY, bitmap.width, bitmap.height)
        }
    }

    /**
     * Two side-by-side halves are read in the order their script reads: the first line of each is
     * recognized, and when they are Arabic the right half goes first. Otherwise the layout's own
     * order (left first) stands.
     */
    private fun sidesInReadingOrder(active: Sessions, page: Bitmap, layout: TextLayout.Layout, frame: PageFrame): List<List<TextBox>> {
        val start = layout.rightSideStart ?: return layout.units
        val probes = layout.units[0] + layout.units[start]
        val text = readBoxes(active, page, probes, LIVE_RECOGNITION_MAX_WIDTH, frame).filterNotNull().joinToString(" ") { it.text }
        val rightFirst = BilingualLineSelector.isRightToLeft(text)
        DiagnosticHub.record("PPOCR_SIDES_ORDERED", mapOf("rightFirst" to rightFirst, "leftUnits" to start,
            "rightUnits" to layout.units.size - start))
        return if (rightFirst) layout.units.drop(start) + layout.units.take(start) else layout.units
    }

    /**
     * The live reader's recognition: every unit in reading order, the first alone so speech can
     * start from it, then consecutive whole units batched up to [RECOGNITION_BATCH] crops of
     * similar width. A unit is handed to [emit] as soon as it and every unit before it are read.
     */
    private suspend fun readLive(
        active: Sessions,
        page: Bitmap,
        units: List<List<TextBox>>,
        maxCropWidth: Int,
        frame: PageFrame,
        unreadable: IntArray,
        emit: (List<LineReading>, List<TextBox>) -> Unit,
    ): List<List<LineReading>> {
        val results = arrayOfNulls<List<LineReading?>>(units.size)
        val lines = mutableListOf<List<LineReading>>()
        val bands = HeightBands()
        val heights = units.flatten().map { it.height }.sorted()
        val lineHeight = heights.getOrElse(heights.size / 2) { 1 }.coerceAtLeast(1)
        var next = 0
        var unit = 0
        fun paddedWidth(box: TextBox): Float = (box.width.toFloat() / box.height.coerceAtLeast(1) * RECOGNITION_HEIGHT)
            .coerceIn(OcrImagePreprocessor.RECOGNITION_MIN_WIDTH.toFloat(), maxCropWidth.toFloat().coerceAtLeast(1f))
        while (unit < units.size) {
            currentCoroutineContext().ensureActive()
            val group = mutableListOf(unit)
            var size = units[unit].size
            var narrowest = units[unit].minOf(::paddedWidth)
            var widest = units[unit].maxOf(::paddedWidth)
            unit++
            if (group.first() != 0) {
                while (unit < units.size && size + units[unit].size <= RECOGNITION_BATCH) {
                    val low = minOf(narrowest, units[unit].minOf(::paddedWidth))
                    val high = maxOf(widest, units[unit].maxOf(::paddedWidth))
                    if (high > low * MAX_BATCH_WIDTH_RATIO) break
                    narrowest = low
                    widest = high
                    group += unit
                    size += units[unit].size
                    unit++
                }
            }
            val readings = readBoxes(active, page, group.flatMap { units[it] }, maxCropWidth, frame)
            var offset = 0
            for (index in group) {
                results[index] = readings.subList(offset, offset + units[index].size)
                offset += units[index].size
            }
            while (next < units.size) {
                val read = results[next] ?: break
                val recognized = orderLine(units[next], read)
                if (recognized != null) {
                    currentCoroutineContext().ensureActive()
                    emit(recognized, units[next])
                    lines += recognized
                }
                // A line of print, not a speck: wider than six of the page's line heights, with
                // nothing in it read legibly. Counted so the listener can be told, never guessed at.
                val lineShaped = units[next].sumOf { it.width } >= lineHeight * UNREADABLE_LINE_WIDTH
                val legible = recognized.orEmpty().any { it.confidence >= LEGIBLE_CONFIDENCE }
                if (lineShaped && !legible) unreadable[0]++
                if (lineShaped) {
                    val heights = units[next].map { it.height }.sorted()
                    val band = HeightBands.of(heights[heights.size / 2])
                    if (legible) bands.legible[band]++ else bands.unreadable[band]++
                }
                next++
            }
        }
        if (bands.any) DiagnosticHub.record("PPOCR_LINE_HEIGHT_BANDS", bands.fields())
        return lines
    }

    /**
     * Lines per height band in the captured frame — 12 px or less, 13–17, 18–23, 24 and up — read
     * legibly or not. The bands are the consultation's: accuracy is to be judged within each band, and
     * whether a band needs a closer shot can only be decided from these counts.
     */
    private class HeightBands {
        val legible = IntArray(4)
        val unreadable = IntArray(4)
        val any: Boolean get() = legible.sum() + unreadable.sum() > 0
        fun fields(): Map<String, Any?> = NAMES.indices.flatMap { band ->
            listOf("legible_${NAMES[band]}" to legible[band], "unreadable_${NAMES[band]}" to unreadable[band])
        }.toMap()

        companion object {
            private val NAMES = listOf("le12", "13to17", "18to23", "ge24")
            fun of(heightPx: Int): Int = when {
                heightPx <= 12 -> 0
                heightPx <= 17 -> 1
                heightPx <= 23 -> 2
                else -> 3
            }
        }
    }

    /** Height in the captured frame of the line last handed to the live reader's callback. */
    @Volatile
    var lastLineHeightPx: Int = 0
        private set

    /** Reads one visual line: every box in it, in the direction the line turns out to run. */
    private suspend fun readLine(
        active: Sessions,
        bitmap: Bitmap,
        line: List<TextBox>,
        maxCropWidth: Int,
        liveFrame: PageFrame?,
    ): List<LineReading>? {
        currentCoroutineContext().ensureActive()
        return orderLine(line, readBoxes(active, bitmap, line, maxCropWidth, liveFrame))
    }

    /**
     * Pairs each box with its reading and orders the readings along the line. Box and reading stay
     * paired: recognition drops boxes it cannot read, so ordering boxes separately and matching
     * them back up by position would shift every word after the first failure onto the wrong box.
     */
    private fun orderLine(line: List<TextBox>, readings: List<LineReading?>): List<LineReading>? {
        val read = line.indices.mapNotNull { index -> readings[index]?.let { line[index] to it } }
        if (read.isEmpty()) return null
        val joined = read.joinToString(" ") { it.second.text }
        val direction = BilingualLineSelector.isRightToLeft(joined)
        return TextLineOrdering.orderWithinLineBy(read, direction) { it.first }.map { it.second }
    }

    /** Cuts [box] out of [bitmap] at the recognizer's height, straight along the line when live. */
    private fun cropFor(bitmap: Bitmap, box: TextBox, maxCropWidth: Int, liveFrame: PageFrame?): Bitmap? =
        (if (liveFrame != null) {
            // Cut straight along the line, padded a few pixels so a crop never ends on a glyph.
            OcrImagePreprocessor.rectifiedLine(
                bitmap, TextLayout.padded(box, BOX_PADDING_PIXELS.toFloat(), liveFrame), RECOGNITION_HEIGHT, maxCropWidth,
            )
        } else null) ?: OcrImagePreprocessor.cropLine(
            source = bitmap,
            box = box.expanded(BOX_PADDING_PIXELS, bitmap.width, bitmap.height),
            targetHeight = RECOGNITION_HEIGHT,
            maxWidth = maxCropWidth,
        )

    /** Readings for [boxes], aligned with them; null where a box could not be read. */
    private fun readBoxes(
        active: Sessions,
        bitmap: Bitmap,
        boxes: List<TextBox>,
        maxCropWidth: Int,
        liveFrame: PageFrame?,
    ): List<LineReading?> {
        val crops = boxes.map { cropFor(bitmap, it, maxCropWidth, liveFrame) }
        try {
            val present = crops.indices.filter { crops[it] != null }
            if (present.isEmpty()) return crops.map { null }
            val read = recognizeAll(active, present.map { checkNotNull(crops[it]) }, liveFrame != null)
            val result = arrayOfNulls<LineReading>(boxes.size)
            present.forEachIndexed { slot, index -> result[index] = read[slot] }
            return result.toList()
        } finally {
            crops.forEach { it?.recycle() }
        }
    }

    /**
     * Recognizes several crops with one run of each model instead of one run per crop.
     *
     * A single 48-pixel line leaves most of a CPU's threads idle — four threads ran one line only
     * 1.5 times faster than one thread did — while a batch keeps them busy: eight lines together
     * cost 12 ms a line against 28 ms one at a time. On the phone in the build-79 bundle a line took
     * 0.3 to 0.6 s, which is why a 36-line page had only 6 lines read before the 12-second limit.
     *
     * The Arabic head runs first on every crop, as before. The English specialist then runs only on
     * the crops that need it: not a pure, confident Arabic line, and not one the Arabic head could
     * not read at all — below [ENGLISH_HEAD_FLOOR] the English head rescued one fragment ("VIN")
     * out of 91 crops across both field bundles, at the price of a full recognition for each.
     */
    private fun recognizeAll(active: Sessions, crops: List<Bitmap>, normalizePolarity: Boolean): List<LineReading?> {
        val upright = uprightAll(active, crops)
        try {
            val tensors = upright.map { OcrImagePreprocessor.toRecognitionTensor(it, normalizePolarity) }
            val arabic = recognizeBatch(active, tensors, active.arabic, active.arabicDictionary, OcrScript.ARABIC)
            val needsLatin = tensors.indices.filter { index ->
                val reading = arabic[index]
                reading != null && reading.confidence >= ENGLISH_HEAD_FLOOR &&
                    !BilingualLineSelector.isPureConfidentArabic(reading)
            }
            val latin = arrayOfNulls<LineReading>(tensors.size)
            if (needsLatin.isNotEmpty()) {
                recognizeBatch(active, needsLatin.map { tensors[it] }, active.latin, active.latinDictionary, OcrScript.LATIN)
                    .forEachIndexed { slot, reading -> latin[needsLatin[slot]] = reading }
            }
            return tensors.indices.map { index ->
                val arabicReading = arabic[index]
                if (arabicReading != null && BilingualLineSelector.isPureConfidentArabic(arabicReading)) {
                    recordLineDecision(arabicReading, arabicReading, null, englishHeadSkipped = true)
                    arabicReading
                } else {
                    val chosen = BilingualLineSelector.select(arabicReading, latin[index])
                    recordLineDecision(chosen, arabicReading, latin[index], englishHeadSkipped = index !in needsLatin)
                    chosen
                }
            }
        } finally {
            upright.forEachIndexed { index, bitmap -> if (bitmap !== crops[index]) bitmap.recycle() }
        }
    }

    /**
     * Records what each head read for one crop and which reading won.
     *
     * Without this, a missing word is indistinguishable from a word the detector never found, a
     * crop both heads failed, and a crop where the wrong head was believed — four different bugs
     * that all look identical in the final text. The candidates are the only way to tell them
     * apart from a device the developer cannot hold.
     */
    private fun recordLineDecision(
        chosen: LineReading?,
        arabic: LineReading?,
        latin: LineReading?,
        englishHeadSkipped: Boolean,
    ) {
        DiagnosticHub.record(
            "PPOCR_LINE_DECISION",
            mapOf(
                "chosen" to chosen?.text,
                "chosenScript" to chosen?.script?.name,
                "chosenConfidence" to chosen?.confidence,
                "arabicCandidate" to arabic?.text,
                "arabicConfidence" to arabic?.confidence,
                "latinCandidate" to latin?.text,
                "latinConfidence" to latin?.confidence,
                "englishHeadSkipped" to englishHeadSkipped,
                "droppedEverything" to (chosen == null),
            ),
        )
    }

    /**
     * Turns upside-down lines the right way up before they reach a recognizer, one classifier run
     * for the whole batch.
     *
     * A mirrored screen can arrive rotated, and a recognizer shown a 180-degree line does not fail —
     * it returns whatever those shapes look like the right way up, which is the confidently-wrong
     * output this pipeline exists to avoid. The classifier's threshold is deliberately high: leaving
     * a line alone costs one bad line, while rotating a correctly-oriented one costs a good line.
     */
    private fun uprightAll(active: Sessions, crops: List<Bitmap>): List<Bitmap> {
        val batch = OcrImagePreprocessor.stack(
            crops.map { OcrImagePreprocessor.toOrientationTensor(it, ORIENTATION_HEIGHT, ORIENTATION_WIDTH) },
            minWidth = ORIENTATION_WIDTH,
        )
        val upsideDown = runTensor(
            active.environment,
            active.orientation,
            batch.data,
            longArrayOf(batch.count.toLong(), 3, batch.height.toLong(), batch.width.toLong()),
        ) { output, _ ->
            // The classifier emits [N, 2]: probability of 0 degrees, then of 180.
            BooleanArray(batch.count) { index -> output.size >= 2 * (index + 1) && output[2 * index + 1] >= ORIENTATION_CONFIDENCE }
        }
        return crops.mapIndexed { index, crop -> if (upsideDown[index]) OcrImagePreprocessor.rotate180(crop) else crop }
    }

    /** One recognition head over a padded batch; readings align with [tensors]. */
    private fun recognizeBatch(
        active: Sessions,
        tensors: List<OcrImagePreprocessor.Tensor>,
        session: OrtSession,
        dictionary: List<String>,
        script: OcrScript,
    ): List<LineReading?> {
        // On the AI processor: the fixed-width session that holds this batch, the spare lines zero.
        val accelerated = if (tensors.size <= NpuModels.BATCH) {
            npu?.recognizer(script, maxOf(OcrImagePreprocessor.RECOGNITION_MIN_WIDTH, tensors.maxOf { it.width }))
        } else null
        // Widths rounded up to a multiple of 64, so a GPU sees a handful of input shapes rather than
        // one per line; the extra columns are padding the recognizer already reads as blank.
        val batch = if (accelerated != null) OcrImagePreprocessor.stack(tensors, minWidth = accelerated.second)
            else OcrImagePreprocessor.stack(tensors, quantum = WIDTH_QUANTUM)
        val rows = if (accelerated != null) NpuModels.BATCH else batch.count
        val data = if (rows > batch.count) batch.data.copyOf(rows * 3 * batch.height * batch.width) else batch.data
        return runTensor(
            active.environment,
            accelerated?.first ?: session,
            data,
            longArrayOf(rows.toLong(), 3, batch.height.toLong(), batch.width.toLong()),
        ) { output, shape ->
            // Recognition heads emit [N, steps, classes].
            val steps = shape[shape.size - 2].toInt()
            val classes = shape[shape.size - 1].toInt()
            val stride = steps * classes
            List(batch.count) { index ->
                val decoded = CtcDecoder.decode(output.copyOfRange(index * stride, (index + 1) * stride), steps, classes, dictionary)
                if (decoded.beamSearched) {
                    // Recorded so a bundle shows how often the extra decoding was spent and how often it
                    // was worth spending — the only way to know whether the confidence floor is right.
                    DiagnosticHub.record(
                        "PPOCR_BEAM_DECODED",
                        mapOf(
                            "changed" to decoded.changedByBeam,
                            "confidence" to decoded.confidence,
                            "script" to script.name,
                            "characters" to decoded.text.length,
                        ),
                    )
                }
                // The decoder emits image-column order. Arabic reads the other way, so this is where a
                // correct recognition stops being backwards.
                val text = BidiTextOrder.toLogicalOrder(decoded.text)
                if (text.isBlank()) null else LineReading(text, decoded.confidence, script)
            }
        }
    }

    /** Runs one session and hands the flattened output plus its shape to [consume]. */
    private fun <T> runTensor(
        environment: OrtEnvironment,
        session: OrtSession,
        data: FloatArray,
        shape: LongArray,
        consume: (FloatArray, LongArray) -> T,
    ): T {
        OnnxTensor.createTensor(environment, FloatBuffer.wrap(data), shape).use { input ->
            val inputs = mapOf(session.inputNames.first() to input)
            (runOptions?.let { session.run(inputs, it) } ?: session.run(inputs)).use { results ->
                val value = results[0] as OnnxTensor
                val outputShape = value.info.shape
                val buffer = checkNotNull(value.floatBuffer)
                val flattened = FloatArray(buffer.remaining())
                buffer.get(flattened)
                return consume(flattened, outputShape)
            }
        }
    }

    private fun inferenceThreadCount(): Int =
        (Runtime.getRuntime().availableProcessors() - 1).coerceIn(2, 6)

    @Volatile
    private var activeChoice: OrtRuntimeChoice? = null

    /** The AI-processor sessions, when the measurement chose the AI processor for a model. */
    @Volatile
    private var npu: NpuModels? = null

    /** Zero-based indices of the performance cores, when the kernel says which they are. */
    private val fastCoreIds: List<Int>? by lazy {
        OrtRuntimeProfile.fastCores(OrtRuntimeProfile.readMaxFrequencies(Runtime.getRuntime().availableProcessors()))
    }

    /** Reads completed since load, to clear the GPU crash counter once a session has proven itself. */
    private var cleanReads = 0

    /**
     * Session options for [profile]. Spinning stays off: the threads sleep between frames instead
     * of burning the battery and the cores capture, speech and the UI need.
     *
     * XNNPACK registration is best-effort: a device where it will not initialise falls back to the
     * default CPU path with the same thread count rather than losing on-device reading. With
     * XNNPACK, the layers it does not take still run on ONNX Runtime's CPU path, which gets the
     * same threads instead of one: those layers are a third of the detector's nodes. WebGPU is not
     * best-effort: a device that cannot start it throws here, and the caller decides.
     */
    private fun sessionOptions(profile: OrtRuntimeProfile, dimensions: Map<String, Long> = emptyMap()): OrtSession.SessionOptions =
        OrtSession.SessionOptions().apply {
            dimensions.forEach { (name, value) -> setSymbolicDimensionValue(name, value) }
            addConfigEntry("session.intra_op.allow_spinning", "0")
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            var xnnpack = false
            when (profile.accelerator) {
                OrtRuntimeProfile.Accelerator.XNNPACK -> xnnpack = runCatching {
                    addXnnpack(mapOf("intra_op_num_threads" to profile.threads.toString()))
                }.isSuccess
                OrtRuntimeProfile.Accelerator.WEBGPU -> addWebGPU(emptyMap())
                // Full precision: FP16 moved thousands of pixels of the detector's text mask.
                OrtRuntimeProfile.Accelerator.NNAPI -> addNnapi(java.util.EnumSet.noneOf(ai.onnxruntime.providers.NNAPIFlags::class.java))
                OrtRuntimeProfile.Accelerator.CPU -> Unit
            }
            val cores = fastCoreIds
            if (profile.pinned && cores != null && profile.threads > 1) {
                addConfigEntry("session.intra_op_thread_affinities", OrtRuntimeProfile.affinities(profile.threads, cores))
            }
            setIntraOpNumThreads(if (xnnpack && advisoryProfile) 1 else profile.threads)
        }

    /**
     * The measured fastest runtime set-up for this device, for the detector and for the
     * recognizers separately, timed once per device build and benchmark revision and remembered.
     *
     * The GPU is guarded twice, because a driver fault is a native crash no exception handler sees.
     * Each candidate is written down before it is tried and crossed off after: a candidate still
     * written down at the next start crashed the process, and the GPU is not tried again on this
     * device. A GPU set-up in use counts its starts until it has completed [GPU_PROVEN_READS] reads;
     * [GPU_UNCLEAN_LIMIT] starts that never got there take it out of use.
     */
    private fun chooseRuntime(environment: OrtEnvironment): OrtRuntimeChoice {
        val cores = Runtime.getRuntime().availableProcessors()
        val legacy = OrtRuntimeProfile(OrtRuntimeProfile.Accelerator.XNNPACK, inferenceThreadCount())
        val preferences = context.getSharedPreferences(RUNTIME_PREFERENCES, Context.MODE_PRIVATE)
        val deviceKey = "${android.os.Build.FINGERPRINT}|$BENCHMARK_REVISION|$cores"
        // The GPU is out of the running on every phone. Timing it once after installation crashed inside the
        // maker's Vulkan driver on two phones of three (Galaxy A55 and A36), which takes the whole app down,
        // and on the phone this is made for the processor had been chosen over it anyway.
        fun blocked(): Set<String> = preferences.getString(RUNTIME_BLOCKED_KEY, "").orEmpty().split(',').filter { it.isNotEmpty() }.toSet() +
            OrtRuntimeProfile.Accelerator.WEBGPU.id
        fun block(ids: Collection<String>) = preferences.edit().putString(RUNTIME_BLOCKED_KEY, (blocked() + ids).joinToString(",")).commit()
        preferences.getString(RUNTIME_RUNNING_KEY, null)?.let { crashed ->
            DiagnosticHub.record("PPOCR_RUNTIME_CANDIDATE_CRASHED", mapOf("candidate" to crashed))
            preferences.edit().remove(RUNTIME_RUNNING_KEY).commit()
            OrtRuntimeProfile.parse(crashed)?.takeIf { it.accelerator.offloaded }?.let { block(listOf(it.accelerator.id)) }
        }
        if (preferences.getString(RUNTIME_DEVICE_KEY, null) == deviceKey) {
            OrtRuntimeChoice.parse(preferences.getString(RUNTIME_PROFILE_KEY, null))?.let { stored ->
                val offloaded = listOf(stored.detector, stored.recognizer).filter { it.accelerator.offloaded }.map { it.accelerator.id }
                if (offloaded.isEmpty()) return stored
                val unclean = preferences.getInt(RUNTIME_GPU_UNCLEAN_KEY, 0)
                if (offloaded.none { it in blocked() } && unclean < GPU_UNCLEAN_LIMIT) {
                    preferences.edit().putInt(RUNTIME_GPU_UNCLEAN_KEY, unclean + 1).commit()
                    return stored
                }
                DiagnosticHub.record("PPOCR_RUNTIME_GPU_RETIRED", mapOf("uncleanStarts" to unclean, "accelerators" to offloaded.joinToString(",")))
                block(offloaded)
                preferences.edit().putInt(RUNTIME_GPU_UNCLEAN_KEY, 0).commit()
            }
        }
        val fast = fastCoreIds
        val off = blocked()
        val npuModels = BundledOcrModels.npuPresent(context)
        val candidates = OrtRuntimeProfile.candidates(cores, fast?.size, legacy.threads, pinnable = fast != null,
            gpu = OrtRuntimeProfile.Accelerator.WEBGPU.id !in off,
            npu = npuModels && OrtRuntimeProfile.Accelerator.NNAPI.id !in off)
        val inputs = BenchmarkInputs.render(BENCHMARK_SIDE, BENCHMARK_LINES, NpuModels.WIDTHS[1])
        val detectorShape = longArrayOf(1, 3, inputs.side.toLong(), inputs.side.toLong())
        val recognizerShape = longArrayOf(inputs.lines.toLong(), 3, RECOGNITION_HEIGHT.toLong(), inputs.lineWidth.toLong())
        fun model(name: String, candidate: OrtRuntimeProfile): ByteArray = BundledOcrModels.read(context,
            if (candidate.accelerator != OrtRuntimeProfile.Accelerator.NNAPI) name else when (name) {
                BundledOcrModels.DETECTION -> BundledOcrModels.DETECTION_NPU
                BundledOcrModels.ARABIC_RECOGNITION -> BundledOcrModels.ARABIC_RECOGNITION_NPU
                else -> BundledOcrModels.ENGLISH_RECOGNITION_NPU
            })
        val detectorDimensions = mapOf("DynamicDimension.0" to 1L, "DynamicDimension.1" to inputs.side.toLong(), "DynamicDimension.2" to inputs.side.toLong())
        val recognizerDimensions = mapOf("DynamicDimension.0" to inputs.lines.toLong(), "line_height" to RECOGNITION_HEIGHT.toLong(),
            "DynamicDimension.1" to inputs.lineWidth.toLong())
        /** Fastest of [BENCHMARK_RUNS] after a warm-up, and the output it produced. */
        fun time(name: String, candidate: OrtRuntimeProfile, input: FloatArray, shape: LongArray, dimensions: Map<String, Long>): Pair<Double, FloatArray> =
            sessionOptions(candidate, if (candidate.accelerator == OrtRuntimeProfile.Accelerator.NNAPI) dimensions else emptyMap()).use { options ->
                environment.createSession(model(name, candidate), options).use { session ->
                    runTensor(environment, session, input, shape) { _, _ -> }
                    var output = FloatArray(0)
                    val best = (0 until BENCHMARK_RUNS).minOf {
                        val runStarted = SystemClock.elapsedRealtimeNanos()
                        output = runTensor(environment, session, input, shape) { values, _ -> values }
                        (SystemClock.elapsedRealtimeNanos() - runStarted) / 1_000_000.0
                    }
                    best to output
                }
            }
        // The reference every candidate must agree with: ONNX Runtime's own CPU kernels.
        val reference = OrtRuntimeProfile(OrtRuntimeProfile.Accelerator.CPU, fast?.size?.coerceIn(2, 4) ?: 2)
        val referenceDetector = time(BundledOcrModels.DETECTION, reference, inputs.page, detectorShape, detectorDimensions).second
        val referenceRecognizer = time(BundledOcrModels.ARABIC_RECOGNITION, reference, inputs.lineBatch, recognizerShape, recognizerDimensions).second
        val classes = referenceRecognizer.size / inputs.lines / (inputs.lineWidth / RECOGNITION_STRIDE).coerceAtLeast(1)
        val detectorTimings = linkedMapOf<OrtRuntimeProfile, Double>()
        val recognizerTimings = linkedMapOf<OrtRuntimeProfile, Double>()
        val failures = mutableMapOf<String, String>()
        val started = SystemClock.elapsedRealtimeNanos()
        for (candidate in candidates) {
            preferences.edit().putString(RUNTIME_RUNNING_KEY, candidate.key).commit()
            detectorTimings[candidate] = runCatching {
                val (ms, output) = time(BundledOcrModels.DETECTION, candidate, inputs.page, detectorShape, detectorDimensions)
                if (!BenchmarkInputs.sameMask(referenceDetector, output)) { failures[candidate.key] = "detector_differs"; Double.NaN } else ms
            }.onFailure { failures[candidate.key] = it::class.simpleName ?: "failed" }.getOrDefault(Double.NaN)
            recognizerTimings[candidate] = if (detectorTimings[candidate]?.isFinite() != true) Double.NaN
                else runCatching {
                    val (ms, output) = time(BundledOcrModels.ARABIC_RECOGNITION, candidate, inputs.lineBatch, recognizerShape, recognizerDimensions)
                    if (!BenchmarkInputs.sameCharacters(referenceRecognizer, output, classes)) { failures[candidate.key] = "recognizer_differs"; Double.NaN } else ms
                }.onFailure { failures[candidate.key] = it::class.simpleName ?: "failed" }.getOrDefault(Double.NaN)
            preferences.edit().remove(RUNTIME_RUNNING_KEY).commit()
        }
        val chosen = OrtRuntimeChoice(
            detector = OrtRuntimeProfile.fastest(detectorTimings) ?: legacy,
            recognizer = OrtRuntimeProfile.fastest(recognizerTimings) ?: legacy,
        )
        preferences.edit().putString(RUNTIME_DEVICE_KEY, deviceKey).putString(RUNTIME_PROFILE_KEY, chosen.key)
            .putInt(RUNTIME_GPU_UNCLEAN_KEY, 0).commit()
        fun describe(timings: Map<OrtRuntimeProfile, Double>) =
            timings.entries.joinToString(", ") { (profile, ms) -> "${profile.key}=${"%.1f".format(ms)}" }
        DiagnosticHub.record("PPOCR_RUNTIME_BENCHMARK", mapOf(
            "cores" to cores,
            "fastCores" to fast?.joinToString(","),
            "benchmarkSide" to inputs.side,
            "timingsMs" to describe(detectorTimings),
            "recognizerTimingsMs" to describe(recognizerTimings),
            "failures" to failures.entries.joinToString(", ") { "${it.key}=${it.value}" },
            "blockedAccelerators" to off.joinToString(","),
            "npuModelsPackaged" to npuModels,
            "chosen" to chosen.key,
            "legacy" to legacy.key,
            "speedupOverLegacy" to detectorTimings[legacy]?.let { legacyMs -> detectorTimings[chosen.detector]?.let { legacyMs / it } },
            "recognizerSpeedupOverLegacy" to recognizerTimings[legacy]?.let { legacyMs -> recognizerTimings[chosen.recognizer]?.let { legacyMs / it } },
            "durationMs" to (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000.0,
        ) + CpuPlacement.snapshot())
        return chosen
    }

    /** Counts a finished read; once a GPU set-up has proven itself, its start counter is cleared. */
    private fun readCompleted() {
        val choice = activeChoice ?: return
        if (choice.detector.accelerator != OrtRuntimeProfile.Accelerator.WEBGPU &&
            choice.recognizer.accelerator != OrtRuntimeProfile.Accelerator.WEBGPU) return
        if (++cleanReads == GPU_PROVEN_READS) {
            context.getSharedPreferences(RUNTIME_PREFERENCES, Context.MODE_PRIVATE).edit().putInt(RUNTIME_GPU_UNCLEAN_KEY, 0).apply()
        }
    }

    companion object {
        /** PP-OCRv5 recognizers take a fixed 48-pixel input height. */
        const val RECOGNITION_HEIGHT = 48
        const val BOX_PADDING_PIXELS = 3

        /** Below this Arabic-head confidence a crop is not worth an English-head run. */
        const val ENGLISH_HEAD_FLOOR = 0.3f

        /** Most crops recognized in one batch after a page's first line. */
        const val RECOGNITION_BATCH = 6
        private const val WIDTH_QUANTUM = 64

        /**
         * Widest line crop the live reader recognizes. A book line is 25 to 40 characters, which at
         * the recognizer's 48-pixel height is 1200 to 1900 pixels; capped at 960 it was squeezed
         * sideways by up to half before the recognizer saw it.
         */
        const val LIVE_RECOGNITION_MAX_WIDTH = 1440
        private const val UNREADABLE_LINE_WIDTH = 6
        private const val LEGIBLE_CONFIDENCE = 0.74f

        /** A batch's widest crop may be at most this many times its narrowest, after padding. */
        const val MAX_BATCH_WIDTH_RATIO = 2.5f
        private const val RUNTIME_PREFERENCES = "ppocr_runtime"
        private const val RUNTIME_DEVICE_KEY = "device"
        private const val RUNTIME_PROFILE_KEY = "profile"
        private const val BENCHMARK_SIDE = 416
        private const val BENCHMARK_RUNS = 2
        private const val LEGIBILITY_CROP_WIDTH = 400
        private const val LEGIBLE = .8f

        /** Up to three pieces of lines: small, middling and large, each wide enough to hold a word. */
        internal fun linesToTry(boxes: List<TextBox>): List<TextBox> {
            val lines = boxes.filter { it.width >= it.height * 3 / 2 && it.height >= 6 }.sortedBy { it.height }
            return (if (lines.size <= 3) lines else listOf(lines[lines.size / 5], lines[lines.size / 2], lines[lines.size * 4 / 5])).map { line ->
                // A few words from the middle of a long line tell as much as all of it.
                val spare = line.width - line.height * 8
                if (spare <= 0) line else line.copy(left = line.left + spare / 2, right = line.right - spare / 2, baseline = null)
            }
        }
        private const val LOCATE_WAIT_MS = 300L
        private const val BENCHMARK_LINES = NpuModels.BATCH
        /** The recognizers emit one step per this many input columns. */
        private const val RECOGNITION_STRIDE = 8
        /** Raised when the candidates change, so every device measures again. */
        private const val BENCHMARK_REVISION = 3
        private const val RUNTIME_RUNNING_KEY = "running"
        private const val RUNTIME_BLOCKED_KEY = "blocked_accelerators"
        private const val RUNTIME_GPU_UNCLEAN_KEY = "gpu_unclean_starts"
        private const val GPU_UNCLEAN_LIMIT = 3
        private const val GPU_PROVEN_READS = 20

        /**
         * Most crops one frame may be recognised into.
         *
         * Work per frame is otherwise unbounded in the number of detected regions, and a dense page
         * at the highest quality could hold the reader for tens of seconds. Reading most of a page
         * promptly serves a listener better than reading all of it far too late.
         */
        /** Long edge of the plane the text-height probe works on. Cheap, and enough to count lines. */
        const val PROBE_LONG_EDGE = 512

        const val MAX_CROPS_PER_FRAME = 120

        /** Live detection sizes; see [liveScale]. */
        const val LIVE_FULL_EDGE = 960
        const val LIVE_SMALL_EDGE = 704

        /** A line this many pixels tall in the 704 map is comfortably detectable there. */
        const val LIVE_LARGE_TEXT_MAP_PIXELS = 26f

        /** The orientation classifier's fixed input, and PaddleOCR's own 0.9 decision threshold. */
        const val ORIENTATION_HEIGHT = 48
        const val ORIENTATION_WIDTH = 192
        const val ORIENTATION_CONFIDENCE = 0.9f

        /** Where RapidOCR's ONNX exports keep the recognizer's character list. */
        private const val DICTIONARY_METADATA_KEY = "character"
    }
}

data class PaddleOcrResult(
    val text: String, val confidence: Float, val lineCount: Int, val detectedBoxCount: Int = lineCount,
    /** Line-shaped units nothing legible was read from; the live reader reports them, never fills them. */
    val unreadableLines: Int = 0,
)
