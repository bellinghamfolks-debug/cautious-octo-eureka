package com.abdullah.visionbridge.capture

import android.graphics.Bitmap
import android.os.SystemClock
import com.abdullah.visionbridge.capture.vision.FrameStack
import com.abdullah.visionbridge.data.diagnostics.DiagnosticHub
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Keeps the clearer picture of what the glasses are looking at ready, in the background; see [FrameStack].
 *
 * Frames are offered as they come and never waited for: one that arrives while the last is being laid
 * down is passed over. The picture is given only when it is of the same view as the frame in hand. A
 * phone too slow for it goes on with single frames, as before.
 */
internal class ClearView {
    private val worker = Executors.newSingleThreadExecutor { task -> Thread(task, "clear-view").apply { priority = Thread.NORM_PRIORITY - 1; isDaemon = true } }
    private val busy = AtomicBoolean()
    private val stack = FrameStack()
    private var colours = IntArray(0)
    private var width = 0
    private var height = 0
    private var joinedAt = 0L
    private var joined = 0
    private var spentMs = 0L
    @Volatile private var tooSlow = false

    /** Takes a copy of [view]'s pixels; the caller keeps the bitmap. */
    fun offer(view: Bitmap, capturedAtMs: Long) {
        if (tooSlow || view.isRecycled || !busy.compareAndSet(false, true)) return
        try {
            val w = view.width; val h = view.height
            val pixels = IntArray(w * h)
            view.getPixels(pixels, 0, w, 0, 0, w, h)
            worker.execute {
                try { add(pixels, w, h, capturedAtMs) } catch (error: Throwable) {
                    tooSlow = true
                    DiagnosticHub.record("CLEAR_VIEW_OFF", mapOf("reason" to error.javaClass.simpleName))
                } finally { busy.set(false) }
            }
        } catch (_: Throwable) { busy.set(false) }
    }

    private fun add(pixels: IntArray, w: Int, h: Int, at: Long) {
        val started = SystemClock.elapsedRealtime()
        val luma = FloatArray(pixels.size) { i -> val p = pixels[i]; ((p shr 16 and 255) * 77 + (p shr 8 and 255) * 150 + (p and 255) * 29) / 256f }
        synchronized(this) {
            if (!stack.add(luma, w, h, at)) { colours = pixels; width = w; height = h }
            joinedAt = at
        }
        spentMs += SystemClock.elapsedRealtime() - started
        if (++joined % 20 == 0) {
            val each = spentMs / 20
            spentMs = 0
            DiagnosticHub.record("CLEAR_VIEW_PACE", mapOf("millisecondsEach" to each))
            if (each > SLOWEST_MS) { tooSlow = true; DiagnosticHub.record("CLEAR_VIEW_OFF", mapOf("reason" to "slow", "millisecondsEach" to each)) }
        }
    }

    /** The clearer picture of the view in [now], as a new bitmap, or null when there is none better than it. */
    fun of(now: Bitmap, atMs: Long): Bitmap? = synchronized(this) {
        if (tooSlow || now.isRecycled || now.width != width || now.height != height || atMs - joinedAt > FRESH_MS) return null
        val started = SystemClock.elapsedRealtime()
        val clear = stack.picture() ?: return null
        val out = IntArray(clear.size)
        for (i in clear.indices) {
            val p = colours[i]
            val r = p shr 16 and 255; val g = p shr 8 and 255; val b = p and 255
            val change = clear[i].toInt() - (r * 77 + g * 150 + b * 29 shr 8)
            out[i] = (255 shl 24) or ((r + change).coerceIn(0, 255) shl 16) or ((g + change).coerceIn(0, 255) shl 8) or (b + change).coerceIn(0, 255)
        }
        if (!sameView(now, out)) return null
        DiagnosticHub.record("CLEAR_VIEW_USED", mapOf("frames" to stack.frames, "ms" to SystemClock.elapsedRealtime() - started))
        Bitmap.createBitmap(out, width, height, Bitmap.Config.ARGB_8888)
    }

    /** The same, given up to [waitMs] for the frames that are still coming in. */
    suspend fun soon(now: Bitmap, waitMs: Long): Bitmap? {
        val until = SystemClock.elapsedRealtime() + waitMs
        while (true) {
            of(now, SystemClock.elapsedRealtime())?.let { return it }
            if (tooSlow || SystemClock.elapsedRealtime() >= until) return null
            kotlinx.coroutines.delay(40)
        }
    }

    fun reset() = synchronized(this) { stack.reset(); joinedAt = 0L }

    fun close() { worker.shutdownNow() }

    /** The view may have changed in the moment since the last frame was laid down. */
    private fun sameView(now: Bitmap, clear: IntArray): Boolean {
        var gap = 0L; var n = 0
        val row = IntArray(width)
        for (k in 1..14) {
            val y = height * k / 15
            now.getPixels(row, 0, width, 0, y, width, 1)
            var x = 0
            while (x < width - 16) {
                // Means of short runs, so that a pixel's shift of fine print is not taken for a change.
                var a = 0; var b = 0
                for (i in 0 until 16) { a += row[x + i] shr 8 and 255; b += clear[y * width + x + i] shr 8 and 255 }
                gap += abs(a - b) / 16; n++
                x += 48
            }
        }
        return n > 0 && gap / n < SAME_VIEW
    }

    companion object {
        private const val FRESH_MS = 450L
        private const val SLOWEST_MS = 140L
        private const val SAME_VIEW = 14
    }
}
