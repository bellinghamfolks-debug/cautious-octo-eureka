package com.abdullah.visionbridge.companion

import com.abdullah.visionbridge.data.speech.PlaybackPace
import com.abdullah.visionbridge.data.speech.SpeechLevel
import com.abdullah.visionbridge.data.diagnostics.DiagnosticHub
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.*
import android.media.audiofx.AcousticEchoCanceler
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import java.util.ArrayDeque
import kotlin.concurrent.thread

internal interface DuplexAudio {
    fun start()
    fun interrupt()
    fun offer(bytes: ByteArray): Boolean
    fun close()
    /** Speech accepted but not yet played. */
    fun pendingMs(): Long = 0
    /** The speech-rate setting, applied to the companion's voice without changing its pitch. */
    fun setSpeed(rate: Float) {}
    /** Nothing more of the current answer will arrive. */
    fun answerArrived() {}
}

/** A session owns the communication route, recorder, playback queue and echo canceller together. */
@Suppress("DEPRECATION")
internal class CompanionAudio(
    private val context: Context,
    private val input: (ByteArray) -> Unit,
    private val failed: () -> Unit,
) : DuplexAudio {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val queue = ArrayDeque<ByteArray>()
    private val lock = Object()
    private val level = SpeechLevel()
    private var originalSpeaker = false
    private var changedSpeaker = false
    private var queued = 0
    private var generation = 0L
    @Volatile private var running = false
    @Volatile private var sessionId = 0L
    private var failedSessionId = -1L
    private var recorder: AudioRecord? = null
    private var player: AudioTrack? = null
    private var echo: AcousticEchoCanceler? = null
    private var previousMode = AudioManager.MODE_NORMAL
    private var previousRoute: AudioDeviceInfo? = null
    private var ownRoute: AudioDeviceInfo? = null
    private var scoStarted = false
    private var registered = false
    private var ownsMode = false
    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) = route()
        override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) = route()
    }

    @Synchronized private fun route() {
        if (!running) return
        if (Build.VERSION.SDK_INT >= 31) {
            val available = manager.availableCommunicationDevices
            val headset = available.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLE_HEADSET || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || it.type == AudioDeviceInfo.TYPE_USB_HEADSET || it.type == AudioDeviceInfo.TYPE_HEARING_AID
            }
            val output = headset ?: available.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            if (output != null && output.id != manager.communicationDevice?.id) {
                if (manager.setCommunicationDevice(output)) ownRoute = output
            }
        } else {
            val available = manager.isBluetoothScoAvailableOffCall &&
                manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                }
            if (available && !scoStarted && !manager.isBluetoothScoOn) {
                manager.startBluetoothSco()
                manager.isBluetoothScoOn = true
                scoStarted = true
            } else if (!available && scoStarted) {
                manager.stopBluetoothSco()
                manager.isBluetoothScoOn = false
                scoStarted = false
            }
            val wired = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET }
            val speaker = !wired && !available
            if (manager.isSpeakerphoneOn != speaker) {
                manager.isSpeakerphoneOn = speaker
                changedSpeaker = true
            }
        }
    }

    @Volatile private var speed = 1f

    override fun setSpeed(rate: Float) {
        speed = rate.coerceIn(0.5f, 2f)
        pacedGeneration = -1L
        player?.let(::applySpeed)
    }

    private fun applySpeed(track: AudioTrack) {
        val applied = runCatching {
            track.playbackParams = PlaybackParams().setSpeed(speed).setPitch(1f)
            track.playbackParams.speed
        }.getOrNull()
        DiagnosticHub.record("COMPANION_AUDIO_SPEED", mapOf("requested" to speed, "applied" to applied))
    }

    private val pace = PlaybackPace()
    private var pacedAt = 0L
    @Volatile private var pacedGeneration = -1L
    private var pacedSpeed = 1f
    private var writtenFrames = 0L
    @Volatile private var answerWhole = false

    override fun answerArrived() { answerWhole = true }

    /** See [PlaybackPace]. The voice thread only, under [lock]. */
    private fun keepPace(track: AudioTrack, epoch: Long) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (pacedGeneration != epoch) { pacedGeneration = epoch; pace.restart(speed); answerWhole = false }
        else if (now - pacedAt < PlaybackPace.EVERY_MS) return
        pacedAt = now
        val played = track.playbackHeadPosition.toLong() and 0xffffffffL
        val inHand = queued * 1000L / 48_000 + (writtenFrames - played).coerceAtLeast(0) / 24
        val next = pace.next(speed, inHand, answerWhole)
        if (kotlin.math.abs(next - pacedSpeed) < 0.015f) return
        if (runCatching { track.playbackParams = track.playbackParams.setSpeed(next).setPitch(1f) }.isSuccess) pacedSpeed = next
    }

    @Synchronized override fun start() {
        check(ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        previousMode = manager.mode
        if (Build.VERSION.SDK_INT < 31) originalSpeaker = manager.isSpeakerphoneOn
        if (Build.VERSION.SDK_INT >= 31) previousRoute = manager.communicationDevice
        manager.mode = AudioManager.MODE_IN_COMMUNICATION
        ownsMode = true
        val id = ++sessionId
        running = true
        route()
        manager.registerAudioDeviceCallback(devices, Handler(Looper.getMainLooper()))
        registered = true
        val minIn = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setAudioFormat(format(16000, AudioFormat.CHANNEL_IN_MONO)).setBufferSizeInBytes(maxOf(6400, minIn * 2)).build()
        recorder = record
        check(record.state == AudioRecord.STATE_INITIALIZED)
        if (AcousticEchoCanceler.isAvailable()) {
            echo = runCatching { AcousticEchoCanceler.create(record.audioSessionId)?.apply { enabled = true } }.getOrNull()
        }
        val minOut = AudioTrack.getMinBufferSize(24000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(format(24000, AudioFormat.CHANNEL_OUT_MONO)).setBufferSizeInBytes(maxOf(4800,minOut * 2))
            .setTransferMode(AudioTrack.MODE_STREAM).build()
        player = track
        check(track.state == AudioTrack.STATE_INITIALIZED)
        applySpeed(track)
        track.play()
        record.startRecording()
        check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING)
        DiagnosticHub.record("COMPANION_AUDIO_CONFIGURED", mapOf(
            "echoCancellation" to (echo?.enabled == true),
            "inputRateHz" to record.sampleRate, "outputRateHz" to track.sampleRate,
            "routeType" to if (Build.VERSION.SDK_INT >= 31) manager.communicationDevice?.type else null))
        thread(name = "sight-companion-mic", isDaemon = true) {
            val buffer = ByteArray(1280) // 40 ms at 16 kHz. Never replay microphone history after a network outage.
            try {
                while (running && sessionId == id) {
                    val count = record.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                    if (count < 0) { reportFailure(id); break }
                    if (count > 0 && running && sessionId == id) input(buffer.copyOf(count))
                }
            } catch (_: RuntimeException) { reportFailure(id) }
        }
        thread(name = "sight-companion-voice", isDaemon = true) {
            try { play(track, id) } catch (_: RuntimeException) { reportFailure(id) }
        }
    }

    private fun format(rate: Int, channel: Int) = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .setSampleRate(rate).setChannelMask(channel).build()

    @Synchronized private fun reportFailure(id: Long) {
        if (running && sessionId == id && failedSessionId != id) {
            failedSessionId = id
            failed()
        }
    }

    /** Used by the voice thread only. */
    private val gaps = com.abdullah.visionbridge.data.diagnostics.SpeechGapMeter {
        DiagnosticHub.record("SPEECH_GAP", it + ("voice" to "companion"))
    }

    private fun play(track: AudioTrack, id: Long) {
        var reportedGeneration = -1L
        while (running && sessionId == id) {
            val (epoch, bytes) = synchronized(lock) {
                while (running && sessionId == id && queue.isEmpty()) lock.wait()
                if (!running || sessionId != id) return
                val bytes = queue.removeFirst()
                queued -= bytes.size
                generation to bytes
            }
            var offset = 0
            while (offset < bytes.size && running && sessionId == id) {
                val n = synchronized(lock) {
                    if (!running || sessionId != id || epoch != generation) return@synchronized null
                    track.write(bytes, offset, bytes.size - offset, AudioTrack.WRITE_NON_BLOCKING).also {
                        if (it > 0) writtenFrames += it / 2
                        keepPace(track, epoch)
                    }
                } ?: break
                if (n < 0) { reportFailure(id); return }
                if (n == 0) Thread.sleep(8)
                else {
                    DiagnosticHub.heard("heard-companion", bytes, offset, n, 24_000)
                    gaps.wrote(epoch, n / 2, 24_000, speed, android.os.SystemClock.elapsedRealtime())
                    offset += n
                    if (reportedGeneration != epoch) {
                        reportedGeneration = epoch
                        DiagnosticHub.record("COMPANION_AUDIO_OUTPUT_WRITTEN", mapOf(
                            "routeType" to track.routedDevice?.type, "generation" to epoch))
                    }
                }
            }
        }
    }

    override fun offer(bytes: ByteArray): Boolean = synchronized(lock) {
        if (!running || bytes.size + queued > MAX_QUEUED_BYTES) return false
        level.adjust(bytes, 24000)
        answerWhole = false
        queue.addLast(bytes)
        queued += bytes.size
        lock.notifyAll()
        true
    }

    override fun pendingMs(): Long = synchronized(lock) { queued * 1000L / 48_000 }

    override fun interrupt() = synchronized(lock) {
        if (queued > 0) DiagnosticHub.record("COMPANION_AUDIO_DISCARDED", mapOf("queuedMs" to queued * 1000L / 48_000))
        level.reset()
        generation++
        writtenFrames = 0
        queue.clear()
        queued = 0
        player?.let { track ->
            runCatching { track.pause(); track.flush(); if (running) track.play() }
        }
        Unit
    }

    @Synchronized override fun close() {
        sessionId++
        running = false
        synchronized(lock) { interrupt(); lock.notifyAll(); player?.release(); player = null }
        runCatching { recorder?.stop() }
        recorder?.release()
        recorder = null
        echo?.release()
        echo = null
        if (registered) manager.unregisterAudioDeviceCallback(devices)
        registered = false
        if (Build.VERSION.SDK_INT >= 31) {
            if (ownRoute != null && manager.communicationDevice?.id == ownRoute?.id) {
                manager.clearCommunicationDevice()
                previousRoute?.let { old -> manager.availableCommunicationDevices.firstOrNull { it.id == old.id }?.let(manager::setCommunicationDevice) }
            }
        } else if (scoStarted) { manager.stopBluetoothSco(); manager.isBluetoothScoOn = false }
        if (Build.VERSION.SDK_INT < 31 && changedSpeaker) manager.isSpeakerphoneOn = originalSpeaker
        changedSpeaker = false
        ownRoute = null
        scoStarted = false
        if (ownsMode && manager.mode == AudioManager.MODE_IN_COMMUNICATION) manager.mode = previousMode
        ownsMode = false
    }

    private companion object {
        /**
         * Two minutes of speech. The service sends faster than speech is played; at the earlier ten
         * seconds a long answer — a menu, a full label — filled the queue and was thrown away whole.
         */
        const val MAX_QUEUED_BYTES = 48_000 * 120
    }
}
