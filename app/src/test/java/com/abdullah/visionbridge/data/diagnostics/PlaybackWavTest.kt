package com.abdullah.visionbridge.data.diagnostics

import com.abdullah.visionbridge.data.speech.PlayedSamples
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PlaybackWavTest {
    @Test fun writtenButUnplayedSamplesNeverEnterTheWaveFile() {
        val frames = PlayedSamples()
        frames.queued(7)
        frames.wrote(90L, 5)
        assertEquals(0, frames.observe(90L))
        assertEquals(3, frames.observe(93L))
        val source = ByteArray(14) { it.toByte() }
        val out = ByteArrayOutputStream()
        PlaybackWav.write(out, source, frames.played, 24_000)
        val wav = out.toByteArray()
        val header = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", wav.copyOfRange(0, 4).toString(Charsets.US_ASCII))
        assertEquals(24_000, header.getInt(24))
        assertEquals(6, header.getInt(40))
        assertArrayEquals(source.copyOf(6), wav.copyOfRange(44, wav.size))
        assertEquals(5, frames.observe(9999L))
    }
}
