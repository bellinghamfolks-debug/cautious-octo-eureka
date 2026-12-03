package com.abdullah.visionbridge.capture

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.abdullah.visionbridge.capture.vision.EsightShareLayout
import kotlin.math.roundToInt

/** Copies only the camera viewport. The small controls which overlap the camera are occlusions. */
internal object GlassesFrame {
    fun crop(source: Bitmap, layout: EsightShareLayout): Bitmap {
        val bounds = layout.camera
        val left = (bounds.left * source.width).roundToInt()
        val top = (bounds.top * source.height).roundToInt()
        val width = (bounds.right * source.width).roundToInt() - left
        val height = (bounds.bottom * source.height).roundToInt() - top
        val view = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(view)
        val from = android.graphics.Rect(left, top, left + width, top + height)
        canvas.drawBitmap(source, from, android.graphics.Rect(0, 0, width, height), null)
        fun x(n: Int) = layout.x(n) * source.width - left
        fun y(n: Int) = layout.y(n) * source.height - top
        val mask = Paint().apply { color = Color.BLACK }
        if (layout.closeVisible) canvas.drawOval(x(102), y(25), x(179), y(102), mask)
        if (layout.closeFocused) {
            // TalkBack's hollow green focus ring overlays only these thin strips.
            canvas.drawRect(x(136), y(72), x(148), y(105), mask)
            canvas.drawRect(x(271), y(72), x(283), y(105), mask)
            canvas.drawRect(x(136), y(93), x(283), y(105), mask)
        }
        if (layout.railFocused) canvas.drawRect(x(67), y(124), x(81), y(199), mask)
        return view
    }
}

