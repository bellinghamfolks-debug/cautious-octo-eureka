package com.abdullah.visionbridge.capture

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The three modes one press moves between, and the running capture that carries out a move.
 *
 * Everything that switches modes during a session — the floating mode button, the system
 * accessibility shortcut — goes through here, so they cannot disagree about the order or about what
 * the current mode is. The capture service attaches itself while sharing is on; with nothing
 * attached a press has nothing to switch and says so.
 */
object ModeControl {
    enum class Mode(val label: String, val announcement: String) {
        READING("قراءة", "القراءة. وجّه النظر إلى المكتوب."),
        DESCRIPTION("وصف", "الوصف. سأصف ما أمامك."),
        COMPANION("رفيق", "الرفيق. تكلّم واسأل عمّا تراه."),
    }

    /** What the capture service does when asked to change mode. */
    interface Switcher {
        fun switchTo(mode: Mode)

        /** A long press: silence what is being said; in the companion, also close or open the microphone. */
        fun hush()
    }

    private val current = MutableStateFlow<Mode?>(null)

    /** The running capture's mode, or null when nothing is being shared. */
    val mode: StateFlow<Mode?> = current.asStateFlow()

    @Volatile private var switcher: Switcher? = null

    fun attach(target: Switcher, mode: Mode) {
        switcher = target
        current.value = mode
    }

    fun detach(target: Switcher) {
        if (switcher !== target) return
        switcher = null
        current.value = null
    }

    /** The service reports every mode it actually entered, whoever asked for it. */
    fun entered(mode: Mode) {
        if (switcher != null) current.value = mode
    }

    /** The order one press follows. */
    fun next(mode: Mode): Mode = when (mode) {
        Mode.READING -> Mode.DESCRIPTION
        Mode.DESCRIPTION -> Mode.COMPANION
        Mode.COMPANION -> Mode.READING
    }

    /** Moves the running capture to the next mode; false when nothing is being shared. */
    fun advance(): Boolean {
        val target = switcher ?: return false
        val from = current.value ?: return false
        target.switchTo(next(from))
        return true
    }

    /** Silences the running capture; false when nothing is being shared. */
    fun hush(): Boolean {
        val target = switcher ?: return false
        target.hush()
        return true
    }

    const val NOT_SHARING = "مشاركة الشاشة غير مفعّلة. افتح VisionBridge واضغط بدء مرة واحدة، " +
        "وبعدها ينقلك الزر بين القراءة والوصف والرفيق."
}
