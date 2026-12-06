package com.abdullah.visionbridge.data.gemini

import com.abdullah.visionbridge.data.vision.TextGroundingGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveReadingContinuityTest {
    private fun heard(page: LiveReadingPage, vararg lines: String) =
        page.markHeard(lines.map(TextGroundingGate::literalTokens))

    @Test fun aValueIsHeardWithItsUnit() {
        val lines = ReadingPhrases.attachNumbers(listOf("سعة المجمد", "CAPACITY OF FREEZER", "LITERS لتر", "77"))
        assertEquals("77 LITERS لتر", lines.last().text)
        assertEquals(listOf("LITERS لتر", "77"), lines.last().sources)
    }

    @Test fun aValueUnderAHeadingStaysAfterIt() {
        val lines = ReadingPhrases.attachNumbers(listOf("Net weight", "250"))
        assertEquals(listOf("Net weight: 250"), lines.map { it.text })
    }

    @Test fun wrappingNeverCutsAWord() {
        val pieces = ReadingPhrases.wrap("TOM FORD NOIR EXTREME PARFUM ".repeat(10).trim(), 40)
        assertTrue(pieces.all { it.length <= 40 })
        assertEquals("TOM FORD NOIR EXTREME PARFUM ".repeat(10).trim(), pieces.joinToString(" "))
    }

    /** F060: the turn retired before NOIR EXTREME played; the same label continues with it. */
    @Test fun unplayedLinesOfTheSamePageAreStillRead() {
        val page = LiveReadingPage()
        assertEquals(LiveReadingPage.Decision.SAME_PAGE, page.observe(listOf("TOM FORD", "NOIR EXTREME"), 0))
        heard(page, "TOM FORD")
        page.visualChange(500)
        assertEquals(LiveReadingPage.Decision.SAME_PAGE, page.observe(listOf("TOMFORD", "NOIR EXTREME"), 900))
        assertTrue(page.wasHeard("TOMFORD"))
        assertFalse(page.wasHeard("NOIR EXTREME"))
    }

    @Test fun differentPrintIsANewPage() {
        val page = LiveReadingPage()
        page.observe(listOf("TOM FORD", "NOIR EXTREME"), 0)
        heard(page, "TOM FORD", "NOIR EXTREME")
        page.visualChange(1000)
        assertEquals(LiveReadingPage.Decision.NEW_PAGE, page.observe(listOf("NIVEA", "Creme"), 1500))
        assertFalse(page.wasHeard("TOM FORD"))
    }

    @Test fun returningAfterLookingAwayReadsAgain() {
        val page = LiveReadingPage()
        page.observe(listOf("TOM FORD"), 0)
        heard(page, "TOM FORD")
        page.visualChange(1000)
        assertEquals(LiveReadingPage.Decision.NEW_PAGE,
            page.observe(listOf("TOM FORD"), 1000 + LiveReadingPage.RETURN_AFTER_MS))
        assertFalse(page.wasHeard("TOM FORD"))
    }

    @Test fun aShortLineIsNotSwallowedByALongerHeardOne() {
        val page = LiveReadingPage()
        page.observe(listOf("CFCS في الجو العلوي للأرض"), 0)
        heard(page, "CFCS في الجو العلوي للأرض")
        assertFalse(page.wasHeard("CFCS"))
    }
}
