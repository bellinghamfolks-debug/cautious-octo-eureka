package com.abdullah.visionbridge.data.phone

import com.abdullah.visionbridge.data.vision.TextGroundingGate

/**
 * The exact print as it is told to the language model: with its columns, when it stands in columns.
 *
 * As one list, "77, 213, 308" lost what each of them stood under, and asked for the refrigerator the model gave the freezer's figure. Lines
 * that stand below one another and apart from the rest are one column, whatever the language: it is the place on the paper that
 * decides, and the script only the order in which they are told.
 */
internal object PrintTable {
    private class Cell(val text: String, val place: TextGroundingGate.Place, val line: TextGroundingGate.OpticalLine? = null)

    /**
     * [lines] with each name and the figure across from it made one line, when the print is a list of that kind: "السكريات 9.4 جم".
     *
     * The page is read column by column, which is right for a page, and of a list of nutrition facts told all the names and
     * after them all the figures. Who sees the paper puts them together; who listens cannot.
     */
    fun rows(lines: List<TextGroundingGate.OpticalLine>): List<TextGroundingGate.OpticalLine> {
        val cells = lines.mapNotNull { line -> line.place?.let { Cell(line.text.trim(), it, line) } }
        if (cells.size != lines.size || cells.size < 5) return lines
        fun figure(cell: Cell) = cell.text.any(Char::isDigit) && cell.text.count(Char::isLetter) <= 6
        val figures = cells.filter(::figure); val names = cells.filter { !figure(it) }
        if (figures.size < 3 || names.size < 3) return lines
        // Each figure to the name on its level, if there is one beside it and none between.
        val of = figures.associateWith { f -> names.filter { level(it, f) && (it.place.left >= f.place.right || it.place.right <= f.place.left) }.minByOrNull { minOf(kotlin.math.abs(it.place.left - f.place.right), kotlin.math.abs(f.place.left - it.place.right)) } }
        // A list, and not a heading that happens to stand beside something: most figures have a name, and no name many figures.
        if (of.values.count { it != null } < figures.size * .7 || of.values.filterNotNull().groupBy { it }.values.any { it.size > 3 } || of.values.filterNotNull().distinct().size < 3) return lines
        val withFigures = of.entries.filter { it.value != null }.groupBy({ it.value!! }, { it.key })
        val joined = withFigures.values.flatten().toSet()
        return cells.filter { it !in joined }.map { name ->
            val own = withFigures[name] ?: return@map name.line!!
            val arabic = name.text.any { it in '\u0600'..'\u06FF' }
            val row = listOf(name) + if (arabic) own.sortedByDescending { it.place.left } else own.sortedBy { it.place.left }
            TextGroundingGate.OpticalLine(row.joinToString(" ") { it.text }, row.minOf { it.line!!.confidence }, name.line!!.heightPx,
                TextGroundingGate.Place(row.minOf { it.place.left }, name.place.top, row.maxOf { it.place.right }, name.place.bottom, name.place.pictureX, name.place.pictureY))
        }
    }

    fun evidence(lines: List<TextGroundingGate.OpticalLine>): String {
        val cells = lines.mapNotNull { line -> line.place?.let { Cell(line.text.trim(), it) } }
        val columns = if (cells.size == lines.size) columns(cells) else emptyList()
        if (columns.size < 2) return lines.joinToString("\n") { it.text.trim() }
        val left = columns.minOf { c -> c.minOf { it.place.left } }; val wide = columns.maxOf { c -> c.maxOf { it.place.right } } - left
        // What runs across several columns belongs to none of them.
        val inColumns = columns.flatten().toSet()
        val across = cells.filter { it !in inColumns }.sortedBy { it.place.top }
        return buildString {
            if (across.isNotEmpty()) append("فوق الأعمدة أو حولها: ").append(across.joinToString("، ") { it.text }).append("\n")
            columns.forEachIndexed { i, column ->
                if (i > 0) append("\n")
                append("العمود ").append(name(i, columns.size)).append(" من اليسار، من أعلى إلى أسفل: ").append(column.sortedBy { it.place.top }.joinToString(" ← ") { it.text })
            }
        }.also { check(wide >= 0) }
    }

    /**
     * When [sentence] gives one figure of several that stand side by side, and names something that is not written with it: those
     * figures. On a field picture the headings of an energy label could not be read, and asked for the refrigerator's capacity
     * the model gave the freezer's, as a fact. Null when the sentence may stand.
     */
    fun unbound(sentence: String, lines: List<TextGroundingGate.OpticalLine>): List<String>? {
        val given = PageWitness.figures(sentence).distinct()
        if (given.size != 1) return null
        val cells = lines.mapNotNull { line -> line.place?.let { Cell(line.text.trim(), it) } }
        val beside = cells.firstOrNull { given[0] in PageWitness.figures(it.text) }?.let { one ->
            // Figures alone in one row are as good as columns, with nothing above them that could be read.
            cells.filter { it.text.none(Char::isLetter) && level(it, one) }.takeIf { it.size > 1 && one in it }?.map(::listOf) }
        val columns = columns(cells).takeIf { found -> found.any { column -> column.any { given[0] in PageWitness.figures(it.text) } } } ?: beside ?: return null
        val own = columns.first { column -> column.any { given[0] in PageWitness.figures(it.text) } }
        // Written with it: in its column, or in its row beside the columns.
        val cell = own.first { given[0] in PageWitness.figures(it.text) }
        val row = cells.filter { it !== cell && level(it, cell) && it.text.none(Char::isDigit) }
        val written = (own + row).flatMap { words(it.text) }
        if (words(sentence).any { said -> written.any { PageWitness.alikeFlat(said, it) >= .75 } }) return null
        return columns.map { column -> column.sortedBy { it.place.top }.flatMap { PageWitness.figures(it.text) }.firstOrNull() }.filterNotNull().distinct().takeIf { it.size > 1 }
    }

    private fun level(a: Cell, b: Cell) = minOf(a.place.bottom, b.place.bottom) - maxOf(a.place.top, b.place.top) > minOf(a.place.bottom - a.place.top, b.place.bottom - b.place.top) / 2

    /** What a thing may be called by: no units, no small words, no article. */
    private fun words(text: String): List<String> = TextGroundingGate.literalTokens(text).filter { it.all(Char::isLetter) }
        .map { PageWitness.flat(it).removePrefix("بال").removePrefix("ال") }.filter { it.length >= 3 && it !in COMMON }
    private val COMMON = setOf("لتر", "لترا", "liters", "liter", "kwh", "sar", "ريال", "ملغ", "ملجم", "جرام", "سعه", "هذا", "هذه", "هيه", "رقم", "قيمه", "قيمته", "سعر", "سعره", "سعرها", "مكتوب", "تظهر", "صوره", "يبلغ", "تبلغ", "قدره", "قدرها", "feet", "cubic", "مكعب", "قدم", "the", "capacity")

    private fun name(i: Int, of: Int) = listOf("الأول", "الثاني", "الثالث", "الرابع", "الخامس", "السادس").getOrElse(i) { "${i + 1}" } + if (i == of - 1) " والأخير" else ""

    /** Cells by column from left to right; empty when this is no table. */
    private fun columns(cells: List<Cell>): List<List<Cell>> {
        if (cells.size < 4) return emptyList()
        // Wide lines join columns that are apart without them.
        val widths = cells.map { it.place.right - it.place.left }.sorted()
        val narrow = cells.filter { it.place.right - it.place.left <= widths[widths.size / 2] * 5 / 2 }.sortedBy { it.place.left }
        val groups = ArrayList<MutableList<Cell>>(); var end = Int.MIN_VALUE
        for (cell in narrow) {
            if (cell.place.left > end) groups += mutableListOf(cell) else groups.last() += cell
            end = maxOf(end, cell.place.right)
        }
        val columns = groups.filter { it.size >= 2 }
        // Words set apart in running text are not a table: in one there are figures, in two columns or more.
        return if (columns.size >= 2 && columns.count { column -> column.any { it.text.any(Char::isDigit) } } >= 2) columns else emptyList()
    }
}
