package com.abdullah.visionbridge.capture

import org.junit.Assert.*
import org.junit.Test

class ProjectionFrameClockTest {
    @Test fun timestampsWithSleepDifferentTimebasesZeroAndDuplicateFrames() {
        val clock = ProjectionFrameClock()
        assertEquals(100_990L, clock.capturedAt(990_000_000, 1_000_000_000, 101_000_000_000))
        assertNull(clock.capturedAt(990_000_000, 1_000_000_000, 101_000_000_000))
        assertEquals(100_980L, clock.capturedAt(100_980_000_000, 1_000_000_000, 101_000_000_000))
        assertEquals(101_000L, clock.capturedAt(0, 1_000_000_000, 101_000_000_000))
        clock.reset()
        assertNull(clock.capturedAt(1_000_000_000, 4_000_000_000, 104_000_000_000))
        assertEquals(104_000L, clock.capturedAt(4_010_000_000, 4_000_000_000, 104_000_000_000))
    }
}
