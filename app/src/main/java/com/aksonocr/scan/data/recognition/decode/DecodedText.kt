package com.aksonocr.scan.data.recognition.decode

/**
 * Output of a token decoder.
 *
 * @param confidence arithmetic mean of the per-character probabilities (what the UI shows).
 * @param geometricConfidence `exp(mean(log p))`; this penalises a single very low character and is
 *   what we compare when deciding whether a 180° rotated reading is better.
 */
data class DecodedText(
    val text: String,
    val confidence: Float,
    val geometricConfidence: Float,
    val characterCount: Int,
) {
    companion object {
        val EMPTY = DecodedText(text = "", confidence = 0f, geometricConfidence = 0f, characterCount = 0)
    }
}
