package com.abdullah.visionbridge.data.phone

import android.os.SystemClock
import com.abdullah.visionbridge.data.speech.BilingualTtsEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** What the queue below needs of a speech engine. */
internal interface Mouth {
    /** Ends whatever is being said, and is ready for more when it returns. */
    suspend fun silence()
    suspend fun speak(number: Int, text: String)
    fun onSpoken(spoken: (number: Int) -> Unit)
}

/**
 * The phone's own voice for everything said without the network: the app's notices, readings, descriptions and
 * answers go through this one queue, so that no two of them are ever heard at once.
 *
 * It hands the engine the sentence being said and the next one only, so that the rest can still be dropped. What the
 * app itself announces ([announce]) cuts in at once and is heard to its end: a press of the mode button says the new mode, and the
 * old mode, which ends a moment later, used to take the announcement with it.
 */
class TtsPhoneVoice internal constructor(private val mouth: Mouth, private val clock: () -> Long = SystemClock::elapsedRealtime) : PhoneVoice {
    constructor(tts: BilingualTtsEngine, rate: () -> Float) : this(Engine(tts, rate))

    private class Said(val text: String, val announcement: Boolean)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val waiting = ArrayDeque<Said>()
    private var feeding: Job? = null
    private var handed = 0
    private var done = 0
    /** The number of the announcement being said, or 0. */
    private var announcing = 0
    @Volatile private var pending = false
    @Volatile private var lastSaid = -10_000L

    init {
        mouth.onSpoken { number -> scope.launch {
            if (number <= done) return@launch
            done = number
            if (number >= announcing) announcing = 0
            lastSaid = clock()
        } }
    }

    override val speaking: Boolean
        get() = pending || synchronized(waiting) { waiting.isNotEmpty() } || handed > done || clock() - lastSaid < ECHO_MS

    override fun say(text: String) = add(Said(text, announcement = false))

    fun announce(text: String) {
        pending = true
        scope.launch {
            synchronized(waiting) { waiting.clear() }
            quiet()
            add(Said(text, announcement = true))
            pending = false
        }
    }

    private fun add(said: Said) {
        synchronized(waiting) { waiting.addLast(said) }
        scope.launch { if (feeding?.isActive != true) feeding = scope.launch { feed() } }
    }

    private suspend fun feed() {
        while (true) {
            while (handed - done >= 2) delay(40)
            val next = synchronized(waiting) { waiting.removeFirstOrNull() } ?: return
            handed++
            if (next.announcement) announcing = handed
            mouth.speak(handed, next.text)
        }
    }

    private suspend fun quiet() {
        feeding?.cancel(); feeding = null
        // Numbers go on counting, so that the end of something cut off is not taken for the end of what follows it.
        done = handed; announcing = 0
        mouth.silence()
    }

    override fun dropRest() { synchronized(waiting) { waiting.removeAll { !it.announcement } } }

    override fun hush() {
        dropRest()
        scope.launch { if (announcing == 0 && synchronized(waiting) { waiting.none { it.announcement } }) quiet() }
    }

    private class Engine(private val tts: BilingualTtsEngine, private val rate: () -> Float) : Mouth {
        private var reading = -1L
        override suspend fun silence() { reading = tts.beginReading(interruptPrevious = true); tts.finishReading(reading) }
        override suspend fun speak(number: Int, text: String) {
            if (reading < 0) reading = tts.beginReading(interruptPrevious = false)
            tts.speakReadingBlock(reading, number, text, rate())
            tts.finishReading(reading)
        }
        override fun onSpoken(spoken: (number: Int) -> Unit) = tts.onBlockDelivered { id, number, _ -> if (id == reading) spoken(number) }
    }

    private companion object {
        /** The room goes on sounding after the last word; the microphone would take it for a question. */
        const val ECHO_MS = 350L
    }
}
