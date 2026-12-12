package com.abdullah.visionbridge.capture

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import com.abdullah.visionbridge.data.diagnostics.DiagnosticHub
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * A floating button over whatever app is in front, that moves the running capture between reading,
 * description and the companion.
 *
 * The earlier control was Android's own accessibility button, which reaches the app only when the
 * user has assigned the service to it, and opens a chooser instead when TalkBack shares the button —
 * in practice it did nothing. This is a window of the app's own: one press (a double tap under
 * TalkBack) moves to the next mode and the new mode is spoken; a long press repeats the current one.
 * It can be dragged anywhere and stays where it was left.
 *
 * The window is marked secure, so screen capture never sees it: its label would otherwise be read
 * aloud as print, or described as part of the scene.
 *
 * It is placed by VisionBridge's accessibility service when that is on, which needs no further
 * permission, or with "display over other apps"; with neither there is no button, and Settings
 * says which switch to turn on.
 */
object FloatingModeButton {
    private const val PREFERENCES = "floating_mode_button"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_X = "x"
    private const val KEY_Y = "y"
    private const val SIZE_DP = 72f

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var appContext: Context? = null
    private var announce: ((String) -> Unit)? = null
    private var view: TextView? = null
    private var manager: WindowManager? = null
    private var params: WindowManager.LayoutParams? = null
    private var watching: Job? = null
    private var wanted = false

    fun enabled(context: Context): Boolean =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, enabled).apply()
        main.post {
            if (!enabled) detach() else if (wanted) appContext?.let(::attach)
        }
    }

    /** Shows the button while sharing is on; [speak] says what a press did. */
    fun show(context: Context, speak: (String) -> Unit) {
        main.post {
            wanted = true
            appContext = context.applicationContext
            announce = speak
            if (view == null && enabled(context)) attach(context.applicationContext)
        }
    }

    fun hide() {
        main.post {
            wanted = false
            detach()
        }
    }

    /** The accessibility service came or went: move the button onto the best host available. */
    internal fun hostChanged() {
        main.post {
            if (!wanted) return@post
            detach()
            appContext?.takeIf(::enabled)?.let(::attach)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attach(context: Context) {
        val service = ScreenKeeper.accessibilityHost
        val (host, type) = when {
            service != null -> service to WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            Settings.canDrawOverlays(context) -> context to WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else -> {
                DiagnosticHub.record("MODE_BUTTON_UNAVAILABLE")
                return
            }
        }
        val windows = host.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val density = host.resources.displayMetrics.density
        val size = (SIZE_DP * density).toInt()
        val stored = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val button = TextView(host).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(18, 53, 91))
                setStroke((3 * density).toInt(), Color.WHITE)
            }
            isClickable = true
            isLongClickable = true
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = android.widget.Button::class.java.name
                }
            }
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                if (!ModeControl.advance()) announce?.invoke(ModeControl.NOT_SHARING)
            }
            // A long press silences: the reading or description stops, and in the companion the
            // microphone closes (or opens again). TalkBack users reach it by double-tap-and-hold.
            setOnLongClickListener {
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                if (!ModeControl.hush()) announce?.invoke(ModeControl.NOT_SHARING)
                true
            }
        }
        val layout = WindowManager.LayoutParams(
            size, size, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                // Never part of a screen capture: its label must not be read as print.
                WindowManager.LayoutParams.FLAG_SECURE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = stored.getInt(KEY_X, (8 * density).toInt())
            y = stored.getInt(KEY_Y, (host.resources.displayMetrics.heightPixels * .45f).toInt())
            title = "VisionBridge mode button"
        }
        button.setOnTouchListener(Drag(layout, windows, button, density) { x, y ->
            stored.edit().putInt(KEY_X, x).putInt(KEY_Y, y).apply()
        })
        runCatching { windows.addView(button, layout) }
            .onSuccess {
                view = button
                manager = windows
                params = layout
                render(ModeControl.mode.value)
                watching = scope.launch { ModeControl.mode.collect(::render) }
                DiagnosticHub.record("MODE_BUTTON_SHOWN", mapOf("host" to if (service != null) "accessibility" else "overlay"))
            }
            .onFailure { DiagnosticHub.record("MODE_BUTTON_UNAVAILABLE", mapOf("reason" to (it::class.simpleName ?: "add_failed"))) }
    }

    private fun render(mode: ModeControl.Mode?) {
        val button = view ?: return
        button.text = mode?.label ?: "—"
        button.contentDescription = if (mode == null) {
            "زر أوضاع VisionBridge. المشاركة متوقفة."
        } else {
            "زر أوضاع VisionBridge. الوضع الحالي ${mode.label}. اضغط للانتقال إلى ${ModeControl.next(mode).label}. " +
                if (mode == ModeControl.Mode.COMPANION) "اضغط مطوّلًا لإغلاق الميكروفون أو فتحه." else "اضغط مطوّلًا للإسكات."
        }
    }

    private fun detach() {
        watching?.cancel()
        watching = null
        view?.let { shown -> runCatching { manager?.removeView(shown) } }
        view = null
        manager = null
        params = null
    }

    /** Drags the button when the finger travels; a press without travel stays a click. */
    private class Drag(
        private val layout: WindowManager.LayoutParams,
        private val windows: WindowManager,
        private val button: View,
        density: Float,
        private val moved: (Int, Int) -> Unit,
    ) : View.OnTouchListener {
        private val slop = 12 * density
        private var startX = 0
        private var startY = 0
        private var touchX = 0f
        private var touchY = 0f
        private var dragging = false

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouch(view: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = layout.x; startY = layout.y
                    touchX = event.rawX; touchY = event.rawY
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - touchX
                    val dy = event.rawY - touchY
                    if (!dragging && (abs(dx) > slop || abs(dy) > slop)) {
                        dragging = true
                        button.cancelLongPress()
                    }
                    if (dragging) {
                        layout.x = startX + dx.toInt()
                        layout.y = startY + dy.toInt()
                        runCatching { windows.updateViewLayout(button, layout) }
                        return true
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (dragging) {
                    moved(layout.x, layout.y)
                    dragging = false
                    return true
                }
            }
            return false
        }
    }
}
