package com.aksonocr.scan.ui

import com.aksonocr.scan.domain.ScanMode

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
    val autoCaptureArmed: Boolean = true,
)

/** Snapshot shown on the result screen; all fields are editable by the user. */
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
) {
    val needsReview: Boolean get() = issues.isNotEmpty() || lowConfidence
}

/** One-shot signals (navigation, auto capture, toasts). */
sealed interface UiEvent {
    /** A valid ID number was read on [OcrViewModel.AUTO_CAPTURE_FRAMES] consecutive frames. */
    data object AutoCapture : UiEvent

    /** A still image finished processing; the host should open the result screen. */
    data object OpenResult : UiEvent

    data class Message(val text: String) : UiEvent
}
