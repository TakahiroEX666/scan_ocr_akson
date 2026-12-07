package com.aksonocr.scan.ui

import com.aksonocr.scan.domain.ScanMode
import com.aksonocr.scan.pipeline.RunRecord

/**
 * Everything the camera screen renders. Held in a [kotlinx.coroutines.flow.StateFlow] in
 * [OcrViewModel] so a configuration change (rotation is locked, but process death is not)
 * never loses the last read text.
 */
data class CameraUiState(
    val mode: ScanMode = ScanMode.DOCUMENT,
    val statusText: String = "",
    /** Text read from the most recent processed frame (already Thai, from rec.onnx). */
    val liveText: String = "",
    /** Extra line under the live text, e.g. the parsed citizen id + checksum state. */
    val liveHint: String = "",
    val modelReady: Boolean = false,
    val modelDirectory: String = "",
    /** "bundled" or "imported": where the model bytes come from. */
    val modelSource: String = "",
)

/**
 * Snapshot shown on the result screen; all fields are editable by the user.
 *
 * @param run the full pipeline result (page artifact + records + decisions). Kept here so the
 *   result screen, the lab export and the training capture all read one object instead of
 *   re-parsing the text three different ways.
 */
data class ResultUiState(
    val mode: ScanMode = ScanMode.DOCUMENT,
    val rawText: String = "",
    val citizenId: String? = null,
    val prefix: String? = null,
    val fullName: String? = null,
    val birthDate: String? = null,
    val birthDateIso: String? = null,
    val address: String? = null,
    val checksumValid: Boolean = false,
    val issues: List<String> = emptyList(),
    val averageConfidence: Float = 0f,
    val lowConfidence: Boolean = false,
    val durationMs: Long = 0L,
    val lineCount: Int = 0,
    val confirmed: Boolean = false,
    val run: RunRecord? = null,
) {
    val needsReview: Boolean
        get() = issues.isNotEmpty() || lowConfidence ||
            run?.records?.any { it.decision == com.aksonocr.scan.pipeline.Decision.DRAFT } == true

    /**
     * One-line money summary for the result screen, e.g.
     * `SLIP · 1,250.00 · spending · 2026-01-14 · DRAFT (amount unconfirmed)`.
     */
    val moneySummary: String
        get() {
            val currentRun = run ?: return ""
            val decided = currentRun.records.firstOrNull() ?: return ""
            val record = decided.record
            val parts = ArrayList<String>()
            parts += currentRun.docType.name
            record.amount.format()?.let { parts += it }
            if (record.kind != com.aksonocr.scan.pipeline.RecordKind.UNKNOWN) parts += record.kind.name
            record.dateIso.value?.let { parts += it }
            parts += decided.decision.name
            if (decided.reasons.isNotEmpty()) {
                parts += decided.reasons.take(3).joinToString(",")
            }
            return parts.joinToString(" · ")
        }
}

/** One-shot signals (navigation, auto capture, toasts). */
sealed interface UiEvent {
    /** A valid ID number was read on [OcrViewModel.AUTO_CAPTURE_FRAMES] consecutive frames. */
    data object AutoCapture : UiEvent

    /** A still image finished processing; the host should open the result screen. */
    data object OpenResult : UiEvent

    data class Message(val text: String) : UiEvent
}
