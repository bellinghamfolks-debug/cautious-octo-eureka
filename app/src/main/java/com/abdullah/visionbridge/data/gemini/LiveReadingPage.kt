package com.abdullah.visionbridge.data.gemini

import com.abdullah.visionbridge.data.vision.TextGroundingGate

/**
 * What the listener has heard of the page in front of the camera, kept across reading turns.
 *
 * A turn is one image. The page outlives it: the hand moves a little, the visual tracker calls a
 * new target, a time budget runs out, and the next image shows the same print. In the 06 Dec 2026
 * bundle that boundary is where words went missing: "NOIR EXTREME" was sent to the voice 0.25 s
 * before a gradual pan retired the turn, its audio never played, and the next turn started the
 * label again from "TOM FORD". The page decides by the print itself:
 *
 *  * the same print continues: lines already heard are skipped, anything unheard — including a
 *    phrase that was cut off or never played — is read;
 *  * different print is a new page: old speech stops and the new page is read from the top;
 *  * coming back to an earlier page after another one was read starts it again.
 *
 * Lines count as heard only once their audio fully played, so nothing is lost by being skipped.
 */
internal class LiveReadingPage {
    private val heard = mutableListOf<List<String>>()
    private val seen = mutableListOf<List<String>>()

    /**
     * The page set aside by the last NEW_PAGE decision, kept for the rest of that turn. The decision
     * is made on the first legible line, which can be a line the previous turn never reached: on
     * the chemistry page "ملخص كيمياء" decided a new page, and "Introduction to Chemistry / النقية /
     * غاز الأوزون" was read a second time. A later line of the same turn that matches the set-aside
     * page brings it back.
     */
    private val priorHeard = mutableListOf<List<String>>()
    private val priorSeen = mutableListOf<List<String>>()
    private var revivable = false

    /** True while a visual change is waiting for print to confirm or refute it. */
    var pendingChange = false
        private set
    private var changeAtMs = 0L
    private var printSinceChange = false

    val isEmpty: Boolean get() = heard.isEmpty() && seen.isEmpty()

    /** Distinct lines seen on this page so far. */
    val seenLines: Int get() = seen.size

    /** Whether the end of this page has been announced; a new page starts over. */
    var endAnnounced = false

    /** Whether the user was asked to come closer on this page; said once per page. */
    var closerSuggested = false

    enum class Decision { SAME_PAGE, NEW_PAGE }

    /** The tracker reported a new target; the next legible print settles what it was. */
    fun visualChange(nowMs: Long) {
        if (!pendingChange) {
            pendingChange = true
            changeAtMs = nowMs
            printSinceChange = false
        }
    }

    /**
     * Classifies the first legible lines of a turn. Lines are recorded as seen either way.
     *
     * After a visual change with nothing legible for [RETURN_AFTER_MS], the user has looked away
     * and come back, which is a new visit even to the same print.
     */
    fun observe(lines: List<String>, nowMs: Long): Decision {
        val keys = lines.map(TextGroundingGate::literalTokens).filter { it.isNotEmpty() }
        if (keys.isEmpty()) return Decision.SAME_PAGE
        val returning = pendingChange && !printSinceChange && nowMs - changeAtMs >= RETURN_AFTER_MS
        val overlapping = keys.any { key -> (seen + heard).any { known -> sameLine(known, key) } }
        val decision = if (isEmpty || (overlapping && !returning)) Decision.SAME_PAGE else Decision.NEW_PAGE
        revivable = false
        priorHeard.clear()
        priorSeen.clear()
        if (decision == Decision.NEW_PAGE) {
            // Coming back after looking away is a deliberate new visit; it is never revived.
            if (!returning) {
                priorHeard += heard
                priorSeen += seen
                revivable = priorHeard.isNotEmpty() || priorSeen.isNotEmpty()
            }
            heard.clear()
            seen.clear()
            endAnnounced = false
            closerSuggested = false
        }
        if (pendingChange) printSinceChange = true
        pendingChange = false
        keys.forEach { key -> if (seen.none { it == key }) seen += key }
        while (seen.size > MAX_LINES) seen.removeAt(0)
        return decision
    }

    /**
     * Records further lines of a page already classified this turn. Returns true when one of them
     * belongs to the page this turn's decision set aside, which is then the page again: what was
     * heard of it stays heard.
     */
    fun see(lines: List<String>): Boolean {
        val keys = lines.map(TextGroundingGate::literalTokens).filter { it.isNotEmpty() }
        var revived = false
        if (revivable && keys.any { key -> (priorSeen + priorHeard).any { known -> sameLine(known, key) } }) {
            priorHeard.forEach { key -> if (heard.none { it == key }) heard += key }
            priorSeen.forEach { key -> if (seen.none { it == key }) seen += key }
            revivable = false
            revived = true
        }
        keys.forEach { key -> if (seen.none { it == key }) seen += key }
        while (seen.size > MAX_LINES) seen.removeAt(0)
        while (heard.size > MAX_LINES) heard.removeAt(0)
        return revived
    }

    /** True when [line] (or a re-recognition of it) has already been heard in full. */
    fun wasHeard(line: String): Boolean {
        val key = TextGroundingGate.literalTokens(line)
        return key.isEmpty() || heard.any { sameLine(it, key, strict = true) }
    }

    fun markHeard(keys: List<List<String>>) {
        keys.filter { it.isNotEmpty() }.forEach { key -> if (heard.none { it == key }) heard += key }
        while (heard.size > MAX_LINES) heard.removeAt(0)
    }

    fun clear() {
        heard.clear()
        seen.clear()
        priorHeard.clear()
        priorSeen.clear()
        revivable = false
        endAnnounced = false
        closerSuggested = false
        pendingChange = false
        printSinceChange = false
    }

    companion object {
        const val RETURN_AFTER_MS = 4_000L
        private const val MAX_LINES = 240

        /**
         * Two recognitions of one printed line. Exact token lists, one containing the other when
         * the shorter side has substance, or most tokens shared. [strict] is for skipping a line
         * as already heard, which must not swallow a shorter line of its own. "TOMFORD" against "TOM FORD"
         * matches by its joined letters.
         */
        internal fun sameLine(a: List<String>, b: List<String>, strict: Boolean = false): Boolean {
            if (a == b) return true
            val joinedA = a.joinToString("")
            val joinedB = b.joinToString("")
            val shorter = minOf(joinedA.length, joinedB.length)
            // Skipping a line as heard needs it to be most of what was heard; "CFCS" alone is its
            // own line even after "CFCS في الجو" was read.
            val substantial = !strict || shorter * 10 >= maxOf(joinedA.length, joinedB.length) * 6
            if (shorter >= 4 && substantial && (joinedA.contains(joinedB) || joinedB.contains(joinedA))) return true
            if (a.size < 2 || b.size < 2) return false
            val shared = a.toSet().intersect(b.toSet()).size.toDouble()
            return shared / minOf(a.toSet().size, b.toSet().size) >= .75
        }
    }
}
