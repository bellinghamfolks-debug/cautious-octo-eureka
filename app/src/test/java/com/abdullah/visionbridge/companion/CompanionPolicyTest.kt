package com.abdullah.visionbridge.companion

import org.junit.Assert.*
import org.junit.Test

class CompanionPolicyTest {
    @Test fun historyExpiresAndStopsAtTwentyFourDistinctNotes() {
        val memory = CompanionContext()
        repeat(26) { memory.remember("Last observed", "object $it by the chair", 1000L + it) }
        memory.remember("Last observed", "object 24 by the chair", 2000)
        val history = memory.history(3000)
        assertEquals(24, history.lines().size)
        assertFalse(history.contains("object 1 by"))
        assertTrue(history.contains("1s ago: object 24"))
        assertTrue(memory.history(16 * 60_000L).isEmpty())
        memory.remember("User said", "use my left", 960001)
        memory.clear()
        assertTrue(memory.history(960002).isEmpty())
    }

    @Test fun laterRestaurantQuestionFindsOnlyTheMatchingPlaceAndMostRecentLocation() {
        val memory = CompanionContext()
        val observedAt = 1000L
        val minute = 60_000L
        assertTrue(memory.observe("بيبسي، مشروب غازي", "المطعم", "على الرف بجوار المحاسب", observedAt))
        assertTrue(memory.observe("بيبسي، مشروب غازي", "البقالة", "داخل ثلاجة البقالة", 55000L))
        memory.remember("User said", "بطلع وأرجع", 60000L)
        val later = 45 * minute
        val recalled = memory.recall("المشروب", "مطعم", later)
        assertTrue(recalled.contains("على الرف بجوار المحاسب"))
        assertFalse(recalled.contains("ثلاجة البقالة"))
        assertFalse(memory.history(later).contains("بطلع وأرجع"))
        assertTrue(memory.recall("عصير البرتقال", "مطعم", later).isEmpty())
        memory.observe("بيبسي، مشروب غازي", "مطعم", "على الطاولة بجوار الباب", later)
        val moved = memory.recall("بِيبسي", "المطعم", later + 2000L)
        assertTrue(moved.contains("2s ago: على الطاولة بجوار الباب"))
        assertFalse(moved.contains("الرف"))
        assertTrue(memory.recall("بيبسي", "مطعم", later + 4 * 60 * minute + 1L).isEmpty())
        memory.observe("بيبسي", "مطعم", "بجوار الباب", later)
        memory.clear()
        assertTrue(memory.recall("بيبسي", "", later).isEmpty())
    }

    @Test fun aStillViewUsesLessBandwidthAndAnOldFrameCannotBecomeCurrent() {
        val frames = CompanionFrames()
        val still = FloatArray(32)
        assertTrue(frames.admit(still, 0, 0, false, false))
        assertFalse(frames.admit(still, 1000, 1000, false, false))
        assertTrue(frames.admit(still, 3000, 3000, false, false))
        val different = FloatArray(32) { 120f }
        assertFalse(frames.admit(different, 3500, 3500, true, true))
        assertTrue(frames.admit(different, 4000, 4000, false, true))
        assertTrue(frames.significant)
        frames.reset()
        assertFalse(frames.admit(still, 1000, 10000, true, true))
        assertFalse(frames.admit(still, 11000, 10000, true, true))
        assertTrue(frames.admit(still, 10000, 10000, true, true))
    }

    @Test fun anUnfinishedUtteranceIncludesThePauseButExpiresAfterSilence() {
        val pending = UtteranceBuffer()
        val silence = ByteArray(1280)
        val voice = ByteArray(1280) { if (it%2 == 0) 0 else -10 }
        repeat(8) { pending.append(silence, it*40L, 2200) }
        assertTrue(pending.append(voice, 320, 2200))
        repeat(35) { pending.append(silence, 360+it*40L, 2200) }
        assertTrue(pending.active(1750))
        assertTrue(pending.snapshot().any { it === voice })
        assertFalse(pending.active(3200))
        repeat(300) { pending.append(voice, 4000+it*40L, 3800) }
        assertTrue(pending.snapshot().size <= 175)
        pending.clear()
        assertFalse(pending.active(16000))
    }
}
