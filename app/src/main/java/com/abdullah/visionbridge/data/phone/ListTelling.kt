package com.abdullah.visionbridge.data.phone

/**
 * Tells a list, a receipt or the facts on a packet, in the order of the paper.
 *
 * The small reader has put the names and the figures together by where they stand ([PrintTable.rows]); the large one spells better
 * and is the second witness of the figures, but gives names and figures in an order of its own. So the rows are told
 * one after another: a certain one when its turn comes, any other as soon as the large reader has read it too.
 */
internal class ListTelling(private val rows: List<Row>, private val tell: (List<String>) -> Unit) {
    /** [certain]: may be told as it is. [sure]: legible, but for the figures in it. */
    class Row(val text: String, val certain: Boolean, val sure: Boolean)

    private val read = ArrayList<String>()
    private val figures = HashSet<String>()
    private var next = 0
    /** Rows left out because neither could read them. */
    var left = 0
        private set

    fun begin() = go(over = false)

    /** The large reader has read [line], which the small one bears out but for its figures. */
    fun heard(line: String, asRead: String) {
        read += line
        figures += PageWitness.figures(asRead)
        go(over = false)
    }

    fun end() {
        go(over = true)
        // What the large one read and the small one had no row for.
        val all = rows.map { PageWitness.flat(it.text) }
        tell(read.filter { line -> PageWitness.flat(line.replace(PageWitness.UNCLEAR, "")).let { flat -> flat.isNotEmpty() && all.none { PageWitness.within(flat, it) >= .6 || PageWitness.alikeFlat(flat, it) >= .6 } } })
    }

    private fun go(over: Boolean) {
        val out = ArrayList<String>()
        while (next < rows.size) {
            val row = rows[next]
            val text = if (row.certain) row.text else second(row, over) ?: if (over) { left++; "" } else break
            if (text.isNotEmpty()) out += text
            next++
        }
        if (out.isNotEmpty()) tell(out)
    }

    /** [row] with what both have read, or null while, or because, the other has not read it. */
    private fun second(row: Row, over: Boolean): String? {
        val own = PageWitness.figures(row.text)
        val at = row.text.indexOfFirst(Char::isDigit)
        val name = (if (at < 0) row.text else row.text.take(at)).trim()
        val spelt = read.filter { PageWitness.figures(it).isEmpty() && PageWitness.UNCLEAR !in it || at < 0 }.maxByOrNull { PageWitness.alike(it, name) }?.takeIf { PageWitness.alike(it, name) >= .6 }
        val met = spelt != null || name.isEmpty() || read.any { PageWitness.within(PageWitness.flat(name), PageWitness.flat(it)) >= .7 }
        if (!over && !(met && figures.containsAll(own))) return null
        if (!met && !row.sure) return null
        val best = if (spelt != null && name.isNotEmpty()) (if (at < 0) spelt else "$spelt ${row.text.drop(at)}") else row.text
        return PageWitness.withoutUnseen(best, figures)
    }
}
