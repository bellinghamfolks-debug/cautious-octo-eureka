package com.abdullah.visionbridge.data.gemini

import com.abdullah.visionbridge.data.vision.TextGroundingGate.OpticalLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LineConsensusTest {
    private var now = 0L
    private val consensus = LineConsensus { now }

    @Test fun clearPrintIsSpokenAtOnce() {
        assertTrue(consensus.admit(OpticalLine("REFRIGERATOR AND FREEZER", .99f, heightPx = 30), "frame-a"))
        assertTrue(consensus.admit(OpticalLine("77", .99f, heightPx = 40), "frame-a"))
    }

    @Test fun smallPrintWaitsForASecondFrameThatReadsItTheSame() {
        val line = OpticalLine("سعة المجمد", .93f, heightPx = 11)
        assertFalse(consensus.admit(line, "frame-a"))
        now = 2_000
        assertTrue(consensus.admit(line, "frame-b"))
    }

    @Test fun aRepeatedFrameIsNotASecondReading() {
        val line = OpticalLine("سعة المجمد", .93f, heightPx = 11)
        assertFalse(consensus.admit(line, "frame-a"))
        assertFalse(consensus.admit(line, "frame-a"))
    }

    /** LIZERS in one frame and LITERS in the next: neither is spoken. */
    @Test fun twoDifferentReadingsConfirmNothing() {
        assertFalse(consensus.admit(OpticalLine("LIZERS", .89f, heightPx = 12), "frame-a"))
        now = 2_000
        assertFalse(consensus.admit(OpticalLine("LITERS", .90f, heightPx = 12), "frame-b"))
        now = 5_000
        assertEquals(2, consensus.unconfirmed())
    }

    /** A number must agree digit for digit, separator included: 2.7 against 27 is no agreement. */
    @Test fun numbersMustAgreeExactly() {
        assertFalse(consensus.admit(OpticalLine("2.7", .95f, heightPx = 30), "frame-a"))
        now = 2_000
        assertFalse(consensus.admit(OpticalLine("27", .95f, heightPx = 30), "frame-b"))
        now = 4_000
        assertTrue(consensus.admit(OpticalLine("2.7", .96f, heightPx = 30), "frame-c"))
    }

    @Test fun aWaitingLineExpires() {
        val line = OpticalLine("GEN-CL2-370", .95f, heightPx = 14)
        assertFalse(consensus.admit(line, "frame-a"))
        now = LineConsensus.EXPIRY_MS + 1
        assertFalse(consensus.admit(line, "frame-b"))
    }
}
