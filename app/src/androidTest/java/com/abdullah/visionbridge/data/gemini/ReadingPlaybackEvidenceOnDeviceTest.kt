package com.abdullah.visionbridge.data.gemini

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.abdullah.visionbridge.data.diagnostics.DiagnosticHub
import com.abdullah.visionbridge.data.diagnostics.DiagnosticRecorder
import com.abdullah.visionbridge.data.speech.LivePcmAudioPlayer
import com.abdullah.visionbridge.data.speech.ReadingPlayout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.zip.ZipFile

@RunWith(AndroidJUnit4::class)
class ReadingPlaybackEvidenceOnDeviceTest {
    @Test fun actualAudioTrackPlayoutExportsOnlyThePlayedPrefixWhenOptedIn() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val recorder = DiagnosticRecorder(context)
        DiagnosticHub.initialize(recorder)
        DiagnosticHub.startSession(mapOf("captureMode" to "TEXT_READING"))
        val output = LivePcmAudioPlayer()
        val offId = UUID.randomUUID().toString()
        val fullId = UUID.randomUUID().toString()
        val cutId = UUID.randomUUID().toString()
        try {
            suspend fun play(id: String, pcm: ByteArray, interrupt: Boolean) {
                val started = CompletableDeferred<Long>()
                val done = CompletableDeferred<Boolean>()
                val cue = ReadingPlayout(id, mapOf("frameId" to "synthetic"), SystemClock.elapsedRealtimeNanos(),
                    started = { started.complete(it) }, finished = { done.complete(it) })
                val epoch = output.currentEpoch()
                assertTrue(output.enqueueReading(epoch, pcm.copyOf(), RATE, cue))
                // An actual playhead advances even before the end of the server turn.
                checkNotNull(withTimeoutOrNull(5_000) { started.await() }) {
                    "AudioTrack did not start the ${pcm.size / 2}-sample clip (save=${DiagnosticHub.readingAudioEvidence.value})"
                }
                if (interrupt) output.interrupt("synthetic_target_changed")
                else output.finishReading(epoch, id, generatedFully = true)
                val completed = withTimeoutOrNull(5_000) { done.await() }
                assertEquals("AudioTrack did not finish the ${pcm.size / 2}-sample clip", !interrupt, completed)
            }
            DiagnosticHub.setReadingAudioEvidence(false)
            val short = tone(3_600)
            play(offId, short, interrupt = false)
            DiagnosticHub.setReadingAudioEvidence(true)
            play(fullId, short, interrupt = false)
            val long = tone(RATE * 2)
            play(cutId, long, interrupt = true)

            val export = DiagnosticHub.export()
            ZipFile(export).use { zip ->
                val files = zip.entries().asSequence().map { it.name }.toList()
                assertFalse(files.any { it.endsWith("reading-$offId.wav") })
                fun data(id: String): ByteArray {
                    val file = files.single { it.endsWith("reading-$id.wav") }
                    val wav = zip.getInputStream(zip.getEntry(file)).use { it.readBytes() }
                    assertEquals(wav.size - 44, ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN).getInt(40))
                    return wav.copyOfRange(44, wav.size)
                }
                assertArrayEquals(short, data(fullId))
                val prefix = data(cutId)
                assertTrue(prefix.isNotEmpty() && prefix.size < long.size)
                assertArrayEquals(long.copyOf(prefix.size), prefix)
                val manifest = zip.getInputStream(zip.getEntry("export_manifest.json")).bufferedReader().use {
                    JSONObject(it.readText())
                }
                assertTrue(manifest.getBoolean("includesReadingPlaybackAudio"))
                assertFalse(manifest.getBoolean("includesMicrophoneAudio"))
            }
        } finally {
            output.close()
            DiagnosticHub.setReadingAudioEvidence(false)
            DiagnosticHub.clearReadingPlayback()
            DiagnosticHub.endSession("synthetic_test_complete")
        }
    }

    private fun tone(frames: Int): ByteArray {
        val signal = ByteBuffer.allocate(frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(frames) { signal.putShort(if (it % 56 < 28) 6000 else -6000) }
        return signal.array()
    }

    private companion object { const val RATE = 24_000 }
}
