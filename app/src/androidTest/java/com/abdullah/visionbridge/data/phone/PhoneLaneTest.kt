package com.abdullah.visionbridge.data.phone

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.abdullah.visionbridge.capture.SpokenNotices
import com.abdullah.visionbridge.data.paddleocr.TextBox
import com.abdullah.visionbridge.data.vision.TextGroundingGate
import com.abdullah.visionbridge.domain.model.AnalysisMode
import com.abdullah.visionbridge.domain.model.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Collections
import java.util.Random

/** What a blind user hears of the work on the phone: each line once, nothing made up, and quiet when asked for. */
@RunWith(AndroidJUnit4::class)
class PhoneLaneTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @After fun over() = scope.cancel()

    private class Reader : SmallReader {
        @Volatile var spots = emptyList<TextBox>()
        @Volatile var lines = emptyList<TextGroundingGate.OpticalLine>()
        @Volatile var unreadable = 0
        @Volatile var reads = 0
        override suspend fun locate(picture: Bitmap) = spots
        override suspend fun legibility(picture: Bitmap, spots: List<TextBox>) = .95f
        override suspend fun read(picture: Bitmap): TextGroundingGate.Evidence { reads++; return TextGroundingGate.Evidence("", .9f, lines.size, lines, unreadable) }
        fun sees(vararg text: String, sure: Float = .99f) {
            lines = text.map { TextGroundingGate.OpticalLine(it, sure, 40) }
            spots = text.indices.map { TextBox(200, 150 + it * 70, 900, 200 + it * 70, .9f) }
        }
    }

    private class Model(override var available: Boolean = true) : SeeingModel {
        @Volatile var answer = ""; @Volatile var asked = 0; @Volatile var pace = 0L
        val prompts = Collections.synchronizedList(ArrayList<String>()); val shown = Collections.synchronizedList(ArrayList<SeeingModel.Shown>())
        override val ready get() = available
        override suspend fun prepare() = available
        override suspend fun ask(shown: List<SeeingModel.Shown>, prompt: String, mostTokens: Int, onText: suspend (String) -> Boolean): Boolean {
            asked++; prompts += prompt; this.shown += shown
            for (piece in (if (shown.any { it is SeeingModel.Sound }) question else answer).chunked(7)) { delay(pace); if (!onText(piece)) break }
            return true
        }
        @Volatile var question = ""
        override fun release() = Unit
    }

    private class Voice : PhoneVoice {
        val said: MutableList<String> = Collections.synchronizedList(ArrayList()); @Volatile var hushed = 0; @Volatile override var speaking = false
        override fun say(text: String) { said += text.lines() }
        override fun dropRest() = Unit
        override fun hush() { hushed++ }
    }

    private val reader = Reader(); private val model = Model(); private val voice = Voice()
    private fun lane() = PhoneLane(scope, reader, model, voice, { _, _ -> })
    private val reading = AppSettings(mode = AnalysisMode.TEXT_READING, onPhone = true)
    private val describing = reading.copy(mode = AnalysisMode.SCENE_DESCRIPTION)

    /** A page with enough on it to be known again. */
    private fun page(seed: Int): Bitmap = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888).apply {
        val canvas = Canvas(this); canvas.drawColor(Color.rgb(225, 228, 220)); val r = Random(seed.toLong()); val ink = Paint()
        repeat(420) { ink.color = Color.rgb(r.nextInt(140), r.nextInt(140), r.nextInt(140)); val x = r.nextInt(1240).toFloat(); val y = r.nextInt(690).toFloat(); canvas.drawRect(x, y, x + 6 + r.nextInt(30), y + 4 + r.nextInt(18), ink) }
    }

    private fun PhoneLane.watch(view: Bitmap, ms: Long, settings: AppSettings = reading) {
        val end = SystemClock.elapsedRealtime() + ms
        while (SystemClock.elapsedRealtime() < end) { frame(view, SystemClock.elapsedRealtime(), settings, null); Thread.sleep(60) }
    }

    @Test fun aPageIsSaidOnceThoughItIsReadDifferentlyEachTime() {
        val lane = lane(); val view = page(1)
        reader.sees("Introduction to Chemistry", "المادة الكيميائية لها تركيب محدد")
        lane.watch(view, 2_500)
        reader.sees("lntroduction to Chemistry", "المادة الكيميائبة لها تركيب محدد")
        lane.watch(view, 3_500)
        assertEquals(listOf("Introduction to Chemistry", "المادة الكيميائية لها تركيب محدد"), voice.said.toList())
        assertEquals("the large model is not asked about what is certain", 0, model.asked)
    }

    @Test fun whatTheSmallReaderCannotReadTheModelReadsAndItsInventionsStayOut() {
        reader.sees("LITERS 77", sure = .99f)
        reader.lines += TextGroundingGate.OpticalLine("خلل تعرض غز الأوكسجين للشعة", .6f, 40)
        model.answer = "LITERS 77\nخلال تعرض غاز الأوكسجين للأشعة\nمجموعة رائعة من النباتات المنزلية الجميلة"
        lane().watch(page(2), 3_000)
        assertEquals(listOf("LITERS 77", "خلال تعرض غاز الأوكسجين للأشعة"), voice.said.toList())
    }

    @Test fun anotherPageEndsTheOldOneAndIsRead() {
        val lane = lane(); model.pace = 150
        reader.sees("الصفحة الأولى من الكتاب", "سطر ثان طويل", sure = .7f)
        model.answer = "الصفحة الأولى من الكتاب\nسطر ثان طويل\n" + "سطر ثان طويل جدا ".repeat(30)
        lane.watch(page(3), 1_500)
        reader.sees("فاتورة مطعم", "المجموع 45"); 
        lane.watch(page(4), 5_000)
        assertTrue("the old page is ended", voice.hushed > 0)
        assertEquals(listOf("فاتورة مطعم", "المجموع 45"), voice.said.takeLast(2))
    }

    @Test fun askedForQuietItStaysQuietUntilSomethingElseIsInView() {
        val lane = lane(); val view = page(5)
        reader.sees("عنوان الصفحة هنا"); lane.watch(view, 1_500)
        lane.hush(); voice.said.clear(); lane.watch(view, 3_000)
        assertTrue(voice.said.toString(), voice.said.isEmpty())
        reader.sees()
        lane.watch(Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }, 1_200)
        reader.sees("ورقة أخرى تماما"); lane.watch(page(6), 3_000)
        assertEquals(listOf("ورقة أخرى تماما"), voice.said.toList())
    }

    @Test fun nothingToReadIsSaidOnce() {
        lane().watch(Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }, 7_000)
        assertEquals(listOf(SpokenNotices.NO_TEXT), voice.said.toList())
    }

    @Test fun aViewIsDescribedOnceSentenceBySentenceAndAgainWhenItChanges() {
        val lane = lane(); val first = page(7)
        reader.sees("MEMO", "PARIS"); model.answer = "أمامك علبة عطر زرقاء. على يمينك سلة برتقالية."
        lane.watch(first, 3_000, describing)
        assertEquals(listOf("أمامك علبة عطر زرقاء.", "على يمينك سلة برتقالية."), voice.said.toList())
        assertTrue("the exact print goes with the question", "MEMO" in model.prompts.last())
        model.answer = "أمامك باب مفتوح."
        lane.watch(Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(40, 60, 90)) }, 2_500, describing)
        assertEquals("أمامك باب مفتوح.", voice.said.last()); assertEquals(3, voice.said.size)
    }

    @Test fun withoutTheModelReadingWorksAndDescribingSaysWhatIsMissing() {
        model.available = false; val lane = lane()
        reader.sees("سطر واضح", "سطر آخر واضح"); lane.watch(page(8), 2_000)
        assertEquals(listOf("سطر واضح", "سطر آخر واضح"), voice.said.toList())
        voice.said.clear(); lane.watch(page(8), 3_000, describing)
        assertEquals(listOf(PhoneLane.MODEL_NEEDED), voice.said.toList()); assertEquals(0, model.asked)
    }

    private class Heard : Ear {
        private var hear: ((ByteArray) -> Unit)? = null
        override fun open(heard: (ByteArray) -> Unit): Boolean { hear = heard; return true }
        override fun close() { hear = null }
        val open get() = hear != null
        private fun sound(loud: Boolean) = ByteArray(1_280) { i -> if (i % 2 == 1 && loud) (if (i / 40 % 2 == 0) 12 else -12).toByte() else 0 }
        fun hears(loud: Boolean, chunks: Int) = repeat(chunks) { hear?.invoke(sound(loud)); Thread.sleep(40) }
    }

    private fun companion(ear: Heard) = PhoneCompanion(reader, model, voice, null, {}, ear = ear).apply { start(); while (!ear.open) Thread.sleep(10); frame(page(9), SystemClock.elapsedRealtime()) }
    private fun Heard.question() { hears(false, 5); hears(true, 25); hears(false, 75) }

    @Test fun aSpokenQuestionIsAnsweredFromThePictureAndItsPrint() {
        val ear = Heard()
        reader.sees("LITERS 213", "LITERS 77"); model.question = "كم سعة الثلاجة باللتر؟"; model.answer = "الأرقام الظاهرة 213 و77 لتر."
        val companion = companion(ear)
        ear.question()
        assertEquals(listOf("الأرقام الظاهرة 213 و77 لتر."), voice.said.toList())
        assertTrue("LITERS 213" in model.prompts.last() && "كم سعة الثلاجة" in model.prompts.last())
        // While it speaks it does not listen to itself, and with the microphone closed not at all.
        voice.speaking = true; val asked = model.asked; ear.question(); assertEquals(asked, model.asked); voice.speaking = false
        assertTrue(companion.toggleMicrophone()); ear.question(); assertEquals(asked, model.asked)
        companion.close()
    }

    @Test fun anAnswerGivesNoFigureThatIsNotThereAndNeverTellsTheUserToWalk() {
        val ear = Heard(); reader.sees("LITERS 213"); model.question = "كم السعة؟"; model.answer = "السعة 218 لتر."
        val companion = companion(ear); ear.question()
        assertEquals(listOf("السعة ${PageWitness.UNCLEAR} لتر."), voice.said.toList())
        voice.said.clear(); model.question = "أقدر أمشي؟"; model.answer = "نعم، تقدر تمشي الآن."
        companion.frame(page(9), SystemClock.elapsedRealtime()); ear.question()
        assertEquals(listOf(PhoneCompanion.NOT_MINE_TO_SAY), voice.said.toList())
        companion.close()
    }

    @Test fun theQuestionIsAnsweredFromWhatWasInViewWhenItWasAsked() {
        val ear = Heard(); reader.sees("أ"); model.question = "وش هذا؟"; model.answer = "علبة."; model.pace = 250
        val companion = companion(ear)
        ear.hears(false, 5); ear.hears(true, 25); ear.hears(false, 38)
        // He looks away while the question is being written down.
        val other = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        repeat(10) { companion.frame(other, SystemClock.elapsedRealtime()); ear.hears(false, 2) }
        Thread.sleep(3_000)
        val shown = model.shown.filterIsInstance<SeeingModel.Picture>().last().bytes.let { android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size) }
        assertNotEquals("not the red one", Color.RED, shown.getPixel(640, 360)); assertTrue(Color.green(shown.getPixel(5, 5)) > 100)
        companion.close()
    }
}
