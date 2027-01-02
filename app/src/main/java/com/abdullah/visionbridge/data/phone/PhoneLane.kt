package com.abdullah.visionbridge.data.phone

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import com.abdullah.visionbridge.capture.BitmapFrames
import com.abdullah.visionbridge.capture.ClearView
import com.abdullah.visionbridge.capture.SpokenNotices
import com.abdullah.visionbridge.capture.vision.Feature
import com.abdullah.visionbridge.capture.vision.SamePage
import com.abdullah.visionbridge.data.diagnostics.DiagnosticHub
import com.abdullah.visionbridge.data.gemini.CloudReading
import com.abdullah.visionbridge.data.gemini.LiveFrameEncoder
import com.abdullah.visionbridge.data.gemini.PageWatch
import com.abdullah.visionbridge.data.gemini.PrintLook
import com.abdullah.visionbridge.data.gemini.TextZoom
import com.abdullah.visionbridge.data.paddleocr.TextBox
import com.abdullah.visionbridge.data.vision.TextGroundingGate
import com.abdullah.visionbridge.domain.model.AnalysisMode
import com.abdullah.visionbridge.domain.model.AppSettings
import com.abdullah.visionbridge.domain.model.SceneDescriptionStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/** The small reader of print: where it is, and what it says, line by line in reading order. */
interface SmallReader {
    suspend fun locate(picture: Bitmap): List<TextBox>?
    suspend fun legibility(picture: Bitmap, spots: List<TextBox>): Float?
    suspend fun read(picture: Bitmap): TextGroundingGate.Evidence
}

/** The phone's own voice. What is said is heard in order; [hush] ends all of it. */
interface PhoneVoice {
    fun say(text: String)
    /** Lets the sentence in the air end and says nothing more of what was waiting. */
    fun dropRest()
    fun hush()
    val speaking: Boolean
}

/**
 * Reading and describing with nothing leaving the phone.
 *
 * Reading has two readers. The small one finds the print and reads it in a moment; the language model reads what
 * the small one cannot, and the small one is its witness ([PageWitness]). Without the model, which has to be
 * fetched once, the small one reads alone. A page is read once: each line is spoken when it is first read well
 * ([HeardPage]), what no picture had shown is read when it comes into view ([PageWatch]), and lines that could not
 * be read are tried again on clearer pictures. Before build 103 a page was spoken from its beginning again whenever
 * a letter of it was recognised differently, and not at all when one of its lines was bad.
 */
class PhoneLane internal constructor(
    private val scope: CoroutineScope,
    private val reader: SmallReader,
    private val model: SeeingModel,
    private val voice: PhoneVoice,
    private val show: (text: String, working: Boolean) -> Unit,
    private val heat: () -> Heat = { Heat.COOL },
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val encode: (Bitmap) -> ByteArray = ::jpeg,
) {
    private val heard = HeardPage()
    private val watch = PageWatch { LiveFrameEncoder().encode(it, AppSettings()) }
    private val look = PrintLook(reader::locate, reader::legibility, clock)
    private val busy = AtomicBoolean()
    private var work: Job? = null

    private var mode: AnalysisMode? = null
    private var looks = 0
    private var lookedAt = 0L
    private var complete = false
    private var advised = false
    private var toldCut = false
    private var elsewhere = 0
    private var emptySince = -1L
    private var saidEmpty = false
    private var still: FloatArray? = null
    @Volatile private var quiet = false

    private var describedView: FloatArray? = null
    private var describedPoints = emptyList<Feature>()
    private var described = emptyList<String>()
    private var describedAt = 0L
    /** Something of the view being described has been said, so that leaving it may end the rest. */
    @Volatile private var saidOfView = false

    /** Shows the lane a frame; the caller keeps [view]. */
    fun frame(view: Bitmap, seenAt: Long, settings: AppSettings, views: ClearView?) {
        if (settings.mode != mode) { stop(); mode = settings.mode }
        val now = clock()
        val due = if (settings.mode == AnalysisMode.TEXT_READING) now - lookedAt >= (if (looks == 0) 0 else if (elsewhere > 0) SURE_MS else if (complete) WATCH_MS else AGAIN_MS)
            else now - lookedAt >= DESCRIBE_LOOK_MS
        if (quiet) return leftWhileQuiet(view, now)
        if (!due) return
        if (!busy.compareAndSet(false, true)) return replacedMeanwhile(view, now, settings)
        lookedAt = now
        val copy = view.copy(Bitmap.Config.ARGB_8888, false) ?: run { busy.set(false); return }
        work = scope.launch {
            try {
                if (settings.mode == AnalysisMode.TEXT_READING) read(copy, seenAt, settings, views) else describe(copy, settings)
            } catch (gone: CancellationException) {
                throw gone
            } catch (error: Exception) {
                DiagnosticHub.failure("PHONE_LANE", error)
            } finally {
                copy.recycle()
                show("", false)
            }
        }.also { job -> job.invokeOnCompletion { lookedAt = clock(); busy.set(false) } }
    }

    private var checkedAt = 0L
    /** Counts the pages, so that what was found out about one is not held against the next. */
    @Volatile private var pages = 0
    private val checking = AtomicBoolean()

    /**
     * While a page is being read: has the user taken another one up? Another page ends the reading of this one; the
     * floor, a wall or a blurred moment does not, for what is being read still stands on the page.
     */
    private fun replacedMeanwhile(view: Bitmap, now: Long, settings: AppSettings) {
        if (now - checkedAt < CHECK_MS) return
        if (settings.mode != AnalysisMode.TEXT_READING) {
            checkedAt = now
            val before = describedView ?: return
            val sample = BitmapFrames.aspectPlane(view, 64).luma
            // Of a place the user has left the sentence in the air is ended, and the rest is not said.
            elsewhere = if (before.size == sample.size && moved(before, sample) > SOMETHING_ELSE) elsewhere + 1 else 0
            if (elsewhere >= 2 && saidOfView) { elsewhere = 0; work?.cancel(); voice.dropRest() }
            return
        }
        if (looks == 0 || !checking.compareAndSet(false, true)) return
        checkedAt = now
        val copy = view.copy(Bitmap.Config.ARGB_8888, false) ?: run { checking.set(false); return }
        val about = pages
        scope.launch {
            try {
                if (!another(copy, BitmapFrames.aspectPlane(copy, 64).luma)) { elsewhere = 0; return@launch }
                val spots = PrintLook.withoutSigns(copy, reader.locate(copy).orEmpty())
                if (TextZoom.printed(spots) < copy.width.toLong() * copy.height / 250 || about != pages || ++elsewhere < 2) return@launch
                DiagnosticHub.record("PHONE_PAGE_REPLACED")
                again(settings.interruptSpeechOnVisualChange)
            } finally { copy.recycle(); checking.set(false) }
        }
    }

    private var firstView: FloatArray? = null
    /**
     * Whether [view] shows another page. Two papers on the same plain table look alike to the eye that compares
     * points, and the second was never read; where that eye cannot tell, the print itself does.
     */
    private suspend fun another(view: Bitmap, sample: FloatArray): Boolean {
        val eye = watch.shows(view)
        val moved = firstView?.takeIf { it.size == sample.size }?.let { moved(it, sample) }
        val known = if (eye == SamePage.Answer.TOO_PLAIN && (moved ?: 0.0) >= STILL) heard.knows(TextGroundingGate.liveReading(reader.read(view)).lines()) else null
        DiagnosticHub.record("PHONE_PAGE_COMPARED", mapOf("points" to eye.name, "moved" to moved, "printKnown" to known))
        return eye == SamePage.Answer.OTHER || known == false
    }

    private var quietView: FloatArray? = null
    /** After the user asked for quiet the lane waits until something else is in view. */
    private fun leftWhileQuiet(view: Bitmap, now: Long) {
        if (now - checkedAt < CHECK_MS) return
        checkedAt = now
        val sample = BitmapFrames.aspectPlane(view, 64).luma
        val before = quietView
        if (before == null || before.size != sample.size) { quietView = sample; return }
        if (moved(before, sample) > SOMETHING_ELSE) again(false)
    }

    /** Starts over with whatever is in view now; [interrupt] also ends what is being said. */
    fun again(interrupt: Boolean) {
        work?.cancel()
        if (interrupt) voice.hush()
        forget()
        quiet = false; quietView = null
    }

    /** The user wants quiet. The view that is there now is not taken up again; the next one is. */
    fun hush() { work?.cancel(); voice.hush(); quiet = true; quietView = null }

    /** The mode or the session ends. */
    fun stop() { again(interrupt = true); describedView = null; describedPoints = emptyList(); described = emptyList() }

    private fun forget() {
        pages++
        heard.forget(); watch.forget()
        looks = 0; complete = false; advised = false; toldCut = false; elsewhere = 0; emptySince = -1; saidEmpty = false; still = null
    }

    // Reading

    private suspend fun read(frame: Bitmap, seenAt: Long, settings: AppSettings, views: ClearView?) {
        val sample = BitmapFrames.aspectPlane(frame, 64).luma
        // A page that has been read through is not looked at again until something moves.
        if (complete && still.let { it != null && it.size == sample.size && moved(it, sample) < STILL }) return
        val spots = PrintLook.withoutSigns(frame, reader.locate(frame) ?: return)
        if (spots.isEmpty()) return nothingThere(settings)
        emptySince = -1; saidEmpty = false
        if (looks > 0) {
            val missed = watch.missed(frame, spots)
            if (missed != null) {
                elsewhere = 0
                if (missed.isNotEmpty()) {
                    DiagnosticHub.record("PHONE_PAGE_MISSED", mapOf("pieces" to missed.size))
                    for (piece in missed.sortedBy { it.down }) {
                        val picture = android.graphics.BitmapFactory.decodeByteArray(piece.picture.bytes, 0, piece.picture.bytes.size) ?: continue
                        try { readPrint(picture, reader.locate(picture).orEmpty(), settings, missed = true) } finally { picture.recycle() }
                    }
                }
                if (complete) { still = sample; return }
            } else {
                if (another(frame, sample)) {
                    // Looked at once more before the old page is given up; until then nothing of it is read or ticked off.
                    if (++elsewhere < 2) return
                    DiagnosticHub.record("PHONE_PAGE_NEW")
                    if (settings.interruptSpeechOnVisualChange) voice.hush()
                    forget()
                } else { elsewhere = 0; if (complete) { still = sample; return } }
            }
        }
        val best = look.at(frame, seenAt, spots, views, if (looks == 0) WAIT_MS else 0)
        try {
            if (looks == 0) { watch.begin(best.picture, best.spots); firstView = sample }
            if (!model.available || model.ready || looks == 0 || heat() >= Heat.HOT) looks++
            val left = readPrint(best.picture, best.spots, settings, missed = false)
            complete = left == 0 || looks >= MOST_LOOKS && (model.ready || !model.available || heat() >= Heat.HOT)
            if (complete) still = sample
            if (!advised && (heard.isEmpty && looks >= 2 || complete && left > 0)) {
                advised = true
                // Who cannot see the paper cannot know that a line of it was left out.
                say(if (heard.isEmpty) PrintLook.advice(best.picture, best.spots, best.certainty) else SOME_UNREAD, settings)
            }
        } finally { if (best.picture !== frame) best.picture.recycle() }
    }

    private fun nothingThere(settings: AppSettings) {
        val now = clock()
        if (emptySince < 0) emptySince = now
        if (looks > 0) { if (now - emptySince > LEFT_MS) forget().also { emptySince = now; saidEmpty = true } }
        else if (!saidEmpty && now - emptySince > EMPTY_MS) { saidEmpty = true; say(SpokenNotices.NO_TEXT, settings) }
    }

    /** Reads the print of [picture] aloud, and says how many of its lines are still owed. */
    private suspend fun readPrint(picture: Bitmap, spots: List<TextBox>, settings: AppSettings, missed: Boolean): Int {
        val started = clock()
        val clean = withoutSigns(picture)
        try {
            val read = reader.read(clean)
            val small = read.copy(recognizedLines = PrintTable.rows(read.recognizedLines))
            // Names with their figures, put together by where they stand on the paper.
            val rows = (small.recognizedLines - read.recognizedLines.toSet()).map { it.text }
            val seen = small.recognizedLines.map { it.text }
            val sure = TextGroundingGate.liveReading(small).lines().filter(String::isNotBlank)
            val cut = if (missed) emptySet() else TextZoom.cutSides(spots, picture.width, picture.height)
            var first = 0L
            fun begun() {
                if (first == 0L) first = clock() - started
                if (!toldCut && cut.isNotEmpty()) { toldCut = true; say(CloudReading.cutSentence(cut), settings) }
            }
            fun speakOne(line: String) { if (heard.fresh(line)) { begun(); say(line, settings) } }
            // Lines that are ready together are said together: word by word, a name in three lines is not one.
            fun speak(lines: List<String>) {
                heard.pass()
                val fresh = lines.filter(heard::fresh)
                if (fresh.isEmpty()) return
                begun()
                val phrase = StringBuilder()
                for (line in fresh) {
                    if (phrase.length + line.length > PHRASE) { say(phrase.toString(), settings); phrase.clear() }
                    if (phrase.isNotEmpty()) phrase.append('\n')
                    phrase.append(line)
                }
                say(phrase.toString(), settings)
            }
            var kept = 0; var trust = 0.0; val said = ArrayList<String>()
            // The first pages of a session are read while the model is still being loaded: by the small reader, and then again.
            val cool = heat() < Heat.HOT
            val strong = model.ready && cool
            if (model.available && !model.ready && cool) scope.launch { model.prepare() }
            // What the small reader is certain of is not kept waiting for the large one; certain of every line, it is not asked.
            fun certain(line: TextGroundingGate.OpticalLine) = line.confidence >= (if (line.text.any(Char::isDigit)) CERTAIN_FIGURE else CERTAIN)
            val certain = small.unreadableLines == 0 && seen.isNotEmpty() && small.recognizedLines.all(::certain)
            // Certain of everything, or with nobody else to ask, it is told as it was read: what it was not sure of is left out.
            val list = if (rows.isEmpty() || certain || !strong) null else
                ListTelling(small.recognizedLines.map { ListTelling.Row(it.text, certain(it) && it.text in sure, it.text in sure) }, ::speak)
            if (list != null) list.begin()
            else if (certain || !strong) speak(sure)
            else speak(small.recognizedLines.takeWhile { certain(it) && it.text in sure }.map { it.text })
            if (strong && !certain && spots.isNotEmpty()) {
                for (part in parts(spots, picture.width, picture.height)) {
                    val cutOut = enlarged(clean, part)
                    val bytes = try { encode(cutOut) } finally { cutOut.recycle() }
                    // Only what the small reader saw in this part is a witness to what is read in it.
                    val hearing = PageWitness.Hearing(small.recognizedLines.filter { line -> line.place.let { it == null || it.pictureX in part.left..part.right && it.pictureY in part.top..part.bottom } }.map { it.text })
                    var line = StringBuilder()
                    heard.pass()
                    fun take(text: String) {
                        val line = hearing.line(text) ?: return
                        said += line
                        if (list != null) list.heard(line, text) else speakOne(line)
                    }
                    val answered = model.ask(listOf(SeeingModel.Picture(bytes)), READ, MOST_TOKENS) { piece ->
                        for (c in piece) if (c == '\n') { take(line.toString()); line = StringBuilder() } else line.append(c)
                        !hearing.looping
                    }
                    // The last line of an answer that broke off is half a line.
                    if (answered && !hearing.looping) take(line.toString())
                    kept += hearing.kept
                    trust = hearing.trust
                }
            }
            // What the small reader is sure of and the model passed over.
            if (list != null) { list.end(); kept += list.left }
            // What the small reader is sure of and the model passed over.
            else if (!certain) { val told = said.map(PageWitness::flat); speak(sure.filter { PageWitness.support(PageWitness.flat(it), told) < .5 }) }
            val owed = if (certain) 0 else if (strong) kept else if (model.available && cool) maxOf(1, seen.size) else seen.size - sure.size + small.unreadableLines
            DiagnosticHub.record("PHONE_PAGE_READ", mapOf("model" to strong, "missedPart" to missed, "look" to looks, "smallLines" to seen.size,
                "smallSure" to sure.size, "said" to said.size, "owed" to owed, "trust" to trust, "certain" to certain, "firstMs" to first, "durationMs" to clock() - started))
            return owed
        } finally { clean.recycle() }
    }

    // Describing

    private suspend fun describe(frame: Bitmap, settings: AppSettings) {
        if (!model.available) {
            if (!advised) { advised = true; say(MODEL_NEEDED, settings) }
            return
        }
        if (heat() >= Heat.HOT) {
            if (!advised) { advised = true; say(TOO_WARM, settings) }
            return
        }
        if (!model.ready) { if (!advised) { advised = true; say(PREPARING, settings) }; model.prepare() }
        val sample = BitmapFrames.aspectPlane(frame, 64).luma
        val before = describedView
        if (before != null && before.size == sample.size) {
            val moved = moved(before, sample)
            // Said of a place the user has left, the rest of a description misleads.
            if (voice.speaking) { if (moved > SOMETHING_ELSE) voice.dropRest(); return }
            if (moved < SCENE_STILL || heat() == Heat.WARM && clock() - describedAt < WARM_PAUSE_MS) return
            // The same place from a step aside is not a new one.
            if (clock() - describedAt < SAME_PLACE_MS && SamePage().apply { begin(describedPoints) }.compare(points(frame)) == SamePage.Answer.SAME) return
        }
        val small = runCatching { reader.read(frame) }.getOrNull()
        val print = small?.let(TextGroundingGate::liveReading).orEmpty().lines().filter(String::isNotBlank).take(12)
        saidOfView = false; describedView = sample; describedPoints = points(frame); describedAt = clock()
        val sentences = ArrayList<String>()
        val figures = small?.recognizedLines.orEmpty().flatMap { PageWitness.figures(it.text) }.toSet()
        val most = if (settings.sceneDescriptionStyle == SceneDescriptionStyle.BRIEF || heat() == Heat.WARM) 2 else 5
        val spoken = Sentences { whole ->
            val text = Guard.spoken(whole, figures) ?: return@Sentences
            if (sentences.size >= most) return@Sentences
            sentences += text
            if (described.none { PageWitness.alike(it, text) >= SAME_SENTENCE }) { say(text, settings); saidOfView = true }
        }
        model.ask(listOf(SeeingModel.Picture(encode(shrunk(frame)))), describeWith(settings.sceneDescriptionStyle, print), DESCRIBE_TOKENS) { piece ->
            spoken.add(piece)
            // Enough was said; the rest would only keep the phone warm.
            sentences.size < most
        }
        spoken.end()
        if (sentences.isNotEmpty()) described = sentences
    }

    private fun say(text: String, settings: AppSettings) {
        if (text.isBlank()) return
        show(text, true)
        if (settings.speechEnabled) voice.say(text)
    }

    private fun points(picture: Bitmap) = SamePage.points(BitmapFrames.aspectPlane(picture, SamePage.WIDTH))

    private fun moved(a: FloatArray, b: FloatArray): Double = a.indices.count { abs(a[it] - b[it]) > 14 }.toDouble() / a.size

    /** A copy without the marks the glasses draw into its corners, which would be read as print. */
    private suspend fun withoutSigns(picture: Bitmap): Bitmap {
        val copy = picture.copy(Bitmap.Config.ARGB_8888, true)
        val all = reader.locate(picture).orEmpty()
        val signs = all - PrintLook.withoutSigns(picture, all).toSet()
        if (signs.isNotEmpty()) {
            val black = Paint().apply { color = android.graphics.Color.BLACK }
            val canvas = Canvas(copy)
            signs.forEach { canvas.drawRect(it.left - 4f, it.top - 4f, it.right + 4f, it.bottom + 4f, black) }
        }
        return copy
    }

    companion object {
        /** Read through or not, how often a page is looked at again. */
        private const val WATCH_MS = 1_200L
        private const val AGAIN_MS = 1_500L
        private const val SURE_MS = 350L
        private const val DESCRIBE_LOOK_MS = 700L
        private const val WAIT_MS = 600L
        private const val PHRASE = 90
        /** On pictures with known print not one word was lost by leaving the model out when every line was read this surely. */
        private const val CERTAIN = .93f
        /** Of figures read at .93 eight of a hundred were wrong in blurred video, at .96 one. */
        private const val CERTAIN_FIGURE = .96f
        private const val MOST_LOOKS = 4
        private const val EMPTY_MS = 2_500L
        private const val LEFT_MS = 2_500L
        private const val STILL = .05
        private const val SCENE_STILL = .22
        private const val SOMETHING_ELSE = .5
        private const val CHECK_MS = 900L
        private const val SAME_PLACE_MS = 20_000L
        private const val SAME_SENTENCE = .7
        private const val MOST_TOKENS = 700
        private const val DESCRIBE_TOKENS = 220
        private const val JPEG_QUALITY = 92
        /** What the model looks at a picture with; more is averaged away. */
        private const val SEEN_PIXELS = 620_000.0
        /** The height a line of print needs, as the model sees it. */
        private const val READABLE = 26.0

        private const val WARM_PAUSE_MS = 15_000L
        const val TOO_WARM = "الهاتف ساخن. أوقفت الوصف حتى يبرد، والقراءة تعمل."
        const val SOME_UNREAD = "بعض الأسطر غير واضحة ولم أقرأها."
        const val PREPARING = "أجهّز النموذج المحلي، لحظات."
        const val MODEL_NEEDED = "الوصف بدون إنترنت يحتاج تنزيل النموذج مرة واحدة من الإعدادات."

        internal const val READ = "Read all the text in this image exactly as printed, line by line, from top to bottom, in its own language (Arabic or English). " +
            "Output only the text. Skip anything you cannot read clearly; never guess. If there is no text, output: NO_TEXT"

        internal fun describeWith(style: SceneDescriptionStyle, print: List<String>): String = buildString {
            append("أنت عينا شخص كفيف. الصورة هي ما أمامه الآن من نظارته.")
            if (print.isNotEmpty()) append("\nكتابة قرأها قارئ دقيق من الصورة نفسها:\n").append(print.joinToString("\n"))
            append("\nصف له بالعربية ")
            append(if (style == SceneDescriptionStyle.BRIEF) "في جملة أو جملتين قصيرتين أهم ما أمامه." else "في ثلاث إلى خمس جمل قصيرة ما أمامه.")
            append("\n- ابدأ بما قد يعيقه أو يؤذيه إن كان ظاهرًا، ثم أهم شيء، ثم ما حوله، مع مكانه: يمينك، يسارك، أمامك.")
            append("\n- اذكر فقط ما تراه فعلًا. لا تخمّن، ولا تقل إن الطريق آمن أو إنه لا توجد عوائق.")
            append("\n- ما يظهر في أسفل المشهد من رجلين أو قدمين أو يدين هو غالبًا جسمه هو، فقل: رجلاك، يدك.")
            append("\n- لا تذكر الصورة ولا النظارة ولا جودة التصوير، وابدأ بالوصف مباشرة.")
        }

        /**
         * The parts of a picture shown to the model one after another, each as large as it can look at.
         *
         * Shown whole, closely printed lines were a blur to it, and it said one sentence 150 times; the same
         * bottle in three parts was read. Large print goes in one piece: what surrounds it helps.
         */
        internal fun parts(spots: List<TextBox>, width: Int, height: Int): List<TextZoom.Part> {
            val whole = TextZoom.whole(spots, width, height) ?: return emptyList()
            val line = spots.map { minOf(it.height, it.width) }.sorted()[spots.size / 4].coerceAtLeast(6)
            fun seen(area: Double) = minOf(MOST_ENLARGED, kotlin.math.sqrt(SEEN_PIXELS / area))
            val full = TextZoom.Part(0, 0, width, height)
            if (line * seen(width.toDouble() * height) >= READABLE) return listOf(full)
            var count = 1
            while (count < TextZoom.MAX_PARTS && line * seen(whole.area.toDouble() / count) < READABLE) count++
            if (count == 1) return listOf(if (seen(whole.area.toDouble()) > seen(width.toDouble() * height) * 1.15) whole else full)
            val step = whole.height / count + 1; val overlap = line * 2
            return List(count) { i -> TextZoom.Part(whole.left, (whole.top + i * step - if (i > 0) overlap else 0).coerceAtLeast(0), whole.right, (whole.top + (i + 1) * step).coerceAtMost(whole.bottom)) }
        }
        private const val MOST_ENLARGED = 1.6

        private fun enlarged(picture: Bitmap, part: TextZoom.Part): Bitmap {
            val cut = Bitmap.createBitmap(picture, part.left, part.top, part.width, part.height)
            val by = kotlin.math.sqrt(SEEN_PIXELS / part.area).coerceAtMost(MOST_ENLARGED)
            if (by < 1.05) return if (cut === picture) picture.copy(Bitmap.Config.ARGB_8888, false) else cut
            return Bitmap.createScaledBitmap(cut, (part.width * by).toInt().coerceAtLeast(32), (part.height * by).toInt().coerceAtLeast(32), true)
                .also { if (cut !== picture && cut !== it) cut.recycle() }
        }

        /** The model averages anything larger away; a smaller picture is made ready sooner. */
        private fun shrunk(picture: Bitmap): Bitmap {
            val by = kotlin.math.sqrt(SEEN_PIXELS * 1.3 / (picture.width.toDouble() * picture.height))
            return if (by >= 1) picture else Bitmap.createScaledBitmap(picture, (picture.width * by).toInt(), (picture.height * by).toInt(), true)
        }

        internal fun jpeg(picture: Bitmap): ByteArray =
            java.io.ByteArrayOutputStream().also { picture.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }.toByteArray()
    }
}
