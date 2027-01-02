package com.abdullah.visionbridge.data.phone

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** One voice for everything without the network: nothing overlaps, and a press of the button is always answered. */
@OptIn(ExperimentalCoroutinesApi::class)
class TtsPhoneVoiceTest {
    private val dispatcher = StandardTestDispatcher()
    private val scope = TestScope(dispatcher)
    @Before fun main() = Dispatchers.setMain(dispatcher)
    @After fun over() = Dispatchers.resetMain()

    /** Says one thing after another, a second each, and knows what was cut off. */
    private inner class FakeMouth : Mouth {
        val said = ArrayList<String>(); val cut = ArrayList<String>()
        private val queue = ArrayDeque<Pair<Int, String>>(); private var ends = 0L
        private var spoken: (Int) -> Unit = {}
        override fun onSpoken(spoken: (number: Int) -> Unit) { this.spoken = spoken }
        override suspend fun silence() { queue.forEach { cut += it.second; spoken(it.first) }; queue.clear(); ends = 0 }
        override suspend fun speak(number: Int, text: String) { if (queue.isEmpty()) ends = scope.currentTime + 1_000; queue.addLast(number to text) }
        fun tick() { while (queue.isNotEmpty() && scope.currentTime >= ends) { val (n, t) = queue.removeFirst(); said += t; ends += 1_000; spoken(n) } }
    }

    private fun TestScope.pass(mouth: FakeMouth, ms: Long) { repeat((ms / 50).toInt()) { advanceTimeBy(50); mouth.tick(); runCurrent() } }

    @Test fun thingsAreSaidInTurn() = scope.runTest {
        val mouth = FakeMouth(); val voice = TtsPhoneVoice(mouth) { currentTime }
        listOf("أ", "ب", "ج", "د").forEach(voice::say); runCurrent()
        assertTrue(voice.speaking)
        pass(mouth, 5_500)
        assertEquals(listOf("أ", "ب", "ج", "د"), mouth.said); assertFalse(voice.speaking)
    }

    @Test fun theNewModeIsAnnouncedThoughTheOldOneEndsAMomentLater() = scope.runTest {
        val mouth = FakeMouth(); val voice = TtsPhoneVoice(mouth) { currentTime }
        repeat(6) { voice.say("سطر $it") }; pass(mouth, 1_200)
        voice.hush(); voice.announce("الوصف. سأصف ما أمامك."); runCurrent()
        // The change of settings arrives, and the old mode ends once more.
        pass(mouth, 200); voice.hush(); pass(mouth, 200); voice.hush()
        pass(mouth, 3_000)
        assertEquals(listOf("سطر 0", "الوصف. سأصف ما أمامك."), mouth.said)
        voice.say("أمامك طاولة."); pass(mouth, 1_500)
        assertEquals("أمامك طاولة.", mouth.said.last())
    }

    @Test fun pressesInQuickSuccessionSayOnlyTheLastMode() = scope.runTest {
        val mouth = FakeMouth(); val voice = TtsPhoneVoice(mouth) { currentTime }
        voice.announce("القراءة"); pass(mouth, 300); voice.announce("الوصف"); pass(mouth, 300); voice.announce("الرفيق"); pass(mouth, 2_000)
        assertEquals(listOf("الرفيق"), mouth.said)
    }

    @Test fun droppingTheRestLeavesTheSentenceInTheAir() = scope.runTest {
        val mouth = FakeMouth(); val voice = TtsPhoneVoice(mouth) { currentTime }
        repeat(6) { voice.say("$it") }; pass(mouth, 500); voice.dropRest(); pass(mouth, 6_000)
        assertEquals(listOf("0", "1"), mouth.said); assertTrue(mouth.cut.isEmpty())
    }
}
