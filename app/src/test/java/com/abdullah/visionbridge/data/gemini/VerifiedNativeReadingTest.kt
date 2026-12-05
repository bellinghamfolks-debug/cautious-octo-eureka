package com.abdullah.visionbridge.data.gemini

import com.abdullah.visionbridge.data.vision.TextGroundingGate as Gate
import org.junit.Assert.*
import org.junit.Test

class VerifiedNativeReadingTest {
    @Test fun mixedPrintRequiresOrderNumbersAndIndependentOpticalEvidence() {
        val optical = Gate.Evidence("مياه للشرب\nPrice ١٢٫٥٠ ريال\nNET 500 ml", .95f, 3)
        val reported = "مِياه للشرب\nfree delivery\nPrice 1250 ريال\nPrice 12.50 ريال\nml 500 NET\nNET 500 ml\nNET 500 ml"
        assertEquals("مِياه للشرب\nPrice 12.50 ريال\nNET 500 ml", Gate.confirmedLines(reported, optical))
        assertEquals("", Gate.confirmedLines(reported, optical.copy(confidence = .41f)))
        assertEquals("", Gate.confirmedLines(reported, optical.copy(detectedBoxes = 0)))
    }

    @Test fun speculativeAudioAndAnIncorrectPriceAreWithheld() {
        val voice = LiveReadingVoice()
        val pcm = byteArrayOf(23, 44)
        voice.packet(pcm, 24000)
        voice.prepare("الحليب 15 ريال\nWater", "")
        assertEquals("الحليب 15 ريال", voice.next())
        voice.packet(pcm, 24000)
        assertTrue(voice.verified(String::equals).isEmpty())
        voice.transcription("الحليب 50 ريال")
        assertTrue(voice.verified(String::equals).isEmpty())
        assertTrue(voice.retry())
        assertFalse(voice.retry())
        voice.packet(pcm, 24000)
        voice.transcription("الحليب "); voice.transcription("15 ريال")
        assertArrayEquals(pcm, voice.verified(String::equals).single().bytes)
        assertEquals("Water", voice.next())
        assertTrue(voice.verified(String::equals).isEmpty())
        assertNull(voice.next())
    }

    @Test fun aFragmentOrIsolatedNumberNeedsCorroborationAndExactDigits() {
        fun evidence(text: String, confidence: Float) =
            Gate.Evidence("", 0f, 1, listOf(Gate.OpticalLine(text, confidence)))
        assertEquals("", Gate.liveReading(evidence("با", .99f), ""))
        assertEquals("", Gate.liveReading(evidence("٧٧", .99f), "78"))
        assertEquals("٧٧", Gate.liveReading(evidence("٧٧", .99f), "", setOf(listOf("77"))))
        assertEquals("كريم مرطب", Gate.liveReading(evidence("كريم مرطب", .86f), ""))
        assertEquals("كريم مرطب", Gate.liveReading(evidence("كريم مرطب", .77f), "كريمٌ مُرطب"))
        assertEquals("", Gate.liveReading(evidence("السعر 77", .88f), "السعر 78"))
    }

    @Test fun sameViewQueuesNewPhrasesWithoutReplayingHeardOnes() {
        val previous = setOf(listOf("كريم", "مرطب"))
        val voice = LiveReadingVoice(previous)
        voice.prepare("كريم مرطب\nللبشرة الجافة", "", voice.priorSpoken)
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
        voice.prepare(Gate.liveReading(evidence, ""), "")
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
        assertTrue(cues.all { it.length <= 96 })
        assertEquals(tail, cues.joinToString(" "))
    }

    @Test fun overflowCannotReleaseIncompleteSpeech() {
        val voice = LiveReadingVoice()
        voice.prepare("Test", ""); voice.next()
        voice.packet(ByteArray(1_536_002), 24000)
        voice.packet(byteArrayOf(1, 2), 24000); voice.transcription("Test")
        assertTrue(voice.verified(String::equals).isEmpty())
    }
}
