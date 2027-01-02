package com.abdullah.visionbridge.data.speech

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DocumentSpeechPolicyTest {
    @Test fun straySeparatorsAreNotSpokenAndNamesAre() {
        assertFalse(DocumentSpeechPolicy.isSpeakable("..")); assertFalse(DocumentSpeechPolicy.isSpeakable("  ...  "))
        assertTrue(DocumentSpeechPolicy.isSpeakable("STC")); assertTrue(DocumentSpeechPolicy.isSpeakable("7"))
    }
}
