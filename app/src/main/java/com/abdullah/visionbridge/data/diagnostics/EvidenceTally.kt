package com.abdullah.visionbridge.data.diagnostics

/**
 * Counts everything handed to the diagnostic writer and everything it kept.
 *
 * Until build 98 a sound slice refused by a full allowance, or an event whose write failed, left no
 * trace: the bundle looked whole while it was not, and a gap in a recording could be taken for a
 * silence the user heard. The tally is written into the bundle (EVIDENCE_INTEGRITY), so what is
 * missing is known, with its amount and its reason.
 */
internal class EvidenceTally {
    private class Count { var offered = 0L; var kept = 0L; val lost = linkedMapOf<String, Long>() }

    private val counts = linkedMapOf<String, Count>()
    private var worstDelayMs = 0L

    @Synchronized fun offered(kind: String, amount: Long = 1) { count(kind).offered += amount }
    @Synchronized fun kept(kind: String, amount: Long = 1) { count(kind).kept += amount }
    @Synchronized fun lost(kind: String, reason: String, amount: Long = 1) {
        val lost = count(kind).lost
        lost[reason] = (lost[reason] ?: 0L) + amount
    }
    /** How far behind the writer ran; times in the bundle are stamped at the source regardless. */
    @Synchronized fun delay(ms: Long) { if (ms > worstDelayMs) worstDelayMs = ms }

    /** What was offered but neither kept nor accounted for is still in the writer's queue. */
    @Synchronized fun summary(): Map<String, Any?> {
        val lost = counts.values.sumOf { it.lost.values.sum() }
        return mapOf("complete" to (lost == 0L), "worstWriterDelayMs" to worstDelayMs) +
            counts.map { (kind, count) ->
                kind to "offered=${count.offered} kept=${count.kept}" +
                    count.lost.entries.joinToString("") { " lost[${it.key}]=${it.value}" } +
                    (count.offered - count.kept - count.lost.values.sum()).let { if (it > 0) " queued=$it" else "" }
            }
    }

    @Synchronized fun reset() { counts.clear(); worstDelayMs = 0 }

    private fun count(kind: String) = counts.getOrPut(kind) { Count() }
}
