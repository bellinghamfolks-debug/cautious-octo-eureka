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
        assertTrue(text.contains("continue"))
    }

    @Test fun aFinishedPageIsNotReadAgain() {
        val text = CloudReading.instruction(CloudReading.Continuation("انتهى النص", finished = true), describe = true)
        assertTrue(text.contains("do not read it again"))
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
