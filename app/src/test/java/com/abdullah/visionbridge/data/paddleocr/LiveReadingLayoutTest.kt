package com.abdullah.visionbridge.data.paddleocr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class LiveReadingLayoutTest {
    private fun box(l: Int, t: Int, r: Int, b: Int) = TextBox(l, t, r, b, .9f)

    /** Three panels of the refrigerator label: each heading stays with its own value. */
    @Test fun panelsAreReadOneAfterAnother() {
        val freezer = listOf(box(10, 10, 110, 30), box(10, 40, 110, 60), box(40, 70, 80, 100))
        val fridge = listOf(box(200, 10, 300, 30), box(200, 40, 300, 60), box(230, 70, 270, 100))
        val units = TextLayout.readingUnits(fridge + freezer, PageFrame.upright(400, 200))
        assertEquals(6, units.size)
        assertEquals(freezer, units.take(3).map { it.single() })
        assertEquals(fridge, units.drop(3).map { it.single() })
    }

    @Test fun stackedBlocksReadTopToBottom() {
        val top = box(10, 10, 200, 30)
        val bottom = box(10, 120, 200, 140)
        val units = TextLayout.readingUnits(listOf(bottom, top), PageFrame.upright(300, 200))
        assertEquals(listOf(top, bottom), units.map { it.single() })
    }

    @Test fun pageFrameRoundTrips() {
        val frame = PageFrame(.14f, 320f, 240f)
        val u = frame.toPageU(100f, 50f)
        val v = frame.toPageV(100f, 50f)
        assertEquals(100f, frame.toSourceX(u, v), .01f)
        assertEquals(50f, frame.toSourceY(u, v), .01f)
    }

    @Test fun pageAngleFollowsTheLongLinesNotTheOutlier() {
        val angle = DbPostProcessor.pageAngleOf(listOf(.14 to 200f, .13 to 180f, .15 to 160f, -.5 to 20f, 1.2 to 400f))
        assertEquals(.14, angle, .011)
    }

    /** A tilted page: every line gets its own straight crop and lines never merge. */
    @Test fun tiltedLinesStaySeparate() {
        val angle = .14
        val map = FloatArray(320 * 240) { i ->
            val x = i % 320f
            val y = i / 320f
            val v = (y - 120f) * cos(angle) - (x - 160f) * sin(angle) + 120f
            if (x in 30f..290f && (abs(v - 80) < 5 || abs(v - 110) < 5 || abs(v - 140) < 5)) .9f else 0f
        }
        val detection = DbPostProcessor.extractOriented(map, 320, 240, 1f, 1f, 320, 240)
        assertEquals(3, detection.boxes.size)
        assertEquals(angle, detection.frame!!.angle.toDouble(), .03)
        val units = TextLayout.readingUnits(detection.boxes, detection.frame!!)
        assertEquals(3, units.size)
    }

    @Test fun lightOnDarkIsDetectedByTheMedian() {
        val dark = 0xFF101010.toInt()
        val light = 0xFFF0F0F0.toInt()
        assertTrue(OcrImagePreprocessor.isLightOnDark(IntArray(100) { if (it < 70) dark else light }))
        assertFalse(OcrImagePreprocessor.isLightOnDark(IntArray(100) { if (it < 30) dark else light }))
    }
}
