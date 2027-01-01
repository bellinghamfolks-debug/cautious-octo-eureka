package com.abdullah.visionbridge.capture.vision

/**
 * Whether two views show the same page or object, decided by the phone from the pictures themselves.
 *
 * A reading that was cut by a movement is taken up where it stopped, but only on the same page. The
 * model used to be asked to see that for itself from the last words heard, and when something else was
 * in front of the camera it went on with the old text over it in three changes of five in the trial.
 * Points of one view are looked for in the other and have to agree on one movement of the camera. Of 820
 * pairs among 41 pictures no two different things came near the limit.
 */
class SamePage {
    private val views = ArrayDeque<List<Feature>>()

    enum class Answer { SAME, OTHER, TOO_PLAIN }

    /** A new reading begins on [view]. */
    fun begin(view: List<Feature>) { views.clear(); views.addLast(view) }

    /** The camera moved along the page being read; its new part belongs to it as well. */
    fun moved(view: List<Feature>) { views.addLast(view); while (views.size > MOST_VIEWS) views.removeAt(1) }

    fun forget() = views.clear()

    fun compare(view: List<Feature>): Answer {
        if (views.isEmpty()) return Answer.OTHER
        var plain = view.size < PLAIN
        for (known in views.reversed()) {
            if (known.size < PLAIN) { plain = true; continue }
            val found = Homography.estimate(Features.match(known, view)) ?: continue
            if (found.inliers >= AGREEING && found.inlierRatio >= RATIO && found.warp.isPlausible()) return Answer.SAME
        }
        return if (plain) Answer.TOO_PLAIN else Answer.OTHER
    }

    /**
     * Whether [view] shows a part of the page that the last one kept did not. A hand that trembles moves
     * the picture too; taken for a move along the page, it cost a label's reading a second request of more
     * than a megabyte, in the way of whatever was looked at next.
     */
    fun showsNewPart(view: List<Feature>): Boolean {
        val known = views.lastOrNull() ?: return true
        val found = if (known.size < PLAIN || view.size < PLAIN) null else Homography.estimate(Features.match(known, view))
        if (found == null || found.inliers < AGREEING || found.inlierRatio < RATIO || !found.warp.isPlausible()) return true
        val x = WIDTH / 2.0; val y = WIDTH / 4.0
        val now = found.warp.apply(x, y) ?: return true
        return kotlin.math.hypot(now[0] - x, now[1] - y) > WIDTH * NEW_PART
    }

    companion object {
        const val WIDTH = 900
        private const val NEW_PART = .09
        private const val FEATURES = 700
        private const val AGREEING = 14
        private const val RATIO = .18
        private const val PLAIN = 60
        private const val MOST_VIEWS = 4

        fun points(plane: ImagePlane): List<Feature> = Features.detect(plane, FEATURES)
    }
}
