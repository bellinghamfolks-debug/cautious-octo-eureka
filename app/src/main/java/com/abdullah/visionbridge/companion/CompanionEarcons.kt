package com.abdullah.visionbridge.companion

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.abdullah.visionbridge.data.diagnostics.DiagnosticHub
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.sin

/**
 * The companion's state in a quarter of a second of sound, for states the user would otherwise have
 * to guess: is it connected, did it hear me, has it gone, can it see. Five only — more cannot be
 * told apart, and sound that hides the street is worse than none. No tone means "safe".
 */
internal class CompanionEarcons(private val enabled: () -> Boolean, private val clock: () -> Long) {
    /** Notes as (frequency Hz, duration ms); rising is good news, falling is bad, flat is waiting. */
    enum class Tone(val label: String, val meaning: String, val notes: List<Pair<Int, Int>>, val volume: Double) {
        READY("جاهز", "الرفيق متصل ويسمعك", listOf(523 to 90, 784 to 140), .30),
        THINKING("أفكّر", "سمعك ويجهّز الجواب", listOf(660 to 60), .16),
        LOST("انقطع", "انقطع الاتصال ويعيد المحاولة وحده", listOf(587 to 110, 392 to 190), .32),
        RESTORED("رجع", "رجع الاتصال بعد انقطاع", listOf(392 to 80, 587 to 80, 784 to 130), .30),
        NO_PICTURE("لا صورة", "لا تصل صورة من النظارة", listOf(440 to 90, 0 to 70, 440 to 90, 0 to 70, 440 to 90), .30),
    }

    private val gate = HapticGate(REPEAT_MS)
    private val player = Executors.newSingleThreadExecutor { Thread(it, "companion-earcons").apply { isDaemon = true } }

    fun play(tone: Tone) {
        if (!enabled() || !gate.allow(tone.name, clock())) return
        DiagnosticHub.record("COMPANION_TONE", mapOf("tone" to tone.name))
        runCatching { player.execute { sound(tone, AudioAttributes.USAGE_VOICE_COMMUNICATION) } }
    }

    fun close() { player.shutdown() }

    companion object {
        private const val RATE = 24_000
        private const val REPEAT_MS = 3_000L

        /** For the settings screen, where no conversation is running. */
        fun preview(tone: Tone) { Thread({ sound(tone, AudioAttributes.USAGE_MEDIA) }, "earcon-preview").start() }

        fun samples(tone: Tone): ShortArray = tone.notes.flatMap { (frequency, ms) ->
            val frames = RATE * ms / 1000
            (0 until frames).map { i ->
                val envelope = minOf(1.0, i / 200.0, (frames - i) / 400.0)
                (sin(2 * PI * frequency * i / RATE) * envelope * tone.volume * Short.MAX_VALUE).toInt().toShort()
            }
        }.toShortArray()

        private fun sound(tone: Tone, usage: Int) {
            val samples = samples(tone)
            runCatching {
                val track = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(usage)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                    .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(samples.size * 2).build()
                try {
                    track.write(samples, 0, samples.size)
                    track.play()
                    Thread.sleep(samples.size * 1000L / RATE + 120)
                } finally { track.release() }
            }
        }
    }
}
