package com.abdullah.visionbridge.data.gemini

import android.graphics.Bitmap
import android.os.SystemClock
import com.abdullah.visionbridge.domain.model.AnalysisMode
import com.abdullah.visionbridge.domain.model.AppSettings
import com.abdullah.visionbridge.domain.model.SceneDescriptionStyle
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/**
 * Fast encoder dedicated to Gemini Live.
 *
 * One resize plus one JPEG encode only. Dense labels need more pixels than a general scene, so the
 * stable text profile keeps enough detail for small Arabic/English print while scene frames remain
 * compact for latency. Backpressure in the Live turn lane prevents higher text detail from creating
 * a request storm.
 */
class LiveFrameEncoder {
    data class EncodedFrame(
        val bytes: ByteArray,
        val mimeType: String,
        val width: Int,
        val height: Int,
        val quality: Int,
        val scaleMs: Double,
        val compressionMs: Double,
        val copyMs: Double,
        val hashMs: Double,
        val totalMs: Double,
        val imageHash: String,
    )

    fun encode(source: Bitmap, settings: AppSettings): EncodedFrame {
        val targetEdge = when (settings.mode) {
            // The glasses crop (about 1220 x 1461) goes at its own size: the cloud reader is the
            // reader now, and every pixel of small print is worth its upload.
            AnalysisMode.TEXT_READING -> TEXT_EDGE
            AnalysisMode.SCENE_DESCRIPTION -> if (
                settings.sceneDescriptionStyle == SceneDescriptionStyle.BRIEF
            ) {
                SCENE_BRIEF_EDGE
            } else {
                SCENE_COMPREHENSIVE_EDGE
            }
        }
        val quality = when (settings.mode) {
            AnalysisMode.TEXT_READING -> TEXT_QUALITY
            AnalysisMode.SCENE_DESCRIPTION -> SCENE_QUALITY
        }

        return encode(source, targetEdge, quality)
    }

    fun encode(source: Bitmap, targetEdge: Int, quality: Int): EncodedFrame {
        val encodeStarted = SystemClock.elapsedRealtimeNanos()
        val scaleStarted = SystemClock.elapsedRealtimeNanos()
        val scaled = scaleToLongEdge(source, targetEdge)
        val scaleMs = elapsedMs(scaleStarted)
        return try {
            val compressionStarted = SystemClock.elapsedRealtimeNanos()
            val out = ByteArrayOutputStream(256 * 1024)
            check(scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)) { "JPEG encoding failed" }
            val compressionMs = elapsedMs(compressionStarted)
            val copyStarted = SystemClock.elapsedRealtimeNanos()
            val bytes = out.toByteArray()
            val copyMs = elapsedMs(copyStarted)
            val hashStarted = SystemClock.elapsedRealtimeNanos()
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            val hashMs = elapsedMs(hashStarted)
            EncodedFrame(
                bytes = bytes,
                mimeType = "image/jpeg",
                width = scaled.width,
                height = scaled.height,
                quality = quality,
                scaleMs = scaleMs,
                compressionMs = compressionMs,
                copyMs = copyMs,
                hashMs = hashMs,
                totalMs = elapsedMs(encodeStarted),
                imageHash = hash,
            )
        } finally {
            if (scaled !== source) scaled.recycle()
        }
    }

    private fun scaleToLongEdge(source: Bitmap, targetEdge: Int): Bitmap {
        val current = maxOf(source.width, source.height).coerceAtLeast(1)
        if (current <= targetEdge) return source
        val factor = targetEdge.toDouble() / current
        return Bitmap.createScaledBitmap(
            source,
            (source.width * factor).toInt().coerceAtLeast(1),
            (source.height * factor).toInt().coerceAtLeast(1),
            true,
        )
    }

    private fun elapsedMs(started: Long): Double =
        (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000.0

    private companion object {
        const val TEXT_EDGE = 1800
        // The glasses window is about 1930 x 915 on the Xiaomi 14T. At 760 it reached the model as
        // 760 x 360 in the build-87 bundle: a room described from a thumbnail. Gemini reads an
        // image at a fixed token cost per tile, so the extra pixels cost upload bytes, not tokens.
        const val SCENE_BRIEF_EDGE = 1024
        const val SCENE_COMPREHENSIVE_EDGE = 1280
        /**
         * Lowered from 96 in build 61 (now 92 for reading, which the cloud does itself).
         *
         * Gemini resamples every tile to 768 px regardless of what it is sent, so the last few
         * points of JPEG quality buy no legibility at all — while the bytes are paid for on a
         * mobile uplink before the model has seen anything. The field measured 1.8-2.1 s to first
         * audio on a model whose thinking level cannot be lowered, which leaves upload size as the
         * one remaining lever on that delay.
         */
        const val TEXT_QUALITY = 92
        const val SCENE_QUALITY = 80
    }
}
