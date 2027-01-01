package com.abdullah.visionbridge.data.gemini

import com.abdullah.visionbridge.capture.SpokenNotices
import com.abdullah.visionbridge.capture.vision.DisplacedCapture
import com.abdullah.visionbridge.capture.vision.EsightShareLayout
import com.abdullah.visionbridge.capture.vision.ImagePlane
import com.abdullah.visionbridge.data.paddleocr.TextBox
import com.abdullah.visionbridge.data.speech.PlaybackPace
import org.junit.Assert.*
import org.junit.Test

/** What the build-98 field test found, as rules. The pictures here are drawn, not the user's. */
class FieldNinetyEightTest {
    private fun plane(w: Int, h: Int, color: (Float, Float) -> Int) = ImagePlane.fromArgb(w, h, IntArray(w * h) { i -> color((i % w + .5f) / w, (i / w + .5f) / h) })
    private val lit = 0xff5a7868.toInt()
    private val black = 0xff000000.toInt()
    private val yellow = 0xffffe80a.toInt()

    @Test fun `a picture drawn for the old orientation is recognised`() {
        val r = requireNotNull(DisplacedCapture.expected(2712, 1220))
        assertEquals(1081f / 1220, r.top, .01f); assertEquals(1220f / 2712, r.right, .01f)
        val stale = plane(160, 72) { x, y -> if (x < r.right && y > r.top) lit else black }
        assertTrue(DisplacedCapture.detect(stale, 2712, 1220))
        val whole = plane(160, 72) { x, _ -> if (x < .76f) lit else black }
        assertFalse(DisplacedCapture.detect(whole, 2712, 1220))
        assertFalse("a dark room is not displaced", DisplacedCapture.detect(plane(160, 72) { _, _ -> black }, 2712, 1220))
    }

    @Test fun `yellow menu cards are not the glasses' controls`() {
        val menu = plane(143, 320) { x, y -> if (y in .43f.. .57f && x > .52f && x < .95f) yellow else if (y in .2f.. .3f) 0xffffffff.toInt() else 0xff1e1e1e.toInt() }
        assertNull(EsightShareLayout.detect(menu, 1220, 2712))
    }

    @Test fun `a long answer is not played faster than it arrives`() {
        // 1.4 s in hand, then one second of sound a second, as measured.
        fun silence(governed: Boolean): Int {
            val pace = PlaybackPace().apply { restart(1.1f) }
            var hand = 1_400.0; var speed = 1.1f; var dry = 0
            for (t in 0 until 45_000 step 10) {
                hand += 10
                if (governed && t % 150 == 0) speed = pace.next(1.1f, hand.toLong(), false)
                if (hand >= 10 * speed) hand -= 10 * speed else dry += 10
            }
            return dry
        }
        assertTrue(silence(false) > 2_000)
        assertEquals(0, silence(true))
        val pace = PlaybackPace().apply { restart(1.1f) }
        repeat(20) { pace.next(1.1f, 200, false) }
        repeat(20) { pace.next(1.1f, 200, true) }
        assertEquals("the end of an answer is at the chosen speed", 1.1f, pace.next(1.1f, 50, true), .001f)
        assertEquals(.8f, PlaybackPace().apply { restart(.8f) }.next(.8f, 10, false), .001f)
    }

    @Test fun `pictures of a page are kept in order and spread over the way`() {
        val f = PageFollower(); fun sample(v: Float) = FloatArray(60) { v }
        f.begin(sample(0f), 0)
        assertFalse("too soon", f.offer(sample(99f), 1_000) { byteArrayOf(0) })
        assertFalse("the same view", f.offer(sample(3f), 3_000) { byteArrayOf(0) })
        for (i in 1..6) assertTrue(f.offer(sample(i * 30f), i * 3_000L) { byteArrayOf(i.toByte()) })
        val sent = f.take(3).map { it[0].toInt() }
        assertEquals(listOf(2, 4, 6), sent)
        assertTrue(f.isEmpty)
    }

    @Test fun `the newest model is told to speak, to stop at the edge, and has no tool`() {
        val told = CloudReading.VOICE_ONLY_INSTRUCTION
        assertFalse(told.contains("report_visible_text"))
        assertTrue(CloudReading.SYSTEM_INSTRUCTION.contains("report_visible_text"))
        assertTrue(told.contains("never finish it from knowledge") && told.contains("Never translate"))
        val follow = CloudReading.instruction(CloudReading.Continuation("غاز الأوزون O3", true), false, 3)
        assertTrue(follow.contains("3 images") && follow.contains("غاز الأوزون O3") && follow.contains("each line once"))
    }

    @Test fun `a kept sentence is the sentence`() {
        fun ok(said: String, ms: Long) = LiveSentences.saidAsWritten(SpokenNotices.NO_TEXT, said, ms)
        assertTrue(ok("لا يوجد نصّ", 1_200))
        assertFalse("an answer to it", ok("حسنًا، لا يوجد نص في الصورة التي أرسلتها لي", 3_000))
        assertFalse("half of it", ok("لا", 1_200))
        assertFalse("clipped sound", ok("لا يوجد نص", 120))
        assertEquals(SpokenNotices.ALL.size, SpokenNotices.ALL.distinct().size)
    }

    private fun line(l: Int, t: Int, w: Int, h: Int) = com.abdullah.visionbridge.data.paddleocr.TextBox(l, t, l + w, t + h, .9f)

    @Test fun `small print is sent enlarged and large print is left alone`() {
        // The back of a bottle on the left half of the glasses' view, as in the field test.
        val bottle = (0 until 22).map { line(430, 20 + it * 38, 620, 20) }
        val parts = TextZoom.parts(bottle, 1930, 916)
        assertEquals(1, parts.size)
        assertTrue(parts[0].left in 380..430 && parts[0].right >= 1050 && parts[0].area < 1930L * 916 * .5)
        val page = (0 until 30).map { line(40, 10 + it * 30, 1850, 16) }
        val halves = TextZoom.parts(page, 1930, 916)
        assertTrue("a full page of small lines is cut in parts", halves.size >= 2)
        assertTrue(halves.first().left <= 20); assertTrue(halves.last().right >= 1_880 && halves.last().bottom >= 890)
        assertTrue("the parts overlap", halves[1].left < halves[0].right || halves[1].top < halves[0].bottom)
        assertTrue(TextZoom.parts((0 until 5).map { line(40, 20 + it * 170, 1850, 120) }, 1930, 916).isEmpty())
        assertTrue(TextZoom.parts(emptyList(), 1930, 916).isEmpty())
        assertTrue(CloudReading.instruction(null, false, 1, 2).contains("The last 2 images are parts"))
    }

    @Test fun `a view without print does not occupy the reader, and is not forgotten`() {
        val views = BlankViews()
        assertFalse(views.ask(0, 0, false)); assertFalse(views.ask(0, 1_000, false))
        assertTrue("asked once it has settled", views.ask(0, 2_000, false))
        assertFalse(views.ask(0, 4_000, true)); assertTrue(views.ask(0, 6_100, true)); assertFalse(views.ask(0, 12_000, true))
        assertTrue("print is asked about at once", views.ask(9_000, 12_100, true))
        assertFalse("the same specks, called nothing, wait", views.ask(9_100, 13_000, true))
        assertTrue("a label does not", views.ask(60_000, 13_100, true))
        assertTrue(views.ask(60_000, 13_600, false))
    }

    /** Transcripts and sound lengths of the first live trial, 1 Jan 2027. */
    @Test fun aReadingWhoseSoundStoppedEarlyIsKnown() {
        assertTrue(CloudReading.wasCut("THAMEEN\nCARVED", 950))
        assertTrue(CloudReading.wasCut("THAMEEN CARVED OUD انتهى", 1_950))
        assertTrue(CloudReading.wasCut("JAMAL'S PALACE EAU DE PARFUM MEMO PARIS. انتهى النص.", 2_730))
        assertFalse(CloudReading.wasCut("THAMEEN CARVED OUD انتهى النص.", 4_000))
        assertFalse(CloudReading.wasCut("JAMAL'S PALACE EAU DE PARFUM MEMO PARIS انتهىالنص.", 7_800))
        assertFalse(CloudReading.wasCut("THAMEEN CARVED OUD انتـهى النص.", 5_640))
        assertTrue(CloudReading.sayAgain(2_000).contains("whole text"))
        assertTrue(CloudReading.sayAgain(40_000).contains("last printed line"))
    }

    @Test fun theEndMarkIsNotWhatTheNextPictureContinuesFrom() {
        assertEquals("THAMEEN CARVED OUD", CloudReading.withoutEnd("THAMEEN CARVED OUD انتهى النص."))
        assertEquals("308 كيلوواط ساعة", CloudReading.withoutEnd("308 كيلوواط ساعة. انتهى"))
        assertEquals("الفصل الأول", CloudReading.withoutEnd("الفصل الأول"))
        assertEquals("MEMO PARIS", CloudReading.withoutEnd("MEMO PARIS\nهذا كل المكتوب، انتهى النص."))
        assertEquals("MEMO PARIS", CloudReading.withoutEnd("MEMO PARIS هذا كل"))
        val said = "THAMEEN CARVED OUD هذا كل المكتوب، انتهى النص."
        assertTrue(CloudReading.heardAllThePrint(said, .6))
        assertFalse(CloudReading.heardAllThePrint(said, .2))
    }

    @Test fun theOldTextSaidAgainOverANewPageIsRecognised() {
        val quoted = "فينوكسي إيثانول، إي دي تي ايه رباعي الصوديوم، حمض أيدرونتيك، حمض الستياريك، حمض السلفايك، توكوفيرول أسيتات، " +
            "صوديوم أسكوربيل فوسفات، نياسيناميد، حمض هيدروكسي ستيريك"
        assertTrue(CloudReading.repeatsWhatWasHeard("ديهيدروكسي أسيتيك، حمض الستياريك، حمض السلفايك،", quoted))
        assertFalse(CloudReading.repeatsWhatWasHeard("الفصل الأول، مقدمة في Introduction to Chemistry", quoted))
        assertFalse("a small overlap is carrying on", CloudReading.repeatsWhatWasHeard("نياسيناميد، حمض هيدروكسي ستيريك، بنزوات الصوديوم", quoted))
        assertFalse(CloudReading.repeatsWhatWasHeard("حمض", quoted))
        assertFalse(CloudReading.repeatsWhatWasHeard("THAMEEN CARVED OUD انتهى النص", "THAMEEN CARVED OUD"))
    }

    @Test fun aLongNumberOfSmallPrintThatThePhoneDidNotReadIsCalledUncertain() {
        fun line(text: String) = com.abdullah.visionbridge.data.vision.TextGroundingGate.OpticalLine(text, .8f, 14)
        val said = listOf("رقم الهاتف 0097148813657", "EXP 02/2029", "15 ml")
        assertEquals(listOf("0097148813657"), NumberCheck.unconfirmed(said, listOf(line("02/2029"))))
        assertTrue(NumberCheck.unconfirmed(listOf("هاتف 97022963621+"), listOf(line("رقم الهاتف 97022963621"))).isEmpty())
        assertTrue("split by the phone into parts", NumberCheck.unconfirmed(listOf("6281047930562"), listOf(line("6281047 930562"))).isEmpty())
    }

    @Test fun anUnchangedSceneIsNotSaidAgain() {
        assertEquals(true, SceneInstruction.unchanged("نفس المشهد.", false))
        assertEquals(true, SceneInstruction.unchanged("لا يوجد أي تغيير.", true))
        assertEquals(null, SceneInstruction.unchanged("نفس", false))
        assertEquals(false, SceneInstruction.unchanged("نفس المشهد، لكن شخصًا دخل من الباب على يسارك الآن", true))
        assertEquals(false, SceneInstruction.unchanged("دخل", false))
        assertTrue(SceneInstruction.restMs(3) > SceneInstruction.restMs(0))
        assertTrue(SceneInstruction.asksOnlyForNews(SceneInstruction.build(com.abdullah.visionbridge.domain.model.SceneDescriptionStyle.BRIEF, "سرير", emptyList())))
    }

    /** The detector found the table of the energy label and not the arrow above it. */
    @Test fun theRestOfALabelIsEnlargedWithItsPrint() {
        val table = listOf(TextBox(609, 703, 675, 726, .9f), TextBox(318, 714, 377, 730, .9f), TextBox(988, 745, 1060, 785, .9f), TextBox(425, 823, 482, 846, .9f))
        val parts = TextZoom.partsWithSurroundings(table, 1800, 854)
        assertEquals(2, parts.size)
        assertEquals(0, parts[0].top)
        assertTrue(parts[0].bottom >= 600 && parts[0].left < 300)
        // Nothing is added when the print fills the view.
        assertEquals(TextZoom.parts(listOf(TextBox(100, 40, 800, 70, .9f), TextBox(100, 800, 800, 830, .9f)), 1800, 854),
            TextZoom.partsWithSurroundings(listOf(TextBox(100, 40, 800, 70, .9f), TextBox(100, 800, 800, 830, .9f)), 1800, 854))
    }
}
