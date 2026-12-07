package com.aksonocr.scan.domain

/**
 * One text line as read by the ONNX recognizer.
 *
 * @param text Thai text produced by `rec.onnx` (never by ML Kit).
 * @param confidence mean per-character probability, 0..1.
 * @param box where the line came from, in upright-bitmap coordinates (debug/UI).
 * @param upsideDown true when the higher-confidence reading was the 180° rotated one.
 */
data class RecognizedLine(
    val text: String,
    val confidence: Float,
    val box: LineBox,
    val upsideDown: Boolean = false,
)
