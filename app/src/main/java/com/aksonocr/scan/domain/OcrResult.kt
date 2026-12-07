package com.aksonocr.scan.domain

import com.aksonocr.scan.pipeline.PageArtifact
import com.aksonocr.scan.pipeline.RunRecord

/**
 * Result of a single scan (one camera frame or one still image).
 *
 * @param artifact every line with its geometry and confidence: the contract later stages read.
 *   Null only for a scan that failed before producing any line.
 * @param run the finance interpretation of [artifact] (doc type, records, decision, reasons).
 *   Null when the pipeline could not run.
 * @param qrRaw the raw QR payload found in the image, if any.
 */
data class OcrResult(
    val mode: ScanMode,
    val text: String,
    val lines: List<RecognizedLine>,
    val averageConfidence: Float,
    val lowConfidence: Boolean,
    val durationMs: Long,
    val artifact: PageArtifact? = null,
    val run: RunRecord? = null,
    val qrRaw: String? = null,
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
