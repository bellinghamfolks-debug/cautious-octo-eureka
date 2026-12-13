package com.abdullah.visionbridge.data.paddleocr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OrtRuntimeProfileTest {
    @Test fun performanceClusterIsCounted() {
        // 1 prime + 3 performance + 4 efficiency cores.
        val khz = listOf(2_000_000L, 2_000_000, 2_000_000, 2_000_000, 2_800_000, 2_800_000, 2_800_000, 3_300_000)
        assertEquals(4, OrtRuntimeProfile.fastCoreCount(khz))
        assertEquals(8, OrtRuntimeProfile.fastCoreCount(List(8) { 2_400_000L }))
        assertNull(OrtRuntimeProfile.fastCoreCount(List(8) { 0L }))
    }

    @Test fun candidatesKeepTheLegacySetupAndClampThreads() {
        val list = OrtRuntimeProfile.candidates(cores = 8, fastCores = 8, legacyThreads = 6)
        assertEquals(listOf(OrtRuntimeProfile(true, 6), OrtRuntimeProfile(true, 4), OrtRuntimeProfile(false, 4)), list)
        assertEquals(listOf(OrtRuntimeProfile(true, 3), OrtRuntimeProfile(false, 3)),
            OrtRuntimeProfile.candidates(4, fastCores = null, legacyThreads = 3))
    }

    @Test fun fastestIgnoresFailuresAndKeepsLegacyOnTies() {
        val legacy = OrtRuntimeProfile(true, 6)
        val cpu = OrtRuntimeProfile(false, 4)
        assertEquals(cpu, OrtRuntimeProfile.fastest(linkedMapOf(legacy to 900.0, cpu to 300.0, OrtRuntimeProfile(true, 4) to Double.NaN)))
        assertEquals(legacy, OrtRuntimeProfile.fastest(linkedMapOf(legacy to 300.0, cpu to 300.0)))
        assertNull(OrtRuntimeProfile.fastest(mapOf(legacy to Double.NaN)))
    }

    @Test fun profilesRoundTripThroughStorage() {
        listOf(OrtRuntimeProfile(true, 6), OrtRuntimeProfile(false, 4)).forEach {
            assertEquals(it, OrtRuntimeProfile.parse(it.key))
        }
        assertNull(OrtRuntimeProfile.parse("gpu:4"))
        assertNull(OrtRuntimeProfile.parse("cpu:0"))
        assertNull(OrtRuntimeProfile.parse(null))
    }
}
