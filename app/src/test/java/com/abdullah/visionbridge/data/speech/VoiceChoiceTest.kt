package com.abdullah.visionbridge.data.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VoiceChoiceTest {
    private fun voice(name: String, network: Boolean, language: String = "ar", installed: Boolean = true, quality: Int = 300) =
        VoiceChoice.Candidate(name, language, network, installed, quality, 200, if (installed) "" else "notInstalled")

    @Test fun withoutTheNetworkNoVoiceIsTakenThatNeedsIt() {
        val voices = listOf(voice("ar-female-network", network = true, quality = 500), voice("ar-xa-x-ard-local", network = false), voice("en-us-x-sfg-local", network = false, language = "en"))
        assertEquals("ar-female-network", VoiceChoice.best(voices, "ar", offlineOnly = false)?.name)
        assertEquals("ar-xa-x-ard-local", VoiceChoice.best(voices, "ar", offlineOnly = true)?.name)
    }

    @Test fun withoutTheNetworkThereIsRatherNoVoice() {
        assertNull(VoiceChoice.best(listOf(voice("ar-xa-x-arc-network", network = true)), "ar", offlineOnly = true))
        assertNull("not downloaded yet", VoiceChoice.best(listOf(voice("ar-xa-x-arc-local", network = false, installed = false)), "ar", offlineOnly = true))
        assertNull("another language", VoiceChoice.best(listOf(voice("en-us-x-sfg-local", network = false, language = "en")), "ar", offlineOnly = true))
    }

    @Test fun amongAllowedVoicesTheUsualChoiceStands() {
        val voices = listOf(voice("ar-xa-x-ard-local", network = false, quality = 500), voice("ar-xa-x-arc-local", network = false), voice("ar-xa-x-arc-network", network = true))
        for (offline in listOf(true, false)) assertEquals("ar-xa-x-arc-local", VoiceChoice.best(voices, "ar", offline)?.name)
    }
}
