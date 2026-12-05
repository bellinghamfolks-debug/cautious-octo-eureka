package com.abdullah.visionbridge.data.speech

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import com.abdullah.visionbridge.data.diagnostics.DiagnosticHub
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max

interface LiveAudioOutput {
    fun currentEpoch(): Long
    fun enqueue(packetEpoch: Long, bytes: ByteArray, sampleRateHz: Int)
    fun interrupt(reason: String)
    fun stopSession(reason: String) = interrupt(reason)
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
    private var audioTrack: AudioTrack? = null

    private val level = SpeechLevel()
    private var queuedMs = 0L
    private var writtenFrames = 0L

    init {
        scope.launch {
            for (packet in packets) {
                if (packet.epoch != epoch.get()) continue
                try {
                    play(packet)
                } finally {
                    synchronized(trackLock) {
                        if (packet.epoch == epoch.get()) queuedMs -= durationMs(packet.bytes, packet.sampleRateHz)
                    }
                }
            }
        }
    }

    private suspend fun play(packet: Packet) {
        synchronized(trackLock) {
            if (packet.epoch != epoch.get()) return
            level.adjust(packet.bytes, packet.sampleRateHz)
        }
        var offset = 0
        var recovered = false
        var lastProgress = SystemClock.elapsedRealtime()
        while (offset < packet.bytes.size) {
            val count = synchronized(trackLock) {
                if (packet.epoch != epoch.get()) return
                try {
                    trackForLocked(packet.sampleRateHz)
                        .write(packet.bytes, offset, minOf(4096, packet.bytes.size - offset), AudioTrack.WRITE_NON_BLOCKING)
                        .also { if (it > 0) writtenFrames += it / 2 }
                } catch (_: RuntimeException) { AudioTrack.ERROR_INVALID_OPERATION }
            }
            val now = SystemClock.elapsedRealtime()
            if (count > 0) {
                offset += count
                lastProgress = now
                if (firstPlayedEpoch.getAndSet(packet.epoch) != packet.epoch) {
                    DiagnosticHub.record("LIVE_AUDIO_PLAYBACK_STARTED", mapOf("epoch" to packet.epoch,
                        "sampleRateHz" to packet.sampleRateHz, "usage" to "MEDIA"))
                    observePlayhead(packet.epoch)
                }
            } else if (count == 0 && now - lastProgress < 1500L) {
                delay(6)
            } else {
                synchronized(trackLock) {
                    if (packet.epoch != epoch.get()) return
                    releaseTrackLocked()
                }
                DiagnosticHub.record("LIVE_AUDIO_WRITE_FAILED", mapOf("code" to count, "retry" to !recovered))
                if (recovered) return
                recovered = true
                lastProgress = now
            }
        }
    }

    private fun observePlayhead(packetEpoch: Long) {
        scope.launch {
            repeat(15) {
                delay(50)
                synchronized(trackLock) {
                    if (packetEpoch != epoch.get()) return@launch
                    val track = audioTrack ?: return@launch
                    val head = track.playbackHeadPosition.toLong() and 0xffffffffL
                    if (head > 0) {
                        DiagnosticHub.record("LIVE_AUDIO_PLAYHEAD_ADVANCED", mapOf("epoch" to packetEpoch,
                            "playedFrames" to head, "routeType" to track.routedDevice?.type))
                        return@launch
                    }
                }
            }
        }
    }

    private fun durationMs(bytes: ByteArray, rate: Int) = bytes.size * 500L / rate

    override fun pendingMs(): Long = synchronized(trackLock) {
        val track = audioTrack ?: return@synchronized queuedMs
        val played = track.playbackHeadPosition.toLong() and 0xffffffffL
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
        audioTrack?.let { track ->
            runCatching { track.pause() }
            runCatching { track.flush() }
        }
        writtenFrames = 0
        DiagnosticHub.record("LIVE_AUDIO_FLUSHED", mapOf("reason" to reason))
    }

    override fun currentEpoch(): Long = epoch.get()

    override fun stopSession(reason: String) = synchronized(trackLock) {
        interrupt(reason)
        releaseTrackLocked()
    }

    fun close() {
        stopSession("audio_closed")
        packets.close()
        scope.cancel()
    }

    private fun trackForLocked(rate: Int): AudioTrack {
        if (rate != configuredSampleRateHz) releaseTrackLocked()
        val track = audioTrack ?: createTrack(rate).also {
            audioTrack = it
            configuredSampleRateHz = rate
        }
        if (track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()
        return track
    }

    private fun releaseTrackLocked() {
        audioTrack?.let { track -> runCatching { track.release() } }
        audioTrack = null
        writtenFrames = 0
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
