package com.abdullah.visionbridge.companion

import com.abdullah.visionbridge.data.network.UplinkMeter
import org.junit.Assert.*
import org.junit.Test

class VoiceGateTest {
    private fun chunk(level: Int) = ByteArray(1280).also { b -> for (i in 0 until 640) { val v = if (i % 2 == 0) level else -level; b[2 * i] = v.toByte(); b[2 * i + 1] = (v shr 8).toByte() } }
    private class Run(val gate: VoiceGate) { var t = 0L; val out = mutableListOf<VoiceGate.Out>()
        fun feed(c: ByteArray, n: Int) = repeat(n) { out += gate.offer(c, t, 2_200); t += 40 } }

    @Test fun `silence and a single click are not sent`() {
        val r = Run(VoiceGate()); r.feed(chunk(20), 50); r.feed(chunk(3_000), 1); r.feed(chunk(20), 50)
        assertTrue(r.out.isEmpty())
    }

    @Test fun `speech goes with the moment before it, its pauses, and one end`() {
        val r = Run(VoiceGate()); r.feed(chunk(20), 50)
        r.feed(chunk(900), 10)
        assertEquals("480 ms up to the second voiced chunk, then the rest", VoiceGate.BEFORE_CHUNKS + 8, r.out.size)
        r.feed(chunk(20), 40)
        val held = r.out.size
        assertTrue("most of a pause waits", held < VoiceGate.BEFORE_CHUNKS + 8 + 20)
        r.feed(chunk(900), 1)
        assertEquals("and is sent when the user goes on", VoiceGate.BEFORE_CHUNKS + 8 + 41, r.out.size)
        r.feed(chunk(20), 70)
        assertEquals(1, r.out.count { it.sound == null })
        assertNull(r.out.last().sound)
        assertFalse(r.gate.open)
    }

    @Test fun `a quiet voice over a quiet room is heard, and a steady fan becomes the floor`() {
        val quiet = Run(VoiceGate()); quiet.feed(chunk(15), 100); quiet.feed(chunk(140), 5)
        assertTrue(quiet.out.isNotEmpty())
        val fan = Run(VoiceGate()); fan.feed(chunk(300), 1_500)
        assertFalse(fan.gate.open)
        fan.out.clear(); fan.feed(chunk(1_200), 3)
        assertTrue(fan.out.isNotEmpty())
    }

    @Test fun `a question is kept until it is answered or too old`() {
        val q = SpokenQuestion(); val s = VoiceGate.Out(ByteArray(2)); val end = VoiceGate.Out(null)
        q.heard(listOf(s, s, end), 1_000)
        assertEquals(3, q.unanswered(5_000).size); assertEquals(1_000L, q.endedAt)
        assertTrue(q.unanswered(40_000).isEmpty())
        q.answered(); assertTrue(q.unanswered(5_000).isEmpty()); assertNull(q.endedAt)
        q.heard(listOf(s, end), 6_000); q.heard(listOf(s), 20_000)
        assertEquals("a later question stands alone", 1, q.unanswered(20_000).size)
        repeat(400) { q.heard(listOf(s), 21_000) }
        assertEquals(SpokenQuestion.MAX_CHUNKS, q.unanswered(21_000).size)
    }

    @Test fun `a weak link costs pictures before it costs speech, and a question keeps the most detail`() {
        val a = CompanionAutopilot(CompanionAutopilot.Continuity()); val plan = CompanionAutopilot.FramePlan(1_000, 3_000, 1_200, 84)
        assertEquals(plan, a.forUplink(plan, UplinkMeter.Level.GOOD, false))
        val idle = a.forUplink(plan, UplinkMeter.Level.POOR, false); val asked = a.forUplink(plan, UplinkMeter.Level.POOR, true)
        assertTrue(idle.edge < asked.edge && idle.restMs >= 12_000)
    }
}
