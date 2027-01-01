package com.abdullah.visionbridge.data.gemini

import android.graphics.Bitmap
import android.os.SystemClock
import com.abdullah.visionbridge.capture.ClearView
import com.abdullah.visionbridge.capture.SpokenNotices
import com.abdullah.visionbridge.capture.vision.RecentFrames
import com.abdullah.visionbridge.data.diagnostics.DiagnosticHub
import com.abdullah.visionbridge.data.paddleocr.TextBox
import kotlinx.coroutines.delay

/**
 * Chooses the picture of the print that is sent, with the phone's own reader as the judge.
 *
 * The reader is not good enough to be heard, but it knows when it cannot read: on simulated video with
 * known print its certainty told lines that could be read from lines that could not in 98 cases of a
 * hundred, where every measure of blur did worse and was deceived by the noise of the video. So a view
 * it reads with certainty goes at once. For one it does not, the sharpest frame of the last moment is
 * tried in its place, and for a moment a better one is waited for: the glasses may just be focusing.
 */
internal class PrintLook(
    private val locate: suspend (Bitmap) -> List<TextBox>?,
    private val legibility: suspend (Bitmap, List<TextBox>) -> Float?,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    /** [picture] is the frame asked about, or a sharper one of the same view that the receiver recycles. */
    class Look(val picture: Bitmap, val spots: List<TextBox>, val certainty: Float?, val seenAt: Long)

    suspend fun at(frame: Bitmap, seenAt: Long, spots: List<TextBox>, views: ClearView?, waitMs: Long, wanted: () -> Boolean = { true }): Look {
        val first = legibility(frame, spots)
        // From here: what the reader took is not waiting, and on a phone it is as long as the pause allowed below.
        val started = clock()
        var best = Look(frame, spots, first, seenAt)
        val whole = TextZoom.whole(spots, frame.width, frame.height)
        if (views == null || whole == null || (first ?: 0f) >= CLEAR) return best
        val area = RecentFrames.Area(whole.left, whole.top, whole.right, whole.bottom)
        var tried = 1.0
        var newest = -1L
        var improvedAt = started
        var looks = 0
        while (true) {
            if (views.newestAt != newest) {
                newest = views.newestAt
                val next = views.sharpest(frame, seenAt, area, tried * ClearView.WORTH_IT).firstOrNull()
                if (next != null) {
                    looks++
                    tried = next.sharper
                    improvedAt = clock()
                    // Print too soft to be found in the one frame is found in the other.
                    val found = locate(next.picture)?.ifEmpty { null } ?: spots
                    val certainty = legibility(next.picture, found)
                    val sure = best.certainty
                    if (sure == null || certainty == null || certainty > sure + BETTER) {
                        if (best.picture !== frame) best.picture.recycle()
                        best = Look(next.picture, found, certainty, next.at)
                    } else next.picture.recycle()
                }
            }
            val now = clock()
            val sure = best.certainty ?: 1f
            // A picture that has stopped getting sharper is as good as it will be. More patience for one of which
            // hardly a word can be read: sent as it is, the answer would only be that it is unclear.
            val lost = sure < UNCLEAR
            if (sure >= CLEAR || now - started >= (if (lost) waitMs * 3 / 2 else waitMs) || now - improvedAt >= (if (lost) STILL_MS * 3 / 2 else STILL_MS) || !wanted()) break
            delay(25)
        }
        DiagnosticHub.record("PRINT_LOOK", mapOf("certaintyInHand" to first, "certaintySent" to best.certainty, "sharper" to tried,
            "looks" to looks, "olderByMs" to seenAt - best.seenAt, "waitedMs" to clock() - started, "changed" to (best.picture !== frame)))
        return best
    }

    companion object {
        /** From here on the reader's own reading is nearly always right, and there is nothing to wait for. */
        const val CLEAR = .8f
        /** Below this most letters of a line were wrong. */
        const val UNCLEAR = .6f
        private const val BETTER = .03f
        private const val STILL_MS = 300L

        /**
         * What to do about print that could not be read, from what the phone measures: the model only says
         * that it is small. Coming closer does not help when a lamp is mirrored in it or the picture is smeared.
         */
        fun advice(lineHeightShare: Double, certainty: Float?, mirrored: Boolean): String = when {
            mirrored -> SpokenNotices.TILT
            lineHeightShare >= LARGE_LINE && (certainty ?: 1f) < UNCLEAR -> SpokenNotices.HOLD_STILL
            else -> SpokenNotices.COME_CLOSER
        }
        private const val LARGE_LINE = .03

        fun advice(picture: Bitmap, spots: List<TextBox>, certainty: Float?): String {
            val heights = spots.map { minOf(it.width, it.height) }.sorted()
            if (heights.isEmpty()) return SpokenNotices.COME_CLOSER
            return advice(heights[heights.size / 2].toDouble() / picture.height, certainty, mirrored(picture, spots))
        }

        /** Whether a patch of light lies over darker print: burnt out in part, and not simply white paper. */
        private fun mirrored(picture: Bitmap, spots: List<TextBox>): Boolean {
            val a = TextZoom.whole(spots, picture.width, picture.height) ?: return false
            val samples = ArrayList<Int>()
            val step = maxOf(8, a.width / 60)
            val row = IntArray(a.width)
            for (y in a.top until a.bottom step step) {
                picture.getPixels(row, 0, a.width, a.left, y, a.width, 1)
                for (x in 0 until a.width step step) { val p = row[x]; samples += (p shr 16 and 255) * 77 + (p shr 8 and 255) * 150 + (p and 255) * 29 shr 8 }
            }
            samples.sort()
            return samples.size > 30 && samples[samples.size / 2] < 170 && samples.count { it > 245 } > samples.size * .03 && samples[samples.size * 97 / 100] > 245
        }

        /**
         * The glasses draw their zoom level and a lens into two corners of the picture. They are large and
         * sharp, and were found as print and read aloud.
         */
        fun withoutSigns(picture: Bitmap, spots: List<TextBox>): List<TextBox> = spots.filterNot { box ->
            val w = picture.width; val h = picture.height
            val inCorner = (box.right < w * .17 || box.left > w * .83) && (box.bottom < h * .36 || box.top > h * .68)
            inCorner && box.height > h * .07 && box.width < w * .16 && onBlack(picture, box)
        }

        private fun onBlack(picture: Bitmap, box: TextBox): Boolean {
            val pad = maxOf(4, box.height / 8)
            var black = 0; var all = 0
            for (k in 0..8) for ((x, y) in listOf(box.left - pad to box.top + box.height * k / 8, box.right + pad to box.top + box.height * k / 8,
                box.left + box.width * k / 8 to box.top - pad, box.left + box.width * k / 8 to box.bottom + pad)) {
                if (x !in 0 until picture.width || y !in 0 until picture.height) continue
                val p = picture.getPixel(x, y)
                all++
                if ((p shr 16 and 255) < 26 && (p shr 8 and 255) < 26 && (p and 255) < 26) black++
            }
            return all > 8 && black >= all * .7
        }
    }
}
