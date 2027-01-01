package com.abdullah.visionbridge.data.diagnostics

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Produce a playable file of exactly the confirmed prefix of mono PCM16. */
internal object PlaybackWav {
    const val HEADER_BYTES = 44

    fun write(output: OutputStream, pcm: ByteArray, playedFrames: Int, rate: Int) {
        require(playedFrames in 1..pcm.size / 2 && rate in 8_000..96_000)
        val bytes = playedFrames * 2
        output.write(header(rate, bytes))
        output.write(pcm, 0, bytes)
    }

    fun header(rate: Int, bytes: Int): ByteArray {
        val header = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(36 + bytes)
        header.put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        header.put("data".toByteArray(Charsets.US_ASCII)).putInt(bytes)
        return header.array()
    }
}
