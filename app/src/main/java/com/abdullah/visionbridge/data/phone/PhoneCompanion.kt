package com.abdullah.visionbridge.data.phone

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import com.abdullah.visionbridge.capture.ClearView
import com.abdullah.visionbridge.companion.CompanionSession
import com.abdullah.visionbridge.companion.VoiceGate
import com.abdullah.visionbridge.data.diagnostics.DiagnosticHub
import com.abdullah.visionbridge.data.gemini.PrintLook
import com.abdullah.visionbridge.data.vision.TextGroundingGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Gives 40 ms of 16 kHz speech at a time until it is closed. */
internal interface Ear {
    fun open(heard: (ByteArray) -> Unit): Boolean
    fun close()
}

/**
 * The companion with nothing leaving the phone: a spoken question, answered from what the camera shows.
 *
 * The question is written down first and asked together with the picture and the print the small reader is sure of.
 * Asked from the sound and the picture alone the model went by the sound of the question: of a bottle it could
 * not read it said "shampoo" because shampoo had been asked about. It listens while it is silent, and not while it speaks: the
 * phone would hear itself. It speaks only when it is asked.
 */
internal class PhoneCompanion(
    private val reader: SmallReader,
    private val model: SeeingModel,
    private val voice: PhoneVoice,
    private val views: ClearView?,
    private val status: (String) -> Unit,
    private val thinking: () -> Unit = {},
    private val ready: () -> Unit = {},
    private val ear: Ear = PhoneEar(),
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val encode: (Bitmap) -> ByteArray = PhoneLane::jpeg,
) : CompanionSession {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val gate = VoiceGate()
    private val question = ByteArrayOutputStream()
    private var latest: Bitmap? = null
    private var latestAt = 0L
    private var work: Job? = null
    @Volatile private var muted = false
    private val talk = ArrayDeque<Pair<String, String>>()

    override fun start() {
        status(OPENING)
        scope.launch {
            if (!model.available) { voice.say(PhoneLane.MODEL_NEEDED); return@launch }
            if (!model.ready) { voice.say(PhoneLane.PREPARING); model.prepare() }
            if (!ear.open(::heard)) { voice.say(NO_MICROPHONE); status(NO_MICROPHONE); return@launch }
            status(LISTENING)
            ready()
        }
    }

    override fun frame(bitmap: Bitmap, captured: Long) {
        val copy = bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return
        synchronized(this) { latest?.recycle(); latest = copy; latestAt = captured }
    }

    private fun heard(sound: ByteArray) {
        // Its own voice, and a question asked while the last one is being answered, are not questions.
        if (muted || voice.speaking || work?.isActive == true) {
            synchronized(question) { gate.end(); question.reset() }
            return
        }
        val whole = synchronized(question) {
            var ended = false
            for (out in gate.offer(sound, clock(), PAUSE_MS)) { val part = out.sound; if (part == null) ended = true else question.write(part) }
            if (question.size() >= LONGEST_BYTES) { gate.end(); ended = true }
            if (!ended) return
            question.toByteArray().also { question.reset() }
        }
        if (whole.size >= SHORTEST_BYTES) work = scope.launch { answer(whole) }
    }

    private suspend fun answer(sound: ByteArray) {
        val started = clock()
        try {
            thinking()
            val words = StringBuilder()
            model.ask(listOf(SeeingModel.Sound(wav(sound))), LISTEN, 120) { words.append(it); true }
            val asked = words.toString().trim()
            if (TextGroundingGate.literalTokens(asked).size < 2 || HUSH.any { PageWitness.alike(it, asked) > .8 }) {
                DiagnosticHub.record("PHONE_COMPANION_NOT_A_QUESTION", mapOf("text" to kept(asked)))
                return
            }
            val picture = synchronized(this) { latest?.copy(Bitmap.Config.ARGB_8888, false) }
            if (picture == null) { voice.say(NO_PICTURE); return }
            val said = StringBuilder(); val sentences = Sentences { voice.say(it); said.append(it).append(' ') }
            try {
                val spots = PrintLook.withoutSigns(picture, reader.locate(picture).orEmpty())
                val best = if (spots.isEmpty()) null else PrintLook(reader::locate, reader::legibility, clock).at(picture, latestAt, spots, views, 400)
                try {
                    val view = best?.picture ?: picture
                    val print = if (spots.isEmpty()) emptyList() else TextGroundingGate.liveReading(reader.read(view)).lines().filter(String::isNotBlank).take(30)
                    model.ask(listOf(SeeingModel.Picture(encode(view))), ask(asked, print, talk.toList()), 180) { piece ->
                        sentences.add(piece)
                        true
                    }
                    sentences.end()
                } finally { best?.picture?.takeIf { it !== picture }?.recycle() }
            } finally { picture.recycle() }
            if (said.isEmpty()) voice.say(NO_ANSWER) else { talk.addLast(asked to said.toString().trim()); while (talk.size > 3) talk.removeFirst() }
            DiagnosticHub.record("PHONE_COMPANION_ANSWER", mapOf("question" to kept(asked), "answer" to kept(said.toString()), "durationMs" to clock() - started))
        } catch (gone: CancellationException) { throw gone } catch (error: Exception) {
            DiagnosticHub.failure("PHONE_COMPANION", error)
            voice.say(NO_ANSWER)
        }
    }

    /** What was said between the two goes into a diagnostic bundle only in the field test the user switched on. */
    private fun kept(text: String): Any = if (com.abdullah.visionbridge.data.diagnostics.DiagnosticProfile.comprehensive) text else text.length

    override fun toggleMicrophone(): Boolean {
        voice.hush(); work?.cancel()
        muted = !muted
        return muted
    }

    override fun obscuredView() = Unit
    override fun noImage() { synchronized(this) { latest?.recycle(); latest = null } }
    override fun modelsChanged() = Unit

    override fun close() {
        ear.close(); scope.cancel(); voice.hush(); noImage()
    }

    companion object {
        const val OPENING = "يجهز الرفيق المحلي."
        const val LISTENING = "الرفيق المحلي يسمعك. اسأل عما أمامك."
        const val NO_MICROPHONE = "تعذر فتح الميكروفون."
        const val NO_PICTURE = "لا تصلني صورة الآن."
        const val NO_ANSWER = "لم أستطع الإجابة. اسأل مرة أخرى."
        private const val PAUSE_MS = 900
        /** 16 kHz, two bytes: 0.5 s, for a knock is no question, and 20 s. */
        private const val SHORTEST_BYTES = 16_000
        private const val LONGEST_BYTES = 640_000
        private val HUSH = listOf("خلاص", "اسكت", "توقف", "تمام شكرا", "شكرا")

        internal const val LISTEN = "Transcribe the following speech segment in Arabic into Arabic text. The speaker is a blind person from Saudi Arabia asking about what is in front of them. Only output the transcription, with no newlines. When transcribing numbers, write the digits."

        internal fun ask(question: String, print: List<String>, before: List<Pair<String, String>>): String = buildString {
            append("أنت عينا شخص كفيف. الصورة هي ما أمامه الآن من نظارته.")
            if (print.isNotEmpty()) append("\nكتابة قرأها قارئ دقيق من الصورة نفسها:\n").append(print.joinToString("\n"))
            if (before.isNotEmpty()) append("\nما دار بينكما قبل قليل:\n").append(before.joinToString("\n") { "هو: ${it.first}\nأنت: ${it.second}" })
            append("\nسؤاله الآن كما سُمع، وقد تكون كلمة منه سُمعت خطأ فافهمها مما في الصورة: «").append(question).append("»")
            append("\nأجب بالعربية في جملة أو جملتين قصيرتين.")
            append("\n- أجب فقط بما تراه فعلًا في الصورة. لا تخمّن من شكل الشيء أو من صيغة السؤال.")
            append("\n- إذا كان في الصورة أكثر من رقم قد يكون الجواب فاذكرها كلها مع ما كُتب بجانب كل رقم، ولا تختر واحدًا.")
            append("\n- إذا كان الجواب يحتاج قراءة كلمة أو رقم لا تراه واضحًا فقل: لا أستطيع قراءته، قرّبه أو ثبّته.")
            append("\n- إذا لم يكن الشيء ظاهرًا فقل: لا أراه أمامك.")
            append("\n- لا تقل أبدًا إن الطريق آمن أو إن الدواء هو المطلوب إلا إذا قرأت اسمه.")
        }

        /** The sound with the header a WAV file begins with. */
        internal fun wav(sound: ByteArray): ByteArray = ByteBuffer.allocate(44 + sound.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + sound.size); put("WAVEfmt ".toByteArray()); putInt(16); putShort(1); putShort(1)
            putInt(16_000); putInt(32_000); putShort(2); putShort(16); put("data".toByteArray()); putInt(sound.size); put(sound)
        }.array()
    }
}

private class PhoneEar : Ear {
    @Volatile private var record: AudioRecord? = null

    @SuppressLint("MissingPermission")
    override fun open(heard: (ByteArray) -> Unit): Boolean {
        val least = AudioRecord.getMinBufferSize(16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val made = runCatching {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(least, CHUNK * 8))
                .also { check(it.state == AudioRecord.STATE_INITIALIZED); it.startRecording(); check(it.recordingState == AudioRecord.RECORDSTATE_RECORDING) }
        }.getOrElse { DiagnosticHub.failure("PHONE_EAR", it); return false }
        record = made
        Thread({
            while (record === made) {
                val chunk = ByteArray(CHUNK)
                val got = made.read(chunk, 0, CHUNK)
                if (got < 0) break
                if (got == CHUNK) heard(chunk)
            }
            runCatching { made.stop() }
            made.release()
        }, "phone-ear").start()
        return true
    }

    override fun close() { record = null }

    private companion object { const val CHUNK = 1_280 }
}
