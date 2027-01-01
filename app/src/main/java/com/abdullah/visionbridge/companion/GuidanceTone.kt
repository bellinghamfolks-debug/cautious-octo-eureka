package com.abdullah.visionbridge.companion

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Where the target is, as a sound: a short beep that comes from the target's side and quickens as
 * it comes to the centre — the way a parking sensor quickens as the wall comes closer — and a
 * distinct double chime once it is there.
 *
 * The position comes from the model ([update]), about once a second, as an offset of the target
 * from a reference point: the middle of the picture when finding a thing, the fingertip when
 * guiding a finger onto a button. Between updates the last offset is kept for [STALE_MS]; after
 * that the beeps stop, because a guess about where something was is worse than silence.
 */
internal class GuidanceTone(
    /** Told of every beep as it is handed to the speaker, for the field-test record. */
    private val played: (Beep) -> Unit = {},
    private val clock: () -> Long,
) {
    /** One position: x right-positive and y up-positive, each -1..1 of the picture's half-size. */
    data class Offset(val x: Float, val y: Float, val atMs: Long)

    /** The sound for an offset; pure, so the mapping can be tested without audio. */
    data class Beep(val pan: Float, val frequencyHz: Float, val gapMs: Long, val onTarget: Boolean)

    @Volatile private var latest: Offset? = null
    @Volatile private var running = false
    private var thread: Thread? = null

    fun update(x: Float, y: Float) { latest = Offset(x.coerceIn(-1f, 1f), y.coerceIn(-1f, 1f), clock()) }
    fun lost() { latest = null }

    @Synchronized fun start() {
        if (running) return
        running = true
        thread = Thread(::loop, "companion-guidance-tone").apply { isDaemon = true; start() }
    }

    @Synchronized fun stop() {
        running = false
        latest = null
        thread?.interrupt()
        thread = null
    }

    private fun loop() {
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(RATE / 2 * 4)
                .build()
        }.getOrNull() ?: return
        try {
            track.play()
            while (running) {
                val offset = latest?.takeIf { clock() - it.atMs <= STALE_MS }
                if (offset == null) { Thread.sleep(120); continue }
                val beep = beepFor(offset)
                val samples = if (beep.onTarget) chime(beep.pan) else tone(beep.frequencyHz, BEEP_MS, beep.pan)
                if (track.write(samples, 0, samples.size) > 0) played(beep)
                Thread.sleep(beep.gapMs + if (beep.onTarget) 2 * BEEP_MS else BEEP_MS)
            }
        } catch (_: InterruptedException) {
        } finally {
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    private fun chime(pan: Float): ShortArray = tone(1320f, BEEP_MS, pan) + tone(1760f, BEEP_MS, pan)

    private fun tone(frequency: Float, durationMs: Long, pan: Float): ShortArray {
        val frames = (RATE * durationMs / 1000).toInt()
        // Equal-power pan: the side the target is on is louder, the other side never quite silent.
        val left = sqrt((1f - pan) / 2f)
        val right = sqrt((1f + pan) / 2f)
        val out = ShortArray(frames * 2)
        for (i in 0 until frames) {
            val envelope = minOf(1f, i / 120f, (frames - i) / 120f)
            val sample = (sin(2 * PI * frequency * i / RATE) * envelope * AMPLITUDE).toFloat()
            out[2 * i] = (sample * left).toInt().toShort()
            out[2 * i + 1] = (sample * right).toInt().toShort()
        }
        return out
    }

    companion object {
        private const val RATE = 24_000
        private const val BEEP_MS = 70L
        private const val AMPLITUDE = 9_000.0
        /** An update older than this is no longer where the target is. */
        const val STALE_MS = 2_500L
        /** Within this distance of the reference the target counts as reached. */
        const val ON_TARGET = 0.12f

        fun beepFor(offset: Offset): Beep {
            val distance = hypot(offset.x, offset.y).coerceAtMost(1.4f)
            val onTarget = distance <= ON_TARGET
            // Up is a higher note, down a lower one; the gap shrinks from 700 ms to 90 ms.
            val frequency = 880f * (1f + 0.35f * offset.y)
            val gap = (90 + 610 * (distance / 1.4f)).toLong()
            return Beep(pan = if (abs(offset.x) < 0.05f) 0f else offset.x, frequencyHz = frequency,
                gapMs = if (onTarget) 600L else gap, onTarget = onTarget)
        }
    }
}
