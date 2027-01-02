package com.abdullah.visionbridge.data.gemini

import com.abdullah.visionbridge.capture.SpokenNotices
import com.abdullah.visionbridge.data.paddleocr.PaddleOcrEngine
import com.abdullah.visionbridge.data.paddleocr.TextBox
import com.abdullah.visionbridge.data.vision.TextGroundingGate.OpticalLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the second opinion on the blurred field pictures led to. */
class BlurredPrintTest {
    private fun line(text: String, sure: Float, high: Int) = OpticalLine(text, sure, high)

    @Test fun aNumberReadAlikeInTwoFramesMayContradictEvenWhenItIsSmall() {
        val said = listOf("هاتف 0138046275")
        val one = listOf(line("0138046215", .8f, 12))
        assertTrue("one small reading is not enough", NumberCheck.contradictions(said, one).isEmpty())
        assertEquals("0138046215", NumberCheck.contradictions(said, one, one).single().device)
    }

    @Test fun twoFramesThatDisagreeAreNoWitness() {
        val said = listOf("250 mg")
        val sure = listOf(line("260 mg", .97f, 30))
        assertEquals(1, NumberCheck.contradictions(said, sure).size)
        // The other frame agrees with the cloud.
        assertTrue(NumberCheck.contradictions(said, sure, listOf(line("250 mg", .9f, 30))).isEmpty())
    }

    @Test fun aNumberSeenInEitherFrameIsConfirmed() {
        val said = listOf("رخصة 812274594")
        assertEquals(1, NumberCheck.unconfirmed(said, emptyList()).size)
        assertTrue(NumberCheck.unconfirmed(said, listOf(line("x", .9f, 9)) + line("812274594", .8f, 9)).isEmpty())
    }

    @Test fun wordsOnlyTheModelCouldMakeOutAreCounted() {
        val said = "ضعي كمية قليلة على إسفنجة ناعمة ثم دلكي جسمك جيدا واشطفي بالماء الدافئ كل صباح ومساء\nهذا كل المكتوب، انتهى النص."
        assertTrue(NumberCheck.sharedWords(said, listOf(line("بلا بلا", .8f, 9)))!! < NumberCheck.FEW_SHARED)
        assertTrue(NumberCheck.sharedWords(said, listOf(line("ضعي كمية قليله على اسفنجة ناعمة دلكي جسمك جيدا واشطفي بالماء", .8f, 9)))!! > .6)
        assertNull("a name says nothing", NumberCheck.sharedWords("THAMEEN CARVED OUD", emptyList()))
    }

    @Test fun theUserIsToldWhatWouldHelp() {
        assertEquals(SpokenNotices.COME_CLOSER, PrintLook.advice(.012, .2f, mirrored = false))
        assertEquals("large letters that cannot be read are out of focus", SpokenNotices.HOLD_STILL, PrintLook.advice(.06, .2f, mirrored = false))
        assertEquals(SpokenNotices.TILT, PrintLook.advice(.06, .2f, mirrored = true))
        assertEquals(SpokenNotices.COME_CLOSER, PrintLook.advice(.06, null, mirrored = false))
    }

    @Test fun smallLinesAreAmongThoseTried() {
        val boxes = (0 until 20).map { TextBox(0, it * 50, 300, it * 50 + 8 + it, .9f) } + TextBox(900, 0, 910, 40, .9f)
        val tried = PaddleOcrEngine.linesToTry(boxes).map { it.height }
        assertEquals(3, tried.size); assertEquals(12, tried.first()); assertTrue(tried.last() < 27)
        assertTrue("a mark is not a line", PaddleOcrEngine.linesToTry(listOf(TextBox(900, 0, 910, 40, .9f))).isEmpty())
    }

    @Test fun aPageThatBecameClearIsReadFromItsStart() {
        val asked = CloudReading.instruction(null, describe = false, newest = true, clearer = true)
        assertTrue(asked.contains("«صارت أوضح:»") && asked.contains("from the beginning"))
        assertEquals(CloudReading.Opening.READING, CloudReading.opening("صارت أوضح: JAMAL"))
    }

    @Test fun aMissedPartIsCutWholeAndWithoutWhatWasRead() {
        fun line(l: Int, t: Int, w: Int) = TextBox(l, t, l + w, t + 20, .9f)
        val spots = listOf(line(300, 60, 200), line(100, 200, 500), line(100, 260, 300), line(120, 500, 90), line(130, 540, 110))
        val title = PageWatch.part(spots, listOf(0), 1000, 700); val end = PageWatch.part(spots, listOf(3, 4), 1000, 700)
        // As wide as the page: a word beside the one that was found is in it too.
        assertEquals(76, title.left); assertEquals(624, title.right); assertEquals(title.left, end.left); assertEquals(title.right, end.right)
        assertEquals("room for a fainter line above", 20, title.top); assertTrue(title.bottom in 80..200)
        assertTrue(end.top in 281..500); assertEquals("and below", 610, end.bottom)
        // Between two lines that were read nothing of them is taken.
        val between = PageWatch.part(spots, listOf(2), 1000, 700); assertTrue(between.top >= 220 && between.bottom <= 500)
    }
}
