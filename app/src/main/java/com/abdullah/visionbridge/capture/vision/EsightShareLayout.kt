package com.abdullah.visionbridge.capture.vision

import kotlin.math.min

/** Maps the eSight chrome, independent of brightness or text in the actual camera feed. */
class EsightShareLayout private constructor(
    private val bounds: Viewport.Rect,
    val closeVisible: Boolean,
    val closeFocused: Boolean,
    val railFocused: Boolean,
) {
    fun x(ref: Int) = bounds.left + bounds.width * (ref / 1356f)
    fun y(ref: Int) = bounds.top + bounds.height * (ref / 610f)
    val camera = Viewport.Rect(x(69), y(76), x(1034), y(534))

    companion object {
        private val full = Viewport.Rect(0f, 0f, 1f, 1f)

        fun detect(plane: ImagePlane, width: Int, height: Int): EsightShareLayout? {
            val scale = min(width / 1356f, height / 610f)
            val w = 1356 * scale / width
            val h = 610 * scale / height
            val fitted = Viewport.Rect((1-w)/2, (1-h)/2, (1+w)/2, (1+h)/2)
            // Older projections keep the landscape app letterboxed inside a portrait surface.
            val candidates = if (width > height) listOf(full, fitted) else listOf(fitted)
            for (bounds in candidates) {
                fun index(x: Int, y: Int): Int {
                    val col = ((bounds.left + bounds.width*x/1356f)*plane.width).toInt().coerceIn(0, plane.width-1)
                    val row = ((bounds.top + bounds.height*y/610f)*plane.height).toInt().coerceIn(0, plane.height-1)
                    return row * plane.width + col
                }
                fun yellow(x: Int, y: Int): Boolean {
                    val i = index(x,y)
                    return plane.luma[i] > 145 && plane.chromaBlue[i] < 82
                }
                // Off-centre samples avoid the black icons printed inside the yellow buttons.
                val controls = listOf(1164 to 168, 1259 to 326, 1166 to 541, 1120 to 278, 1120 to 406)
                if (controls.count { (x,y) -> yellow(x,y) } < 3) continue
                if (listOf(662 to 28, 674 to 577, 1060 to 332).count { (x,y) -> plane.luma[index(x,y)] < 38 } < 2) continue
                if (height > width && !letterboxed(plane, bounds)) continue
                fun green(x: Int, y: Int): Boolean {
                    val i = index(x,y)
                    return plane.chromaRed[i] < 108 && plane.chromaBlue[i] < 111 && plane.luma[i] > 55
                }
                val red = plane.chromaRed[index(130,51)] > 158 || plane.chromaRed[index(153,65)] > 158
                return EsightShareLayout(bounds, red, green(215,27) || green(217,99),
                    green(54,130) || green(74,163) || green(55,192))
            }
            return null
        }

        /**
         * A landscape app shown in an upright frame has nothing but black above and below it. The
         * eSight app's own home screen does not: its large yellow cards fell on three of the five
         * control positions, and the menu was sent to the cloud as the glasses' view.
         */
        private fun letterboxed(plane: ImagePlane, bounds: Viewport.Rect): Boolean {
            var lit = 0
            var all = 0
            for (y in 0 until plane.height) {
                val row = (y + .5f) / plane.height
                if (row > bounds.top - .02f && row < bounds.bottom + .02f) continue
                for (x in 0 until plane.width) { all++; if (plane.luma(x, y) > 40) lit++ }
            }
            return all == 0 || lit <= all * .03
        }
    }
}
