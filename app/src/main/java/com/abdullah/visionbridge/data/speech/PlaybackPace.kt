package com.abdullah.visionbridge.data.speech

/**
 * The speed at which a live voice can be played without running dry.
 *
 * The service sends a long answer at the speed it is spoken, one second of sound a second, after a
 * small head start. Played at 1.1 that head start is used up in about ten seconds, and from then on
 * every sentence had holes: in the build-98 field test 2.9 s of silence inside one page. The chosen
 * speed is used while there is sound in hand, and eased to what arrives when there is not; once the
 * answer has arrived whole, the rest is played at the chosen speed.
 */
internal class PlaybackPace {
    private var current = 1f

    /** The speed to play at, given the sound in hand. Changes are small enough not to be heard. */
    fun next(wanted: Float, inHandMs: Long, arrivedWhole: Boolean): Float {
        val target = when {
            // At its own speed or slower a voice is never ahead of what arrives.
            arrivedWhole || wanted <= 1f -> wanted
            inHandMs >= ENOUGH_MS -> wanted
            inHandMs <= LOW_MS -> SLOWEST
            inHandMs <= EVEN_MS -> SLOWEST + (1f - SLOWEST) * (inHandMs - LOW_MS) / (EVEN_MS - LOW_MS)
            else -> 1f + (wanted - 1f) * (inHandMs - EVEN_MS) / (ENOUGH_MS - EVEN_MS)
        }
        current = if (target > current) minOf(target, current + STEP) else maxOf(target, current - STEP)
        return Math.round(current * 100) / 100f
    }

    /** A new answer starts at the chosen speed: it has its head start. */
    fun restart(wanted: Float) { current = wanted }

    companion object {
        const val EVERY_MS = 150L
        const val SLOWEST = .94f
        const val LOW_MS = 250L
        const val EVEN_MS = 900L
        const val ENOUGH_MS = 1_800L
        private const val STEP = .03f
    }
}
