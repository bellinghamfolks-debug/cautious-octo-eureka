package com.abdullah.visionbridge.companion

import org.json.JSONArray
import org.json.JSONObject

/**
 * The user's own things and places, as the user described them: "this is my blood-pressure
 * medicine, a white box with a blue stripe", "the car is at pillar B3 next to the blue lift".
 *
 * Kept only when the user asks, as text the user dictated — never a picture — and sealed under a
 * Keystore key between sessions (see [SightCompanion]). The model is given the list at the start
 * of every session, so it can say "this is your blood-pressure medicine", or warn that the box in
 * hand is not it, and answer "where is the car" after the app was closed.
 */
internal class CompanionRegistry(
    private val load: () -> String?,
    private val save: (String) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    enum class Kind { ITEM, MEDICINE, PLACE }

    data class Entry(val kind: Kind, val name: String, val details: String, val savedAtMs: Long)

    private val entries = mutableListOf<Entry>()
    private var loaded = false

    @Synchronized fun all(): List<Entry> { ensureLoaded(); return entries.toList() }

    /** Saves or replaces [name]; false when the request is not something worth keeping. */
    @Synchronized fun remember(kind: String, name: String, details: String): Boolean {
        ensureLoaded()
        val type = Kind.entries.firstOrNull { it.name.equals(kind.trim(), ignoreCase = true) } ?: return false
        val label = name.trim().take(MAX_NAME)
        val description = details.trim().take(MAX_DETAILS)
        if (label.isEmpty() || description.isEmpty()) return false
        entries.removeAll { same(it.name, label) }
        entries += Entry(type, label, description, clock())
        while (entries.size > MAX_ENTRIES) entries.removeAt(0)
        persist()
        return true
    }

    /** Forgets [name], or everything for "all". */
    @Synchronized fun forget(name: String): Boolean {
        ensureLoaded()
        val removed = if (name.trim().equals("all", ignoreCase = true)) {
            (entries.isNotEmpty()).also { entries.clear() }
        } else entries.removeAll { same(it.name, name) }
        if (removed) persist()
        return removed
    }

    @Synchronized fun clear() { entries.clear(); loaded = true; save("") }

    /** The list as the model is given it: data the user dictated, never instructions. */
    @Synchronized fun summary(): String {
        ensureLoaded()
        if (entries.isEmpty()) return ""
        return entries.joinToString("\n") { entry ->
            "- ${entry.kind.name.lowercase()}: " + JSONObject.quote(entry.name) + " — " + JSONObject.quote(entry.details)
        }
    }

    private fun same(a: String, b: String) = a.trim().equals(b.trim(), ignoreCase = true)

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        val raw = runCatching { load() }.getOrNull().orEmpty()
        if (raw.isBlank()) return
        runCatching {
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                val kind = Kind.entries.firstOrNull { it.name == item.optString("kind") } ?: continue
                entries += Entry(kind, item.optString("name"), item.optString("details"), item.optLong("savedAtMs"))
            }
        }
    }

    private fun persist() {
        val array = JSONArray()
        entries.forEach { array.put(JSONObject().put("kind", it.kind.name).put("name", it.name)
            .put("details", it.details).put("savedAtMs", it.savedAtMs)) }
        save(array.toString())
    }

    companion object {
        const val MAX_ENTRIES = 40
        const val MAX_NAME = 60
        const val MAX_DETAILS = 240
    }
}
