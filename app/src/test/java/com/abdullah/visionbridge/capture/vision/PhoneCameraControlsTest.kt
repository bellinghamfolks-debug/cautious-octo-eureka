package com.abdullah.visionbridge.capture.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhoneCameraControlsTest {
    private val preview = Viewport.Rect(0f, .15f, 1f, .747f)

    @Test fun verifiedShutterRemovesZoomStripFromCameraInput() {
        val crop = PhoneCameraControls.textBounds(plane(shutter = true), preview)!!
        assertEquals(.6885f, crop.bottom, .001f)
        assertEquals(preview.top, crop.top, 0f)
    }

    @Test fun noCropForFullScreenOrMissingShutter() {
        assertNull(PhoneCameraControls.textBounds(plane(shutter = false), preview))
        assertNull(PhoneCameraControls.textBounds(plane(shutter = true), Viewport.Rect(0f, 0f, 1f, 1f)))
    }

    private fun plane(shutter: Boolean): ImagePlane {
        val w = 144
        val h = 320
        val luma = FloatArray(w * h) { i ->
            val dx = i % w - 71.5
            val dy = i / w - 278.0
            val radiusSquared = dx * dx + dy * dy
            if (shutter && (radiusSquared <= 10 * 10 ||
                    radiusSquared in (12.0 * 12.0)..(13.0 * 13.0))) 255f else 0f
        }
        return ImagePlane(w, h, luma, FloatArray(w * h), FloatArray(w * h))
    }
}
