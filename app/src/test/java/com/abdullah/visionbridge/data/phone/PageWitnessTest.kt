package com.abdullah.visionbridge.data.phone

import com.abdullah.visionbridge.data.vision.TextGroundingGate
import org.junit.Assert.*
import org.junit.Test

class PageWitnessTest {
    private fun spoken(other: List<String>, read: List<String>, earlier: List<String> = emptyList()): List<String> {
        val hearing = PageWitness.Hearing(other, earlier)
        return read.flatMap { hearing.line(it) } + hearing.end()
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

    @Test fun whatIsReadTheSameWayInTwoLooksNeedsLessOfAWitnessButNotNone() {
        val line = "Manufactured in Kingdom of Saudi Arabia"; val again = listOf("Manufactured in Kingdom of Saudi Arabla")
        val little = listOf("Mnofactd in gi of Aabi", "405")
        assertEquals(emptyList<String>(), spoken(little, listOf(line)))
        assertEquals(listOf(line), spoken(little, listOf(line), again))
        assertEquals("made up twice", emptyList<String>(), spoken(listOf("ww", "405"), listOf(line), again))
    }

    @Test fun aLineIsSaidOnceHoweverItIsSpelt() {
        val heard = HeardPage()
        assertTrue(heard.fresh("المادة الكيميائية لها تركيب محدد وثابت وتسما بالمادة"))
        assertFalse(heard.fresh("المادة الكيميائية لها تركيب محدد وثابت وتسمى بالمادة"))
        assertFalse("a part of it", heard.fresh("لها تركيب محدد وثابت"))
        assertTrue(heard.fresh("77")); assertTrue("one digit makes another number", heard.fresh("27"))
        assertFalse(heard.fresh("٧٧"))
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
        for (text in listOf("لا يوجد أي عوائق واضحة أو أشياء بارزة في مجال الرؤية المباشر.", "الطريق أمامك سالك.", "المكان آمن للمشي.", "الممر خالٍ من العوائق.", "يمكنك المشي بأمان.",
            "لا يوجد شيء واضح في يمينك أو يسارك، والمساحة أمامك تبدو فارغة ومستوية.", "الممر أمامك مفتوح."))
            assertTrue(text, Sentences.callsItSafe(text))
        for (text in listOf("أمامك عائق خشبي على يسارك.", "أمامك كرسي ولا أرى ما خلفه.", "هاتف ذكي أسود كبير.", "لافتة كتب عليها خطر.", "شركة التأمين على اليمين.", "أمامك مساحة واسعة من الجدار بلون رمادي فاتح.", "باب مفتوح على يمينك."))
            assertFalse(text, Sentences.callsItSafe(text))
    }
}
