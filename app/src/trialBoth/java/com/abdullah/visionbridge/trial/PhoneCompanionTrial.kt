package com.abdullah.visionbridge.data.phone

import android.graphics.Bitmap
import android.os.SystemClock

/** Asks the phone's companion one recorded question about one picture, as its microphone would hear it. */
object PhoneCompanionTrial {
    private class Recorded : Ear {
        var heard: ((ByteArray) -> Unit)? = null
        override fun open(heard: (ByteArray) -> Unit): Boolean { this.heard = heard; return true }
        override fun close() { heard = null }
    }

    fun ask(reader: SmallReader, model: SeeingModel, voice: PhoneVoice, view: Bitmap, question: ByteArray, seconds: Int = 28, status: (String) -> Unit) {
        val ear = Recorded()
        val companion = PhoneCompanion(reader, model, voice, null, status, ear = ear)
        companion.start()
        while (ear.heard == null) Thread.sleep(20)
        companion.frame(view, SystemClock.elapsedRealtime())
        val quiet = java.util.Random(1)
        fun silence() = ByteArray(1_280) { i -> if (i % 2 == 0) quiet.nextInt(20).toByte() else 0 }
        repeat(12) { ear.heard?.invoke(silence()); Thread.sleep(40) }
        for (i in question.indices step 1_280) { ear.heard?.invoke(question.copyOfRange(i, minOf(i + 1_280, question.size)).copyOf(1_280)); Thread.sleep(40) }
        repeat(seconds * 25) { ear.heard?.invoke(silence()); Thread.sleep(40) }
        companion.close()
    }
}
