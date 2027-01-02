package com.abdullah.visionbridge.data.phone

import com.abdullah.visionbridge.data.vision.TextGroundingGate

/**
 * What of the language model's reading is spoken: what the phone's other reader bears witness to.
 *
 * The two fail differently. The language model reads whole lines the small reader strews about, and on print it cannot
 * see it goes on fluently: a plant pot on an energy label, a sentence said fifty times. The small reader never
 * makes up a sentence. So a line is spoken when half of it was seen by the other, each line on its own, and by what the other saw in the
 * same part of the picture: letters of another column are no witness.
 *
 * A figure needs more. "213" and "218" differ by one letter of eleven, and one of them is wrong. Only a figure both have read the same way is
 * spoken; for any other the listener is told that it is not clear. A "not" that only one of them read keeps the line back.
 */
object PageWitness {
    /** Letters and digits alone, in one spelling, so that two readings of a line can be laid side by side. */
    fun flat(text: String): String = TextGroundingGate.literalTokens(text).joinToString("", transform = ::spelt)

    private fun spelt(word: String): String =
        word.map { when (it) { 'أ', 'إ', 'آ', 'ٱ' -> 'ا'; 'ى', 'ی' -> 'ي'; 'ة' -> 'ه'; 'ک' -> 'ك'; else -> it } }.joinToString("")

    /** How alike two readings of one line are, 1 for the same letters. */
    fun alike(a: String, b: String): Double = alikeFlat(flat(a), flat(b))

    internal fun alikeFlat(a: String, b: String): Double =
        if (a.isEmpty() || b.isEmpty()) 0.0 else 1 - distance(a, b, anywhere = false).toDouble() / maxOf(a.length, b.length)

    /** How much of [a] is found, in order, somewhere within [b]. */
    internal fun within(a: String, b: String): Double =
        if (a.isEmpty() || b.isEmpty()) 0.0 else (1 - distance(a, b, anywhere = true).toDouble() / a.length).coerceAtLeast(0.0)

    private fun distance(a: String, b: String, anywhere: Boolean): Int {
        var row = IntArray(b.length + 1) { if (anywhere) 0 else it }
        for (i in 1..a.length) {
            val next = IntArray(b.length + 1)
            next[0] = i
            for (j in 1..b.length) next[j] = minOf(row[j] + 1, next[j - 1] + 1, row[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            row = next
        }
        return if (anywhere) row.min() else row.last()
    }

    /** The share of [line] the [other] reader's lines bear out. Both already [flat]. */
    internal fun support(line: String, other: List<String>): Double {
        if (line.isEmpty()) return 0.0
        if (line.length < 2) return if (line in other) 1.0 else 0.0
        val best = other.maxOfOrNull { supportBy(line, it) } ?: 0.0
        // A line the other reader found in pieces, or in another order.
        val pairs = HashSet<String>()
        for (seen in other) for (i in 0 until seen.length - 1) pairs += seen.substring(i, i + 2)
        val own = (0 until line.length - 1).count { line.substring(it, it + 2) in pairs }
        return maxOf(best, .9 * own / (line.length - 1))
    }

    private fun supportBy(line: String, seen: String): Double = if (seen.isEmpty()) 0.0 else
        maxOf(alikeFlat(line, seen), if (seen.length >= line.length) within(line, seen) else within(seen, line) * seen.length / line.length)

    /** The figures of [text], each as it is written but for the kind of its digits: "7.5" is neither "75" nor "7". */
    internal fun figures(text: String): List<String> = TextGroundingGate.literalTokens(text).filter { t -> t.any(Char::isDigit) }.map { it.trimStart('+') }

    private val NOT = setOf("لا", "ولا", "لم", "لن", "ليس", "ليست", "غير", "بدون", "دون", "ممنوع", "يمنع", "not", "no", "never", "without", "don", "non")
    internal fun denials(text: String): List<String> = TextGroundingGate.literalTokens(text).map(::spelt).filter { it in NOT }

    /** Whether two readings say the same: in figures and denials to the letter, in the rest nearly. */
    internal fun sameFacts(a: String, b: String): Boolean = figures(a) == figures(b) && denials(a).size == denials(b).size

    const val UNCLEAR = "رقم غير واضح"
    private val FIGURE = Regex("[+-]?[0-9٠-٩]+(?:[.,٫٬][0-9٠-٩]+)*")

    /**
     * [line] with [UNCLEAR] in the place of every figure that is not among the [seen]. A single digit that hangs on a letter, as in O2,
     * is part of a name and stands.
     */
    internal fun withoutUnseen(line: String, seen: Set<String>): String = FIGURE.replace(line) { found ->
        val figure = figures(found.value).singleOrNull() ?: found.value
        val before = line.getOrNull(found.range.first - 1)
        when {
            figure in seen -> found.value
            figure.length == 1 && before != null && before.isLetter() -> found.value
            else -> if (before != null && !before.isWhitespace()) " $UNCLEAR" else UNCLEAR
        }
    }

    /** A reading as it comes in, line by line; says what of it may be spoken. */
    class Hearing(other: List<String>) {
        private val lines = other.filter { flat(it).isNotEmpty() }
        private val other = lines.map(::flat)
        private val seen = lines.flatMap(::figures).toSet()
        private val times = HashMap<String, Int>()
        private var borne = 0.0
        private var letters = 0
        /** Said nothing new for so long that it has lost the page. */
        var looping = false
            private set
        /** How many lines were kept back, or had a figure kept back; another, clearer look at the page is for them. */
        var kept = 0
            private set
        /** How much of the page the other reader bears out, 0 to 1. */
        val trust: Double get() = if (letters == 0) 0.0 else borne / letters

        /** What may be said of [line], or null. */
        fun line(line: String): String? {
            val flat = flat(line)
            if (flat.isEmpty() || flat == "notext") return null
            // A price or a unit may stand on a label twice; a sentence three times is the model going round.
            val often = times.merge(flat, 1, Int::plus)!!
            if (often > (if (flat.length > 3) 2 else 8)) { if (flat.length > 3) looping = true; return null }
            val support = support(flat, other)
            borne += support * flat.length
            letters += flat.length
            if (support < LEAST || denied(line, flat)) { kept++; return null }
            val said = withoutUnseen(line.trim(), seen)
            if (said != line.trim()) kept++
            // Nothing is left of a line that was a figure alone.
            return said.takeIf { flat(it.replace(UNCLEAR, "")).isNotEmpty() || figures(line).isNotEmpty() && support >= FIGURE_ALONE }
        }

        /** Whether the line the other read in its place says the opposite. */
        private fun denied(line: String, flat: String): Boolean {
            val best = other.indices.maxByOrNull { supportBy(flat, other[it]) } ?: return false
            return supportBy(flat, other[best]) >= SAME_LINE && denials(line).size != denials(lines[best]).size
        }
    }

    const val LEAST = .5
    private const val SAME_LINE = .7
    private const val FIGURE_ALONE = .7
}

/** What of a page has been spoken, so that no line is said twice however often the page is looked at. */
class HeardPage {
    private class Said(val text: String) { val flat = PageWitness.flat(text); var met = true }
    private val said = ArrayList<Said>()
    val isEmpty: Boolean get() = said.isEmpty()

    /** Whether [lines] are, for the most part, lines of this page; null when too little was said of it to tell. */
    fun knows(lines: List<String>): Boolean? {
        val now = lines.map(PageWitness::flat).filter { it.length > SHORT }
        if (said.none { it.flat.length > SHORT } || now.isEmpty()) return null
        val all = said.map { it.flat }
        return now.count { PageWitness.support(it, all) >= .6 } >= now.size * .4
    }

    fun forget() = said.clear()

    /** A reader begins to go over the page: each line said before answers for one line of it, for a price may stand there twice. */
    fun pass() = said.forEach { it.met = false }

    /** Notes [line] as spoken and returns true, or false when it was heard already. Another figure makes it another line. */
    fun fresh(line: String): Boolean {
        val now = Said(line)
        if (now.flat.isEmpty()) return false
        said.firstOrNull { !it.met && same(now, it) }?.let { it.met = true; return false }
        said += now
        return true
    }

    private fun same(now: Said, before: Said): Boolean {
        if (now.flat.length <= SHORT) return now.flat == before.flat
        val mine = PageWitness.figures(now.text); val its = PageWitness.figures(before.text)
        if (PageWitness.alikeFlat(now.flat, before.flat) >= SAME) return PageWitness.sameFacts(now.text, before.text) ||
            // Said with its figure before, it is not said again without.
            PageWitness.UNCLEAR in now.text && its.containsAll(mine)
        return before.flat.length > now.flat.length && PageWitness.within(now.flat, before.flat) >= PART_OF && its.containsAll(mine)
    }

    private companion object {
        /** "77" and "27" differ by one letter and are not the same line. */
        const val SHORT = 4
        const val SAME = .72
        const val PART_OF = .85
    }
}
