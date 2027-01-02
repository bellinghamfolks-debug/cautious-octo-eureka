package com.abdullah.visionbridge.data.speech

import android.speech.tts.TextToSpeech
import android.speech.tts.Voice

/**
 * Which of a speech engine's voices is used.
 *
 * With [offlineOnly] only one that needs no network and is installed. The preference for a woman's voice used to come before the
 * question whether it works on the phone, so that a voice could be taken that sends every word it says to a server; and with
 * no voice chosen the engine went on with whatever it had. While the user works without the network neither may happen:
 * then there is no voice rather than one that tells.
 */
internal object VoiceChoice {
    class Candidate(val name: String, val language: String, val needsNetwork: Boolean, val installed: Boolean, val quality: Int, val latency: Int, val features: String)

    fun of(voice: Voice) = Candidate(voice.name, voice.locale.language, voice.isNetworkConnectionRequired,
        TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in voice.features.orEmpty(), voice.quality, voice.latency, voice.features.orEmpty().joinToString(" "))

    /** Whether [voice] may speak at all. */
    fun allowed(voice: Candidate, language: String, offlineOnly: Boolean): Boolean =
        voice.language.equals(language, ignoreCase = true) && (!offlineOnly || !voice.needsNetwork && voice.installed)

    /** The best of [voices]; null when none is right. Without the network any that is allowed will do. */
    fun best(voices: List<Candidate>, language: String, offlineOnly: Boolean): Candidate? = voices.filter { allowed(it, language, offlineOnly) }
        .sortedWith(compareByDescending<Candidate> { score(it) }.thenBy { it.needsNetwork }.thenByDescending { it.quality }.thenBy { it.latency }.thenBy { it.name })
        .firstOrNull { offlineOnly || score(it) > 0 }

    fun score(voice: Candidate): Int {
        val name = voice.name.lowercase(); val features = voice.features.lowercase()
        var score = 0
        if ("female" in name || "female" in features) score += 100
        if (name == "ar-language" || "ar-xa-x-arc" in name || "ar-xa-x-arz" in name) score += 80
        if (name == "en-us-language" || "en-us-x-sfg" in name) score += 80
        // Many engines expose numbered female variants through feature/name suffixes.
        if (Regex("female[_-]?[1-9]").containsMatchIn("$name $features")) score += 40
        return score
    }
}
