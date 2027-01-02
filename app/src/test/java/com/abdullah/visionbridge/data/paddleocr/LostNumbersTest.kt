package com.abdullah.visionbridge.data.paddleocr

import org.junit.Assert.*
import org.junit.Test

/** The Arabic reader passes over figures without a word; the other one, asked about the same line, puts them back. */
class LostNumbersTest {
    /** "ك3 ب5" is the letter at step 3 and the one at step 5; "_7" a space. */
    private fun marks(text: String, sure: Float = .97f) = text.split(' ').map { LostNumbers.Mark(it.take(1).replace('_', ' '), it.drop(1).toInt(), sure) }

    private val dish = marks("ج20 ا22 ج23 د25 _27 ة29 س31 ب33 ك35")

    @Test fun thePriceOfADishIsPutWhereItStood() {
        assertTrue(LostNumbers.gap(dish, 40))
        assertEquals("32 جاجد ةسبك", LostNumbers.fill(dish, marks("38 211 _15 720 423 131")))
    }

    @Test fun whereTheArabicReaderSawLettersTheOtherIsNotHeard() {
        // It knows no Arabic, and takes a letter for a figure.
        assertNull(LostNumbers.fill(dish, marks("120 122 023 125")))
    }

    @Test fun partOfAFigureIsMadeWhole() {
        val line = marks("م2 ج4 _6 412 _16 ة18 ص20 ح22")
        assertEquals("مج 45 ةصح", LostNumbers.fill(line, marks("409 512")))
        assertNull("another figure is no better", LostNumbers.fill(line, marks("612")))
    }

    @Test fun twoFiguresStayTwoAndAPointIsKept() {
        val line = marks("ة30 ب32 ي34 ر36 ض38")
        assertEquals("10.91 15% ةبيرض", LostNumbers.fill(line, marks("12 04 .5 97 19 _11 115 517 %19")))
    }

    @Test fun whatTheOtherIsUnsureOfIsNotPutIn() {
        assertNull(LostNumbers.fill(dish, marks("38 211", sure = .6f)))
        assertTrue("but the line is known to have a hole", LostNumbers.hole(dish, 40))
    }

    @Test fun anOrdinaryLineHasNoGap() {
        val line = marks("ا1 ب3 ت5 _7 ث9 ج11 ح13")
        assertFalse(LostNumbers.gap(line, 16)); assertFalse(LostNumbers.hole(line, 16))
    }
}
