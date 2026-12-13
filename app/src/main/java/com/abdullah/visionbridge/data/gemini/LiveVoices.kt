package com.abdullah.visionbridge.data.gemini

/**
 * The Gemini Live voices a user can choose. One choice serves reading, describing and the companion,
 * so the user hears one voice whatever the mode; "" leaves the model's default voice.
 */
object LiveVoices {
    data class Voice(val name: String, val label: String, val character: String)

    const val DEFAULT = ""

    val all = listOf(
        Voice("Puck", "Puck", "صوت رجالي مرح ونشيط"),
        Voice("Charon", "Charon", "صوت رجالي هادئ ومعلوماتي"),
        Voice("Orus", "Orus", "صوت رجالي رصين وثابت"),
        Voice("Fenrir", "Fenrir", "صوت رجالي متحمس وحيوي"),
        Voice("Kore", "Kore", "صوت نسائي واثق وواضح"),
        Voice("Aoede", "Aoede", "صوت نسائي خفيف ومنساب"),
        Voice("Leda", "Leda", "صوت نسائي شبابي"),
        Voice("Zephyr", "Zephyr", "صوت نسائي مشرق"),
    )

    val names: Set<String> = all.map { it.name }.toSet()

    /** A stored value as the voice to request, or null for the model's own default. */
    fun resolve(stored: String?): String? = stored?.trim()?.takeIf { it in names }

    /** The sentence each voice reads in its preview: Arabic and English, a number, as in real use. */
    fun sample(voice: String?): String {
        val name = resolve(voice) ?: "الافتراضي"
        return "مرحبًا، أنا الصوت $name. سأقرأ لك النصوص وأصف ما حولك. Price: 15 riyals."
    }
}
