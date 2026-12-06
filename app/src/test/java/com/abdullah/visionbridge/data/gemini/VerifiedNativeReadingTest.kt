package com.abdullah.visionbridge.data.gemini

import com.abdullah.visionbridge.data.vision.TextGroundingGate as Gate
import org.junit.Assert.*
import org.junit.Test

class VerifiedNativeReadingTest {
    @Test fun legibleMixedPrintKeepsDigitsAndTheOrderOfTheImage() {
        val optical = Gate.Evidence("", 0f, 4, listOf(
            Gate.OpticalLine("قدم مكعب", .797f),
            Gate.OpticalLine("Price ١٢٫٥٠ ريال", .95f),
            Gate.OpticalLine("NET 500 ml", .95f),
            Gate.OpticalLine("١٥٠٠", .41f),
        ))
        assertEquals("قدم مكعب\nPrice ١٢٫٥٠ ريال\nNET 500 ml", Gate.liveReading(optical))
        assertEquals("", Gate.liveReading(optical.copy(detectedBoxes = 0)))
    }

    @Test fun anEmptyAudioResponseDoesNotBlockTheFollowingLine() {
        val voice = LiveReadingVoice()
        voice.prepare("الحليب 15 ريال", "")
        voice.prepare("Water", "")
        assertEquals("الحليب 15 ريال", voice.next())
        assertTrue(voice.retry())
        assertFalse(voice.retry())
        assertEquals("Water", voice.next())
        assertNull(voice.next())
    }

    @Test fun theFirstLegibleFrameCanReadShortWordsAndNumbers() {
        fun evidence(text: String, confidence: Float) =
            Gate.Evidence("", 0f, 1, listOf(Gate.OpticalLine(text, confidence)))
        assertEquals("٧٧", Gate.liveReading(evidence("٧٧", .99f)))
        assertEquals("NOIR", Gate.liveReading(evidence("NOIR", .95f)))
        assertEquals("كريم مرطب", Gate.liveReading(evidence("كريم مرطب", .77f)))
        assertEquals("", Gate.liveReading(evidence("السعر 77", .88f)))
    }

    @Test fun sameViewQueuesNewPhrasesWithoutReplayingHeardOnes() {
        val page = LiveReadingPage()
        page.observe(listOf("كريم مرطب"), 0L)
        page.markHeard(listOf(listOf("كريم", "مرطب")))
        val lines = listOf("كريم مرطب", "للبشرة الجافة")
        assertEquals(LiveReadingPage.Decision.SAME_PAGE, page.observe(lines, 1_000L))
        val voice = LiveReadingVoice()
        voice.prepare(lines.filterNot(page::wasHeard).joinToString("\n"), "")
        assertEquals("للبشرة الجافة", voice.next())
        assertNull(voice.next())
    }

    @Test fun thePerfumeNameReadsInVisualOrderWithSeparateLedgerKeys() {
        val evidence = Gate.Evidence("", 0f, 3, listOf(
            Gate.OpticalLine("TOM FORD", .988f),
            Gate.OpticalLine("NOIR", .997f),
            Gate.OpticalLine("EXTREME", .991f),
        ))
        val voice = LiveReadingVoice()
        voice.prepare(Gate.liveReading(evidence), "")
        assertEquals("TOM FORD\nNOIR\nEXTREME", voice.next())
        assertEquals(listOf(listOf("tom", "ford"), listOf("noir"), listOf("extreme")), voice.lineKeys)
        assertNull(voice.next())
    }

    @Test fun aLongDescriptionTailKeepsBoundedVoiceRequests() {
        val voice = LiveReadingVoice()
        val tail = (1..40).joinToString(" ") { "word$it" }
        voice.prepare("Label", tail)
        assertEquals("Label", voice.next())
        val cues = generateSequence { voice.next() }.toList()
        assertTrue(cues.size > 1)
        assertTrue(cues.all { it.length <= LiveReadingVoice.MAX_PHRASE_CHARACTERS })
        assertEquals(tail, cues.joinToString(" "))
    }
}
