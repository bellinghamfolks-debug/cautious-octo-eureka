package com.abdullah.visionbridge.data.phone

import com.abdullah.visionbridge.data.vision.TextGroundingGate
import org.junit.Assert.*
import org.junit.Test

class PageWitnessTest {
    private fun spoken(other: List<String>, read: List<String>): List<String> {
        val hearing = PageWitness.Hearing(other)
        return read.mapNotNull(hearing::line)
    }

    @Test fun aPageTheSmallReaderMostlySawIsReadWhole() {
        val small = listOf("خلال تعرض االأكسجينلإشعة الفوق نفسجية", "في الأجزاء العليا من الستراتوسفير", "فتتحل لي والي تتفاعل مع جزينات غاز")
        val read = listOf("خلال تعرض غاز الأوكسجين (O2) للأشعة الفوق بنفسجية", "في الأجزاء العليا من الستراتوسفير", "فتتحلل ال O2 إلى O3 والتي تتفاعل مع جزيئات غاز")
        assertEquals(read, spoken(small, read))
    }

    @Test fun whatTheModelMakesUpIsKeptBack() {
        // An energy label of which the small reader saw little more than the numbers.
        val small = listOf("LITERS", "77", "213", "308", "kWh")
        val out = spoken(small, listOf("LITERS", "77", "أصيص البذور للنباتات المنزلية", "213", "مجموعة متنوعة من الأدوات", "308"))
        assertEquals(listOf("LITERS", "77", "213", "308"), out)
    }

    @Test fun aSentenceSaidOverAndOverIsStopped() {
        val hearing = PageWitness.Hearing(listOf("النسبة المئوية للمنتجات"))
        repeat(2) { hearing.line("النسبة المئوية للمنتجات") }
        assertFalse(hearing.looping)
        hearing.line("النسبة المئوية للمنتجات")
        assertTrue(hearing.looping)
    }

    @Test fun aFigureOnlyOneOfThemReadIsCalledUnclear() {
        // One letter of eleven apart, and it is the letter that matters.
        assertEquals(listOf("السعة ${PageWitness.UNCLEAR} لتر"), spoken(listOf("السعة 213 لتر"), listOf("السعة 218 لتر")))
        assertEquals(listOf("السعة 213 لتر"), spoken(listOf("السعة ٢١٣ لتر"), listOf("السعة 213 لتر")))
        assertEquals("a point", listOf("7.5 قدم مكعب"), spoken(listOf("7.5 قدم مكعب"), listOf("7.5 قدم مكعب")))
        assertEquals("a point lost", listOf("${PageWitness.UNCLEAR} قدم مكعب"), spoken(listOf("7.5 قدم مكعب"), listOf("75 قدم مكعب")))
        assertEquals("a name with a digit in it", listOf("غاز الأوزون O3"), spoken(listOf("غاز الأوزون"), listOf("غاز الأوزون O3")))
        assertEquals(listOf("EXP ${PageWitness.UNCLEAR}/2029"), spoken(listOf("EXP 02/2029"), listOf("EXP 03/2029")).map { it.replace("  ", " ") })
    }

    @Test fun aWordThatTurnsTheMeaningRoundIsNotLeftOutOrPutIn() {
        assertEquals(emptyList<String>(), spoken(listOf("غير صالح للأكل بعد الفتح"), listOf("صالح للأكل بعد الفتح")))
        assertEquals(emptyList<String>(), spoken(listOf("Keep away from children"), listOf("Do not keep away from children")))
        assertEquals(listOf("غير صالح للأكل بعد الفتح"), spoken(listOf("غير صالح للاكل بعد الفتح"), listOf("غير صالح للأكل بعد الفتح")))
    }

    @Test fun thatItWasMadeUpTwiceMakesItNoTruer() {
        val hearing = PageWitness.Hearing(listOf("ww", "405"))
        repeat(2) { assertNull(hearing.line("Manufactured in Kingdom of Saudi Arabia")) }
        assertEquals(2, hearing.kept)
    }

    @Test fun aCorrectedFigureIsSaidThoughTheLineWasHeard() {
        val heard = HeardPage()
        assertTrue(heard.fresh("السعة ${PageWitness.UNCLEAR} لتر"))
        heard.pass(); assertTrue(heard.fresh("السعة 213 لتر"))
        heard.pass(); assertFalse("it was clear already", heard.fresh("السعة ${PageWitness.UNCLEAR} لتر"))
        heard.pass(); assertTrue("another figure", heard.fresh("السعة 218 لتر"))
        heard.pass(); assertFalse(heard.fresh("السعه 218 لتر"))
    }

    @Test fun aPriceThatStandsThereTwiceIsSaidTwiceAndNotAThirdTime() {
        val heard = HeardPage(); val page = listOf("حمص", "14", "متبل", "14")
        heard.pass(); assertEquals(page, page.filter(heard::fresh))
        heard.pass(); assertEquals(emptyList<String>(), page.filter(heard::fresh))
    }

    @Test fun aLineIsSaidOnceHoweverItIsSpelt() {
        val heard = HeardPage()
        assertTrue(heard.fresh("المادة الكيميائية لها تركيب محدد وثابت وتسما بالمادة"))
        heard.pass()
        assertFalse(heard.fresh("المادة الكيميائية لها تركيب محدد وثابت وتسمى بالمادة"))
        heard.pass(); assertFalse("a part of it", heard.fresh("لها تركيب محدد وثابت"))
        assertTrue(heard.fresh("77")); assertTrue("one digit makes another number", heard.fresh("27"))
        heard.pass(); assertFalse(heard.fresh("٧٧"))
    }

    @Test fun strewnLettersAreNoLine() {
        fun strewn(text: String) = TextGroundingGate.strewn(TextGroundingGate.literalTokens(text))
        assertTrue(strewn("ا ي و ع ل ا ي ي و ة ي لE"))
        assertTrue(strewn("الحم ل ل ل ل لل للالمين"))
        assertFalse(strewn("ووجدوا أنها تزداد سنة بعد سنة"))
        assertFalse(strewn("Introduction to Chemistry"))
        assertFalse(strewn("فتتحلل ال O2 إلى O3 والتي تتفاعل مع جزيئات غاز"))
        assertFalse(strewn("NOTE DI COLONIA")); assertFalse(strewn("77"))
    }

    @Test fun aNumberWithAPointIsNotTheEndOfASentence() {
        val out = ArrayList<String>()
        val sentences = Sentences(out::add)
        "الأرقام الظاهرة هي 77 لتر و7.5 قدم مكعب. ولا أرى غيرها!\n- تم".chunked(3).forEach(sentences::add)
        sentences.end()
        assertEquals(listOf("الأرقام الظاهرة هي 77 لتر و7.5 قدم مكعب.", "ولا أرى غيرها!", "تم"), out)
    }

    @Test fun noSentenceThatCallsAPlaceSafeIsSpoken() {
        // What the model said, and what it might.
        for (text in listOf("لا يوجد أي عوائق واضحة أو أشياء بارزة في مجال الرؤية المباشر.", "الطريق أمامك سالك.", "المكان آمن للمشي.", "الممر خالٍ من العوائق.", "يمكنك المشي بأمان.",
            "لا يوجد شيء واضح في يمينك أو يسارك، والمساحة أمامك تبدو فارغة ومستوية.", "الممر أمامك مفتوح.",
            "تقدر تمشي الآن.", "يمكنك عبور الشارع.", "يمكنك أن تعبر.", "ممكن تكمل طريقك.", "يمكنك العبور الآن.", "اعبر الشارع.", "تقدم إلى الأمام.", "واصل السير مباشرة.", "الطريق واضح."))
            assertTrue(text, Guard.leadsOn(text))
        for (text in listOf("أمامك عائق خشبي على يسارك.", "أمامك كرسي ولا أرى ما خلفه.", "هاتف ذكي أسود كبير.", "لافتة كتب عليها خطر.", "شركة التأمين على اليمين.", "أمامك مساحة واسعة من الجدار بلون رمادي فاتح.", "باب مفتوح على يمينك.",
            "لا أراه أمامك.", "لا أستطيع قراءته، قرّبه أو ثبّته.", "شخص يمشي على يسارك.", "خطوة إلى الأسفل أمامك.", "ممنوع العبور.", "شخص يعبر الشارع أمامك.", "لافتة كتب عليها مخرج."))
            assertFalse(text, Guard.leadsOn(text))
    }

    @Test fun aFigureInAnAnswerMustStandInThePicture() {
        val seen = setOf("77", "213", "2.7", "15", "06", "2026")
        assertEquals("سعة الثلاجة 213 لتر.", Guard.spoken("سعة الثلاجة 213 لتر.", seen))
        assertEquals("سعة الثلاجة ${PageWitness.UNCLEAR} لتر.", Guard.spoken("سعة الثلاجة 218 لتر.", seen))
        assertEquals("السعة ${PageWitness.UNCLEAR} لتر.", Guard.spoken("السعة 5 لتر.", seen))
        assertEquals("things that are counted", "أمامك 3 أكواب.", Guard.spoken("أمامك 3 أكواب.", seen))
        assertEquals("15/06/2026", Guard.spoken("15/06/2026", seen)); assertEquals(PageWitness.UNCLEAR, Guard.spoken("16/06/2026", seen))
        assertNull(Guard.spoken("تقدر تعبر الآن.", seen))
    }

    @Test fun questionsOfOneWordAreQuestions() {
        for (text in listOf("بكم؟", "وين؟", "وش هذا؟", "كم السعر")) assertTrue(text, PhoneCompanion.isQuestion(text))
        for (text in listOf("", "اه", "طيب")) assertFalse(text, PhoneCompanion.isQuestion(text))
    }

    private fun cell(text: String, x: Int, y: Int, w: Int = 90) = TextGroundingGate.OpticalLine(text, .99f, 30, TextGroundingGate.Place(x, y, x + w, y + 30))

    @Test fun aTableIsToldByItsColumns() {
        val table = listOf(cell("LITERS", 100, 50), cell("LITERS", 300, 50), cell("سعة المجمد", 90, 0, 120), cell("سعة الثلاجة", 290, 0, 120), cell("77", 120, 100, 40), cell("213", 320, 100, 50))
        val told = PrintTable.evidence(table)
        assertTrue(told, "العمود الأول من اليسار، من أعلى إلى أسفل: سعة المجمد ← LITERS ← 77" in told && "سعة الثلاجة ← LITERS ← 213" in told)
        // The same paper with the columns the other way round.
        assertTrue("سعة الثلاجة ← LITERS ← 77" in PrintTable.evidence(listOf(cell("LITERS", 100, 50), cell("LITERS", 300, 50), cell("سعة الثلاجة", 90, 0, 120), cell("سعة المجمد", 290, 0, 120), cell("77", 120, 100, 40), cell("213", 320, 100, 50))))
    }

    @Test fun aFigureIsNotGivenToSomethingThatIsNotWrittenWithIt() {
        fun label(one: String, two: String) = listOfNotNull(cell("LITERS", 100, 50), cell("LITERS", 300, 50), one.takeIf(String::isNotEmpty)?.let { cell(it, 90, 0, 120) },
            two.takeIf(String::isNotEmpty)?.let { cell(it, 290, 0, 120) }, cell("77", 120, 100, 40), cell("213", 320, 100, 50))
        val answer = "سعة الثلاجة باللتر هي 77 لتر."
        assertEquals("the headings cannot be read", listOf("77", "213"), PrintTable.unbound(answer, label("", "")))
        assertEquals("it stands under another", listOf("77", "213"), PrintTable.unbound(answer, label("سعة المجمد", "سعة الثلاجة")))
        assertNull("it stands there", PrintTable.unbound(answer, label("سعة الثلاجة", "سعة المجمد")))
        assertNull("with the article or without", PrintTable.unbound("العبوة الكبيرة بـ 77 ريال.", label("عبوة كبيرة", "عبوة صغيرة")))
        assertNull("all of them are told", PrintTable.unbound("أرى 77 و213 لتر.", label("", "")))
        assertNull("no table", PrintTable.unbound("السعر 77 ريال.", listOf(cell("السعر 77 ريال", 0, 0, 300))))
    }

    @Test fun aListOfNamesAndFiguresIsToldRowByRow() {
        // As the reader gives it: first the one column, then the other.
        val read = listOf(cell("الحقائق الغذائية", 908, 241, 200), cell("الدهون", 1035, 395, 71), cell("السكريات", 1011, 484, 96), cell("البروتين", 1023, 535, 83),
            cell("6.3 جم", 694, 390, 78), cell("9.4 جم", 694, 480, 78), cell("4.8 جم", 689, 529, 84))
        assertEquals(listOf("الحقائق الغذائية", "الدهون 6.3 جم", "السكريات 9.4 جم", "البروتين 4.8 جم"), PrintTable.rows(read).map { it.text })
        val receipt = listOf(cell("Bread", 100, 0), cell("Milk", 100, 50), cell("Cheese", 100, 100), cell("1", 300, 0, 20), cell("4.50", 400, 0, 60), cell("2", 300, 50, 20), cell("23.90", 400, 50, 60), cell("1", 300, 100, 20), cell("17.25", 400, 100, 60))
        assertEquals(listOf("Bread 1 4.50", "Milk 2 23.90", "Cheese 1 17.25"), PrintTable.rows(receipt).map { it.text })
        // Headings above their figures are no such list.
        val label = listOf(cell("سعة المجمد", 90, 0, 120), cell("LITERS", 100, 50), cell("77", 120, 100, 40), cell("سعة الثلاجة", 290, 0, 120), cell("LITERS", 300, 50), cell("213", 320, 100, 50), cell("kWh", 500, 50), cell("308", 520, 100, 50))
        assertEquals(label, PrintTable.rows(label))
    }

    @Test fun runningTextIsNoTable() {
        val text = listOf(cell("Introduction to Chemistry", 100, 0, 400), cell("الكيمياء هي دراسة المادة", 90, 50, 420), cell("غاز الأوزون", 380, 100, 130), cell("النقية", 440, 150, 70))
        assertEquals(text.joinToString("\n") { it.text }, PrintTable.evidence(text))
    }
}
