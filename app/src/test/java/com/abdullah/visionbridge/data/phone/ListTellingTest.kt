package com.abdullah.visionbridge.data.phone

import org.junit.Assert.assertEquals
import org.junit.Test

class ListTellingTest {
    private val told = ArrayList<String>()
    private fun row(text: String, certain: Boolean, sure: Boolean = true) = ListTelling.Row(text, certain, sure)
    private val receipt = listOf(row("بقالة الركن", true), row("خيز ير 4.50 1", false), row("حليب كامل الدسم ٤ لتر 23.90", false), row("تمر سكري 38.00", true), row("المجموع 72.74", true))

    @Test fun theRowsComeInTheOrderOfThePaperAsSoonAsTheyAreCertain() {
        val list = ListTelling(receipt) { told += it }
        list.begin(); assertEquals(listOf("بقالة الركن"), told)
        // The large reader gives the figures first and the names after them.
        for (line in listOf("4.50", "1", "23.90", "38.00", "72.74")) list.heard(line, line)
        assertEquals("not yet: no name", listOf("بقالة الركن"), told)
        list.heard("خبز بر", "خبز بر"); assertEquals("spelt as the large one spells it", "خبز بر 4.50 1", told.last())
        // The two read different figures for the milk.
        list.heard("حليب كامل الدسم ${PageWitness.UNCLEAR} لتر", "حليب كامل الدسم 2 لتر"); list.end()
        assertEquals(listOf("بقالة الركن", "خبز بر 4.50 1", "حليب كامل الدسم ${PageWitness.UNCLEAR} لتر 23.90", "تمر سكري 38.00", "المجموع 72.74"), told)
    }

    @Test fun aRowNeitherCouldReadIsLeftOutAndCounted() {
        val list = ListTelling(listOf(row("الدهون 6.3 جم", true), row("ىلم 9 جء", certain = false, sure = false))) { told += it }
        list.begin(); list.end()
        assertEquals(listOf("الدهون 6.3 جم"), told); assertEquals(1, list.left)
    }

    @Test fun whatTheListHasNoRowForIsToldAfterIt() {
        val list = ListTelling(listOf(row("الدهون 6.3 جم", true), row("السكريات 9.4 جم", true))) { told += it }
        list.begin(); list.heard("الدهون", "الدهون"); list.heard("يحفظ في مكان بارد", "يحفظ في مكان بارد"); list.end()
        assertEquals(listOf("الدهون 6.3 جم", "السكريات 9.4 جم", "يحفظ في مكان بارد"), told)
    }
}
