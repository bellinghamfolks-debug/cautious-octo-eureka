package com.abdullah.visionbridge.data.diagnostics

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

class ComprehensiveDiagnosticsTest {
    private val root: File = Files.createTempDirectory("evidence").toFile()

    @After fun reset() {
        DiagnosticProfile.comprehensive = false
        DiagnosticProfile.microphone = false
        root.deleteRecursively()
    }

    private fun store() = EvidenceStore(File(root, "evidence").apply { mkdirs() }).apply { currentSessionId = "s1" }

    @Test fun theComprehensiveProfileCoversFortyMinutesWithRoomForEverything() {
        assertEquals(10 * 60_000L, DiagnosticProfile.windowMs)
        assertEquals(30_000_000L, EvidenceVideoPlan.EXPORT_BYTE_LIMIT)
        DiagnosticProfile.comprehensive = true
        assertTrue(DiagnosticProfile.windowMs >= 20 * 60_000L)
        assertTrue(EvidenceVideoPlan.EXPORT_BYTE_LIMIT > 30_000_000L)
        assertTrue(DiagnosticProfile.evidenceByteCap <= DiagnosticProfile.exportByteLimit)
        // The screen video keeps a sensible rate over the long window instead of the maximum.
        val bitrate = EvidenceVideoPlan.totalBitrate(0, 0)
        assertTrue(bitrate < EvidenceVideoPlan.MAX_TOTAL_BITRATE)
    }

    @Test fun nothingIsKeptUnlessTheProfileIsOn() {
        val store = store()
        assertFalse(store.appendAudio("description-voice", ByteArray(4800), 24_000, 0, 0, emptyMap()))
        assertNull(store.saveSentImage(byteArrayOf(1, 2, 3), "TEXT_READING", 0, emptyMap()))
    }

    @Test fun eachUtteranceBecomesItsOwnPlayableTimestampedFile() {
        DiagnosticProfile.comprehensive = true
        val store = store()
        val second = ByteArray(48_000) { (it % 7).toByte() }
        assertTrue(store.appendAudio("description-voice", second, 24_000, 1_000, 10_000, mapOf("turnId" to "t1")))
        assertTrue(store.appendAudio("description-voice", second, 24_000, 2_000, 11_000, mapOf("turnId" to "t1")))
        // A pause of more than 1.5 s starts a new file.
        assertTrue(store.appendAudio("description-voice", second, 24_000, 9_000, 18_000, mapOf("turnId" to "t2")))
        store.closeAudioStreams()
        val files = File(root, "evidence/s1").listFiles()!!.filter { it.name.endsWith(".wav") }.sortedBy { it.name }
        assertEquals(listOf("audio-description-voice-0001.wav", "audio-description-voice-0002.wav"), files.map { it.name })
        val header = ByteBuffer.wrap(files[0].readBytes(), 0, 44).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(24_000, header.getInt(24))
        assertEquals(96_000, header.getInt(40))
        assertEquals(44 + 96_000L, files[0].length())
        val index = File(root, "evidence/s1/audio.jsonl").readLines().map(::JSONObject)
        assertEquals(2, index.size)
        assertEquals(2_000L, index[0].getLong("durationMs"))
        assertEquals("t1", index[0].getString("turnId"))
        assertEquals(9_000L, index[1].getLong("startEpochMs"))
    }

    @Test fun theSentImageIsKeptByteForByte() {
        DiagnosticProfile.comprehensive = true
        val store = store()
        val jpeg = ByteArray(5_000) { (it * 31).toByte() }
        val path = store.saveSentImage(jpeg, "SCENE_DESCRIPTION", 123, mapOf("turnId" to "t9"))!!
        assertTrue(File(root, "evidence/$path").readBytes().contentEquals(jpeg))
        val entry = JSONObject(File(root, "evidence/s1/sent.jsonl").readLines().single())
        assertEquals("t9", entry.getString("turnId"))
        assertEquals("SCENE_DESCRIPTION", entry.getString("mode"))
    }

    @Test fun badChannelNamesAreRefused() {
        DiagnosticProfile.comprehensive = true
        assertFalse(store().appendAudio("../escape", ByteArray(100), 24_000, 0, 0, emptyMap()))
    }

    @Test fun soundBeingWrittenWhenTheProcessDiedIsRecovered() {
        DiagnosticProfile.comprehensive = true
        val dying = store()
        assertTrue(dying.appendAudio("description-voice", ByteArray(24_000), 24_000, 1_000, 10_000, emptyMap()))
        // No close: the process is gone. The next start finds the half-written file.
        store()
        val file = File(root, "evidence/s1/audio-description-voice-0001.wav")
        assertEquals(44 + 24_000L, file.length())
        assertEquals(24_000, ByteBuffer.wrap(file.readBytes(), 0, 44).order(ByteOrder.LITTLE_ENDIAN).getInt(40))
        val entry = JSONObject(File(root, "evidence/s1/audio.jsonl").readLines().single())
        assertTrue(entry.getBoolean("recoveredAfterProcessDeath"))
        assertEquals("description-voice", entry.getString("channel"))
        assertEquals(500L, entry.getLong("durationMs"))
    }

    @Test fun theLedgerAccountsForEveryMessageAndKeepsBoundaries() {
        val entries = mutableListOf<Map<String, Any?>>()
        val ledger = WireLedger { entries += it }
        ledger.add(0, "t1", "dropped_as_superseded", 960, "أمامك ", emptyList())
        ledger.add(40, "t1", "dropped_as_superseded", 960, "طاولة", emptyList())
        ledger.add(80, "t1", "accepted", 960, " سلك أسود", emptyList())
        ledger.add(90, "t1", "accepted", 0, "", listOf("turnComplete"))
        ledger.add(5_000, "t2", "accepted", 960, "x", emptyList())
        ledger.add(5_600, "t2", "accepted", 960, "y", emptyList())
        ledger.flush(); ledger.flush()
        assertEquals(listOf("dropped_as_superseded", "accepted", "accepted", "accepted"), entries.map { it["disposition"] })
        assertEquals("أمامك طاولة", entries[0]["text"])
        assertEquals(1_920L, entries[0]["audioBytes"])
        assertEquals("turnComplete", entries[1]["flags"])
        assertEquals(6, entries.sumOf { it["messages"] as Int })
    }

    @Test fun aStutterInsideSpeechIsMeasuredAndAnOrdinaryPauseIsNot() {
        val gaps = mutableListOf<Map<String, Any?>>()
        val meter = SpeechGapMeter { gaps += it }
        meter.wrote(1, 24_000, 24_000, 1f, 1_000) // Plays until 2000.
        meter.wrote(1, 12_000, 24_000, 1f, 1_500) // In time; until 2500.
        meter.wrote(1, 12_000, 24_000, 1f, 2_900) // 400 ms of silence; until 3400.
        assertEquals(400L, gaps.single()["gapMs"])
        assertEquals(1_500L, gaps.single()["spokenBeforeMs"])
        meter.wrote(1, 12_000, 24_000, 1f, 9_000) // The next answer, seconds later.
        meter.wrote(2, 12_000, 24_000, 1f, 9_900) // Speech was replaced.
        assertEquals(1, gaps.size)
        // Faster speech runs out sooner.
        meter.wrote(2, 24_000, 24_000, 2f, 9_950)
        meter.wrote(2, 24_000, 24_000, 2f, 11_100)
        assertEquals(200L, gaps.last()["gapMs"])
    }
}
