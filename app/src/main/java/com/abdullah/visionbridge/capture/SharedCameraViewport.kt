package com.abdullah.visionbridge.capture

import android.graphics.Bitmap
import com.abdullah.visionbridge.capture.vision.EsightShareLayout
import com.abdullah.visionbridge.capture.vision.PhoneCameraControls
import com.abdullah.visionbridge.capture.vision.Viewport
import com.abdullah.visionbridge.capture.vision.ViewportSessionResolver
import com.abdullah.visionbridge.domain.model.AppSettings
import com.abdullah.visionbridge.domain.model.ViewportMode

/** The three modes see the same area of the Android-approved surface. After eSight is
 * positively identified, another app can never be mistaken for its camera in this session. */
internal class SharedCameraViewport {
    private val resolver = ViewportSessionResolver()
    private var glassesSeen = false

    data class Region(val bounds: Viewport.Rect, val strategy: String, val glasses: EsightShareLayout? = null) {
        fun crop(source: Bitmap): Bitmap {
            glasses?.let { return GlassesFrame.crop(source, it) }
            val left = (bounds.left * source.width).toInt().coerceIn(0, source.width - 1)
            val top = (bounds.top * source.height).toInt().coerceIn(0, source.height - 1)
            val right = (bounds.right * source.width).toInt().coerceIn(left + 1, source.width)
            val bottom = (bounds.bottom * source.height).toInt().coerceIn(top + 1, source.height)
            return Bitmap.createBitmap(source, left, top, right - left, bottom - top)
        }
    }

    fun select(source: Bitmap, settings: AppSettings, excludePhoneControls: Boolean = false): Region? {
        val plane = BitmapFrames.aspectPlane(source, 320)
        val glasses = EsightShareLayout.detect(plane, source.width, source.height)
        if (glasses != null) {
            glassesSeen = true
            return Region(glasses.camera, "ESIGHT_CONTROL_LANDMARKS", glasses)
        }
        if (glassesSeen) return null
        val region = resolver.resolve(plane, source.width, source.height, settings.viewportMode, settings.mode)
        if (excludePhoneControls) {
            PhoneCameraControls.textBounds(plane, region.rect)?.let { return Region(it, "PHONE_CAMERA_CONTROLS_EXCLUDED") }
        }
        // An upright screen with no camera picture found on it and no camera app's controls is the
        // phone's own interface — the eSight app connecting, its menus, a home screen — not a view
        // of the world. In the build-87 bundle such a screen was sent and read aloud ("Connect to
        // Wi-Fi, Share your view"). The glasses' shared view is landscape and is never refused here.
        if (settings.viewportMode != ViewportMode.AUTO && region.strategy.contains("UNRESOLVED") &&
            source.height > source.width
        ) return null
        return Region(region.rect, region.strategy)
    }

    fun reset() { glassesSeen = false; resolver.reset() }
}
