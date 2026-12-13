package com.abdullah.visionbridge.capture

import com.abdullah.visionbridge.capture.ModeControl.Mode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModeControlTest {
    private val asked = mutableListOf<Mode>()
    private val switcher = object : ModeControl.Switcher {
        override fun switchTo(mode: Mode) { asked += mode; ModeControl.entered(mode) }
        override fun hush() { hushes++ }
    }
    private var hushes = 0

    @Test fun aLongPressSilencesOnlyARunningCapture() {
        assertEquals(false, ModeControl.hush())
        ModeControl.attach(switcher, Mode.COMPANION)
        assertEquals(true, ModeControl.hush())
        assertEquals(1, hushes)
    }

    @After fun release() = ModeControl.detach(switcher)

    @Test fun onePressMovesReadingToDescriptionToCompanionAndBack() {
        assertEquals(Mode.DESCRIPTION, ModeControl.next(Mode.READING))
        assertEquals(Mode.COMPANION, ModeControl.next(Mode.DESCRIPTION))
        assertEquals(Mode.READING, ModeControl.next(Mode.COMPANION))
    }

    @Test fun pressesGoThroughTheRunningCapture() {
        ModeControl.attach(switcher, Mode.READING)
        repeat(3) { assertTrue(ModeControl.advance()) }
        assertEquals(listOf(Mode.DESCRIPTION, Mode.COMPANION, Mode.READING), asked)
        assertEquals(Mode.READING, ModeControl.mode.value)
    }

    @Test fun withNothingSharedAPressDoesNothing() {
        assertFalse(ModeControl.advance())
        ModeControl.attach(switcher, Mode.DESCRIPTION)
        ModeControl.detach(switcher)
        assertNull(ModeControl.mode.value)
        assertFalse(ModeControl.advance())
    }
}
