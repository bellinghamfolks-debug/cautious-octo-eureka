package com.abdullah.visionbridge.companion

import java.util.ArrayDeque
import kotlin.math.abs

/** A short-lived tail of the unfinished utterance for deliberate visual handovers only. */
internal class UtteranceBuffer {
    private val chunks = ArrayDeque<ByteArray>()
    private var lastVoice = -10000L
    private var lastChunk = -10000L
    private var noise = 100.0
    private var pause = 2200

    fun append(bytes: ByteArray, now: Long, pauseMs: Int): Boolean {
        pause = pauseMs
        var total = 0L
        for (i in 0 until bytes.size - 1 step 2) {
            total += abs((bytes[i].toInt() and 255) or (bytes[i+1].toInt() shl 8))
        }
        val level = total.toDouble() / (bytes.size/2).coerceAtLeast(1)
        val voiced = level > maxOf(190.0, noise * 2.8)
        if (!voiced) noise = .98 * noise + .02 * level
        if (now-lastVoice > pause || now-lastChunk > 150) {
            while (chunks.size > 5) chunks.removeFirst()
        }
        if (voiced) lastVoice = now
        lastChunk = now
        chunks.addLast(bytes)
        while (chunks.size > 175) chunks.removeFirst()
        return voiced
    }

    fun active(now: Long) = now - lastVoice in 0..pause.toLong() && now - lastChunk < 500
    fun snapshot(): List<ByteArray> = chunks.toList()
    fun clear() { chunks.clear(); lastVoice = -10000L; lastChunk = -10000L }
}

