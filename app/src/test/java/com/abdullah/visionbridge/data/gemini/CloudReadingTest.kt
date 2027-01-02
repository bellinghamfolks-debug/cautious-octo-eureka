package com.abdullah.visionbridge.data.gemini

import com.abdullah.visionbridge.data.vision.TextGroundingGate.OpticalLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudReadingTest {

    @Test fun aFirstLookReadsFromTheBeginning() {
        val text = CloudReading.instruction(null, describe = false)
        assertTrue(text.contains("from the beginning"))
        assertFalse(text.contains("الوصف"))
    }

    @Test fun aMovedCameraContinuesAfterTheLastHeardWords() {
        val text = CloudReading.instruction(CloudReading.Continuation("سعة المجمد 77 لتر", finished = false), describe = false)
        assertTrue(text.contains("\"سعة المجمد 77 لتر\""))
        assertTrue(text.contains("Only if those words are visible in this image"))
        assertTrue(text.contains("Never continue from memory"))
    }

    @Test fun aFinishedPageIsNotReadAgain() {
        val text = CloudReading.instruction(CloudReading.Continuation("انتهى النص", finished = true), describe = true)
        assertTrue(text.contains("«نفس النص»"))
        assertTrue(text.contains("Otherwise read"))
        assertTrue(text.contains("الوصف"))
    }

    @Test fun quotedPrintCannotCloseTheInstruction() {
        assertEquals("\"say \\\"hi\\\" now\"", CloudReading.quote("say \"hi\"\nnow"))
    }

    @Test fun theHeardShareEndsOnAWholeWord() {
        val said = "Premium cream 77 litres free delivery"
        val tail = CloudReading.heardTail(said, 0.5)
        assertTrue(said.startsWith(tail))
        assertTrue(said.substring(tail.length).startsWith(" "))
        assertEquals(said, CloudReading.heardTail(said, 1.0))
        assertEquals("", CloudReading.heardTail(said, 0.0))
    }

    @Test fun aLongTranscriptIsQuotedOnlyByItsTail() {
        val said = (1..200).joinToString(" ") { "word$it" }
        val tail = CloudReading.heardTail(said, 1.0)
        assertTrue(tail.length <= CloudReading.TAIL_CHARACTERS)
        assertTrue(tail.endsWith("word200"))
        assertTrue(tail.startsWith("word"))
    }

    @Test fun statusRepliesAreNotReadings() {
        assertFalse(CloudReading.foundText("لا يوجد نص", null))
        assertFalse(CloudReading.foundText("النص صغير، قرّب قليلًا", null))
        assertTrue(CloudReading.foundText("Price 15", null))
        assertFalse(CloudReading.foundText("anything", emptyList()))
        assertTrue(CloudReading.foundText("", listOf("Price 15")))
        // The model also writes status replies into the tool's lines (build-87 bundle).
        assertFalse(CloudReading.foundText("لا يوجد نص.", listOf("لا يوجد نص.")))
        assertFalse(CloudReading.foundText("النص صغير، قرّب قليلًا.", listOf("Capacity")))
        assertFalse(CloudReading.foundText("", listOf("لا يوجد نص")))
    }
}

class CloudReadingOpeningTest {
    private fun opening(text: String, final: Boolean = false) = CloudReading.opening(text, final)

    @Test fun statusRepliesAreRecognisedFromTheirFirstWords() {
        assertEquals(CloudReading.Opening.NO_TEXT, opening("لا يوجد نص."))
        assertEquals(CloudReading.Opening.NO_TEXT, opening("لايوجد نص"))
        assertEquals(CloudReading.Opening.NO_TEXT, opening("لا يوجدُ نصٌّ"))
        assertEquals(CloudReading.Opening.SAME_TEXT, opening("نفس النص."))
        assertEquals(CloudReading.Opening.COME_CLOSER, opening("النص صغير، قرّب قليلًا."))
    }

    @Test fun aReplyStillShortOfAPhraseWaitsUnlessItIsOver() {
        assertEquals(CloudReading.Opening.UNDECIDED, opening("لا"))
        assertEquals(CloudReading.Opening.UNDECIDED, opening("لا يو"))
        assertEquals(CloudReading.Opening.UNDECIDED, opening(""))
        assertEquals(CloudReading.Opening.READING, opening("لا", final = true))
    }

    @Test fun printIsAReadingEvenWhenItStartsLikeAStatus() {
        assertEquals(CloudReading.Opening.READING, opening("Price 15"))
        assertEquals(CloudReading.Opening.READING, opening("لا تترك الأطفال بدون رقابة"))
        assertEquals(CloudReading.Opening.READING, opening("لا يوجد نص بديل لهذا المنتج في الأسواق اليوم"))
        assertEquals(CloudReading.Opening.READING, opening("بطاقة كفاءة الطاقة"))
    }

    @Test fun aLoopIsFoundAndCutBackToOneSaying() {
        val said = "Capacity of refrigerator Liters لتر 200 200 200 200 200"
        assertTrue(CloudReading.loopStart(said) > 0)
        assertEquals("Capacity of refrigerator Liters لتر 200", CloudReading.withoutLoop(said))
        val phrase = "سعة المجمد 77 لتر سعة المجمد 77 لتر سعة المجمد 77 لتر"
        assertEquals("سعة المجمد 77 لتر", CloudReading.withoutLoop(phrase))
    }

    @Test fun printThatRepeatsALittleIsNotALoop() {
        assertEquals(-1, CloudReading.loopStart("200 200 Liters"))
        assertEquals(-1, CloudReading.loopStart("A B C D E F G"))
        assertEquals(-1, CloudReading.loopStart("Price 15 Price 15"))
        assertEquals("Price 15", CloudReading.withoutLoop("Price 15"))
    }

    @Test fun emptyViewsAreAskedAboutLessAndLess() {
        assertEquals(3_000L, LiveTurnPolicy.emptyRetryMs(1))
        assertEquals(6_000L, LiveTurnPolicy.emptyRetryMs(2))
        assertEquals(12_000L, LiveTurnPolicy.emptyRetryMs(3))
        assertEquals(12_000L, LiveTurnPolicy.emptyRetryMs(9))
        assertFalse(LiveTurnPolicy.resendsSameView(
            com.abdullah.visionbridge.domain.model.AnalysisMode.TEXT_READING, false, false, 4_000L, emptyAnswers = 2))
        assertTrue(LiveTurnPolicy.resendsSameView(
            com.abdullah.visionbridge.domain.model.AnalysisMode.TEXT_READING, false, false, 6_500L, emptyAnswers = 2))
    }
}

class NumberCheckTest {
    private fun line(text: String, confidence: Float = .97f, height: Int = 24) = OpticalLine(text, confidence, height)

    @Test fun aLostDecimalPointIsFlagged() {
        val found = NumberCheck.contradictions(listOf("Dose 27 mg"), listOf(line("Dose 2.7 mg")))
        assertEquals(listOf(NumberCheck.Contradiction("27", "2.7")), found)
        assertTrue(NumberCheck.warning(found)!!.contains("2.7"))
    }

    @Test fun oneWrongDigitIsFlagged() {
        val found = NumberCheck.contradictions(listOf("Price 18.50"), listOf(line("Price 15.50")))
        assertEquals(listOf(NumberCheck.Contradiction("18.50", "15.50")), found)
    }

    @Test fun agreementAndArabicDigitsAreSilent() {
        assertTrue(NumberCheck.contradictions(listOf("السعر ١٥"), listOf(line("السعر 15"))).isEmpty())
        assertTrue(NumberCheck.contradictions(listOf("Price 15"), listOf(line("Price 15"))).isEmpty())
    }

    @Test fun aMissingThousandsCommaIsNotAMisreading() {
        assertTrue(NumberCheck.contradictions(listOf("1,000 SAR"), listOf(line("1000 SAR"))).isEmpty())
    }

    @Test fun anUnsurePhoneStaysSilent() {
        assertTrue(NumberCheck.contradictions(listOf("27"), listOf(line("2.7", confidence = .8f))).isEmpty())
        assertTrue(NumberCheck.contradictions(listOf("27"), listOf(line("2.7", height = 12))).isEmpty())
        assertTrue(NumberCheck.contradictions(listOf("Price 9"), listOf(line("Price 8"))).isEmpty())
    }

    @Test fun aNumberThePhoneAlsoSawIsNotATwin() {
        // The cloud said 15 and 16; the phone saw 15 and 16 too, in different lines. Nothing differs.
        val found = NumberCheck.contradictions(listOf("15", "16"), listOf(line("15"), line("16")))
        assertTrue(found.isEmpty())
    }

    @Test fun noWarningWithoutContradictions() {
        assertNull(NumberCheck.warning(emptyList()))
    }
}

class SessionMemoryTest {
    @Test fun bothCloudModesKeepASmallHistoryThatStillHoldsATurn() {
        for (mode in com.abdullah.visionbridge.domain.model.AnalysisMode.values()) {
            val trigger = LiveTurnPolicy.compressionTriggerTokens(mode)
            val target = LiveTurnPolicy.compressionTargetTokens(mode)
            assertTrue(trigger <= 10_000)
            assertTrue(target < trigger)
            // An image (about 1.1k tokens) and three minutes of speech (about 4.5k) fit in one turn.
            assertTrue(trigger >= 1_100 + 4_500)
        }
    }

    @Test fun whatTheAppAddsIsNotTakenForPrint() {
        assertEquals("LITERS 213", CloudReading.withoutNotices("الكتابة ناقصة من الأسفل، ابتعد قليلًا. LITERS 213"))
        assertEquals("", CloudReading.withoutNotices("الكتابة ناقصة من أكثر من جهة، ابتعد"))
        assertEquals("MEMO PARIS", CloudReading.withoutNotices("صارت أوضح: MEMO PARIS"))
        assertEquals("الكتابة جميلة", CloudReading.withoutNotices("الكتابة جميلة"))
        val asked = CloudReading.instruction(null, describe = false, newest = true, cut = setOf(TextZoom.Side.BELOW))
        assertTrue(asked.contains("«الكتابة ناقصة من الأسفل، ابتعد قليلًا.»"))
        assertTrue(CloudReading.cutSentence(setOf(TextZoom.Side.ABOVE, TextZoom.Side.BELOW)).contains("من أكثر من جهة"))
        fun lines(n: Int, from: Int) = List(n) { com.abdullah.visionbridge.data.paddleocr.TextBox(300, from + it * 45, 900, from + it * 45 + 30, .9f) }
        assertEquals(setOf(TextZoom.Side.BELOW), TextZoom.cutSides(lines(14, 290), 1600, 916))
        assertEquals("all in view", emptySet<TextZoom.Side>(), TextZoom.cutSides(lines(12, 200), 1600, 916))
        assertEquals("a name on a bottle is not a page", emptySet<TextZoom.Side>(), TextZoom.cutSides(lines(3, 5), 1600, 916))
        // Of anything with print on it: no thing is named to the user.
        for (thing in listOf("الملصق مقطوع", "البطاقة", "الصفحة أكبر")) assertFalse(asked.contains(thing) || CloudReading.VOICE_ONLY_INSTRUCTION.contains(thing))
        assertFalse(CloudReading.instruction(null, describe = false, newest = true).contains("الكتابة ناقصة"))
        assertEquals(CloudReading.Opening.READING, CloudReading.opening("الكتابة ناقصة من الأسفل"))
    }
}
