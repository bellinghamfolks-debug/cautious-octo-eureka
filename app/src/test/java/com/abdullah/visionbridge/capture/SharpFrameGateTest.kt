package com.abdullah.visionbridge.capture

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SharpFrameGateTest {
    @Test fun aBlurredFrameWaitsForASharperOneButNotForever() {
        val gate = SharpFrameGate()
        assertTrue(gate.admit(100.0, 0))
        assertFalse(gate.admit(30.0, 200))
        assertFalse(gate.admit(35.0, 600))
        // A camera that keeps moving is still described.
        assertTrue(gate.admit(32.0, 200 + SharpFrameGate.MAX_WAIT_MS))
        assertTrue(gate.admit(90.0, 1_200))
    }

    @Test fun aNewViewStartsWithoutTheOldViewsSharpness() {
        val gate = SharpFrameGate()
        gate.admit(500.0, 0)
        gate.reset()
        assertTrue(gate.admit(40.0, 100))
    }

    @Test fun edgesAreSharperThanAGradient() {
        val w = 32
        val h = 32
        val checker = IntArray(w * h) { i -> if (((i % w) / 4 + (i / w) / 4) % 2 == 0) 0 else 255 }
        val smooth = IntArray(w * h) { i -> (i % w) * 8 }
        assertTrue(SharpFrameGate.laplacianVariance(checker, w, h) > 10 * SharpFrameGate.laplacianVariance(smooth, w, h) + 1)
    }
}
