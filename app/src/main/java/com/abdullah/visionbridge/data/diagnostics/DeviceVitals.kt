package com.abdullah.visionbridge.data.diagnostics

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.view.accessibility.AccessibilityManager

/**
 * The phone around the app: heat, memory, network, sound route and volume. A cut in the voice looks
 * the same whether the app dropped it, the network stalled, the phone throttled or the volume was
 * at zero; only these tell them apart. Device types only — no names, addresses or identifiers.
 */
internal class DeviceVitals(context: Context) {
    private val app = context.applicationContext
    private val power = app.getSystemService(PowerManager::class.java)
    private val audio = app.getSystemService(AudioManager::class.java)
    private val network = app.getSystemService(ConnectivityManager::class.java)
    private val activities = app.getSystemService(ActivityManager::class.java)
    private val accessibility = app.getSystemService(AccessibilityManager::class.java)

    fun snapshot(): Map<String, Any?> = buildMap {
        part {
            val battery = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            put("batteryPercent", battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1))
            put("batteryTempC", battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)?.div(10.0))
            put("charging", battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0)
        }
        part {
            put("powerSave", power.isPowerSaveMode)
            put("screenOn", power.isInteractive)
            if (Build.VERSION.SDK_INT >= 29) put("thermalStatus", power.currentThermalStatus)
        }
        part {
            val memory = ActivityManager.MemoryInfo().also(activities::getMemoryInfo)
            put("availableMemoryMb", memory.availMem / 1_048_576)
            put("lowMemory", memory.lowMemory)
            val runtime = Runtime.getRuntime()
            put("heapUsedMb", (runtime.totalMemory() - runtime.freeMemory()) / 1_048_576)
            put("nativeHeapMb", Debug.getNativeHeapAllocatedSize() / 1_048_576)
        }
        part {
            val caps = network.getNetworkCapabilities(network.activeNetwork)
            put("network", when {
                caps == null -> "none"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                else -> "other"
            })
            put("networkValidated", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
            put("upKbps", caps?.linkUpstreamBandwidthKbps)
            put("downKbps", caps?.linkDownstreamBandwidthKbps)
        }
        part {
            put("audioMode", audio.mode)
            put("mediaVolume", "${audio.getStreamVolume(AudioManager.STREAM_MUSIC)}/${audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}")
            put("callVolume", "${audio.getStreamVolume(AudioManager.STREAM_VOICE_CALL)}/${audio.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)}")
            put("outputTypes", audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map(AudioDeviceInfo::getType).distinct().joinToString(","))
            if (Build.VERSION.SDK_INT >= 31) put("communicationRoute", audio.communicationDevice?.type)
        }
        part { put("screenReader", accessibility.isTouchExplorationEnabled) }
    }

    /** Why this app's earlier processes ended: the only trace of a native crash or a system kill. */
    fun previousExits(): List<Map<String, Any?>> {
        if (Build.VERSION.SDK_INT < 30) return emptyList()
        return runCatching {
            activities.getHistoricalProcessExitReasons(app.packageName, 0, 8).map { exit ->
                mapOf("atEpochMs" to exit.timestamp, "reason" to exit.reason, "reasonName" to reasonName(exit.reason),
                    "status" to exit.status, "importance" to exit.importance, "description" to exit.description,
                    "pssKb" to exit.pss, "rssKb" to exit.rss,
                    "trace" to if (exit.reason == ApplicationExitInfo.REASON_ANR) runCatching {
                        exit.traceInputStream?.bufferedReader()?.use { reader ->
                            val buffer = CharArray(40_000)
                            val count = reader.read(buffer)
                            if (count > 0) String(buffer, 0, count) else null
                        }
                    }.getOrNull() else null)
            }
        }.getOrDefault(emptyList())
    }

    private fun reasonName(reason: Int) = when (reason) {
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        else -> "OTHER_$reason"
    }

    private inline fun part(block: () -> Unit) { runCatching(block) }
}
