package com.abdullah.visionbridge.data.paddleocr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.abs

class LiveLabelGeometryTest {
    @Test fun anAngledWordHasItsOwnBaseline() {
        val map = FloatArray(80 * 60) { i ->
            val x = i % 80
            val y = i / 80
            if (x in 10..60 && abs(y - (.4 * x + 12)) < 3) .92f else 0f
        }
        assertNull(DbPostProcessor.extract(map, 80, 60, 1f, 1f, 80, 60).boxes.single().baseline)
        val line = DbPostProcessor.extractOriented(map, 80, 60, 1f, 1f, 80, 60).boxes.single().baseline
        assertNotNull(line)
        checkNotNull(line)
        assertEquals(.4f, (line.y1 - line.y0) / (line.x1 - line.x0), .03f)
    }

    @Test fun distantColumnsRemainIndependentlyReadable() {
        val name = TextBox(10, 15, 100, 30, .9f)
        val otherColumn = TextBox(210, 15, 230, 30, .8f)
        assertEquals(listOf(listOf(name), listOf(otherColumn)),
            TextLineOrdering.separateColumns(listOf(otherColumn, name)))
    }
}
