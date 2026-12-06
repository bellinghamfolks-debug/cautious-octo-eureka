package com.abdullah.visionbridge.data.paddleocr

import com.abdullah.visionbridge.data.paddleocr.OrtRuntimeProfile.Accelerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FullPageAndRuntimeTest {
    private fun page(left: Int, lines: Int) = (0 until lines).map { TextBox(left, 20 + it * 30, left + 160, 40 + it * 30, .9f) }

    @Test fun twoPagesOfAnOpenBookAreTwoSides() {
        val layout = TextLayout.readingLayout(page(400, 6) + page(20, 6), PageFrame.upright(600, 300))
        assertEquals(6, layout.rightSideStart)
        assertTrue(layout.units.take(6).all { it.single().left == 20 })
        assertTrue(layout.units.drop(6).all { it.single().left == 400 })
    }

    @Test fun aShortSideIsNotAPage() {
        // A two-line caption beside a column is ordinary layout, not a second page.
        assertNull(TextLayout.readingLayout(page(20, 6) + page(400, 2), PageFrame.upright(600, 300)).rightSideStart)
        assertNull(TextLayout.readingLayout(page(20, 8), PageFrame.upright(600, 300)).rightSideStart)
    }

    @Test fun runtimeChoicesRoundTrip() {
        val choice = OrtRuntimeChoice(OrtRuntimeProfile(Accelerator.WEBGPU, 4), OrtRuntimeProfile(Accelerator.CPU, 4, pinned = true))
        assertEquals("webgpu:4|cpu:4:pinned", choice.key)
        assertEquals(choice, OrtRuntimeChoice.parse(choice.key))
        // What earlier builds stored still loads, for every model.
        assertEquals(OrtRuntimeChoice(OrtRuntimeProfile(Accelerator.CPU, 4), OrtRuntimeProfile(Accelerator.CPU, 4)),
            OrtRuntimeChoice.parse("cpu:4"))
        assertNull(OrtRuntimeChoice.parse("cpu:4:fast"))
        assertNull(OrtRuntimeChoice.parse("nnapi:4|cpu:4"))
    }

    @Test fun candidatesOfferTheGpuAndPinningOnlyWhenTheyCanHelp() {
        val all = OrtRuntimeProfile.candidates(cores = 8, fastCores = 4, legacyThreads = 6, pinnable = true, gpu = true)
        assertTrue(OrtRuntimeProfile(Accelerator.WEBGPU, 4) in all)
        assertTrue(OrtRuntimeProfile(Accelerator.CPU, 4, pinned = true) in all)
        val symmetric = OrtRuntimeProfile.candidates(cores = 4, fastCores = 4, legacyThreads = 3, pinnable = true, gpu = false)
        assertTrue(symmetric.none { it.pinned || it.accelerator == Accelerator.WEBGPU })
    }

    @Test fun performanceCoresAndTheirAffinity() {
        val khz = listOf(2_000_000L, 2_000_000, 2_000_000, 2_000_000, 2_800_000, 2_800_000, 2_800_000, 3_300_000)
        assertEquals(listOf(4, 5, 6, 7), OrtRuntimeProfile.fastCores(khz))
        // Three threads after the calling one, each allowed on processors 5 to 8 (one-based).
        assertEquals("5,6,7,8;5,6,7,8;5,6,7,8", OrtRuntimeProfile.affinities(4, listOf(4, 5, 6, 7)))
    }
}
