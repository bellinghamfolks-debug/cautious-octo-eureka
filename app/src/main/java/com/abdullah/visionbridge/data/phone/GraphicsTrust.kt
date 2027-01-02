package com.abdullah.visionbridge.data.phone

/**
 * Whether the graphics processor may be used for the language model on this phone.
 *
 * A driver that takes the app down cannot be caught, so the attempt is written down before it begins and crossed out when
 * the first picture has been answered: loading the model proves nothing yet about looking at a picture. Found unfinished at
 * the next start, it counts only if the app really crashed; closed by the user or by Android for memory it may try again.
 * What is known holds for this system, library and model, and is forgotten with any of them.
 */
internal class GraphicsTrust(private val store: Store, private val setup: String, private val crashedLast: () -> Boolean) {
    interface Store { var text: String }

    private fun read(): Pair<String, String> = store.text.split('|', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
    private val state get() = read().let { (state, of) -> if (of == setup) state else "" }
    private fun write(state: String) { store.text = "$state|$setup" }

    fun allowed(): Boolean {
        if (state == TRYING) write(if (crashedLast()) REFUSED else "")
        return state != REFUSED
    }

    fun trying() { if (state != PROVEN) write(TRYING) }
    /** A picture was looked at and answered. */
    fun proven() { if (state != PROVEN) write(PROVEN) }
    /** It failed without taking the app down. */
    fun refused() = write(REFUSED)
    /** The attempt was given up before it told anything. */
    fun undecided() { if (state == TRYING) write("") }

    private companion object { const val TRYING = "trying"; const val PROVEN = "proven"; const val REFUSED = "refused" }
}
