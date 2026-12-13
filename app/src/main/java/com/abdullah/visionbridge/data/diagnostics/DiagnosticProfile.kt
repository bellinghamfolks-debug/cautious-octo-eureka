package com.abdullah.visionbridge.data.diagnostics

/**
 * How much the diagnostics keep.
 *
 * STANDARD is the everyday bundle: a ten-minute picture timeline inside a 30 MB export, reading
 * audio only when asked for. COMPREHENSIVE is for a field test the user switched on deliberately:
 * forty minutes, every image exactly as it was sent to Gemini, every word Gemini said in every
 * mode as audio and as text, the companion's conversation, and — only with its own second switch —
 * the companion's microphone. It is large by design (hundreds of MB) and stays on until switched
 * off; the 14-day retention and the delete buttons apply to it as to everything else.
 */
object DiagnosticProfile {
    @Volatile var comprehensive: Boolean = false
        internal set

    /** Recording the companion's microphone: the user's voice and anyone near them. Separate consent. */
    @Volatile var microphone: Boolean = false
        internal set

    private const val MINUTE_MS = 60_000L

    val windowMs: Long get() = if (comprehensive) 40 * MINUTE_MS else 10 * MINUTE_MS
    val evidenceByteCap: Long get() = if (comprehensive) 440_000_000L else 24_000_000L
    val exportByteLimit: Long get() = if (comprehensive) 480_000_000L else 30_000_000L
    /**
     * What the screen video is paced against. Comprehensive keeps the standard bit rate over its
     * longer window (about 2.5 MB a minute), so the room in [evidenceByteCap] goes to the exact
     * sent images and the audio rather than to a sharper screen recording.
     */
    val videoPacingCap: Long get() = if (comprehensive) 110_000_000L else 24_000_000L
    val audioByteCap: Long get() = if (comprehensive) 260_000_000L else 4_000_000L
    val maxFrames: Int get() = if (comprehensive) 30_000 else 8_000

    /** Text of transcripts and tool calls goes into events only in the comprehensive profile. */
    val keepsText: Boolean get() = comprehensive
}
