package com.abdullah.visionbridge.companion

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * The companion's state, felt rather than heard.
 *
 * Its states — listening, waiting for the picture, reconnecting — were text on a screen the user
 * does not look at, and speaking them interrupts the conversation. A short, distinct pattern for
 * each says the same thing without a word. The same pattern is not repeated within [REPEAT_MS].
 */
internal class CompanionHaptics(context: Context, private val clock: () -> Long) {
    enum class Signal(val timings: LongArray) {
        LISTENING(longArrayOf(0, 60)),
        WAITING_FOR_IMAGE(longArrayOf(0, 60, 120, 60)),
        CONNECTION_LOST(longArrayOf(0, 400)),
        STOPPED(longArrayOf(0, 300, 150, 300, 150, 300)),
    }

    private val vibrator: Vibrator? = runCatching {
        if (Build.VERSION.SDK_INT >= 31) context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        else @Suppress("DEPRECATION") context.getSystemService(Vibrator::class.java)
    }.getOrNull()
    private val gate = HapticGate(REPEAT_MS)

    fun signal(signal: Signal) {
        val device = vibrator?.takeIf { it.hasVibrator() } ?: return
        if (!gate.allow(signal.name, clock())) return
        runCatching { device.vibrate(VibrationEffect.createWaveform(signal.timings, -1)) }
    }

    companion object { const val REPEAT_MS = 4_000L }
}

/** Lets a signal through unless the same one was given within [repeatMs]. */
internal class HapticGate(private val repeatMs: Long) {
    private val last = HashMap<String, Long>()
    fun allow(name: String, nowMs: Long): Boolean {
        val previous = last[name]
        if (previous != null && nowMs - previous < repeatMs) return false
        last[name] = nowMs
        return true
    }
}
