package com.abdullah.visionbridge.data.speech

/** What of a text is worth handing to the speech engine at all. */
object DocumentSpeechPolicy {
    /** True when a block carries something worth speaking rather than stray separators. */
    fun isSpeakable(value: String): Boolean = value.any(Char::isLetterOrDigit)
}
