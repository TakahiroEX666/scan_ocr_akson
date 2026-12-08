package com.aksonocr.scan.pipeline

import kotlinx.serialization.Serializable
import java.util.Locale

/**
 * What a confidence advisor is allowed to see.
 *
 * Text only — never the image, never the QR payload, never a file path. That keeps the future
 * AI Agent API module cheap to reason about (and to declare in a privacy policy): it receives the
 * reading, not the document.
 */
@Serializable
data class AdviceRequest(
    val docType: DocType,
    val lines: List<String>,
    val records: List<RecordDraft>,
    val reasons: List<ReasonCode>,
)

/** The only two answers an advisor may give about a record that is about to be imported. */
@Serializable
enum class AdviceVerdict {
    /** No objection: leave the pipeline's decision alone. */
    CONFIRM,

    /** Hold it back for a human. */
    REVIEW,
}

/** An advisor's answer. It never carries field values, only a verdict and a reason. */
@Serializable
data class Advice(
    val verdict: AdviceVerdict,
    val confidence: Float = 0f,
    val note: String = "",
)

/**
 * A pluggable second opinion (the future AI Agent API module plugs in here).
 *
 * Deliberately **downgrade-only**: an advisor can hold an auto-import back, never promote a draft
 * to an auto-import and never invent a value. A filter that can add information is a new source of
 * errors, not a filter — the safety invariant of this project stays with [SafetyGate].
 */
interface ConfidenceAdvisor {
    suspend fun advise(request: AdviceRequest): Advice?
}

/** The default: no advisor, so the pipeline behaves exactly as the gate decided. */
object NoopAdvisor : ConfidenceAdvisor {
    override suspend fun advise(request: AdviceRequest): Advice? = null
}

/**
 * Applies an advisor's verdict to a finished run.
 *
 * A [AdviceVerdict.REVIEW] turns every [Decision.AUTO_OK] into [Decision.DRAFT] and records why.
 * Nothing else changes: amounts, dates and the record count stay exactly as read.
 */
fun RunRecord.withAdvice(advice: Advice?): RunRecord {
    if (advice == null || advice.verdict == AdviceVerdict.CONFIRM) return this

    val downgraded = records.map { decided ->
        if (decided.decision == Decision.AUTO_OK) {
            decided.copy(
                decision = Decision.DRAFT,
                reasons = (decided.reasons + ReasonCode.NEEDS_REVIEW).distinct(),
            )
        } else {
            decided
        }
    }
    val confidence = String.format(Locale.US, "%.2f", advice.confidence)
    val detail = if (advice.note.isBlank()) "" else " (${advice.note})"
    return copy(
        records = downgraded,
        notes = notes + "advisor: ${advice.verdict.name.lowercase(Locale.US)} p=$confidence$detail",
    )
}
