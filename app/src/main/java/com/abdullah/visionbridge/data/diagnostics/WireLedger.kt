package com.abdullah.visionbridge.data.diagnostics

/**
 * What arrived from the model and what became of it.
 *
 * Until build 96 only accepted sound was kept, so the worst fault this app has had — the first four
 * seconds of every description thrown away as a stale answer (build 87) — would have been missing
 * from the very bundle meant to show it. Every message is accounted for here with its disposition.
 * Messages with the same fate inside [WINDOW_MS] are one entry; a flag (interrupted, turnComplete…)
 * always closes the entry, so boundaries keep their exact time.
 */
internal class WireLedger(private val emit: (Map<String, Any?>) -> Unit) {
    private class Entry(val key: String, val turnId: String?, val disposition: String, val firstMs: Long) {
        var lastMs = firstMs
        var messages = 0
        var audioBytes = 0L
        val text = StringBuilder()
    }

    private var open: Entry? = null

    @Synchronized fun add(
        nowMs: Long, turnId: String?, disposition: String, audioBytes: Int, text: String, flags: List<String>,
    ) {
        val key = "$turnId/$disposition"
        open?.let { if (it.key != key || nowMs - it.firstMs >= WINDOW_MS) close(it, emptyList()) }
        val entry = open ?: Entry(key, turnId, disposition, nowMs).also { open = it }
        entry.lastMs = nowMs
        entry.messages++
        entry.audioBytes += audioBytes
        entry.text.append(text)
        if (flags.isNotEmpty()) close(entry, flags)
    }

    @Synchronized fun flush() { open?.let { close(it, emptyList()) } }

    private fun close(entry: Entry, flags: List<String>) {
        open = null
        emit(mapOf("turnId" to entry.turnId, "disposition" to entry.disposition, "messages" to entry.messages,
            "audioBytes" to entry.audioBytes, "text" to entry.text.toString().ifEmpty { null },
            "flags" to flags.joinToString(",").ifEmpty { null },
            "firstElapsedMs" to entry.firstMs, "lastElapsedMs" to entry.lastMs))
    }

    private companion object { const val WINDOW_MS = 500L }
}
