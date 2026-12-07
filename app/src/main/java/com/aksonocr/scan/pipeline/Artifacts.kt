package com.aksonocr.scan.pipeline

import com.aksonocr.scan.domain.LineBox
import kotlinx.serialization.Serializable

/**
 * The stages that produce a [PageArtifact] are versioned so a stored result can always be
 * traced back to the code that made it. Bump [PIPELINE_VERSION] whenever the parsing or the
 * decision rules change in a way that would change the output for the same image.
 */
const val PIPELINE_VERSION: String = "finance-1"

/** Identifier of the Thai recognizer, stored per line so mixed engines stay debuggable. */
const val ENGINE_AKSON_THAI: String = "akson-thai"

/** A rectangle in upright-image pixel coordinates (serializable twin of [LineBox]). */
@Serializable
data class BoxArtifact(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top

    fun toLineBox(): LineBox = LineBox(left, top, right, bottom)

    companion object {
        fun from(box: LineBox): BoxArtifact =
            BoxArtifact(box.left, box.top, box.right, box.bottom)
    }
}

/**
 * One recognized line.
 *
 * @param text exactly what the recognizer returned (never rewritten in place, so the raw
 *   reading survives for debugging and for training data).
 * @param normalized the same line after [ThaiText.normalize]: Thai digits folded to ASCII,
 *   zero-width characters removed, whitespace collapsed. Field extraction reads this.
 * @param confidence mean per-character probability from the CTC decoder.
 * @param geometricConfidence `exp(mean(log p))`: used to compare a 0 and a 180 degree reading.
 */
@Serializable
data class LineArtifact(
    val text: String,
    val box: BoxArtifact,
    val confidence: Float = 0f,
    val geometricConfidence: Float = 0f,
    val engineId: String = ENGINE_AKSON_THAI,
    val upsideDown: Boolean = false,
    val normalized: String = "",
)

/** What produced a page: model, detector, preprocessing and pipeline rules. */
@Serializable
data class EngineVersions(
    val recognizer: String = "",
    val detector: String = "",
    val preprocess: String = "",
    val pipeline: String = PIPELINE_VERSION,
)

/** A stage that failed without killing the whole scan. */
@Serializable
data class StageError(
    val stage: String,
    val message: String,
)

/**
 * Everything the OCR stages produced for one image, in a form that can be written to disk and
 * replayed later (`docs/LAB.md`). This is the contract every later stage reads: it carries the
 * geometry and the confidence that a plain `String` transcript throws away.
 */
@Serializable
data class PageArtifact(
    val lines: List<LineArtifact> = emptyList(),
    val imageWidth: Int = 0,
    val imageHeight: Int = 0,
    val upsideDown: Boolean = false,
    val qrRaw: String? = null,
    val timingsMs: Map<String, Long> = emptyMap(),
    val errors: List<StageError> = emptyList(),
    val versions: EngineVersions = EngineVersions(),
) {
    /** The plain `\n`-joined transcript (kept for the ID-card parser and for the UI). */
    val text: String
        get() = lines.map { it.text }.filter { it.isNotBlank() }.joinToString("\n")

    /** Normalized text of every line, skipping blanks. */
    val normalizedLines: List<String>
        get() = lines.map { if (it.normalized.isEmpty()) ThaiText.normalize(it.text) else it.normalized }
            .filter { it.isNotBlank() }

    /** Mean character confidence of the page, 0 when nothing was read. */
    val meanConfidence: Float
        get() = if (lines.isEmpty()) 0f else lines.map { it.confidence }.average().toFloat()

    /** Lowest line confidence, the signal that a single field may be misread. */
    val minConfidence: Float
        get() = if (lines.isEmpty()) 0f else lines.minOf { it.confidence }

    fun withNormalizedLines(): PageArtifact = copy(
        lines = lines.map { line ->
            if (line.normalized.isEmpty()) line.copy(normalized = ThaiText.normalize(line.text)) else line
        },
    )
}
