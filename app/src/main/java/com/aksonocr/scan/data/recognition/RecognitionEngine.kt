package com.aksonocr.scan.data.recognition

import android.graphics.Bitmap
import java.io.Closeable

/**
 * Reads Thai text from a single cropped line image.
 *
 * The only implementation is [AksonRecognitionEngine] (ONNX Runtime + `rec.onnx`).
 */
interface RecognitionEngine : Closeable {

    /** Human readable model summary, logged once at start-up. */
    val info: String

    /**
     * @param bitmap tightly cropped, upright text line.
     * @param upsideDownCheck also read the 180° rotated crop and keep the more confident
     *   result. Useful for stills, too expensive for every realtime frame.
     */
    fun recognize(bitmap: Bitmap, upsideDownCheck: Boolean = false): LineRecognition
}

/** The recognizer's answer for one line. */
data class LineRecognition(
    val text: String,
    val confidence: Float,
    val geometricConfidence: Float,
    val upsideDown: Boolean = false,
)
