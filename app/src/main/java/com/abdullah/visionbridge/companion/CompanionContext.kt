package com.abdullah.visionbridge.companion

import java.util.ArrayDeque

/**
 * Session notes outlive sockets. Photos and audio never enter this store.
 *
 * Sightings — an item, a place, where it was — can also outlive the session when the user asks for
 * it ([retentionMs] then spans days and [export]/[import] carry them to encrypted storage), so
 * "where did I leave my keys yesterday" has an answer. Conversation turns never leave the session.
 */
internal class CompanionContext {
    private data class Entry(val kind: String, val text: String, val at: Long)
    private data class Sighting(val item: String, val place: String, val detail: String, val at: Long) {
        fun searchable() = "$item $place $detail"
        fun historical(): Entry {
            val location = if (place.isBlank()) "" else " | place: $place"
            val subject = if (item.isBlank()) "" else " | item: $item"
            return Entry("Last observed", "$detail$subject$location", at)
        }
    }

    private val entries = ArrayDeque<Entry>()
    private val sightings = ArrayDeque<Sighting>()

    /** How long a sighting is kept: the session's four hours, or longer when the user asked. */
    var retentionMs: Long = SESSION_RETENTION_MS

    fun remember(kind: String, text: String, at: Long) {
        val value = compact(text, 240)
        if (value.isEmpty()) return
        entries.removeAll { it.kind == kind && it.text == value }
        entries.addLast(Entry(kind, value, at))
        while (entries.size > 24) entries.removeFirst()
    }

    fun observe(item: String, place: String, detail: String, at: Long): Boolean {
        val sighting = Sighting(compact(item, 70), compact(place, 80), compact(detail, 200), at)
        if (sighting.detail.isBlank()) return false
        val itemKey = words(sighting.item)
        val placeKey = words(sighting.place)
        sightings.removeAll { saved ->
            if (itemKey.isNotEmpty() && placeKey.isNotEmpty()) {
                words(saved.item) == itemKey && words(saved.place) == placeKey
            } else saved == sighting.copy(at = saved.at)
        }
        sightings.addLast(sighting)
        while (sightings.size > 80) sightings.removeFirst()
        return true
    }

    fun history(now: Long): String {
        prune(now)
        return render((entries.toList() + sightings.toList().takeLast(8).map { it.historical() })
            .sortedBy { it.at }.takeLast(24), now)
    }

    fun recall(query: String, place: String, now: Long): String {
        prune(now)
        val target = words(query)
        val venue = words(place)
        if (target.isEmpty() && venue.isEmpty()) return history(now)
        val matches = sightings.mapNotNull { sighting ->
            val atPlace = words(sighting.place + " " + sighting.detail)
            if (venue.isNotEmpty() && venue.none { it in atPlace }) return@mapNotNull null
            val exactItem = words(sighting.item)
            val searchable = words(sighting.searchable())
            if (target.isNotEmpty() && target.none { it in searchable }) return@mapNotNull null
            val score = target.count { it in searchable } + 2 * target.count { it in exactItem } + venue.count { it in atPlace }
            sighting to score
        }.sortedWith(compareByDescending<Pair<Sighting, Int>> { it.second }.thenByDescending { it.first.at })
        return render(matches.take(5).map { it.first.historical() }, now)
    }

    private fun prune(now: Long) {
        entries.removeAll { now - it.at !in 0..15 * 60_000L }
        sightings.removeAll { now - it.at !in 0..retentionMs }
    }

    private fun render(items: List<Entry>, now: Long): String =
        items.joinToString("\n") { "${it.kind}, ${ago(now - it.at)}: ${it.text}" }

    private fun ago(ms: Long): String {
        val seconds = ms / 1000
        return when {
            seconds < 3_600 -> "${seconds}s ago"
            seconds < 86_400 -> "${seconds / 3_600}h ago"
            else -> "${seconds / 86_400} days ago"
        }
    }

    /** Sightings with wall-clock times, for encrypted storage between sessions. */
    fun export(nowElapsed: Long, nowEpoch: Long): String {
        prune(nowElapsed)
        return org.json.JSONArray(sightings.map { sighting ->
            org.json.JSONObject().put("item", sighting.item).put("place", sighting.place)
                .put("detail", sighting.detail).put("epochMs", nowEpoch - (nowElapsed - sighting.at))
        }).toString()
    }

    /** Restores stored sightings onto this boot's clock; anything unreadable is skipped. */
    fun import(json: String, nowElapsed: Long, nowEpoch: Long) {
        val stored = runCatching { org.json.JSONArray(json) }.getOrNull() ?: return
        for (index in 0 until stored.length()) {
            val entry = stored.optJSONObject(index) ?: continue
            val at = nowElapsed - (nowEpoch - entry.optLong("epochMs", nowEpoch))
            observe(entry.optString("item"), entry.optString("place"), entry.optString("detail"), at)
        }
        prune(nowElapsed)
    }

    private fun compact(text: String, max: Int) = text.trim().replace(WHITESPACE, " ").take(max)

    private fun words(text: String): Set<String> {
        val normalized = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKD)
            .lowercase(java.util.Locale.ROOT).replace(MARKS, "").replace('ى', 'ي')
        return WORDS.findAll(normalized).map { match ->
            val word = match.value
            if (word.startsWith("ال") && word.length > 4) word.substring(2) else word
        }.filter { it.length >= 2 && it !in SEARCH_STOP_WORDS }.toSet()
    }

    fun clear() {
        entries.clear()
        sightings.clear()
    }

    companion object {
        const val SESSION_RETENTION_MS = 4 * 60 * 60_000L
        const val WEEK_RETENTION_MS = 7 * 24 * 60 * 60_000L
        private val WHITESPACE = Regex("\\s+")
        private val MARKS = Regex("[\\p{M}ـ]")
        private val WORDS = Regex("[\\p{L}\\p{N}]+")
        private val SEARCH_STOP_WORDS = setOf("the", "a", "an", "at", "near", "on", "in", "of", "في", "على", "من", "عند", "هذا", "هذي")
    }
}
/** Admission uses the clock of the actual capture, never the time an upload finished. */
internal class CompanionFrames {
    var significant = false
        private set
    private var sentAt: Long? = null
    private var previous: FloatArray? = null

    fun admit(
        sample: FloatArray, captured: Long, now: Long, interactive: Boolean, changed: Boolean,
        fastMs: Long = 1_000L, restMs: Long = 3_000L,
    ): Boolean {
        if (now - captured !in 0..MAX_FRAME_AGE_MS) return false
        val last = sentAt
        val old = previous
        val changedCells = if (old != null && old.size == sample.size) {
            sample.indices.count { kotlin.math.abs(sample[it] - old[it]) > 14 }
        } else sample.size
        significant = changed || changedCells > sample.size / 16
        val minimum = if (interactive || significant) fastMs else restMs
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
        "memory" to setOf("session", "week"),
        "approach_alert" to setOf("off", "on"),
    )

    fun set(name: String, value: String): Boolean {
        if (value !in allowed[name].orEmpty()) return false
        prefs.edit().putString(name, value).apply()
        return true
    }

    fun summary() = allowed.keys.mapNotNull { key -> prefs.getString(key, null)?.let { "$key=$it" } }.joinToString(", ")
    fun pauseMs() = if (prefs.getString("pace", null) == "extra_patient") 3800 else 2200
    /** Sightings kept, encrypted, between sessions: only when the user asked for it. */
    fun remembersAcrossSessions() = prefs.getString("memory", null) == "week"
    /** The local approach tone: experimental, off unless switched on. */
    fun approachAlert() = prefs.getString("approach_alert", null) == "on"
    /** Self-management and state tones: the user's switches in settings, on unless turned off. */
    fun autopilot() = prefs.getBoolean(AUTOPILOT, true)
    fun tones() = prefs.getBoolean(TONES, true)
    fun clear() {
        val autopilot = autopilot()
        val tones = tones()
        prefs.edit().clear().putBoolean(AUTOPILOT, autopilot).putBoolean(TONES, tones).apply()
    }

    companion object {
        const val AUTOPILOT = "autopilot"
        const val TONES = "state_tones"
    }
}
