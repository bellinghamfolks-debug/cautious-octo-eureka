package com.abdullah.visionbridge.data.paddleocr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** The reader's fixes for the cases in the build-79 field bundle. */
class Build79ReadingTest {
    /** A probability map with bars of the given half-thickness along [angle] through each centre. */
    private fun bars(w: Int, h: Int, angle: Double, halfLength: Float, halfThickness: Float, vararg centres: Pair<Float, Float>) =
        FloatArray(w * h) { i ->
            val x = i % w + .5f
            val y = i / w + .5f
            val hit = centres.any { (cx, cy) ->
                val u = (x - cx) * cos(angle) + (y - cy) * sin(angle)
                val v = (y - cy) * cos(angle) - (x - cx) * sin(angle)
                abs(u) <= halfLength && abs(v) <= halfThickness
            }
            if (hit) .95f else 0f
        }

    @Test fun axesWrapAroundTheVertical() {
        assertEquals(.05, DbPostProcessor.axialDifference(Math.toRadians(-87.0), Math.toRadians(88.0)) * 180 / Math.PI / 1, 5.1)
        val vertical = DbPostProcessor.pageAngleOf(listOf(Math.toRadians(-86.0) to 100f, Math.toRadians(88.0) to 90f, Math.toRadians(-89.0) to 80f))
        assertTrue("got ${Math.toDegrees(vertical)}", abs(abs(Math.toDegrees(vertical)) - 89) < 4)
    }

    @Test fun theLongestLinesSetThePageAngle() {
        val angle = DbPostProcessor.pageAngleOf(listOf(.14 to 200f, .13 to 180f, .15 to 160f, -.5 to 20f))
        assertEquals(.14, angle, .011)
    }

    /** The cream tin: words held at about 60 degrees are each cut along their own axis. */
    @Test fun aSteeplyTurnedLabelIsCutAlongItsWords() {
        val angle = Math.toRadians(-60.0)
        val map = bars(200, 200, angle, 40f, 5f, 90f to 100f, 115f to 115f)
        val detection = DbPostProcessor.extractOriented(map, 200, 200, 1f, 1f, 200, 200)
        assertEquals(2, detection.boxes.size)
        assertEquals(-60.0, Math.toDegrees(detection.frame!!.angle.toDouble()), 4.0)
        detection.boxes.forEach { box ->
            val base = box.baseline!!
            val axis = Math.toDegrees(kotlin.math.atan2((base.y1 - base.y0).toDouble(), (base.x1 - base.x0).toDouble()))
            assertEquals(-60.0, axis, 4.0)
        }
        assertEquals(2, TextLayout.readingUnits(detection.boxes, detection.frame!!).size)
    }

    /** Two lines joined by a thin bridge — "NIVEA" over "Creme" — come apart into two boxes. */
    @Test fun touchingLinesAreSplit() {
        val map = bars(160, 120, 0.0, 50f, 9f, 80f to 40f, 80f to 80f)
        for (y in 49..71) for (x in 40..43) map[y * 160 + x] = .95f // the swash joining them
        val detection = DbPostProcessor.extractOriented(map, 160, 120, 1f, 1f, 160, 120)
        assertEquals(2, detection.boxes.size)
        val units = TextLayout.readingUnits(detection.boxes, detection.frame!!)
        assertEquals(2, units.size)
        assertTrue(units[0].single().top < units[1].single().top)
    }

    /** A turned word beside an upright label is read on its own, never merged into a row. */
    @Test fun aTurnedWordIsItsOwnUnit() {
        val frame = PageFrame.upright(400, 300)
        val row = TextBox(20, 100, 150, 120, .9f)
        val turned = TextBox(170, 95, 260, 125, .9f, frame.corners(170f, 95f, 260f, 125f).let {
            // Same box, cut along a 60-degree axis.
            val c = cos(Math.toRadians(60.0)).toFloat(); val s = sin(Math.toRadians(60.0)).toFloat()
            TextBaseline(200f, 150f, 200f + 80 * c, 150f + 80 * s, 200f - 20 * s, 150f + 20 * c)
        })
        assertTrue(TextLayout.isTurned(turned, frame))
        assertFalse(TextLayout.isTurned(row, frame))
        val units = TextLayout.readingUnits(listOf(row, turned), frame)
        assertEquals(listOf(listOf(row), listOf(turned)), units)
    }

    @Test fun aDroppedDecimalPointLosesToTheReadingThatKeptIt() {
        val arabic = LineReading("27", .96f, OcrScript.ARABIC)
        val latin = LineReading("2.7", .85f, OcrScript.LATIN)
        assertEquals(latin, BilingualLineSelector.select(arabic, latin))
        assertEquals(LineReading("1:51", .9f, OcrScript.ARABIC),
            BilingualLineSelector.select(LineReading("1:51", .9f, OcrScript.ARABIC), LineReading("151", .97f, OcrScript.LATIN)))
        // Different digits are not a dropped separator; confidence still decides.
        assertEquals(arabic, BilingualLineSelector.select(arabic, LineReading("2.1", .85f, OcrScript.LATIN)))
    }

    @Test fun aBatchIsRightPaddedToTheTrainingWidth() {
        val narrow = OcrImagePreprocessor.Tensor(FloatArray(3 * 2 * 4) { it + 1f }, width = 4, height = 2)
        val wide = OcrImagePreprocessor.Tensor(FloatArray(3 * 2 * 6) { 100f + it }, width = 6, height = 2)
        val batch = OcrImagePreprocessor.stack(listOf(narrow, wide), minWidth = 5)
        assertEquals(6, batch.width)
        // First sample, channel 0, row 1: its 4 values, then zero padding.
        val plane = 6 * 2
        assertEquals(listOf(5f, 6f, 7f, 8f, 0f, 0f), batch.data.copyOfRange(6, 12).toList())
        // Second sample, channel 2, row 0.
        assertEquals(100f + 2 * 12, batch.data[3 * plane + 2 * plane])
        assertEquals(320, OcrImagePreprocessor.stack(listOf(narrow)).width)
    }
}
