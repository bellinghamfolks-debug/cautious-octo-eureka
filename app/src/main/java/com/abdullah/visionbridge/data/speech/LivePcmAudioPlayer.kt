package com.abdullah.visionbridge.data.speech

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.abdullah.visionbridge.data.diagnostics.DiagnosticHub
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max

interface LiveAudioOutput {
    fun currentEpoch(): Long
    fun enqueue(packetEpoch: Long, bytes: ByteArray, sampleRateHz: Int)
    fun interrupt(reason: String)
    fun pendingMs(): Long
}

/** Native Gemini speech follows the Android media volume and selected media output. */
class LivePcmAudioPlayer : LiveAudioOutput {
    private data class Packet(val epoch: Long, val bytes: ByteArray, val sampleRateHz: Int)

    private val epoch = AtomicLong(0L)
    private val firstPlayedEpoch = AtomicLong(Long.MIN_VALUE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Do not DROP_OLDEST here. The previous queue silently threw away speech packets whenever
    // Gemini produced audio faster than AudioTrack consumed it; the result on a real Xiaomi device
    // was missing syllables and speech the user described as unintelligible. Stale epochs are still
    // discarded immediately by the consumer, so an unlimited transport queue does not make old
    // visual turns audible after a target change.
    private val packets = Channel<Packet>(Channel.UNLIMITED)
    private val trackLock = Any()
    private var configuredSampleRateHz = DEFAULT_SAMPLE_RATE_HZ
    private var audioTrack = createTrack(configuredSampleRateHz)

    private val level = SpeechLevel()
    private var queuedMs = 0L
    private var writtenFrames = 0L

    init {
        synchronized(trackLock) { audioTrack.play() }
        scope.launch {
            for (packet in packets) {
                if (packet.epoch != epoch.get()) continue
                synchronized(trackLock) {
                    if (packet.epoch == epoch.get()) {
                        ensureSampleRateLocked(packet.sampleRateHz)
                        level.adjust(packet.bytes, packet.sampleRateHz)
                    }
                }
                var offset = 0
                while (isActive && packet.epoch == epoch.get() && offset < packet.bytes.size) {
                    val count = synchronized(trackLock) {
                        if (packet.epoch != epoch.get()) return@synchronized -1
                        audioTrack.write(packet.bytes, offset, minOf(4096, packet.bytes.size - offset),
                            AudioTrack.WRITE_NON_BLOCKING).also { if (it > 0) writtenFrames += it / 2 }
                    }
                    if (count < 0) {
                        if (packet.epoch == epoch.get()) DiagnosticHub.record("LIVE_AUDIO_WRITE_FAILED", mapOf("code" to count))
                        break
                    }
                    if (count == 0) delay(6) else {
                        offset += count
                        if (firstPlayedEpoch.getAndSet(packet.epoch) != packet.epoch) {
                            DiagnosticHub.record("LIVE_AUDIO_PLAYBACK_STARTED", mapOf("epoch" to packet.epoch,
                                "sampleRateHz" to packet.sampleRateHz, "usage" to "MEDIA"))
                        }
                    }
                }
                synchronized(trackLock) {
                    if (packet.epoch == epoch.get()) queuedMs -= durationMs(packet.bytes, packet.sampleRateHz)
                }
            }
        }
    }

    private fun durationMs(bytes: ByteArray, rate: Int) = bytes.size * 500L / rate

    override fun pendingMs(): Long = synchronized(trackLock) {
        val played = audioTrack.playbackHeadPosition.toLong() and 0xffffffffL
        queuedMs + (writtenFrames - played).coerceAtLeast(0) * 1000 / configuredSampleRateHz
    }

    override fun enqueue(packetEpoch: Long, bytes: ByteArray, sampleRateHz: Int) = synchronized(trackLock) {
        if (bytes.size < 2 || packetEpoch != epoch.get()) return@synchronized
        val rate = sampleRateHz.takeIf { it in 8_000..96_000 } ?: DEFAULT_SAMPLE_RATE_HZ
        if (packets.trySend(Packet(packetEpoch, bytes, rate)).isSuccess) queuedMs += durationMs(bytes, rate)
    }

    override fun interrupt(reason: String) = synchronized(trackLock) {
        epoch.incrementAndGet()
        firstPlayedEpoch.set(Long.MIN_VALUE)
        queuedMs = 0
        level.reset()
        flush(reason)
    }

    override fun currentEpoch(): Long = epoch.get()

    fun close() {
        epoch.incrementAndGet()
        packets.close()
        scope.cancel()
        synchronized(trackLock) {
            runCatching { audioTrack.pause() }
            runCatching { audioTrack.flush() }
            runCatching { audioTrack.release() }
        }
    }

    private fun ensureSampleRateLocked(sampleRateHz: Int) {
        if (sampleRateHz == configuredSampleRateHz) return
        runCatching { audioTrack.pause() }
        runCatching { audioTrack.flush() }
        runCatching { audioTrack.release() }
        writtenFrames = 0
        configuredSampleRateHz = sampleRateHz
        audioTrack = createTrack(sampleRateHz)
        audioTrack.play()
        DiagnosticHub.record(
            "LIVE_AUDIO_FORMAT_CHANGED",
            mapOf("sampleRateHz" to sampleRateHz),
        )
    }

    private fun flush(reason: String) {
        synchronized(trackLock) {
            if (audioTrack.state != AudioTrack.STATE_INITIALIZED) return
            runCatching { audioTrack.pause() }
            runCatching { audioTrack.flush() }
            writtenFrames = 0
            runCatching { audioTrack.play() }
        }
        DiagnosticHub.record("LIVE_AUDIO_FLUSHED", mapOf("reason" to reason))
    }

    private fun createTrack(sampleRateHz: Int): AudioTrack {
        val minimum = AudioTrack.getMinBufferSize(
            sampleRateHz,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(0)
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRateHz)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(max(minimum * 2, FALLBACK_BUFFER_BYTES))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
    }

    companion object {
        const val DEFAULT_SAMPLE_RATE_HZ = 24_000
        private const val FALLBACK_BUFFER_BYTES = 9_600
    }
}
