package com.abdullah.visionbridge.data.speech

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** PCM16 little-endian speech leveling before the user's volume control. Retain silence,
 * cap gain on faint speech and immediately back off on peaks to avoid clipping. */
internal class SpeechLevel {
    private var gain = 1.0
    fun reset() { gain = 1.0 }

    fun adjust(bytes: ByteArray, rate: Int) {
        val samples = bytes.size / 2
        if (samples == 0) return
        fun sample(i: Int) = ((bytes[i + 1].toInt() shl 8) or (bytes[i].toInt() and 255))
        var squares = 0.0
        var peak = 0
        for (i in 0 until samples * 2 step 2) {
            val value = sample(i)
            squares += value.toDouble() * value
            peak = maxOf(peak, abs(value))
        }
        val rms = sqrt(squares / samples)
        if (rms < 80) return
        val ceiling = (30600.0 / peak).coerceAtLeast(1.0)
        val target = (5300.0 / rms).coerceIn(1.0, 4.0).coerceAtMost(ceiling)
        val initial = gain.coerceAtMost(ceiling)
        gain = (initial + (target - initial) * (1 - exp(-samples.toDouble() / (rate * .055))))
            .coerceAtMost(ceiling)
        for (n in 0 until samples) {
            val i = n * 2
            val ramp = initial + (gain - initial) * (n + 1) / samples
            val v = (sample(i) * ramp).roundToInt().coerceIn(-32768, 32767)
            bytes[i] = v.toByte()
            bytes[i + 1] = (v shr 8).toByte()
        }
    }
}
