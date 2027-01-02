package com.abdullah.visionbridge.data.phone

import android.content.Context
import android.os.Build
import android.os.PowerManager
import com.abdullah.visionbridge.data.diagnostics.DiagnosticHub

/**
 * What a warm phone may still be asked to do. The large model is the heaviest thing the phone ever runs, and glasses are worn for
 * hours. These steps follow Android's own levels; how soon a phone reaches them has not been measured.
 */
enum class Heat {
    COOL,
    /** Describes less often and more briefly. */
    WARM,
    /** Describes only when asked; print is read by the small reader alone. */
    HOT,
    /** The model is given up until the phone has cooled. */
    TOO_HOT;

    companion object {
        fun of(status: Int): Heat = when {
            status >= 4 -> TOO_HOT
            status == 3 -> HOT
            status == 2 -> WARM
            else -> COOL
        }
    }
}

internal class PhoneHeat(context: Context, private val changed: (Heat) -> Unit) {
    @Volatile var now = Heat.COOL
        private set
    private val power = context.getSystemService(PowerManager::class.java)
    private val listener = if (Build.VERSION.SDK_INT >= 29) PowerManager.OnThermalStatusChangedListener { status ->
        val next = Heat.of(status)
        if (next != now) { now = next; DiagnosticHub.record("PHONE_HEAT", mapOf("status" to status, "heat" to next.name)); changed(next) }
    } else null

    fun watch() { if (Build.VERSION.SDK_INT >= 29) runCatching { power?.addThermalStatusListener(listener!!) } }
    fun end() { if (Build.VERSION.SDK_INT >= 29) runCatching { power?.removeThermalStatusListener(listener!!) }; now = Heat.COOL }
}
