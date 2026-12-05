package com.abdullah.visionbridge.data.speech

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LivePcmAudioPlayerTest {
    @Test fun mediaPlaybackDrainsAndCanRestartWithoutAcceptingRetiredPackets() = runBlocking {
        val player = LivePcmAudioPlayer()
        val pcm = ByteArray(48_000)
        try {
            val first = player.currentEpoch()
            player.enqueue(first, pcm, 24_000)
            withTimeout(5_000) { while (player.pendingMs() > 5) delay(25) }
            player.stopSession("handover")
            player.enqueue(first, pcm, 24_000)
            assertEquals(0L, player.pendingMs())
            player.enqueue(player.currentEpoch(), pcm, 24_000)
            assertTrue(player.pendingMs() > 0)
            player.interrupt("new_target")
            assertEquals(0L, player.pendingMs())
        } finally { player.close() }
    }
}
