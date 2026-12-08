package com.abdullah.visionbridge.companion

import kotlin.math.exp
import kotlin.math.ln

/**
 * Notices the camera closing in on something, from the tracker's frame-to-frame zoom alone.
 *
 * The companion's warnings come from the cloud model and arrive a second or more after the frame.
 * Approaching a surface needs no model to see: the tracked subject grows in the picture. When it
 * grows by [GROWTH] within [WINDOW_MS] while still being tracked as the same subject, the device
 * gives a short tone at once. It is a cue, never a statement that anything is safe or unsafe, and
 * it is off unless the user turns it on.
 */
internal class ApproachDetector(
    private val windowMs: Long = WINDOW_MS,
    private val growth: Double = GROWTH,
    private val cooldownMs: Long = COOLDOWN_MS,
) {
    private val steps = ArrayDeque<Pair<Long, Double>>()
    private var lastAlert = Long.MIN_VALUE / 2

    /** True when this frame completes an approach; [scale] is the zoom since the previous frame. */
    fun observe(scale: Double, sameSubject: Boolean, nowMs: Long): Boolean {
        if (!sameSubject || !scale.isFinite() || scale <= 0.0 || scale < RECEDING) {
            steps.clear()
            return false
        }
        steps.addLast(nowMs to ln(scale))
        while (steps.isNotEmpty() && nowMs - steps.first().first > windowMs) steps.removeFirst()
        val total = exp(steps.sumOf { it.second })
        if (total < growth || nowMs - lastAlert < cooldownMs) return false
        lastAlert = nowMs
        steps.clear()
        return true
    }

    fun reset() = steps.clear()

    companion object {
        const val WINDOW_MS = 1_200L
        const val GROWTH = 1.35
        const val COOLDOWN_MS = 4_000L
        /** A frame that shrinks the subject this much means the camera is moving away. */
        private const val RECEDING = 0.98
    }
}
