package com.abdullah.visionbridge.data.gemini

import kotlin.math.abs

/**
 * Keeps pictures of a page while it is being read aloud.
 *
 * A long page is read from one picture, and the user moves along the page as they listen. In the
 * build-98 field test a paragraph passed in front of the camera during a 44-second reading and was
 * never read: when the voice stopped, the camera was already below it. The pictures kept here go
 * with the next request, which carries on after the last words heard.
 */
internal class PageFollower {
    private data class Kept(val sample: FloatArray, val jpeg: ByteArray)
    private val kept = ArrayDeque<Kept>()
    private var first: FloatArray? = null
    private var lastAt = 0L

    val isEmpty: Boolean @Synchronized get() = kept.isEmpty()

    /** A reading began from the picture [sample] was made from. */
    @Synchronized fun begin(sample: FloatArray, now: Long) { kept.clear(); first = sample; lastAt = now }

    fun due(now: Long): Boolean = synchronized(this) { first != null && now - lastAt >= EVERY_MS }

    /** Looked at and found to show nothing new; not looked at again for a moment. */
    @Synchronized fun looked(now: Long) { lastAt = now - EVERY_MS + 700 }

    /** Keeps the picture when it shows something the ones before it did not. */
    @Synchronized fun offer(sample: FloatArray, now: Long, jpeg: () -> ByteArray): Boolean {
        if (!due(now)) return false
        val previous = kept.lastOrNull()?.sample ?: first ?: return false
        if (!moved(previous, sample)) return false
        lastAt = now
        kept.addLast(Kept(sample, jpeg()))
        // Too many: every other one goes, so the whole way along the page stays covered.
        if (kept.size > MAX_KEPT) {
            val thinned = kept.filterIndexed { index, _ -> index % 2 == 1 }
            kept.clear(); kept.addAll(thinned)
        }
        return true
    }

    /**
     * At most [count] pictures in the order they were seen, spread over the whole way; then empty. No more
     * than [mostBytes] of them, the newest kept, but always one.
     */
    @Synchronized fun take(count: Int, mostBytes: Long = Long.MAX_VALUE): List<ByteArray> {
        val all = kept.map { it.jpeg }
        clear()
        if (count <= 0 || all.isEmpty()) return emptyList()
        val chosen = if (all.size <= count) all else List(count) { all[((it + 1) * all.size / count) - 1] }
        var fits = chosen
        while (fits.size > 1 && fits.sumOf { it.size.toLong() } > mostBytes) fits = fits.drop(1)
        return fits
    }

    @Synchronized fun clear() { kept.clear(); first = null }

    private fun moved(a: FloatArray, b: FloatArray): Boolean {
        if (a.size != b.size) return true
        return a.indices.count { abs(a[it] - b[it]) > 14 } > a.size / 12
    }

    companion object {
        const val EVERY_MS = 2_500L
        const val MAX_KEPT = 8
        const val MAX_SENT = 3
    }
}
