package com.abdullah.visionbridge.ui

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.abdullah.visionbridge.capture.ScreenKeeper

/**
 * The switches only the user can turn, gathered in one place, each with its state spoken.
 *
 * Everything the reader does on the phone competes with the app in front — the camera or the
 * glasses' view — and on a Xiaomi phone the system also throttles and stops apps it considers
 * background. In the field bundles that meant detections three times slower than the same phone
 * managed a moment later, and a capture that died with the screen at about two minutes. The app
 * cannot lift those limits itself; these buttons open the exact page where the user can.
 */
@Composable
internal fun UnrestrictedRunningSection() {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // Re-read every state when the user comes back from a settings page.
    var refresh by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) refresh++ }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val battery = remember(refresh) { UnrestrictedRunning.batteryUnrestricted(context) }
    val overlay = remember(refresh) { Settings.canDrawOverlays(context) }
    val keeper = remember(refresh) { ScreenKeeper.current }

    SectionTitle("تشغيل بلا قيود")
    Text(
        "حتى يقرأ التطبيق بأقصى سرعة ولا يتوقف، فعّل ما يلي مرة واحدة. " +
            "الهاتف يبطئ ويوقف التطبيقات التي لا تظهر في الواجهة، والتطبيق يعمل خلف الكاميرا أو النظارة.",
    )
    StateButton(
        label = "استهلاك البطارية: بلا قيود",
        state = if (battery) "مفعّل" else "غير مفعّل",
        onClick = { UnrestrictedRunning.openBattery(context) },
    )
    StateButton(
        label = "إعدادات توفير الطاقة في شاومي",
        state = "اختر: بلا قيود",
        onClick = { UnrestrictedRunning.openXiaomiPower(context) },
    )
    StateButton(
        label = "التشغيل التلقائي في شاومي",
        state = "فعّله لـ VisionBridge",
        onClick = { UnrestrictedRunning.openXiaomiAutostart(context) },
    )
    StateButton(
        label = "الظهور فوق التطبيقات، لإبقاء الشاشة مضاءة",
        state = if (overlay) "مسموح" else "غير مسموح",
        onClick = { UnrestrictedRunning.openOverlay(context) },
    )
    StateButton(
        label = "اختصار VisionBridge في تسهيل الاستخدام، الأفضل لإبقاء الشاشة مضاءة",
        state = if (keeper == ScreenKeeper.Method.ACCESSIBILITY_OVERLAY) "يعمل الآن" else "يُفعَّل من إعدادات تسهيل الاستخدام",
        onClick = { UnrestrictedRunning.openAccessibility(context) },
    )
}

@Composable
private fun StateButton(label: String, state: String, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().height(64.dp).semantics { contentDescription = "$label. الحالة: $state" },
    ) { Text("$label — $state") }
}

internal object UnrestrictedRunning {
    fun batteryUnrestricted(context: Context): Boolean =
        (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isIgnoringBatteryOptimizations(context.packageName) == true

    @SuppressLint("BatteryLife") // A sideloaded assistive reader that must keep running behind the camera.
    fun openBattery(context: Context) {
        open(context,
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}")),
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            details(context))
    }

    fun openXiaomiPower(context: Context) {
        open(context,
            Intent().setComponent(ComponentName("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"))
                .putExtra("package_name", context.packageName)
                .putExtra("package_label", "VisionBridge"),
            details(context))
    }

    fun openXiaomiAutostart(context: Context) {
        open(context,
            Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")),
            details(context))
    }

    fun openOverlay(context: Context) {
        open(context,
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")),
            details(context))
    }

    fun openAccessibility(context: Context) {
        open(context, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    private fun details(context: Context) =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))

    /** The first page this phone can open; manufacturer pages are not on every phone. */
    private fun open(context: Context, vararg intents: Intent) {
        for (intent in intents) {
            try {
                context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            } catch (_: ActivityNotFoundException) {
            } catch (_: SecurityException) {
            }
        }
    }
}
