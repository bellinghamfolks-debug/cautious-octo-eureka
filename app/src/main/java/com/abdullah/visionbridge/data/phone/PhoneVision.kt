package com.abdullah.visionbridge.data.phone

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.SystemClock
import com.abdullah.visionbridge.data.diagnostics.DiagnosticHub
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.SpeculativeDecodingConfig
import com.google.ai.edge.litertlm.SpeculativeDecodingMode
import com.google.ai.edge.litertlm.ThinkingConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/** Something that looks at a picture, or listens, and answers in words as they come. */
interface SeeingModel {
    sealed interface Shown { val bytes: ByteArray }
    class Picture(override val bytes: ByteArray) : Shown
    /** A whole WAV file. */
    class Sound(override val bytes: ByteArray) : Shown

    /** Whether it can be asked at all. */
    val available: Boolean
    /** Whether it can be asked without waiting for it to be loaded. */
    val ready: Boolean
    suspend fun prepare(): Boolean
    /** [onText] gets each new piece and says whether to go on. False when no answer came, or not the whole of it. */
    suspend fun ask(shown: List<Shown>, prompt: String, mostTokens: Int, onText: suspend (String) -> Boolean): Boolean
    fun release()
}

/**
 * Gemma on the phone, through LiteRT-LM.
 *
 * It runs on the graphics processor, where it should be faster, and on the processor cores where that cannot be had;
 * see [GraphicsTrust]. An answer that fails there before a word of it was given out is asked for once more on the cores. Whatever
 * the library might choose by itself is said here, so that an update of it changes nothing unseen.
 */
@OptIn(ExperimentalApi::class)
class PhoneVision(context: Context, private val model: PhoneModel, private val only: String? = null) : SeeingModel {
    private val context = context.applicationContext
    private val kept = context.getSharedPreferences("phone_vision", Context.MODE_PRIVATE)
    private val trust = GraphicsTrust(object : GraphicsTrust.Store {
        // Written through at once: what follows may be the end of the process.
        override var text: String
            get() = kept.getString("graphics", "").orEmpty()
            set(value) { kept.edit().putString("graphics", value).commit() }
    }, setup = "${Build.FINGERPRINT}/$LIBRARY/${PhoneModel.SHA256.take(12)}", crashedLast = ::crashedLast)
    private val lane = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var engine: Engine? = null
    @Volatile private var talking: Conversation? = null
    /** For the trial on a real phone: the library's own count of each answer. */
    internal var measured: ((com.google.ai.edge.litertlm.BenchmarkInfo) -> Unit)? = null
    /** "gpu" or "cpu", and "" while nothing is loaded. */
    @Volatile var backend: String = ""
        private set

    override val available: Boolean get() = model.file != null
    override val ready: Boolean get() = engine != null

    override suspend fun prepare(): Boolean = lane.withLock { withContext(Dispatchers.IO) { open() != null } }

    override suspend fun ask(shown: List<SeeingModel.Shown>, prompt: String, mostTokens: Int, onText: suspend (String) -> Boolean): Boolean = lane.withLock {
        withContext(Dispatchers.IO) {
            var given = false
            val answer = answer(shown, prompt, mostTokens) { given = true; onText(it) }
            if (answer == Answer.FAILED && backend == "gpu" && !given) {
                trust.refused()
                close()
                DiagnosticHub.record("PHONE_MODEL_GRAPHICS_GIVEN_UP", mapOf("after" to "failed_answer"))
                return@withContext answer(shown, prompt, mostTokens, onText) == Answer.WHOLE
            }
            answer == Answer.WHOLE
        }
    }

    private enum class Answer { WHOLE, FAILED }

    private suspend fun answer(shown: List<SeeingModel.Shown>, prompt: String, mostTokens: Int, onText: suspend (String) -> Boolean): Answer {
        val engine = open() ?: return Answer.FAILED
        val looks = shown.any { it is SeeingModel.Picture }
        val started = SystemClock.elapsedRealtime()
        val pieces = Channel<String>(Channel.UNLIMITED)
        val over = CompletableDeferred<Throwable?>()
        if (backend == "gpu" && looks) trust.trying()
        val conversation = try {
            ExperimentalFlags.visualTokenBudget = VISION_TOKENS
            engine.createConversation(ConversationConfig(samplerConfig = SamplerConfig(topK = 1, topP = 1.0, temperature = 0.0), maxOutputToken = mostTokens,
                thinkingConfig = ThinkingConfig(enableThinking = false), speculativeDecodingConfig = SpeculativeDecodingConfig(SpeculativeDecodingMode.OFF)))
        } catch (error: Exception) { DiagnosticHub.failure("PHONE_MODEL_CONVERSATION", error); return Answer.FAILED }
        talking = conversation
        var first = 0L; var letters = 0
        try {
            conversation.sendMessageAsync(Contents.of(shown.map {
                if (it is SeeingModel.Sound) Content.AudioBytes(it.bytes) else Content.ImageBytes(it.bytes) } + Content.Text(prompt)), object : MessageCallback {
                override fun onMessage(message: Message) {
                    message.contents.contents.filterIsInstance<Content.Text>().forEach { pieces.trySend(it.text) }
                }
                override fun onDone() { pieces.close(); over.complete(null) }
                override fun onError(throwable: Throwable) { pieces.close(); over.complete(throwable) }
            })
            for (piece in pieces) {
                if (first == 0L && piece.isNotBlank()) first = SystemClock.elapsedRealtime() - started
                letters += piece.length
                // Enough was heard; that is no failure.
                if (!onText(piece)) { if (looks) proven(); return Answer.WHOLE }
            }
            val error = over.await()
            DiagnosticHub.record("PHONE_MODEL_ANSWER", mapOf("backend" to backend, "picture" to looks, "firstMs" to first, "letters" to letters,
                "durationMs" to SystemClock.elapsedRealtime() - started, "error" to error?.javaClass?.simpleName))
            if (error == null && looks) proven()
            measured?.let { tell -> runCatching { tell(conversation.getBenchmarkInfo()) } }
            return if (error == null) Answer.WHOLE else Answer.FAILED
        } finally {
            talking = null
            // A conversation still at work must have stopped before it is closed.
            withContext(NonCancellable) {
                if (!over.isCompleted) {
                    runCatching { conversation.cancelProcess() }
                    withTimeoutOrNull(STOP_MS) { over.await() }
                }
                runCatching { conversation.close() }
                if (backend == "gpu") trust.undecided()
            }
            kotlin.coroutines.coroutineContext.ensureActive()
        }
    }

    private fun proven() { if (backend == "gpu") trust.proven() }

    private fun open(): Engine? {
        engine?.let { return it }
        val file = model.file ?: return null
        val graphics = if (only != null) only == "gpu" else trust.allowed()
        if (graphics) {
            trust.trying()
            start(file, graphics = true)?.let { return it }
            trust.refused()
            if (only == "gpu") return null
        }
        return start(file, graphics = false)
    }

    private fun start(file: File, graphics: Boolean): Engine? {
        val started = SystemClock.elapsedRealtime()
        val cores = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
        val memory = ActivityManager.MemoryInfo().also { context.getSystemService(ActivityManager::class.java)?.getMemoryInfo(it) }
        val made = runCatching {
            val on = if (graphics) Backend.GPU() else Backend.CPU(cores)
            // Which parts of the model are loaded depends on how finely it is to look.
            ExperimentalFlags.visualTokenBudget = VISION_TOKENS
            ExperimentalFlags.enableBenchmark = measured != null
            Engine(EngineConfig(file.path, backend = on, visionBackend = on, audioBackend = Backend.CPU(cores), maxNumTokens = MOST_TOKENS,
                cacheDir = File(context.noBackupFilesDir, "phone-vision").apply { mkdirs() }.path,
                speculativeDecodingConfig = SpeculativeDecodingConfig(SpeculativeDecodingMode.OFF))).also { it.initialize() }
        }
        DiagnosticHub.record("PHONE_MODEL_OPENED", mapOf("graphics" to graphics, "opened" to made.isSuccess, "freeMb" to (memory.availMem shr 20),
            "ofMb" to (memory.totalMem shr 20), "lowMemory" to memory.lowMemory,
            "durationMs" to SystemClock.elapsedRealtime() - started, "error" to made.exceptionOrNull()?.toString()?.take(200)))
        return made.getOrNull()?.also { engine = it; backend = if (graphics) "gpu" else "cpu" }
    }

    private fun close() { runCatching { engine?.close() }; engine = null; backend = "" }

    private fun crashedLast(): Boolean {
        if (Build.VERSION.SDK_INT < 30) return true
        val last = runCatching { context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull() }.getOrNull()
            ?: return true
        // Killed for its memory or by the user, which some phones report as the signal alone.
        if (last.reason == ApplicationExitInfo.REASON_SIGNALED && last.status == 9) return false
        return last.reason in listOf(ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_ANR,
            ApplicationExitInfo.REASON_SIGNALED, ApplicationExitInfo.REASON_UNKNOWN, ApplicationExitInfo.REASON_INITIALIZATION_FAILURE)
    }

    /** Gives the memory back; the next question opens it again. */
    override fun release() {
        runCatching { talking?.cancelProcess() }
        scope.launch { lane.withLock { close() } }
    }

    private companion object {
        const val LIBRARY = "0.21.0"
        const val MOST_TOKENS = 2_048
        /** The finest this file of the model offers. */
        const val VISION_TOKENS = 280
        const val STOP_MS = 2_000L
    }
}
