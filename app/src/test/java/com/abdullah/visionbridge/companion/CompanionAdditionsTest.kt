package com.abdullah.visionbridge.companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionAdditionsTest {
    @Test fun closingInOnASubjectGivesOneTone() {
        val detector = ApproachDetector()
        var alerts = 0
        // Ten frames, 200 ms apart, each 7 % larger: 1.07^6 = 1.50 within 1.2 s.
        for (i in 0 until 10) if (detector.observe(1.07, sameSubject = true, nowMs = i * 200L)) alerts++
        assertEquals(1, alerts)
    }

    @Test fun steadyOrRecedingOrANewSubjectIsNotAnApproach() {
        val detector = ApproachDetector()
        for (i in 0 until 20) assertFalse(detector.observe(1.01, sameSubject = true, nowMs = i * 200L))
        val back = ApproachDetector()
        assertFalse(back.observe(1.2, true, 0))
        assertFalse(back.observe(0.9, true, 200))   // moving away resets
        assertFalse(back.observe(1.2, true, 400))
        val switched = ApproachDetector()
        assertFalse(switched.observe(1.25, true, 0))
        assertFalse(switched.observe(1.25, false, 200)) // a different subject resets
        assertFalse(switched.observe(1.25, true, 400))
    }

    @Test fun theSameHapticSignalIsNotRepeatedTooSoon() {
        val gate = HapticGate(4_000)
        assertTrue(gate.allow("LISTENING", 0))
        assertFalse(gate.allow("LISTENING", 3_000))
        assertTrue(gate.allow("CONNECTION_LOST", 3_000))
        assertTrue(gate.allow("LISTENING", 4_100))
    }

    @Test fun sightingsAreKeptAsLongAsTheUserChose() {
        val day = 24 * 60 * 60_000L
        val session = CompanionContext()
        session.observe("keys, keys", "home", "on the kitchen counter", 0)
        assertEquals("", session.recall("keys", "", 2 * day))
        val week = CompanionContext().apply { retentionMs = CompanionContext.WEEK_RETENTION_MS }
        week.observe("keys, keys", "home", "on the kitchen counter", 0)
        val found = week.recall("keys", "", 2 * day)
        assertTrue(found, found.contains("kitchen counter") && found.contains("2 days ago"))
    }
}
