package com.abdullah.visionbridge.capture

import com.abdullah.visionbridge.capture.vision.EsightShareLayout
import com.abdullah.visionbridge.capture.vision.FramePyramid
import com.abdullah.visionbridge.capture.vision.ImagePlane
import com.abdullah.visionbridge.capture.vision.TrackedFrame
import org.junit.Assert.*
import org.junit.Test

class GlassesFocusTest {
    @Test fun aGlintCanPassButAnUnsettledPanRetiresSpeechOnlyOnce() {
        val focus = FocusDeparture()
        assertFalse(focus.observe("awaiting_target_consensus", 1000))
        assertFalse(focus.observe("tracked_through_motion", 1220))
        assertFalse(focus.searching)
        assertFalse(focus.observe("awaiting_target_consensus", 1500))
        assertTrue(focus.observe("awaiting_target_consensus", 2200))
        assertFalse(focus.observe("awaiting_target_consensus", 2600))
        assertFalse(focus.observe("new_target_confirmed", 2900))
        assertFalse(focus.searching)
    }

    @Test fun ambientColourAndDarknessDoNotMoveTheCameraBoundary() {
        for (subject in listOf(0xff000000.toInt(), 0xffefefff.toInt())) {
            val w=678; val h=305
            val pixels = IntArray(w*h) { i ->
                val x=i%w*2; val y=i/w*2
                when {
                    (x in 1143..1247 && y in 147..185) || (x in 1230..1285 && y in 270..430) ||
                    (x in 1142..1244 && y in 522..556) || (x in 1104..1153 && y in 270..290) -> 0xffffff44.toInt()
                    x in 69..1033 && y in 76..533 -> subject
                    else -> 0xff000000.toInt()
                }
            }
            val layout = requireNotNull(EsightShareLayout.detect(ImagePlane.fromArgb(w,h,pixels), w,h))
            assertEquals(69f, layout.camera.left*1356, .01f)
            assertEquals(1034f, layout.camera.right*1356, .01f)
            assertEquals(76f, layout.camera.top*610, .01f)
            assertEquals(534f, layout.camera.bottom*610, .01f)
            assertFalse(layout.closeVisible)
        }
    }

    @Test fun anOrdinaryPhoneScreenIsNotAcceptedAsGlassesEvenAtTheExactAspectRatio() {
        val w=160; val h=72
        val p=ImagePlane.fromArgb(w,h,IntArray(w*h) { (it*419693) or 0xff000000.toInt() })
        assertNull(EsightShareLayout.detect(p,1356,610))
    }

    @Test fun gradualSubjectReplacementGetsNewVisitsIncludingTheReturn() {
        val tracker = VisualTargetTracker(.28, 24.0, 2, 0)
        fun frame(chroma: Float): TrackedFrame {
            val plane=ImagePlane(64,64, FloatArray(4096) { 90f }, FloatArray(4096) { chroma }, FloatArray(4096) { chroma })
            return TrackedFrame(FramePyramid.of(plane,2))
        }
        val a = tracker.evaluate(frame(70f)).trackId
        for (i in 1..21) tracker.evaluate(frame(70f + i*3))
        repeat(6) { tracker.evaluate(frame(133f)) }
        val b = tracker.currentTrackId()
        assertTrue("a slow sweep must eventually leave A", b > a)
        for (i in 20 downTo 0) tracker.evaluate(frame(70f + i*3))
        repeat(6) { tracker.evaluate(frame(70f)) }
        assertTrue("returning to A must rearm its reading",tracker.currentTrackId() > b)
        val returned = tracker.currentTrackId()
        repeat(12) { tracker.evaluate(frame(70f)) }
        assertEquals(returned, tracker.currentTrackId())
    }
}

