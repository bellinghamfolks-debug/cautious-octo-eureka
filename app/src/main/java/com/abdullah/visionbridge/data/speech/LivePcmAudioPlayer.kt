package com.abdullah.visionbridge.data.speech

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.SystemClock
import com.abdullah.visionbridge.data.diagnostics.DiagnosticHub
import com.abdullah.visionbridge.data.diagnostics.EvidenceStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max

interface LiveAudioOutput {
    fun currentEpoch(): Long
    fun enqueue(packetEpoch: Long, bytes: ByteArray, sampleRateHz: Int)
    fun enqueueReading(packetEpoch: Long, bytes: ByteArray, sampleRateHz: Int, reading: ReadingPlayout): Boolean
    fun finishReading(packetEpoch: Long, cueId: String, generatedFully: Boolean)
    fun interrupt(reason: String)
    fun stopSession(reason: String) = interrupt(reason)
    fun pendingMs(): Long
    /**
     * Plays the voice at [rate] times its speed without changing its pitch. The speech-rate setting
     * used to reach only Android's own voice: Gemini's audio played at whatever pace the model chose.
     */
    fun setSpeed(rate: Float) {}
    /** Nothing more of the answer being played in [epoch] will arrive. */
    fun answerArrived(epoch: Long) {}
    /** Frames of a reading cue played so far, while the cue is still tracked; null when unknown. */
    fun playedFrames(cueId: String): Int? = null
}

/** Native Gemini speech follows the Android media volume and selected media output. */
class LivePcmAudioPlayer : LiveAudioOutput {
    private data class Packet(
        val epoch: Long, val bytes: ByteArray, val sampleRateHz: Int, val reading: ActiveReading? = null,
    )

    private class ActiveReading(
        val cue: ReadingPlayout,
        val rate: Int,
        val evidence: EvidenceStore.PlaybackPermit?,
    ) {
        val samples = PlayedSamples()
        var capture = evidence?.let { ByteArrayOutputStream() }
        var generationEnded = false
        var generatedFully = false
        var startedAtNanos: Long? = null
        var firstRoute: Int? = null
        var lastAdvanceNanos: Long? = null
    }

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
    private val pace = PlaybackPace()
    private var pacedAt = 0L
    /** The speed on the track now; eases below [speed] while a long answer arrives no faster than it is spoken. */
    private var pacedSpeed = 1f
    private val readings = ArrayDeque<ActiveReading>()
    private var watchingReadings = false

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
        flushing?.join()
        synchronized(trackLock) {
            if (packet.epoch != epoch.get()) return
            if (packet.reading != null && packet.reading !in readings) return
            level.adjust(packet.bytes, packet.sampleRateHz)
        }
        var offset = 0
        var recovered = false
        var lastProgress = SystemClock.elapsedRealtime()
        while (offset < packet.bytes.size) {
            val count = synchronized(trackLock) {
                if (packet.epoch != epoch.get()) return
                if (packet.reading != null && packet.reading !in readings) return
                try {
                    trackForLocked(packet.sampleRateHz, packet.reading != null)
                        .write(packet.bytes, offset, minOf(4096, packet.bytes.size - offset), AudioTrack.WRITE_NON_BLOCKING)
                        .also {
                            if (it > 0) {
                                packet.reading?.let { reading ->
                                    reading.samples.wrote(writtenFrames, it / 2)
                                    reading.capture?.let { clip ->
                                        if (clip.size() + it <= MAX_CAPTURED_CUE_BYTES) clip.write(packet.bytes, offset, it)
                                        else reading.capture = null
                                    }
                                }
                                writtenFrames += it / 2
                                keepPaceLocked(packet.epoch)
                                DiagnosticHub.heard("heard-live", packet.bytes, offset, it, packet.sampleRateHz)
                                gaps.wrote(packet.epoch, it / 2, packet.sampleRateHz, appliedSpeed ?: 1f, SystemClock.elapsedRealtime())
                            }
                        }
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
                    releaseTrackLocked("audio_write_failed")
                }
                DiagnosticHub.record("LIVE_AUDIO_WRITE_FAILED", mapOf("code" to count, "retry" to !recovered))
                if (recovered || packet.reading != null) return
                recovered = true
                lastProgress = now
            }
        }
    }

    /** Kept under [trackLock]. */
    private val gaps = com.abdullah.visionbridge.data.diagnostics.SpeechGapMeter {
        DiagnosticHub.record("SPEECH_GAP", it + ("voice" to "live"))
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

    override fun enqueueReading(
        packetEpoch: Long, bytes: ByteArray, sampleRateHz: Int, reading: ReadingPlayout,
    ): Boolean {
        if (bytes.size < 2 || bytes.size % 2 != 0 || sampleRateHz !in 8_000..96_000) return false
        return synchronized(trackLock) {
            if (packetEpoch != epoch.get()) return@synchronized false
            val previous = readings.lastOrNull { it.cue.id == reading.id }
            val item = previous ?: ActiveReading(reading, sampleRateHz, DiagnosticHub.readingEvidencePermit())
            if (item.rate != sampleRateHz || item.generationEnded ||
                item.samples.total + bytes.size / 2 > sampleRateHz * 30) return@synchronized false
            if (!packets.trySend(Packet(packetEpoch, bytes, sampleRateHz, item)).isSuccess) return@synchronized false
            if (previous == null) readings += item
            item.samples.queued(bytes.size / 2)
            answerWhole = false
            queuedMs += durationMs(bytes, sampleRateHz)
            if (!watchingReadings) {
                watchingReadings = true
                scope.launch { watchReadings() }
            }
            true
        }
    }

    override fun finishReading(packetEpoch: Long, cueId: String, generatedFully: Boolean) {
        synchronized(trackLock) {
            if (packetEpoch != epoch.get()) return
            val item = readings.firstOrNull { it.cue.id == cueId } ?: return
            item.generationEnded = true
            item.generatedFully = item.generatedFully || generatedFully
            observeReadingsLocked()
        }
    }

    private suspend fun watchReadings() {
        while (true) {
            delay(40)
            synchronized(trackLock) {
                observeReadingsLocked()
                val stalled = readings.any { item ->
                    item.samples.written > item.samples.played && item.lastAdvanceNanos?.let {
                        SystemClock.elapsedRealtimeNanos() - it > 2_500_000_000L
                    } == true
                }
                if (stalled) interrupt("reading_playhead_stalled")
                if (readings.isEmpty()) {
                    watchingReadings = false
                    return
                }
            }
        }
    }

    private fun observeReadingsLocked(cancelReason: String? = null) {
        val track = audioTrack
        val head = track?.playbackHeadPosition?.toLong()?.and(0xffffffffL) ?: 0L
        val now = SystemClock.elapsedRealtimeNanos()
        val items = readings.iterator()
        while (items.hasNext()) {
            val item = items.next()
            val before = item.samples.played
            val played = item.samples.observe(head)
            if (played > before || (item.samples.written > 0 && item.lastAdvanceNanos == null)) {
                item.lastAdvanceNanos = now
            }
            val complete = item.generationEnded && played == item.samples.total
            val starting = played > 0 && item.startedAtNanos == null
            if (!starting && !complete && cancelReason == null) continue
            val fields = item.cue.trace + mapOf(
                "cueId" to item.cue.id, "source" to "GEMINI_PCM",
                "sampleRateHz" to item.rate, "totalFrames" to item.samples.total,
            )
            if (starting) {
                item.startedAtNanos = now
                item.firstRoute = track?.routedDevice?.type
                val captureNanos = (item.cue.trace["capturedAtElapsedNanos"] as? Number)?.toLong()
                DiagnosticHub.record("READING_PLAYOUT_STARTED", fields + mapOf(
                    "playedFrames" to played, "routeType" to item.firstRoute,
                    "startedAtElapsedNanos" to now,
                    "requestToPlayoutMs" to (now - item.cue.requestedAtNanos) / 1_000_000,
                    "captureToPlayoutMs" to captureNanos?.let { (now - it) / 1_000_000 },
                ))
                scope.launch { item.cue.started(now) }
            }
            if (!complete && cancelReason == null) continue
            items.remove()
            val receipt = fields + mapOf(
                "writtenFrames" to item.samples.written, "playedFrames" to played,
                "firstPlayedAtElapsedNanos" to item.startedAtNanos, "finishedAtElapsedNanos" to now,
                "routeType" to item.firstRoute,
                "outcome" to when {
                    complete && item.generatedFully -> "fully_played"
                    played > 0 -> "partly_played"
                    else -> "not_played"
                },
                "stopReason" to cancelReason,
            )
            DiagnosticHub.record("READING_PLAYOUT_FINISHED", receipt)
            if (played > 0 && DiagnosticHub.readingEvidencePermit() == item.evidence) {
                item.capture?.let { clip ->
                    DiagnosticHub.saveReadingPlayback(item.evidence, item.cue.id, clip.toByteArray(), played, item.rate, receipt)
                }
            }
            // Transport takes its own message lock in this callback, never under trackLock.
            scope.launch { item.cue.finished(complete && item.generatedFully) }
        }
    }

    override fun pendingMs(): Long = synchronized(trackLock) {
        val track = audioTrack ?: return@synchronized queuedMs
        val played = track.playbackHeadPosition.toLong() and 0xffffffffL
        queuedMs + (writtenFrames - played).coerceAtLeast(0) * 1000 / configuredSampleRateHz
    }

    override fun enqueue(packetEpoch: Long, bytes: ByteArray, sampleRateHz: Int) = synchronized(trackLock) {
        if (bytes.size < 2 || packetEpoch != epoch.get()) return@synchronized
        val rate = sampleRateHz.takeIf { it in 8_000..96_000 } ?: DEFAULT_SAMPLE_RATE_HZ
        answerWhole = false
        if (packets.trySend(Packet(packetEpoch, bytes, rate)).isSuccess) queuedMs += durationMs(bytes, rate)
    }

    /**
     * Stops what is playing. The epoch moves at once, so no packet of the old answer is written
     * again; the track's own pause and flush run off the caller's thread.
     *
     * They used to run here, under the player's lock and the caller's: in the build-87 field
     * bundle a cut took 2 to 5 seconds (4.29 s, 5.18 s), during which the transport could neither
     * read the socket nor send the next view. Packets of the new epoch wait for the flush before
     * they are written, so the new answer never lands in a buffer that is about to be emptied.
     */
    override fun interrupt(reason: String) {
        val started = SystemClock.elapsedRealtimeNanos()
        var discardedMs = 0L
        val track = synchronized(trackLock) {
            discardedMs = queuedMs
            epoch.incrementAndGet()
            firstPlayedEpoch.set(Long.MIN_VALUE)
            queuedMs = 0
            level.reset()
            observeReadingsLocked(reason)
            writtenFrames = 0
            audioTrack
        }
        val lockedMs = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000.0
        val previous = flushing
        flushing = scope.launch {
            previous?.join()
            val flushStarted = SystemClock.elapsedRealtimeNanos()
            if (track != null) {
                runCatching { track.pause() }
                runCatching { track.flush() }
            }
            DiagnosticHub.record("LIVE_AUDIO_FLUSHED", mapOf("reason" to reason, "durationMs" to lockedMs,
                "discardedQueuedMs" to discardedMs,
                "trackFlushMs" to (SystemClock.elapsedRealtimeNanos() - flushStarted) / 1_000_000.0))
        }
    }

    /** The track flush in progress after an interruption; new audio waits for it. */
    @Volatile private var flushing: Job? = null

    override fun currentEpoch(): Long = epoch.get()

    @Volatile private var speed = 1f

    override fun setSpeed(rate: Float) {
        val wanted = rate.coerceIn(MIN_SPEED, MAX_SPEED)
        if (kotlin.math.abs(wanted - speed) < 0.01f) return
        speed = wanted
        synchronized(trackLock) {
            // A new choice is heard at once, not approached in steps from the old one.
            pace.restart(wanted)
            val track = audioTrack ?: return
            // A low-latency track may refuse a time-stretch; it is then rebuilt for the next packet.
            if (!applySpeed(track)) releaseTrackLocked("speed_changed")
        }
        DiagnosticHub.record("LIVE_AUDIO_SPEED", mapOf("speed" to wanted))
    }

    /**
     * Sets the speed from the sound in hand; see [PlaybackPace]. Kept under [trackLock]. Called as
     * sound is written and, from [watchPace], while the track plays out what it has.
     */
    private fun keepPaceLocked(packetEpoch: Long) {
        val now = SystemClock.elapsedRealtime()
        val fresh = pacedEpoch != packetEpoch
        if (fresh) { pacedEpoch = packetEpoch; pace.restart(speed); watchPace(packetEpoch) }
        else if (now - pacedAt < PlaybackPace.EVERY_MS) return
        pacedAt = now
        val track = audioTrack ?: return
        val played = track.playbackHeadPosition.toLong() and 0xffffffffL
        val inHand = queuedMs + (writtenFrames - played).coerceAtLeast(0) * 1000 / configuredSampleRateHz
        val whole = answerWhole || (readings.isNotEmpty() && readings.all { it.generationEnded })
        val next = pace.next(speed, inHand, whole)
        if (kotlin.math.abs(next - pacedSpeed) < 0.015f) return
        if (runCatching { track.playbackParams = track.playbackParams.setSpeed(next).setPitch(1f) }.isSuccess) pacedSpeed = next
    }

    private var pacedEpoch = Long.MIN_VALUE
    private var answerWhole = false

    /** The whole answer has arrived: what is left is played at the chosen speed. */
    override fun answerArrived(epoch: Long) = synchronized(trackLock) { if (epoch == this.epoch.get()) answerWhole = true }

    private fun watchPace(packetEpoch: Long) {
        answerWhole = false
        scope.launch {
            while (true) {
                delay(PlaybackPace.EVERY_MS)
                synchronized(trackLock) {
                    if (packetEpoch != epoch.get() || pacedEpoch != packetEpoch) return@launch
                    val track = audioTrack ?: return@launch
                    val played = track.playbackHeadPosition.toLong() and 0xffffffffL
                    if (queuedMs <= 0 && writtenFrames <= played && answerWhole) {
                        pacedEpoch = Long.MIN_VALUE
                        return@launch
                    }
                    keepPaceLocked(packetEpoch)
                }
            }
        }
    }

    /** The speed the playing track actually runs at, as Android reports it; for tests and diagnostics. */
    internal val appliedSpeed: Float? get() = synchronized(trackLock) {
        audioTrack?.let { runCatching { it.playbackParams.speed }.getOrNull() }
    }

    private fun applySpeed(track: AudioTrack): Boolean = runCatching {
        track.playbackParams = android.media.PlaybackParams().setSpeed(speed).setPitch(1f)
        pacedSpeed = speed
        kotlin.math.abs(track.playbackParams.speed - speed) < 0.01f
    }.getOrDefault(false)

    override fun playedFrames(cueId: String): Int? = synchronized(trackLock) {
        observeReadingsLocked()
        readings.firstOrNull { it.cue.id == cueId }?.samples?.played
    }

    override fun stopSession(reason: String) = synchronized(trackLock) {
        interrupt(reason)
        releaseTrackLocked(reason)
    }

    fun close() {
        stopSession("audio_closed")
        packets.close()
        scope.cancel()
    }

    private fun trackForLocked(rate: Int, reading: Boolean): AudioTrack {
        if (audioTrack != null && rate != configuredSampleRateHz) {
            // This path is only for provider rate changes. Keep the currently starting cue,
            // whose frames have not been written to the old clock.
            val pending = readings.filter { it.samples.written == 0 }
            readings.removeAll(pending.toSet())
            releaseTrackLocked("audio_rate_changed")
            readings.addAll(pending)
        }
        val track = audioTrack ?: createTrack(rate).also {
            audioTrack = it
            configuredSampleRateHz = rate
            if (reading) tuneReadingStart(it, rate)
            if (speed != 1f && !applySpeed(it)) {
                DiagnosticHub.record("LIVE_AUDIO_SPEED_REFUSED", mapOf("speed" to speed))
            }
        }
        if (track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()
        return track
    }

    private fun tuneReadingStart(track: AudioTrack, rate: Int) {
        // The allocation remains large enough for jitter. A short spoken word can be smaller
        // than that allocation, so waiting for a completely full track can leave it unheard.
        val frames = (rate / 15).coerceIn(1, track.bufferSizeInFrames.coerceAtLeast(1))
        val applied = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) track.setStartThresholdInFrames(frames)
            else track.setBufferSizeInFrames(frames)
        }.getOrNull()
        DiagnosticHub.record("READING_AUDIO_START_BUFFER", mapOf(
            "sampleRateHz" to rate, "requestedFrames" to frames, "appliedFrames" to applied,
        ))
    }

    private fun releaseTrackLocked(reason: String) {
        observeReadingsLocked(reason)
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
            // The low-latency path cannot time-stretch; a voice played faster or slower uses the
            // ordinary one.
            .setPerformanceMode(if (speed == 1f) AudioTrack.PERFORMANCE_MODE_LOW_LATENCY else AudioTrack.PERFORMANCE_MODE_NONE)
            .build()
    }

    companion object {
        const val DEFAULT_SAMPLE_RATE_HZ = 24_000
        const val MIN_SPEED = 0.5f
        const val MAX_SPEED = 2.0f
        private const val FALLBACK_BUFFER_BYTES = 9_600
        private const val MAX_CAPTURED_CUE_BYTES = 1_536_000
    }
}
