package com.aksonocr.scan.domain

/**
 * Result of a single scan (one camera frame or one still image).
 */
data class OcrResult(
    val mode: ScanMode,
    val text: String,
    val lines: List<RecognizedLine>,
    val averageConfidence: Float,
    val lowConfidence: Boolean,
    val durationMs: Long,
) {
    val isEmpty: Boolean get() = lines.none { it.text.isNotBlank() }

    companion object {
        fun empty(mode: ScanMode): OcrResult = OcrResult(
            mode = mode,
            text = "",
            lines = emptyList(),
            averageConfidence = 0f,
            lowConfidence = true,
            durationMs = 0L,
        )
    }
}
