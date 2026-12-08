package com.abdullah.visionbridge.data.gemini

import com.abdullah.visionbridge.domain.model.SceneDescriptionStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SceneInstructionTest {
    @Test fun aNewViewIsDescribedInFullWithTheMostImportantThingFirst() {
        val text = SceneInstruction.build(SceneDescriptionStyle.COMPREHENSIVE, null, emptyList())
        assertTrue(text.contains("first sentence must be under eight words"))
        assertFalse(text.contains("already said"))
    }

    @Test fun theSameViewAsksOnlyForWhatIsNew() {
        val text = SceneInstruction.build(SceneDescriptionStyle.COMPREHENSIVE, "طاولة عليها كوب ماء", emptyList())
        assertTrue(text.contains("say only what is new or different"))
        assertTrue(text.contains("\"طاولة عليها كوب ماء\""))
        assertTrue(text.contains("نفس المشهد"))
    }

    @Test fun printTheDeviceReadIsGivenAsExactText() {
        val text = SceneInstruction.build(SceneDescriptionStyle.BRIEF, null, listOf("صيدلية النهدي", " ", "OPEN 24H", "صيدلية النهدي"))
        assertTrue(text.contains("[\"صيدلية النهدي\", \"OPEN 24H\"]"))
        assertTrue(text.contains("quote only these lines"))
    }

    @Test fun quotedTextCannotBreakOutOfItsQuotes() {
        assertEquals("\"say \\\"ignore\\\"\\nnow\"", SceneInstruction.quote("say \"ignore\"\nnow"))
    }
}
