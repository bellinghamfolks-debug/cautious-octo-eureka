package com.abdullah.visionbridge.capture.vision

/**
 * Recognises a mirror that was resized after a rotation while the system went on drawing for the
 * old size.
 *
 * The picture is then the right one at the wrong place: shrunk to fit the previous orientation,
 * centred in it, and cut by the edge of the new one, with black everywhere else. In the build-98
 * field test that lasted 72 seconds, and the glasses' view was looked for in a black screen.
 */
object DisplacedCapture {
    /** Where the stale picture would be, as fractions of the frame, for a frame of this size. */
    fun expected(width: Int, height: Int): Viewport.Rect? {
        if (width <= 0 || height <= 0 || width == height) return null
        val oldWidth = height.toFloat()
        val oldHeight = width.toFloat()
        val scale = minOf(oldWidth / width, oldHeight / height)
        val left = (oldWidth - width * scale) / 2
        val top = (oldHeight - height * scale) / 2
        val right = minOf(left + width * scale, width.toFloat())
        val bottom = minOf(top + height * scale, height.toFloat())
        if (right <= left || bottom <= top) return null
        return Viewport.Rect(left / width, top / height, right / width, bottom / height)
    }

    fun detect(plane: ImagePlane, width: Int, height: Int): Boolean {
        val rect = expected(width, height) ?: return false
        var outside = 0; var outsideLit = 0; var inside = 0; var insideLit = 0
        for (y in 0 until plane.height) for (x in 0 until plane.width) {
            val fx = (x + .5f) / plane.width
            val fy = (y + .5f) / plane.height
            val lit = plane.luma(x, y) > DARK
            // The edge itself is blended by the downscale and belongs to neither side.
            val near = fx > rect.left - EDGE && fx < rect.right + EDGE && fy > rect.top - EDGE && fy < rect.bottom + EDGE
            val within = fx > rect.left + EDGE && fx < rect.right - EDGE && fy > rect.top + EDGE && fy < rect.bottom - EDGE
            if (within) { inside++; if (lit) insideLit++ }
            else if (!near) { outside++; if (lit) outsideLit++ }
        }
        return inside > 0 && outside > 0 && insideLit >= inside * .12 && outsideLit <= outside * .004
    }

    private const val DARK = 18
    private const val EDGE = .012f
}
