package com.abdullah.visionbridge.data.phone

/** Gives an answer out sentence by sentence as it comes in, so that the first is heard while the rest is being thought of. */
internal class Sentences(private val out: (String) -> Unit) {
    private val now = StringBuilder()

    fun add(piece: String) {
        for (c in piece) {
            // A point ends a sentence when something else than a digit follows it: "7.5 قدم" is one thing.
            if (c == '\n' || c.isWhitespace() && now.length > SHORTEST && now.last() in ENDS) end() else now.append(c)
        }
    }

    fun end() {
        val text = now.toString().trim().trimStart('-', '*', '•', ' ')
        now.clear()
        if (text.any(Char::isLetterOrDigit)) out(text)
    }

    private companion object { const val ENDS = ".!؟?"; const val SHORTEST = 12 }
}

/**
 * What the language model may not say, however it was asked not to.
 *
 * Told never to, it still said of a wall "there are no clear obstacles" and of the next that the way "seems empty and level". What it
 * does not see is no proof that nothing is there, and someone may walk on the strength of it. Nor may it say "you can walk now". Such
 * a sentence is not spoken. And a figure it gives is spoken only if the other reader saw it in the picture.
 */
internal object Guard {
    private const val END = "(?![\\p{L}])"
    private const val BEGIN = "(?<![\\p{L}])"
    private val NOTHING_THERE = Regex("$BEGIN(لا|ولا|ليس|ليست|دون|بدون|خال|خالي|خالية|خالٍ)$END.{0,30}(عوائق|عائق|عقبات|خطر|مخاطر|أخطار|حواجز|حاجز)")
    private val EMPTY = Regex("(المساحة|الطريق|المكان|الممر|الأرض|الأرضية|المسار|المجال|الشارع).{0,40}$BEGIN(فارغ|فارغة|خالٍ|خال|خالي|خالية|مستوية|مستوٍ|مفتوح|مفتوحة|واضح|واضحة|نظيف)$END|(لا يوجد|لا توجد|ليس هناك|لا أرى) (أي )?(شيء|أشياء)$END")
    private val SAFE = Regex("$BEGIN(آمن|آمنة|آمنًا|امن|امنة|بأمان|بامان|سالك|سالكة|سلامتك)$END")
    private val MAY_GO = Regex("$BEGIN(تقدر|بتقدر|يمكنك|يمكن|تستطيع|بإمكانك|ممكن|لك أن|مسموح|الآن وقت).{0,20}$BEGIN((ال|لل|بال)?(مشي|سير|عبور|تقدم|تحرك|حركة|مرور|نزول|صعود|دخول|خروج|متابعة|مواصلة)|(ت|ان |أن ت)?(مشي|تمشي|سير|تسير|عبر|تعبر|تقدم|تتقدم|تتحرك|مر|تمر|نزل|تنزل|صعد|تصعد|كمل|تكمل|تكمّل|واصل|تواصل|دخل|تدخل|خرج|تخرج))$END")
    private val GO = Regex("$BEGIN(امش|امشِ|امشي|اعبر|سر|تقدم|تقدّم|واصل|تابع|أكمل|اكمل|كمّل|كمل|تحرك|تحرّك|انزل|اصعد)$END ?(?=(السير|المشي|طريقك|الطريق|للأمام|إلى|الى|على|مباشرة|خطوة|خطوات|يمين|يسار|الشارع|الدرج|الآن|$|[.!،]))")

    fun leadsOn(text: String): Boolean = listOf(NOTHING_THERE, EMPTY, SAFE, MAY_GO, GO).any { it.containsMatchIn(text) }

    private val COUNTED = Regex("(لتر|مل|ملل|ملغ|ملجم|جم|غرام|جرام|كجم|كيلو|سم|متر|ريال|هللة|درهم|دينار|دولار|حبة|حبات|قرص|أقراص|كبسولة|مرة|مرات|يوم|أيام|ساعة|ساعات|شهر|سنة|%|٪|ml|mg|g|kg|l)($END|$)", RegexOption.IGNORE_CASE)
    private val FIGURE = Regex("[+-]?[0-9٠-٩]+(?:[.,٫٬:/-][0-9٠-٩]+)*")

    /**
     * [sentence] as it may be spoken, or null. A figure that is not among [seen] is called unclear, but for a small count of things,
     * "3 أكواب", which is not read but counted.
     */
    fun spoken(sentence: String, seen: Set<String>): String? {
        if (leadsOn(sentence)) return null
        return FIGURE.replace(sentence) { found ->
            val parts = PageWitness.figures(found.value)
            val counted = parts.size == 1 && parts[0].length == 1 && !COUNTED.matchesAt(sentence, minOf(found.range.last + 2, sentence.length)) && sentence.getOrNull(found.range.last + 1) != '%'
            if (counted || parts.isNotEmpty() && parts.all { it in seen }) found.value else PageWitness.UNCLEAR
        }
    }
}
