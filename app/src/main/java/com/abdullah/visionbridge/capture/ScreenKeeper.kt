package com.abdullah.visionbridge.capture

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.abdullah.visionbridge.data.diagnostics.DiagnosticHub

/**
 * Keeps the display on while the screen is being captured, whichever app is in front.
 *
 * Android stops a screen capture the moment the device locks, and the reading stops with it. In
 * both field bundles from the Xiaomi 14T that happened about two minutes into a session — 121.7,
 * 121.7 and 122.0 s — with the display off and the keyguard up, although the user's sleep setting
 * was ten minutes and build 79 held a screen wake lock. A wake lock held by an app that is not in
 * front is a request the system may ignore, and HyperOS does.
 *
 * What the system does not ignore is a visible window asking to keep the screen on: that is how the
 * window in front keeps a video playing. This puts a one-pixel, fully transparent window on top with
 * that flag. It takes no touches and no focus, is hidden from TalkBack, and draws nothing, so it
 * changes nothing in the captured image.
 *
 * Two ways to place it, in order:
 *  1. VisionBridge's own accessibility shortcut, when the user has it on. An accessibility service
 *     may add an overlay without any further permission. That service still reads nothing: it
 *     receives no events and no window content.
 *  2. "Display over other apps", when the user has granted it.
 * With neither, the wake lock is all that is left, and the user is told which switch to turn on.
 */
object ScreenKeeper {
    enum class Method { ACCESSIBILITY_OVERLAY, APPLICATION_OVERLAY, UNAVAILABLE }

    private val main = Handler(Looper.getMainLooper())

    @Volatile private var service: AccessibilityService? = null
    private var wanted = false
    private var appContext: Context? = null
    private var view: View? = null
    private var manager: WindowManager? = null
    private var method = Method.UNAVAILABLE

    /** What is keeping the screen on right now. */
    val current: Method get() = method

    /** VisionBridge's accessibility service while it is connected; other overlays use it too. */
    internal val accessibilityHost: AccessibilityService? get() = service

    fun serviceConnected(connected: AccessibilityService) {
        service = connected
        FloatingModeButton.hostChanged()
        main.post {
            // A service that came up mid-session replaces the weaker application overlay.
            if (wanted && method != Method.ACCESSIBILITY_OVERLAY) {
                detach()
                appContext?.let(::attach)
            }
        }
    }

    fun serviceGone(gone: AccessibilityService) {
        if (service !== gone) return
        service = null
        FloatingModeButton.hostChanged()
        main.post {
            if (method == Method.ACCESSIBILITY_OVERLAY) {
                detach()
                if (wanted) appContext?.let(::attach)
            }
        }
    }

    /** Starts keeping the screen on; [onResult] receives the method in use, on the main thread. */
    fun hold(context: Context, onResult: (Method) -> Unit = {}) {
        main.post {
            wanted = true
            appContext = context.applicationContext
            if (view == null) attach(context.applicationContext)
            onResult(method)
        }
    }

    fun release() {
        main.post {
            wanted = false
            detach()
            DiagnosticHub.record("SCREEN_KEEPER_RELEASED")
        }
    }

    private fun attach(context: Context) {
        val accessibility = service
        val (host, type, chosen) = when {
            accessibility != null -> Triple(accessibility, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, Method.ACCESSIBILITY_OVERLAY)
            Settings.canDrawOverlays(context) -> Triple(context, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, Method.APPLICATION_OVERLAY)
            else -> {
                method = Method.UNAVAILABLE
                DiagnosticHub.record("SCREEN_KEEPER_UNAVAILABLE", mapOf("reason" to "no_accessibility_service_or_overlay_permission"))
                return
            }
        }
        val windows = host.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val pixel = View(host).apply {
            keepScreenOn = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            isFocusable = false
            isClickable = false
        }
        val params = WindowManager.LayoutParams(
            1, 1, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            title = "VisionBridge screen keeper"
        }
        runCatching { windows.addView(pixel, params) }
            .onSuccess {
                view = pixel
                manager = windows
                method = chosen
                DiagnosticHub.record("SCREEN_KEEPER_HELD", mapOf("method" to chosen.name))
            }
            .onFailure { error ->
                method = Method.UNAVAILABLE
                DiagnosticHub.record("SCREEN_KEEPER_UNAVAILABLE", mapOf("reason" to (error::class.simpleName ?: "add_failed")))
            }
    }

    private fun detach() {
        val shown = view ?: return
        runCatching { manager?.removeView(shown) }
        view = null
        manager = null
        method = Method.UNAVAILABLE
    }
}
