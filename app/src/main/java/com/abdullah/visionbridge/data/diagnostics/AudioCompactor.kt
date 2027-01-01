package com.abdullah.visionbridge.data.diagnostics

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Turns a recorded WAV into AAC for the export. Half an hour of a comprehensive test is some
 * 250 MB of raw sound, ten uploads; as 64 kbit/s speech it is under 30 MB. The WAV is kept whenever
 * anything about the conversion is in doubt.
 */
internal object AudioCompactor {
    fun compact(wav: File): File {
        val output = File(wav.parentFile, wav.nameWithoutExtension + ".m4a")
        val partial = File(wav.parentFile, output.name + ".part")
        val done = runCatching { encode(wav, partial) }.getOrDefault(false) && partial.length() > 0 && partial.renameTo(output)
        partial.delete()
        if (!done) return wav
        output.setLastModified(wav.lastModified())
        wav.delete()
        return output
    }

    private fun encode(wav: File, target: File): Boolean = RandomAccessFile(wav, "r").use { input ->
        val header = ByteArray(PlaybackWav.HEADER_BYTES).also(input::readFully)
        val rate = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).getInt(24)
        val totalFrames = (input.length() - PlaybackWav.HEADER_BYTES) / 2
        if (rate !in 8_000..48_000 || totalFrames < 1) return false
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 64_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        var muxer: MediaMuxer? = null
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            muxer = MediaMuxer(target.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val info = MediaCodec.BufferInfo()
            var track = -1
            var sent = 0L
            var inputDone = false
            var idle = 0
            while (true) {
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val buffer = checkNotNull(codec.getInputBuffer(index))
                        val want = minOf(buffer.capacity().toLong() and 1L.inv(), (totalFrames - sent) * 2).toInt()
                        val chunk = ByteArray(want)
                        if (want > 0) input.readFully(chunk)
                        buffer.clear()
                        buffer.put(chunk)
                        val timeUs = sent * 1_000_000L / rate
                        sent += want / 2
                        inputDone = sent >= totalFrames
                        codec.queueInputBuffer(index, 0, want, timeUs, if (inputDone) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                    }
                }
                val index = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                    }
                    index >= 0 -> {
                        idle = 0
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                            if (track < 0) return false
                            muxer.writeSampleData(track, checkNotNull(codec.getOutputBuffer(index)), info)
                        }
                        codec.releaseOutputBuffer(index, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                    inputDone && ++idle > 300 -> return false
                }
            }
            muxer.stop()
            track >= 0
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { muxer?.release() }
        }
    }
}
