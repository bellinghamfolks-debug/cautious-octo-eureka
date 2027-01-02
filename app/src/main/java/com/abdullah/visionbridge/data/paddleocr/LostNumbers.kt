package com.abdullah.visionbridge.data.paddleocr

/**
 * Puts back the numbers the Arabic reader leaves out of an Arabic line.
 *
 * Of "كبسة دجاج 32" it read "كبسة دجاج", at .96, and left nothing where the price stood: of a menu it lost every price,
 * of a page on chemistry every O2. Nothing in its confidence tells of it. But both readers go over the same picture
 * of the line in the same steps, and where the one is silent the other, which knows no Arabic, reads the figure.
 * So a figure is taken from it only where the Arabic reader saw no letter at all.
 */
object LostNumbers {
    /** One character as it was read: where along the line, and how surely. */
    class Mark(val symbol: String, val step: Int, val probability: Float)

    /** Whether there is room between what was read, or before or after it, for a figure that was not. */
    fun gap(marks: List<Mark>, steps: Int): Boolean {
        val seen = marks.filter { it.symbol.isNotBlank() }
        if (seen.isEmpty()) return false
        if (seen.first().step >= AT_AN_END || steps - 1 - seen.last().step >= AT_AN_END) return true
        return seen.zipWithNext().any { (a, b) -> b.step - a.step >= BETWEEN }
    }

    /** Whether something stands in the line that neither reader could tell: a hole wider than the space between two words. */
    fun hole(marks: List<Mark>, steps: Int): Boolean {
        val seen = marks.filter { it.symbol.isNotBlank() }
        return seen.zipWithNext().any { (a, b) -> b.step - a.step >= HOLE } || seen.isNotEmpty() && (seen.first().step >= HOLE || steps - 1 - seen.last().step >= HOLE)
    }

    /**
     * The line from left to right as the picture has it, [arabic] with the figures of [latin] it is silent about; null
     * when there is nothing to put back.
     */
    fun fill(arabic: List<Mark>, latin: List<Mark>): String? {
        val seen = arabic.filter { it.symbol.isNotBlank() }
        fun under(run: List<Mark>) = seen.filter { it.step in run.first().step - 1..run.last().step + 1 }
        val found = figures(latin).filter { run ->
            val there = under(run)
            // Where it read a part of the figure only, "4" of 45 or "2" of 12, the whole takes its place.
            there.isEmpty() || there.all { it.symbol.single() in '0'..'9' } && run.count { it.symbol.single().isDigit() } > there.size &&
                run.all { it.probability >= WHOLE } && within(there, run)
        }
        if (found.isEmpty()) return null
        val replaced = found.flatMap(::under).toSet()
        val out = StringBuilder()
        val waiting = ArrayDeque(found)
        fun put(run: List<Mark>) { if (out.isNotEmpty() && !out.last().isWhitespace()) out.append(' '); run.forEach { out.append(it.symbol) }; out.append(' ') }
        for (mark in arabic) {
            while (waiting.isNotEmpty() && waiting.first().first().step <= mark.step) put(waiting.removeFirst())
            if (mark in replaced || mark.symbol.isBlank() && (out.isEmpty() || out.last().isWhitespace())) continue
            out.append(mark.symbol)
        }
        waiting.forEach(::put)
        return out.toString().trim()
    }

    /** Whether the digits [few] stand in the order they have among [all]. */
    private fun within(few: List<Mark>, all: List<Mark>): Boolean {
        val rest = all.iterator()
        return few.all { digit -> generateSequence { if (rest.hasNext()) rest.next() else null }.any { it.symbol == digit.symbol } }
    }

    /** Runs of figures, with what belongs to them: "7.5", "6:15", "O2", "15%". */
    private fun figures(marks: List<Mark>): List<List<Mark>> {
        val runs = ArrayList<MutableList<Mark>>()
        var apart = false
        for (mark in marks) {
            // Two figures in one line are two: "15%" and "10.91".
            if (mark.symbol.isBlank()) { apart = true; continue }
            val last = runs.lastOrNull().takeUnless { apart }
            apart = false
            if (last != null && mark.step - last.last().step <= TOGETHER) last += mark else runs += mutableListOf(mark)
        }
        return runs.map { run -> run.dropWhile { it.symbol in LOOSE }.dropLastWhile { it.symbol in LOOSE } }.filter { run ->
            run.any { it.symbol.single().isDigit() } && run.all { it.symbol.single().isDigit() || it.symbol.single().isUpperCase() || it.symbol in JOINED } &&
                run.all { it.probability >= EACH } && run.map { it.probability }.average() >= TOGETHER_SURE
        }
    }

    private const val BETWEEN = 5
    private const val AT_AN_END = 5
    private const val HOLE = 7
    private const val TOGETHER = 4
    private const val WHOLE = .8f
    private const val EACH = .5f
    private const val TOGETHER_SURE = .8
    private const val LOOSE = ".,:/-()'\"|"
    private const val JOINED = ".,:/-%+"
}
