package com.abdullah.visionbridge.data.gemini

import android.icu.text.MessageFormat
import com.abdullah.visionbridge.data.vision.TextGroundingGate
import java.util.Locale

/** Provider speech transcripts sometimes spell a printed number. Accept only deterministic
 * readings of that exact number. A different price or a prefatory sentence fails validation. */
internal object SpokenPhrase {
    private val numbers = Regex("""[0-9]+(?:[.][0-9]+)?""")
    fun matches(expected: String, heard: String): Boolean {
        fun normalize(text: String) = TextGroundingGate.literalTokens(text.replace('٫', '.')
            .replace("٪", " بالمئة ").replace("%", " بالمئة ").replace("−", " ناقص ")
            .replace(Regex("""-(?=\d)"""), " ناقص ").replace("+", " زائد "))
        val spoken = normalize(heard)
        if (spoken.isEmpty()) return false
        if (normalize(expected) == spoken) return true
        val ascii = expected.map { if (it.isDigit()) ('0'.code + Character.digit(it,10)).toChar() else it }
            .joinToString("").replace('٫','.')
        if (!numbers.containsMatchIn(ascii)) return false
        return listOf(Locale.forLanguageTag("ar"), Locale.ENGLISH).any { language ->
            val format = runCatching { MessageFormat("{0,spellout}", language) }.getOrNull() ?: return@any false
            val expanded = numbers.replace(ascii) { m ->
                val value = m.value
                if (value.length > 12 || (value.length > 1 && value.startsWith("0") && !value.startsWith("0."))) value
                else if ('.' in value) format.format(arrayOf<Any>(value.toDouble())) else format.format(arrayOf<Any>(value.toLong()))
            }
            normalize(expanded) == spoken
        }
    }
}
