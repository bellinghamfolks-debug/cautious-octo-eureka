package com.abdullah.visionbridge.data.diagnostics

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.random.Random

class DiagnosticExportPartsTest {
    private val dir: File = Files.createTempDirectory("export").toFile()
    @After fun clean() { dir.deleteRecursively() }

    /** A bundle like the real one: text, then sent images, voices, video and microphone. */
    private fun bundle(): File {
        val random = Random(7)
        val file = File(dir, "VisionBridge-automatic-diagnostics-x.zip")
        ZipOutputStream(file.outputStream()).use { zip ->
            fun put(name: String, bytes: ByteArray, media: Boolean) {
                zip.setLevel(if (media) Deflater.NO_COMPRESSION else Deflater.BEST_COMPRESSION)
                zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry()
            }
            put("00_VERDICT_AR.txt", "verdict".toByteArray(), false)
            put("sessions/s1/events.jsonl", ByteArray(200_000) { 'a'.code.toByte() }, false)
            repeat(6) { put("evidence/s1/sent-0000$it-text_reading.jpg", random.nextBytes(300_000), true) }
            repeat(4) { put("evidence/s1/audio-description-voice-000$it.wav", random.nextBytes(400_000), true) }
            repeat(4) { put("evidence/s1/timeline-000$it.mp4", random.nextBytes(500_000), true) }
            repeat(3) { put("evidence/s1/audio-companion-mic-000$it.wav", random.nextBytes(500_000), true) }
        }
        return file
    }

    private fun names(zip: File) = ZipFile(zip).use { z -> z.entries().toList().map { it.name } }

    @Test fun aSmallBundleIsSentAsItIs() {
        val full = bundle()
        assertEquals(listOf(full), DiagnosticExportParts.split(full, dir, limit = full.length() + 1))
    }

    @Test fun aLargeBundleBecomesPartsUnderTheLimitWithNothingLost() {
        val full = bundle()
        val limit = 2_000_000L
        val parts = DiagnosticExportParts.split(full, dir, limit)
        assertTrue(parts.size > 1)
        parts.forEach { assertTrue("${it.name} is ${it.length()}", it.length() <= limit + 100_000) }
        assertTrue(parts.first().name.contains("part-01-of-"))
        // Part one carries every text file, so analysis starts with it.
        assertTrue(names(parts.first()).containsAll(listOf("00_VERDICT_AR.txt", "sessions/s1/events.jsonl")))
        val all = parts.flatMap(::names).filter { it != "PART_INFO.txt" }.sorted()
        assertEquals(names(full).sorted(), all)
        // Each part opens on its own and says which part it is.
        parts.forEachIndexed { i, part ->
            val info = ZipFile(part).use { z -> z.getInputStream(z.getEntry("PART_INFO.txt")).readBytes().decodeToString() }
            assertTrue(info.contains("Part ${i + 1} of ${parts.size}"))
        }
    }

    @Test fun theCompactFileKeepsTextThenSentImagesThenVoicesUnderTheLimit() {
        val full = bundle()
        val compact = DiagnosticExportParts.compact(full, dir, limit = 3_400_000L)
        assertTrue(compact.length() <= 3_500_000L)
        val kept = names(compact)
        assertTrue(kept.containsAll(listOf("00_VERDICT_AR.txt", "sessions/s1/events.jsonl")))
        assertEquals(6, kept.count { it.contains("/sent-") })
        assertTrue(kept.count { it.contains("-voice-") } >= 1)
        assertEquals(0, kept.count { it.contains("companion-mic") })
        val info = ZipFile(compact).use { z -> z.getInputStream(z.getEntry("PART_INFO.txt")).readBytes().decodeToString() }
        assertTrue(info.contains("audio-companion-mic-0000.wav"))
    }

    @Test fun priorityOrder() {
        assertTrue(DiagnosticExportParts.priority("e/s/sent-00001-x.jpg") < DiagnosticExportParts.priority("e/s/audio-reading-voice-0001.wav"))
        assertTrue(DiagnosticExportParts.priority("e/s/reading-abc.wav") < DiagnosticExportParts.priority("e/s/inputs-0001.mp4"))
        assertTrue(DiagnosticExportParts.priority("e/s/timeline-0001.mp4") < DiagnosticExportParts.priority("e/s/audio-companion-mic-0001.wav"))
    }

    /** Mixing compression levels in one archive damages it on some Android versions: media is stored as it is. */
    @Test fun mediaIsStoredUntouchedAndEveryEntryOpens() {
        val full = bundle()
        val files = DiagnosticExportParts.split(full, dir, 2_000_000L) + DiagnosticExportParts.compact(full, File(dir, "c"), 3_000_000L)
        ZipFile(full).use { original ->
            files.forEach { file -> ZipFile(file).use { zip ->
                zip.entries().toList().filter { it.name != "PART_INFO.txt" }.forEach { entry ->
                    assertEquals(entry.name, if (EvidenceExportSelection.isMedia(entry.name)) ZipEntry.STORED else ZipEntry.DEFLATED, entry.method)
                    assertTrue(entry.name, zip.getInputStream(entry).readBytes()
                        .contentEquals(original.getInputStream(original.getEntry(entry.name)).readBytes()))
                }
            } }
        }
        val image = File(dir, "x.jpg").apply { writeBytes(ByteArray(70_000) { it.toByte() }) }
        assertEquals(70_000L, StoredZipEntry.of("x.jpg", image).size)
    }
}
