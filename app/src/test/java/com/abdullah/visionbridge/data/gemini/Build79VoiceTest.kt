package com.abdullah.visionbridge.data.gemini

import com.abdullah.visionbridge.data.vision.TextGroundingGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class Build79VoiceTest {
    private fun pcm(seconds: Double, rate: Int = 24_000, fadeOut: Boolean): ByteArray {
        val n = (seconds * rate).toInt()
        val out = ByteArray(n * 2)
        for (i in 0 until n) {
            // A complete phrase fades out and ends in 100 ms of near silence, as every complete clip
            // in the field bundles does.
            val envelope = if (fadeOut) (((n - rate / 10) - i).toDouble() / (rate * .2)).coerceIn(0.0, 1.0) else 1.0
            val v = (12_000 * envelope * sin(2 * PI * 220 * i / rate)).toInt()
            out[2 * i] = (v and 0xff).toByte()
            out[2 * i + 1] = (v shr 8).toByte()
        }
        return out
    }

    /** "213" heard as "two hundred thir": 0.75 s ending at full volume. */
    @Test fun aShortClipThatEndsLoudIsCutOff() {
        val clip = pcm(.75, fadeOut = false)
        assertTrue(ReadbackTruncation.isCutOff(listOf(clip.copyOfRange(0, 20_000), clip.copyOfRange(20_000, clip.size)), 24_000))
    }

    @Test fun aClipThatEndsInSilenceIsComplete() {
        assertFalse(ReadbackTruncation.isCutOff(listOf(pcm(.73, fadeOut = true)), 24_000))
        // Long clips are never judged.
        assertFalse(ReadbackTruncation.isCutOff(listOf(pcm(2.0, fadeOut = false)), 24_000))
        assertFalse(ReadbackTruncation.isCutOff(listOf(ByteArray(2_000)), 24_000))
    }

    @Test fun onlyShortPhrasesAreHeld() {
        assertTrue(ReadbackTruncation.shouldHold("213"))
        assertTrue(ReadbackTruncation.shouldHold("CARVED OUD"))
        assertFalse(ReadbackTruncation.shouldHold("REFRIGERATOR AND FREEZER\nLITERS\n77 LITERS"))
    }

    /** F151: the first line was new, but the next ones had been heard — the page is the same one. */
    @Test fun aNewPageDecidedOnItsFirstLineIsRevivedByTheLinesAfterIt() {
        val page = LiveReadingPage()
        page.observe(listOf("الفصل الأول مقدمة في علم الكيمياء"), 0)
        page.markHeard(listOf("الفصل الأول مقدمة في علم الكيمياء", "Introduction to Chemistry", "غاز الأوزون").map(TextGroundingGate::literalTokens))
        page.see(listOf("Introduction to Chemistry", "غاز الأوزون"))
        assertEquals(LiveReadingPage.Decision.NEW_PAGE, page.observe(listOf("ملخص كيمياء"), 1_000))
        assertFalse(page.wasHeard("Introduction to Chemistry"))
        assertTrue(page.see(listOf("ملخص كيمياء", "Introduction to Chemistry")))
        assertTrue(page.wasHeard("Introduction to Chemistry"))
        assertTrue(page.wasHeard("غاز الأوزون"))
        assertFalse(page.wasHeard("ملخص كيمياء"))
    }

    @Test fun aDifferentPageStaysDifferent() {
        val page = LiveReadingPage()
        page.observe(listOf("TOM FORD"), 0)
        page.markHeard(listOf(TextGroundingGate.literalTokens("TOM FORD")))
        assertEquals(LiveReadingPage.Decision.NEW_PAGE, page.observe(listOf("NIVEA"), 1_000))
        assertFalse(page.see(listOf("NIVEA", "Creme")))
        assertFalse(page.wasHeard("TOM FORD"))
    }

    @Test fun laterPhrasesCarryMoreLines() {
        val voice = LiveReadingVoice()
        voice.prepare((1..8).joinToString("\n") { "Line number $it" }, "")
        assertEquals(8, voice.next()!!.lines().size)
    }


    @Test fun theEndOfTextIsAnnouncedOncePerPage() {
        val page = LiveReadingPage()
        page.observe(listOf("الفصل الأول"), 0)
        page.endAnnounced = true
        page.observe(listOf("الفصل الأول"), 500)
        assertTrue(page.endAnnounced)
        page.markHeard(listOf(TextGroundingGate.literalTokens("الفصل الأول")))
        assertEquals(LiveReadingPage.Decision.NEW_PAGE, page.observe(listOf("الفصل الثاني"), 1_000))
        assertFalse(page.endAnnounced)
    }
}
