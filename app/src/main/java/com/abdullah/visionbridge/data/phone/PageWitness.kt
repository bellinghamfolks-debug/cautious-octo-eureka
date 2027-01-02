package com.abdullah.visionbridge.data.phone

import com.abdullah.visionbridge.data.vision.TextGroundingGate

/**
 * What of the language model's reading is spoken: what the phone's other reader bears witness to.
 *
 * The two fail differently. The language model reads whole lines the small reader strews about, and on print it cannot
 * see it goes on fluently: a plant pot on an energy label, a sentence said fifty times. The small reader never
 * makes up a sentence. So the page is believed as a whole when the other saw most of its letters, and on a page
 * it hardly recognised only the lines it recognised are. On thirteen labels, signs and receipts this kept every word the
 * model had read right; on blurred field pictures it kept the inventions back.
 */
object PageWitness {
    /** Letters and digits alone, in one spelling, so that two readings of a line can be laid side by side. */
    fun flat(text: String): String = TextGroundingGate.literalTokens(text).joinToString("") { word ->
        word.map { when (it) { 'أ', 'إ', 'آ', 'ٱ' -> 'ا'; 'ى', 'ی' -> 'ي'; 'ة' -> 'ه'; 'ک' -> 'ك'; else -> it } }.joinToString("")
    }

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
        var best = 0.0
        for (seen in other) if (seen.isNotEmpty()) {
            best = maxOf(best, alikeFlat(line, seen), if (seen.length >= line.length) within(line, seen) else within(seen, line) * seen.length / line.length)
        }
        // A line the other reader found in pieces, or in another order.
        val pairs = HashSet<String>()
        for (seen in other) for (i in 0 until seen.length - 1) pairs += seen.substring(i, i + 2)
        val own = (0 until line.length - 1).count { line.substring(it, it + 2) in pairs }
        return maxOf(best, .9 * own / (line.length - 1))
    }

    /** A reading as it comes in, line by line; says which of its lines may be spoken by now. */
    class Hearing(other: List<String>, earlier: List<String> = emptyList()) {
        private val other = other.map(::flat).filter(String::isNotEmpty)
        private val earlier = earlier.map(::flat).filter(String::isNotEmpty)
        private val waiting = ArrayList<Line>()
        private val seen = HashMap<String, Int>()
        private var borne = 0.0
        private var letters = 0
        /** Said nothing new for so long that it has lost the page. */
        var looping = false
            private set
        /** Lines kept back; another, clearer look at the page is for them. */
        val kept: List<String> get() = waiting.map { it.text }
        /** How much of the page the other reader bears out, 0 to 1. */
        val trust: Double get() = if (letters == 0) 0.0 else borne / letters

        private class Line(val text: String, val support: Double)

        /** The lines that may be spoken now that [line] has been read. */
        fun line(line: String): List<String> {
            val flat = flat(line)
            if (flat.isEmpty() || flat == "notext") return emptyList()
            val times = seen.merge(flat, 1, Int::plus)!!
            // A price or a unit may stand on a label twice; a sentence three times is the model going round.
            if (times > 2) { if (flat.length > 3) looping = true; return emptyList() }
            // Read the same way in an earlier look it is believed on less, but not on nothing: asked again about
            // much the same picture the model makes the same thing up again.
            val seenAs = support(flat, other)
            val again = seenAs >= LINE_OF_A_TRUSTED_PAGE && earlier.any { alikeFlat(flat, it) >= SAME_AGAIN }
            val support = if (again) 1.0 else seenAs
            borne += support * flat.length
            letters += flat.length
            waiting += Line(line.trim(), support)
            return release(letters >= ENOUGH_LETTERS)
        }

        /** The reading is over: what is left is judged by what the whole page came to. */
        fun end(): List<String> = release(true)

        private fun release(judged: Boolean): List<String> {
            if (!judged) return emptyList()
            val least = if (trust >= PAGE) LINE_OF_A_TRUSTED_PAGE else LINE_ALONE
            val out = waiting.filter { it.support >= least }
            waiting.removeAll(out.toSet())
            return out.map { it.text }
        }
    }

    const val PAGE = .55
    const val LINE_ALONE = .55
    const val LINE_OF_A_TRUSTED_PAGE = .3
    private const val SAME_AGAIN = .85
    /** The first line of a page alone says little about it. */
    private const val ENOUGH_LETTERS = 12
}

/** What of a page has been spoken, so that no line is said twice however often the page is looked at. */
class HeardPage {
    private val said = ArrayList<String>()
    val isEmpty: Boolean get() = said.isEmpty()

    fun forget() = said.clear()

    /** Notes [line] as spoken and returns true, or false when it was heard already. */
    fun fresh(line: String): Boolean {
        val flat = PageWitness.flat(line)
        if (flat.isEmpty() || heard(flat)) return false
        said += flat
        return true
    }

    private fun heard(line: String): Boolean = if (line.length <= SHORT) line in said
        else said.any { PageWitness.alikeFlat(line, it) >= SAME || it.length > line.length && PageWitness.within(line, it) >= PART_OF }

    private companion object {
        /** "77" and "27" differ by one letter and are not the same line. */
        const val SHORT = 4
        const val SAME = .72
        const val PART_OF = .85
    }
}
