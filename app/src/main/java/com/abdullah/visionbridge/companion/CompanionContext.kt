package com.abdullah.visionbridge.companion

import java.util.ArrayDeque

/** Session-only notes. Monotonic observation times survive a network handover, never an app stop. */
internal class CompanionContext {
    private data class Entry(val kind: String, val text: String, val at: Long)
    private val entries = ArrayDeque<Entry>()

    fun remember(kind: String, text: String, at: Long) {
        val value = text.trim().replace(Regex("\\s+"), " ").take(240)
        if (value.isEmpty()) return
        entries.removeAll { it.kind == kind && it.text == value }
        entries.addLast(Entry(kind, value, at))
        while (entries.size > 24) entries.removeFirst()
    }

    fun history(now: Long): String {
        entries.removeAll { now - it.at !in 0..15 * 60_000L }
        return entries.joinToString("\n") { "${it.kind}, ${(now - it.at) / 1000}s ago: ${it.text}" }
    }

    fun clear() = entries.clear()
}

/** Admission uses the clock of the actual capture, never the time an upload finished. */
internal class CompanionFrames {
    var significant = false
        private set
    private var sentAt: Long? = null
    private var previous: FloatArray? = null

    fun admit(sample: FloatArray, captured: Long, now: Long, interactive: Boolean, changed: Boolean): Boolean {
        if (now - captured !in 0..MAX_FRAME_AGE_MS) return false
        val last = sentAt
        val old = previous
        val changedCells = if (old != null && old.size == sample.size) {
            sample.indices.count { kotlin.math.abs(sample[it] - old[it]) > 14 }
        } else sample.size
        significant = changed || changedCells > sample.size / 16
        val minimum = if (interactive || significant) 1_000L else 3_000L
        if (last != null && now - last < minimum) return false
        sentAt = now
        previous = sample
        return true
    }

    fun reset() { sentAt = null; previous = null }

    companion object { const val MAX_FRAME_AGE_MS = 2_000L }
}

internal class CompanionPreferences(private val prefs: android.content.SharedPreferences) {
    private val allowed = mapOf(
        "visual_cues" to setOf("nonvisual", "high_contrast", "mixed"),
        "language" to setOf("auto", "saudi_arabic", "standard_arabic", "english"),
        "detail" to setOf("brief", "balanced", "detailed"),
        "pace" to setOf("patient", "extra_patient"),
        "directions" to setOf("left_right", "clock_face"),
    )

    fun set(name: String, value: String): Boolean {
        if (value !in allowed[name].orEmpty()) return false
        prefs.edit().putString(name, value).apply()
        return true
    }

    fun summary() = allowed.keys.mapNotNull { key -> prefs.getString(key, null)?.let { "$key=$it" } }.joinToString(", ")
    fun pauseMs() = if (prefs.getString("pace", null) == "extra_patient") 3800 else 2200
    fun clear() = prefs.edit().clear().apply()
}
