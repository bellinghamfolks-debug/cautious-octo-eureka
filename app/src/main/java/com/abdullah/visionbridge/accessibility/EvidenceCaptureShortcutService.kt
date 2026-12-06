package com.abdullah.visionbridge.accessibility

import android.accessibilityservice.AccessibilityButtonController
import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import com.abdullah.visionbridge.VisionBridgeApp
import com.abdullah.visionbridge.capture.ModeControl
import com.abdullah.visionbridge.data.diagnostics.DiagnosticHub
import com.abdullah.visionbridge.di.AppContainer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Puts the mode a user actually changes mid-session onto Android's accessibility button.
 *
 * The class name is historical — it first carried the diagnostic-capture toggle — and is kept
 * deliberately. Renaming it would make Android treat this as a different service and silently
 * switch it off, and asking someone who navigates by touch and speech to walk back through the
 * accessibility settings is a worse cost than an inaccurate identifier.
 *
 * What it does now is one step of [ModeControl]: reading, description, companion, and round again —
 * the same as the floating mode button. The service also hosts that button and the keep-screen-on
 * window as accessibility overlays, which need no further permission.
 *
 * The problem it solves is a sequencing one. Screen capture mirrors the display, so eSight's shared
 * view has to stay in front for anything to be captured at all; opening VisionBridge to change the
 * mode replaces that view, and by the time the mode is changed the thing the user was pointing at
 * is no longer being captured. Android's accessibility button — the floating shortcut, or the
 * volume-key shortcut, whichever the user has assigned — is reachable from inside any app, and is a
 * surface a TalkBack user already knows.
 *
 * Two properties keep this from costing more than it gives:
 *
 * - **It reads nothing.** The service subscribes to no event types and does not request window
 *   content, which is visible in its configuration and enforced by the system. Asking a blind user
 *   to enable a second accessibility service is only reasonable if the second one demonstrably
 *   cannot see anything. This one receives a press.
 * - **It only moves settings the user already owns**, with the same defaults and the same storage
 *   as the settings screen.
 *
 * Every press is spoken, because the button has no visible state and the person pressing it cannot
 * see one anyway.
 */
class EvidenceCaptureShortcutService : AccessibilityService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val buttonCallback = object : AccessibilityButtonController.AccessibilityButtonCallback() {
        override fun onClicked(controller: AccessibilityButtonController) {
            toggle(source = "accessibility_button")
        }


        override fun onAvailabilityChanged(
            controller: AccessibilityButtonController,
            available: Boolean,
        ) {
            DiagnosticHub.record(
                "MODE_SHORTCUT_AVAILABILITY_CHANGED",
                mapOf("available" to available),
            )
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        accessibilityButtonController.registerAccessibilityButtonCallback(buttonCallback)
        // Lets a running capture keep the display on with an overlay this service may add.
        com.abdullah.visionbridge.capture.ScreenKeeper.serviceConnected(this)
        DiagnosticHub.record(
            "MODE_SHORTCUT_CONNECTED",
            mapOf(
                "buttonAvailable" to accessibilityButtonController.isAccessibilityButtonAvailable,
                "readsScreenContent" to false,
            ),
        )
    }

    /** Nothing is subscribed to, so nothing arrives. Kept because the base class requires it. */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        runCatching {
            accessibilityButtonController.unregisterAccessibilityButtonCallback(buttonCallback)
        }
        DiagnosticHub.record("MODE_SHORTCUT_DISCONNECTED")
        com.abdullah.visionbridge.capture.ScreenKeeper.serviceGone(this)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        com.abdullah.visionbridge.capture.ScreenKeeper.serviceGone(this)
        scope.cancel()
        super.onDestroy()
    }

    /**
     * The system accessibility shortcut does what one press of the floating mode button does:
     * reading, description, companion, and round again. Both go through [ModeControl], so they
     * always agree on the order and on the current mode.
     */
    private fun toggle(source: String) {
        val container = container()
        val moved = ModeControl.advance()
        DiagnosticHub.record("MODE_SHORTCUT_PRESSED", mapOf("source" to source, "applied" to moved))
        if (!moved) {
            container?.tts?.speakUrgentNotice(ModeControl.NOT_SHARING)
            container?.runtime?.notice(ModeControl.NOT_SHARING)
        }
    }

    private fun container(): AppContainer? =
        (application as? VisionBridgeApp)?.container
}
