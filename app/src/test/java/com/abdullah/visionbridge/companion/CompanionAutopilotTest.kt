package com.abdullah.visionbridge.companion

import com.abdullah.visionbridge.companion.CompanionAutopilot.Action
import org.junit.Assert.*
import org.junit.Test

class CompanionAutopilotTest {
    private val pilot = CompanionAutopilot()
    private val pause = 2_200

    private fun actions(from: Long, to: Long) = (from..to step 500).map { it to pilot.tick(it, pause) }.filter { it.second != Action.NONE }

    @Test fun theActivityChoosesThePicture() {
        assertEquals(760, pilot.framePlan(0, guided = false, asking = false).edge)
        assertTrue(pilot.setActivity(" Shopping ", "بنده", 0))
        assertEquals(1_200, pilot.framePlan(0, guided = false, asking = false).edge)
        assertFalse(pilot.setActivity("flying", "", 0))
        assertEquals(CompanionAutopilot.Activity.SHOPPING, pilot.activity)
    }

    @Test fun aStillSceneRestsAndAnyChangeEndsTheRest() {
        assertEquals(3_000, pilot.framePlan(0, false, false).restMs)
        assertEquals(6_000, pilot.framePlan(61_000, false, false).restMs)
        pilot.sceneMoved()
        assertEquals(3_000, pilot.framePlan(61_500, false, false).restMs)
    }

    @Test fun heatAndASlowUplinkShrinkPicturesButGuidanceKeepsItsPace() {
        pilot.setActivity("reading", "", 0)
        assertTrue(pilot.deviceState(3, 80, false))
        assertEquals(760, pilot.framePlan(0, false, false).edge)
        assertEquals(2_000, pilot.framePlan(0, false, false).fastMs)
        assertEquals(1_000, pilot.framePlan(0, guided = true, asking = false).fastMs)
        assertTrue(pilot.deviceState(0, 80, false))
        pilot.uplinkCongested(1_000)
        assertEquals(640, pilot.framePlan(2_000, false, false).edge)
        assertEquals(1_200, pilot.framePlan(20_000, false, false).edge)
    }

    @Test fun aLateAnswerIsHeardAsWaitingThenTheSessionIsReopenedAndTheQuestionKept() {
        pilot.userWords("وين الباب", voiceAt = 10_000, now = 10_000)
        val seen = actions(10_000, 25_000)
        assertEquals(3, seen.count { it.second == Action.THINKING_TONE })
        assertEquals(13_500L, seen.first().first)
        assertEquals(Action.RECOVER, seen.last().second)
        pilot.connectionLost(24_500)
        assertEquals("وين الباب", pilot.takeLostQuestion(25_000))
        assertNull(pilot.takeLostQuestion(25_000))
    }

    @Test fun aPromptAnswerMakesNoToneAndNoReopening() {
        pilot.userWords("وين الباب", 10_000, 10_000)
        assertTrue(pilot.modelSpeaks(12_500, asked = true))
        // The transcript's tail can arrive after the answer began; it is not a new question.
        pilot.userWords("؟", 10_000, 12_600)
        pilot.turnEnded(14_000, interrupted = false, complete = true)
        assertTrue(actions(12_500, 60_000).isEmpty())
        pilot.connectionLost(60_000)
        assertNull(pilot.takeLostQuestion(60_000))
    }

    @Test fun reopeningIsNeverALoop() {
        var now = 10_000L
        var recoveries = 0
        pilot.userWords("هلا", now, now)
        while (now < 600_000) {
            if (pilot.tick(now, pause) == Action.RECOVER) {
                recoveries++
                pilot.connectionLost(now)
                pilot.takeLostQuestion(now + 1_000)
            }
            pilot.userWords("هلا", now, now.also { now += 500 })
            if (now % 20_000 == 0L) pilot.serverBusy(now)
        }
        assertTrue("$recoveries", recoveries <= 2)
    }

    @Test fun theModelsChosenSilenceIsNotAHang() {
        pilot.userWords("كنت أكلم أخوي", 10_000, 10_000)
        pilot.turnEnded(13_000, interrupted = false, complete = true)
        assertTrue(actions(13_000, 60_000).isEmpty())
    }

    @Test fun talkingWithSomeoneMakesNoTonesAndKeepsNoQuestion() {
        pilot.setActivity("talking", "", 0)
        pilot.userWords("كيف حالك", 1_000, 1_000)
        assertTrue(actions(1_000, 60_000).isEmpty())
        pilot.connectionLost(2_000)
        assertNull(pilot.takeLostQuestion(2_500))
    }

    @Test fun theQuestionThatInterruptsIsStillDueAfterTheCutTurnCloses() {
        pilot.modelSpeaks(1_000, asked = true)
        pilot.userWords("لا، الثاني", 2_000, 2_000)
        pilot.turnEnded(2_100, interrupted = true, complete = false)
        pilot.turnEnded(2_200, interrupted = false, complete = true) // The cut turn's own end.
        assertEquals(Action.THINKING_TONE, actions(2_200, 8_000).first().second)
    }

    @Test fun quietWithholdsOnlyUnpromptedRemarksAndEnds() {
        assertTrue(pilot.quietFor(10.0, 0))
        assertFalse(pilot.modelSpeaks(1_000, asked = false))
        pilot.turnEnded(2_000, false, true)
        assertTrue(pilot.modelSpeaks(3_000, asked = true))
        pilot.turnEnded(4_000, false, true)
        pilot.userWords("كم السعر", 5_000, 5_000)
        assertTrue("a question is always answered", pilot.modelSpeaks(6_000, asked = false))
        pilot.turnEnded(7_000, false, true)
        assertTrue(pilot.modelSpeaks(601_000, asked = false))
        pilot.turnEnded(602_000, false, true)
        pilot.quietFor(10.0, 602_000); pilot.quietFor(0.0, 603_000)
        assertTrue(pilot.modelSpeaks(604_000, asked = false))
        assertFalse(pilot.quietFor(-1.0, 0))
    }

    @Test fun withoutAQuietRequestNothingIsEverWithheld() {
        repeat(50) {
            assertTrue(pilot.modelSpeaks(it * 1_000L, asked = false))
            pilot.turnEnded(it * 1_000L + 500, interrupted = it % 2 == 0, complete = true)
        }
    }

    @Test fun beingCutOffIsReportedToTheModelOnceInTwoMinutes() {
        repeat(2) {
            pilot.modelSpeaks(it * 10_000L, asked = false)
            pilot.turnEnded(it * 10_000L + 500, interrupted = true, complete = true)
        }
        assertTrue(pilot.note(21_000)!!.contains("cut off 2"))
        assertNull(pilot.note(60_000))
    }

    @Test fun theTaskSurvivesAModeSwitchButNotAnHourOrAForget() {
        val kept = CompanionAutopilot.Continuity()
        CompanionAutopilot(kept).apply {
            begin(0); setActivity("shopping", "بنده", 1_000); trackTask("مقاضي البيت", "حليب، خبز", "تمر", 2_000)
        }
        val next = CompanionAutopilot(kept).apply { begin(20 * 60_000) }
        val carried = next.carryOver("find \"الباب\"", 20 * 60_000)
        listOf("activity=shopping", "بنده", "مقاضي البيت", "حليب، خبز", "تمر", "guidance in progress").forEach {
            assertTrue(it, carried.contains(it))
        }
        assertEquals("", CompanionAutopilot(kept).apply { begin(3 * 3_600_000L) }.carryOver(null, 3 * 3_600_000L))
        next.trackTask("x", "y", "z", 0); next.forget()
        assertEquals("", next.carryOver(null, 0))
    }

    @Test fun selfManagementIsInTheSetupOnlyWhenOn() {
        val on = CompanionProtocol.setup("gemini-4-live", null, "", 2200, autopilot = true, carryOver = "goal=\"x\"")
        val off = CompanionProtocol.setup("gemini-4-live", null, "", 2200)
        listOf("set_activity", "track_task", "quiet_time", "SELF-MANAGEMENT", "In progress when").forEach {
            assertTrue(it, on.contains(it)); assertFalse(it, off.contains(it))
        }
    }

    @Test fun theTonesAreShortAndDifferent() {
        val tones = CompanionEarcons.Tone.entries
        assertEquals(tones.size, tones.map { CompanionEarcons.samples(it).toList() }.distinct().size)
        tones.forEach {
            assertTrue(CompanionEarcons.samples(it).size <= 24_000 / 2)
            assertTrue(CompanionEarcons.samples(it).any { sample -> sample > 1_000 })
        }
    }
}
