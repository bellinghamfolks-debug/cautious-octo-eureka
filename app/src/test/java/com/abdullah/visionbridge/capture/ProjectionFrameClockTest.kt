package com.abdullah.visionbridge.capture

import org.junit.Assert.*
import org.junit.Test

class ProjectionFrameClockTest {
    @Test fun timestampsWithSleepDifferentTimebasesZeroAndDuplicateFrames() {
        val clock = ProjectionFrameClock()
        assertEquals(100_990L, clock.capturedAt(990_000_000, 1_000_000_000, 101_000_000_000))
        assertNull(clock.capturedAt(990_000_000, 1_000_000_000, 101_000_000_000))
        assertEquals(101_080L, clock.capturedAt(101_080_000_000, 1_100_000_000, 101_100_000_000))
        assertEquals(101_200L, clock.capturedAt(0, 1_200_000_000, 101_200_000_000))
        clock.reset()
        assertNull(clock.capturedAt(1_000_000_000, 4_000_000_000, 104_000_000_000))
        assertEquals(104_000L, clock.capturedAt(4_010_000_000, 4_000_000_000, 104_000_000_000))
    }

    @Test fun rejectedOutliersDoNotBlockTheNextFrameAndWallTimeCanChangeTimebase() {
        val clock = ProjectionFrameClock()
        val wall = 1_800_000_000_000_000_000L
        assertNull(clock.capturedAt(wall + 6_000_000_000L, 7_000_000_000, 10_000_000_000, wall))
        assertEquals(9_980L, clock.capturedAt(wall - 20_000_000, 7_000_000_000, 10_000_000_000, wall))
        assertEquals(10_060L, clock.capturedAt(7_060_000_000, 7_080_000_000, 10_080_000_000, wall))
        assertNull(clock.capturedAt(7_050_000_000, 7_090_000_000, 10_090_000_000, wall))
    }

    @Test fun foreignClockRequiresAdvancingFramesAndRejectsAStalledProducer() {
        val clock = ProjectionFrameClock()
        val stamp = 900_000_000_000_000L
        assertNull(clock.capturedAt(stamp, 6_000_000_000, 9_000_000_000))
        assertEquals(9_100L, clock.capturedAt(stamp + 100_000_000, 6_100_000_000, 9_100_000_000))
        assertNull(clock.capturedAt(stamp + 100_000_000, 9_200_000_000, 12_200_000_000))
        assertNull(clock.capturedAt(stamp + 200_000_000, 9_200_000_000, 12_200_000_000))
    }
}
