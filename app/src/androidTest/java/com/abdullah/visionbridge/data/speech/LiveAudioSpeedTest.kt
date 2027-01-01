package com.abdullah.visionbridge.data.speech

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith

/** The speech-rate setting reaches the Gemini voice: Android reports the track playing at that speed. */
@RunWith(AndroidJUnit4::class)
class LiveAudioSpeedTest {
    @Test fun theChosenSpeedIsTheSpeedTheTrackPlaysAt() {
        val player = LivePcmAudioPlayer()
        try {
            player.setSpeed(1.5f)
            val epoch = player.currentEpoch()
            // Four seconds in hand: with less than it needs, the player eases below the chosen speed.
            player.enqueue(epoch, ByteArray(192_000), 24_000)
            var applied: Float? = null
            repeat(40) { if (applied == null) { Thread.sleep(50); applied = player.appliedSpeed } }
            assertNotNull("a track was created for the audio", applied)
            assertEquals(1.5f, applied!!, 0.01f)
            player.setSpeed(0.8f)
            assertEquals(0.8f, player.appliedSpeed ?: 0.8f, 0.01f)
        } finally { player.close() }
    }
}
