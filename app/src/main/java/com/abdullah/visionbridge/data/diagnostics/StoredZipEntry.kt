package com.abdullah.visionbridge.data.diagnostics

import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry

/**
 * A zip entry kept as it is, for media that is already compressed.
 *
 * Never mix compression levels in one archive instead: switching a stream from level 0 back to 9
 * makes the zlib of some Android versions write entries that cannot be opened ("invalid code lengths
 * set"), and the ones that follow the media are the verdict, the summary and the indexes.
 */
internal object StoredZipEntry {
    fun of(name: String, size: Long, crc: Long) = ZipEntry(name).apply {
        method = ZipEntry.STORED
        this.size = size
        compressedSize = size
        this.crc = crc
    }

    fun of(name: String, file: File): ZipEntry {
        val crc = CRC32()
        var size = 0L
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                crc.update(buffer, 0, count)
                size += count
            }
        }
        return of(name, size, crc.value)
    }
}
