package com.abdullah.visionbridge.data.gemini

import com.abdullah.visionbridge.data.vision.TextGroundingGate

/**
 * Compares the numbers Gemini reported with the numbers the phone read from the same image.
 *
 * The cloud reads; the phone only checks. A number is the one thing a reader can get confidently
 * wrong without sounding wrong — "2.7" and "27" are both fluent — and it is also what the on-device
 * reader is best at when the print is large enough. So a warning is raised only when the phone is
 * sure: a confident line, print at least [MIN_HEIGHT_PX] tall, and a number the cloud did not report
 * while reporting a near twin of it. Anything less certain stays silent: a false alarm about a price
 * or a dose is its own harm.
 */
internal object NumberCheck {

    data class Contradiction(val cloud: String, val device: String)

    /** Print shorter than this is where the phone's own reading is not trustworthy enough to object. */
    const val MIN_HEIGHT_PX = 18

    /** Recognition confidence the phone needs before it may contradict the cloud. */
    const val MIN_CONFIDENCE = 0.92f

    /** At most this many warnings are spoken after one reading. */
    const val MAX_WARNINGS = 2

    private val NUMBER = Regex("""[0-9٠-٩۰-۹]+(?:[.,٫٬:/][0-9٠-٩۰-۹]+)*""")

    /** Number tokens in [text], with Arabic-Indic digits written as ASCII. */
    fun numbers(text: String): List<String> = NUMBER.findAll(text).map { normalize(it.value) }.toList()

    fun normalize(token: String): String = buildString {
        for (c in token) append(
            when (c) {
                in '٠'..'٩' -> '0' + (c - '٠')
                in '۰'..'۹' -> '0' + (c - '۰')
                '٫' -> '.'
                '٬' -> ','
                else -> c
            },
        )
    }

    private fun digits(token: String) = token.filter(Char::isDigit)

    fun contradictions(cloudLines: List<String>, device: List<TextGroundingGate.OpticalLine>): List<Contradiction> {
        val cloud = cloudLines.flatMap(::numbers).toSet()
        if (cloud.isEmpty()) return emptyList()
        val allDevice = device.flatMap { numbers(it.text) }.toSet()
        val found = linkedMapOf<String, Contradiction>()
        for (line in device) {
            if (line.confidence < MIN_CONFIDENCE || line.heightPx < MIN_HEIGHT_PX) continue
            for (seen in numbers(line.text)) {
                if (digits(seen).length < 2 || seen in cloud) continue
                // "1,000" and "1000" are the same number; a missing thousands comma is not a misreading.
                if (cloud.any { it.replace(",", "") == seen.replace(",", "") }) continue
                // A cloud number the phone also saw exactly elsewhere is not the twin of this one.
                val twin = cloud.firstOrNull { said ->
                    said !in allDevice && digits(said).isNotEmpty() && (
                        // Same digits, different punctuation: "2.7" against "27", "1,5" against "15".
                        digits(said) == digits(seen) ||
                            // One digit different, inserted or missing, same punctuation.
                            (shape(said) == shape(seen) && editDistanceAtMostOne(digits(said), digits(seen)))
                        )
                } ?: continue
                found.putIfAbsent(twin, Contradiction(cloud = twin, device = seen))
            }
        }
        return found.values.take(MAX_WARNINGS)
    }

    /**
     * Long numbers of very small print that the phone did not read as well: a telephone, a licence, a
     * batch. Where the letters are a blur the model fills such a number in and says it like any other; on
     * one blurred bottle it gave a telephone number that is not printed there.
     */
    fun unconfirmed(cloudLines: List<String>, device: List<TextGroundingGate.OpticalLine>): List<String> {
        val seen = device.flatMap { numbers(it.text) }.map(::digits).filter { it.length >= LONG_NUMBER }
        val joined = device.joinToString(" ") { digits(normalize(it.text)) }
        return cloudLines.flatMap(::numbers).distinct().filter { said ->
            digits(said).length >= LONG_NUMBER && digits(said) !in seen && !joined.contains(digits(said)) }
    }

    private const val LONG_NUMBER = 5

    /** The punctuation of a number, with every digit run collapsed: "12.50" → "#.#". */
    private fun shape(token: String): String = token.replace(Regex("[0-9]+"), "#")

    private fun editDistanceAtMostOne(a: String, b: String): Boolean {
        if (a == b) return false
        if (kotlin.math.abs(a.length - b.length) > 1) return false
        var i = 0
        var j = 0
        var edits = 0
        while (i < a.length && j < b.length) {
            if (a[i] == b[j]) { i++; j++; continue }
            if (++edits > 1) return false
            when {
                a.length > b.length -> i++
                a.length < b.length -> j++
                else -> { i++; j++ }
            }
        }
        edits += (a.length - i) + (b.length - j)
        return edits <= 1
    }

    /** The spoken warning, in Arabic, for the system voice. */
    fun warning(found: List<Contradiction>): String? {
        if (found.isEmpty()) return null
        val parts = found.joinToString("، و") { "قُرئ ${it.cloud} والهاتف يرى ${it.device}" }
        return "تنبيه أرقام: $parts. قرّب للتأكد."
    }
}
