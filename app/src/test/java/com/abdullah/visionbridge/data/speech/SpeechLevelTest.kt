package com.abdullah.visionbridge.data.speech

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class SpeechLevelTest {
    private fun sample(bytes: ByteArray, index: Int) =
        (bytes[2 * index + 1].toInt() shl 8) or (bytes[2 * index].toInt() and 255)

    private fun pcm(value: Int) = ByteArray(4800).apply {
        for (i in indices step 2) { this[i] = value.toByte(); this[i + 1] = (value shr 8).toByte() }
    }

    @Test fun levelsQuietSpeechWithoutAmplifyingSilenceOrClippingPeaks() {
        val gain = SpeechLevel()
        val quiet = pcm(700); gain.adjust(quiet, 24000)
        assertTrue(sample(quiet, 2300) in 2000..2800)
        for (v in listOf(-32768, 32767, -31000, 31000, 0, 18)) {
            val signal = pcm(v); gain.adjust(signal, 24000)
            assertTrue((0 until signal.size / 2).all { sample(signal, it) == v })
        }
        gain.reset()
        val negative = pcm(-600); gain.adjust(negative, 24000)
        assertTrue(abs(sample(negative, 2350)) > 1500)
    }
}
