package com.abdullah.visionbridge.data.phone

import android.content.Context
import android.os.SystemClock
import com.abdullah.visionbridge.data.diagnostics.DiagnosticHub
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.SamplerConfig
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
    /** [onText] gets each new piece and says whether to go on. False when no answer came. */
    suspend fun ask(shown: List<Shown>, prompt: String, mostTokens: Int, onText: suspend (String) -> Boolean): Boolean
    fun release()
}

/**
 * Gemma on the phone, through LiteRT-LM.
 *
 * It runs on the graphics processor, where it is several times as fast, and on the processor cores where that
 * cannot be had. A driver that takes the app down with it cannot be caught, so the attempt is written down before it is made:
 * an attempt found unfinished at the next start was the end of the app, and is not made again.
 */
class PhoneVision(context: Context, private val model: PhoneModel) : SeeingModel {
    private val context = context.applicationContext
    private val kept = context.getSharedPreferences("phone_vision", Context.MODE_PRIVATE)
    private val lane = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var engine: Engine? = null
    @Volatile private var talking: Conversation? = null
    @Volatile var backend: String = ""
        private set

    override val available: Boolean get() = model.file != null
    override val ready: Boolean get() = engine != null

    override suspend fun prepare(): Boolean = lane.withLock { withContext(Dispatchers.IO) { open() != null } }

    override suspend fun ask(shown: List<SeeingModel.Shown>, prompt: String, mostTokens: Int, onText: suspend (String) -> Boolean): Boolean = lane.withLock {
        withContext(Dispatchers.IO) {
            val engine = open() ?: return@withContext false
            val started = SystemClock.elapsedRealtime()
            val pieces = Channel<String>(Channel.UNLIMITED)
            val over = CompletableDeferred<Throwable?>()
            val conversation = engine.createConversation(ConversationConfig(
                samplerConfig = SamplerConfig(topK = 1, topP = 1.0, temperature = 0.0), maxOutputToken = mostTokens))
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
                    if (first == 0L) first = SystemClock.elapsedRealtime() - started
                    letters += piece.length
                    if (!onText(piece)) return@withContext true
                }
                val error = over.await()
                DiagnosticHub.record("PHONE_MODEL_ANSWER", mapOf("backend" to backend, "firstMs" to first, "letters" to letters,
                    "durationMs" to SystemClock.elapsedRealtime() - started, "error" to error?.javaClass?.simpleName))
                error == null
            } finally {
                talking = null
                // A conversation still at work must have stopped before it is closed.
                withContext(NonCancellable) {
                    if (!over.isCompleted) {
                        runCatching { conversation.cancelProcess() }
                        withTimeoutOrNull(STOP_MS) { over.await() }
                    }
                    runCatching { conversation.close() }
                }
                kotlin.coroutines.coroutineContext.ensureActive()
            }
        }
    }

    private fun open(): Engine? {
        engine?.let { return it }
        val file = model.file ?: return null
        val died = kept.getBoolean(TRYING, false)
        if (died) {
            kept.edit().putBoolean(NO_GRAPHICS, true).remove(TRYING).apply()
            DiagnosticHub.record("PHONE_MODEL_GRAPHICS_GIVEN_UP")
        }
        if (!kept.getBoolean(NO_GRAPHICS, false)) {
            kept.edit().putBoolean(TRYING, true).commit()
            val opened = start(file, graphics = true)
            kept.edit().remove(TRYING).commit()
            if (opened != null) return opened
        }
        return start(file, graphics = false)
    }

    private fun start(file: File, graphics: Boolean): Engine? {
        val started = SystemClock.elapsedRealtime()
        val cores = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
        val made = runCatching {
            val on = if (graphics) Backend.GPU() else Backend.CPU(cores)
            Engine(EngineConfig(file.path, backend = on, visionBackend = if (graphics) Backend.GPU() else Backend.CPU(cores), audioBackend = Backend.CPU(cores),
                maxNumTokens = MOST_TOKENS, cacheDir = File(context.noBackupFilesDir, "phone-vision").apply { mkdirs() }.path)).also { it.initialize() }
        }
        DiagnosticHub.record("PHONE_MODEL_OPENED", mapOf("graphics" to graphics, "opened" to made.isSuccess,
            "durationMs" to SystemClock.elapsedRealtime() - started, "error" to made.exceptionOrNull()?.toString()?.take(200)))
        return made.getOrNull()?.also { engine = it; backend = if (graphics) "gpu" else "cpu" }
    }

    /** Gives the memory back; the next question opens it again. */
    override fun release() {
        runCatching { talking?.cancelProcess() }
        scope.launch { lane.withLock { runCatching { engine?.close() }; engine = null } }
    }

    private companion object {
        const val TRYING = "trying_graphics"
        const val NO_GRAPHICS = "no_graphics"
        const val MOST_TOKENS = 2_048
        const val STOP_MS = 2_000L
    }
}
