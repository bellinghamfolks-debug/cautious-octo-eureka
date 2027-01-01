package com.abdullah.visionbridge.data.diagnostics

/**
 * Finds the short silences inside speech: the stutter a listener hears when sound arrives later than
 * it is played. The recorded files cannot show them — packets are joined end to end — so the player
 * reports each write here, and the time the earlier sound ran out is worked out from its length.
 */
internal class SpeechGapMeter(private val emit: (Map<String, Any?>) -> Unit) {
    private var key = Long.MIN_VALUE
    private var endsAtMs = 0.0
    private var spokenMs = 0.0

    /** [frames] were handed to the speaker at [nowMs]; [epoch] changes when speech is cut or replaced. */
    fun wrote(epoch: Long, frames: Int, rate: Int, speed: Float, nowMs: Long) {
        if (frames <= 0 || rate <= 0 || speed <= 0f) return
        if (epoch != key) { key = epoch; endsAtMs = nowMs.toDouble(); spokenMs = 0.0 }
        val silence = nowMs - endsAtMs
        // Longer than this is the pause between two answers, which the message log already shows.
        if (spokenMs > 0 && silence >= MIN_GAP_MS && silence <= MAX_GAP_MS) {
            emit(mapOf("gapMs" to silence.toLong(), "spokenBeforeMs" to spokenMs.toLong(), "epoch" to epoch))
        }
        if (silence > 0) { endsAtMs = nowMs.toDouble(); if (silence > MAX_GAP_MS) spokenMs = 0.0 }
        val length = frames * 1000.0 / rate / speed
        endsAtMs += length
        spokenMs += length
    }

    private companion object { const val MIN_GAP_MS = 60.0; const val MAX_GAP_MS = 4_000.0 }
}
