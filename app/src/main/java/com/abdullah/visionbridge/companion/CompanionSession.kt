package com.abdullah.visionbridge.companion

import android.graphics.Bitmap

/** A conversation about what the camera shows, over the network or on the phone. */
interface CompanionSession {
    fun start()
    fun close()
    fun frame(bitmap: Bitmap, captured: Long)
    /** Closes or opens the microphone; true when it is closed now. */
    fun toggleMicrophone(): Boolean
    /** A frame came in which the camera's picture is covered. */
    fun obscuredView()
    /** No picture comes any more. */
    fun noImage()
    /** The user chose other models in settings. */
    fun modelsChanged()
}
