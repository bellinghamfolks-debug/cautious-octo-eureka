package com.abdullah.visionbridge.capture.vision

/** Identify portrait camera UI by a filled shutter circle outside the video rectangle.
 * A portrait phone screen or an eSight viewport alone never activates this crop. */
internal object PhoneCameraControls {
    fun textBounds(plane: ImagePlane, bounds: Viewport.Rect): Viewport.Rect? {
        if (plane.height <= plane.width || bounds.right - bounds.left < .92f ||
            bounds.bottom !in 0.62f..0.83f || bounds.bottom - bounds.top < .42f) return null
        val cx = (plane.width - 1) / 2.0
        val start = (bounds.bottom * plane.height + plane.width * .19).toInt()
        val end = (bounds.bottom * plane.height + plane.width * .35).toInt()
        // Sample inside the filled disk, away from the dark ring separating it from the rim.
        val core = plane.width * .04
        val outside = plane.width * .105
        for (cy in start..end) {
            if (cy + outside >= plane.height || cy - outside <= bounds.bottom * plane.height) continue
            fun sample(dx: Double, dy: Double) = plane.sampleLuma(cx + dx, cy + dy)
            if (sample(0.0, 0.0) < 218 || sample(core, core) < 218 ||
                sample(-core, core) < 218 || sample(core, -core) < 218 ||
                sample(-core, -core) < 218) continue
            if (sample(outside, 0.0) > 35 || sample(-outside, 0.0) > 35 ||
                sample(0.0, outside) > 35 || sample(0.0, -outside) > 35) continue
            // The preview includes a zoom strip just above its bottom boundary.
            val strip = plane.width * .13f / plane.height
            return bounds.copy(bottom = bounds.bottom - strip)
        }
        return null
    }
}
