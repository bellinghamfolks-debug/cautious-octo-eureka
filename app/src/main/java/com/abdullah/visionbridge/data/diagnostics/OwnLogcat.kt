package com.abdullah.visionbridge.data.diagnostics

import java.io.File

/**
 * This app's own system log during a comprehensive test. Android lets an app read only its own
 * lines; they carry what no event of ours can — codec, AudioTrack and graphics warnings, and the
 * last words before a native crash. Rotated, at most [FILES] + 1 files of [FILE_KB].
 */
internal class OwnLogcat(private val directory: File) {
    private var process: Process? = null

    @Synchronized fun start() {
        if (process?.isAlive == true) return
        runCatching {
            directory.mkdirs()
            val expired = System.currentTimeMillis() - 14L * 24 * 60 * 60 * 1_000
            files().filter { it.lastModified() < expired }.forEach { it.delete() }
            process = ProcessBuilder("logcat", "-v", "epoch", "-f", File(directory, "app.log").path,
                "-r", FILE_KB.toString(), "-n", FILES.toString()).redirectErrorStream(true).start()
        }
    }

    @Synchronized fun stop() { process?.destroy(); process = null }

    fun files(): List<File> = directory.listFiles()?.filter { it.isFile }.orEmpty().sortedBy { it.name }

    @Synchronized fun clear() {
        val wasRunning = process?.isAlive == true
        stop()
        files().forEach { it.delete() }
        if (wasRunning) start()
    }

    private companion object { const val FILE_KB = 4_096; const val FILES = 4 }
}
