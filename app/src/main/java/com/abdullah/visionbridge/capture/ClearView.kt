package com.abdullah.visionbridge.capture

import android.graphics.Bitmap
import android.os.SystemClock
import com.abdullah.visionbridge.capture.vision.RecentFrames
import com.abdullah.visionbridge.data.diagnostics.DiagnosticHub
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Keeps the last moment of what the glasses saw, and gives its sharpest frame when asked; see [RecentFrames].
 *
 * Frames are offered as they come and never waited for: one that arrives while the last is being put
 * away is passed over. A phone too slow for it goes on with the frame in hand.
 */
class ClearView {
    private val worker = Executors.newSingleThreadExecutor { task -> Thread(task, "clear-view").apply { priority = Thread.NORM_PRIORITY - 1; isDaemon = true } }
    private val busy = AtomicBoolean()
    private val recent = RecentFrames<Kept>()
    private var kept = 0
    private var spentMs = 0L
    @Volatile private var tooSlow = false

    /** When the newest frame that can be chosen was seen. */
    @Volatile var newestAt = 0L
        private set

    /** Brightness at full size and colour at half, as video has it: three bytes for every two pixels. */
    private class Kept(val luma: ByteArray, val blue: ByteArray, val red: ByteArray, val width: Int, val height: Int) {
        fun bitmap(): Bitmap {
            val half = (width + 1) / 2
            val out = IntArray(width * height)
            for (y in 0 until height) for (x in 0 until width) {
                val i = y * width + x; val c = y / 2 * half + x / 2
                val l = luma[i].toInt() and 255; val b = blue[c].toInt(); val r = red[c].toInt()
                // Blue and red are kept as half their distance from the brightness; green is what is left of it.
                val rr = l + 2 * r; val bb = l + 2 * b
                out[i] = (255 shl 24) or (rr.coerceIn(0, 255) shl 16) or (((l * 256 - 77 * rr - 29 * bb) / 150).coerceIn(0, 255) shl 8) or bb.coerceIn(0, 255)
            }
            return Bitmap.createBitmap(out, width, height, Bitmap.Config.ARGB_8888)
        }
    }

    /** Takes a copy of [view]; the caller keeps the bitmap. */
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
        val frame = keep(pixels, w, h)
        synchronized(recent) { recent.add(frame, frame.luma, w, h, at) }
        newestAt = at
        spentMs += SystemClock.elapsedRealtime() - started
        if (++kept % 20 == 0) {
            val each = spentMs / 20
            spentMs = 0
            DiagnosticHub.record("CLEAR_VIEW_PACE", mapOf("millisecondsEach" to each))
            if (each > SLOWEST_MS) { tooSlow = true; DiagnosticHub.record("CLEAR_VIEW_OFF", mapOf("reason" to "slow", "millisecondsEach" to each)) }
        }
    }

    /** A frame of the same view as the one in hand, as the camera sent it; the receiver recycles it. */
    class Sharp internal constructor(val picture: Bitmap, val sharper: Double, val at: Long)

    /**
     * Up to [count] frames of the view in [now], seen at [atMs], sharpest within [area] first, each at
     * least [sharper] times as sharp there as the frame in hand.
     */
    fun sharpest(now: Bitmap, atMs: Long, area: RecentFrames.Area, sharper: Double = WORTH_IT, count: Int = 1): List<Sharp> {
        if (tooSlow || now.isRecycled) return emptyList()
        val started = SystemClock.elapsedRealtime()
        val w = now.width; val h = now.height
        val pixels = IntArray(w * h)
        now.getPixels(pixels, 0, w, 0, 0, w, h)
        val luma = ByteArray(pixels.size) { brightness(pixels[it]).toByte() }
        val found = synchronized(recent) { recent.sharpest(luma, w, h, atMs, area) }
        val chosen = found.filter { it.sharpness >= sharper }.take(count)
        DiagnosticHub.record("CLEAR_VIEW_CHOSEN", mapOf("frames" to found.size, "best" to found.firstOrNull()?.sharpness,
            "taken" to chosen.size, "olderByMs" to chosen.firstOrNull()?.let { atMs - it.at }, "ms" to SystemClock.elapsedRealtime() - started))
        return chosen.map { Sharp(it.picture.bitmap(), it.sharpness, it.at) }
    }

    fun reset() = synchronized(recent) { recent.clear(); newestAt = 0L }

    fun close() { worker.shutdownNow() }

    private fun brightness(p: Int) = (p shr 16 and 255) * 77 + (p shr 8 and 255) * 150 + (p and 255) * 29 shr 8

    private fun keep(pixels: IntArray, w: Int, h: Int): Kept {
        val luma = ByteArray(w * h); val half = (w + 1) / 2
        val blue = ByteArray(half * ((h + 1) / 2)); val red = ByteArray(blue.size)
        for (i in pixels.indices) luma[i] = brightness(pixels[i]).toByte()
        for (y in 0 until h step 2) for (x in 0 until w step 2) {
            val p = pixels[y * w + x]; val l = luma[y * w + x].toInt() and 255; val c = y / 2 * half + x / 2
            blue[c] = (((p and 255) - l) / 2).toByte(); red[c] = (((p shr 16 and 255) - l) / 2).toByte()
        }
        return Kept(luma, blue, red, w, h)
    }

    companion object {
        /** Less than this is not seen in the letters. */
        const val WORTH_IT = 1.08
        private const val SLOWEST_MS = 120L
    }
}
