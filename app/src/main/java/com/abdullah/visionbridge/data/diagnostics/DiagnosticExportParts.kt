package com.abdullah.visionbridge.data.diagnostics

import java.io.File
import java.io.FileOutputStream
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Turns a diagnostic bundle into files that can be sent where uploads are limited to about 30 MB.
 *
 * [split] cuts a large bundle into numbered parts, each a complete zip that opens on its own. The
 * first part always carries every text file — events, verdicts, summaries, indexes — so the
 * analysis can start before the rest arrives; the media follow in order of their paths, which is
 * the order they were recorded in. [compact] makes one file under the limit that keeps what matters
 * most: all the text, then the exact images sent to Gemini, then Gemini's voice, then the screen
 * video, and the microphone last, newest first within each.
 */
object DiagnosticExportParts {
    /** Under the 30 MB upload limit, with room for the zip's own bookkeeping. */
    const val PART_LIMIT = 28_000_000L
    private const val ENTRY_OVERHEAD = 256L

    fun split(full: File, outDir: File, limit: Long = PART_LIMIT): List<File> {
        if (full.length() <= limit) return listOf(full)
        ZipFile(full).use { zip ->
            val entries = zip.entries().toList().filterNot { it.isDirectory }
            val (media, text) = entries.partition { EvidenceExportSelection.isMedia(it.name) }
            val ordered = text + media.sortedBy { it.name }
            val stem = full.name.removeSuffix(".zip")
            val parts = mutableListOf<MutableList<ZipEntry>>(mutableListOf())
            var used = 0L
            for (entry in ordered) {
                val cost = cost(entry)
                if (used + cost > limit && parts.last().isNotEmpty()) {
                    parts += mutableListOf<ZipEntry>()
                    used = 0L
                }
                parts.last() += entry
                used += cost
            }
            return parts.mapIndexed { index, part ->
                val name = "$stem-part-${"%02d".format(index + 1)}-of-${"%02d".format(parts.size)}.zip"
                val note = "الجزء ${index + 1} من ${parts.size}. أرسل الأجزاء كلها؛ كل جزء يُفتح وحده، " +
                    "والجزء الأول فيه السجل والملخص كاملين.\n" +
                    "Part ${index + 1} of ${parts.size}. Each part is a complete zip; part 1 holds every text file.\n\n" +
                    part.joinToString("\n") { it.name }
                write(zip, part, File(outDir, name), note)
            }
        }
    }

    fun compact(full: File, outDir: File, limit: Long = PART_LIMIT): File {
        ZipFile(full).use { zip ->
            val entries = zip.entries().toList().filterNot { it.isDirectory }
            val (media, text) = entries.partition { EvidenceExportSelection.isMedia(it.name) }
            var budget = limit - text.sumOf(::cost)
            val chosen = mutableListOf<ZipEntry>()
            val left = mutableListOf<String>()
            media.sortedWith(compareBy<ZipEntry> { priority(it.name) }.thenByDescending { it.name }).forEach { entry ->
                val cost = cost(entry)
                if (cost <= budget) { chosen += entry; budget -= cost } else left += entry.name
            }
            val out = File(outDir, full.name.removeSuffix(".zip") + "-compact.zip")
            val note = "ملف مختصر أقل من 30 ميجا: السجل كاملًا، ثم الصور المرسلة إلى Gemini، ثم صوت Gemini، " +
                "ثم فيديو الشاشة، الأحدث أولًا. ما لم يتسع مذكور أدناه.\n" +
                "Compact bundle: all text, then sent images, Gemini's voice, screen video, newest first.\n\n" +
                "Left out (${left.size}):\n" + left.joinToString("\n")
            return write(zip, text + chosen.sortedBy { it.name }, out, note)
        }
    }

    /** Lower is kept first. */
    internal fun priority(path: String): Int {
        val name = path.substringAfterLast('/')
        return when {
            name.startsWith("sent-") -> 0
            name.startsWith("audio-heard-") || name.startsWith("reading-") -> 1
            name.startsWith("audio-") && "-voice-" in name -> 2
            name.startsWith("inputs-") -> 3
            name.startsWith("timeline-") -> 4
            name.startsWith("audio-") -> 5
            else -> 6
        }
    }

    private fun cost(entry: ZipEntry): Long =
        maxOf(entry.compressedSize, 0L).let { if (it > 0) it else maxOf(entry.size, 0L) } + ENTRY_OVERHEAD + entry.name.length

    private fun write(zip: ZipFile, entries: List<ZipEntry>, out: File, note: String): File {
        out.parentFile?.mkdirs()
        ZipOutputStream(FileOutputStream(out)).use { target ->
            target.setLevel(Deflater.BEST_COMPRESSION)
            target.putNextEntry(ZipEntry("PART_INFO.txt"))
            target.write(note.toByteArray(Charsets.UTF_8))
            target.closeEntry()
            for (entry in entries) {
                target.setLevel(if (EvidenceExportSelection.isMedia(entry.name)) Deflater.NO_COMPRESSION else Deflater.BEST_COMPRESSION)
                target.putNextEntry(ZipEntry(entry.name))
                zip.getInputStream(entry).use { it.copyTo(target) }
                target.closeEntry()
            }
        }
        return out
    }
}
