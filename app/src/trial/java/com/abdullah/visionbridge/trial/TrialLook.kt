package com.abdullah.visionbridge.data.gemini

import com.abdullah.visionbridge.data.paddleocr.TextBox

/** What the cloud lane would make of the places a detector found. */
object TrialLook {
    fun at(boxes: List<TextBox>, width: Int, height: Int): List<String> =
        TextZoom.parts(boxes, width, height).map { "${it.left},${it.top},${it.right},${it.bottom}" } + TextZoom.cutSides(boxes, width, height).map { it.name }
}
