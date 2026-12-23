package com.aksonocr.scan.bridge

import android.content.Intent
import android.os.Bundle
import com.aksonocr.scan.pipeline.RunRecord
import java.util.Locale

/**
 * The public contract for driving the OCR from another app (Tasker, adb shell, …).
 *
 * Three ways in, one way out:
 * * `com.aksonocr.scan.OCR_IMAGE` with `path` (a file) or `uri` (any readable URI)
 * * `ACTION_SEND` with an image stream (the Share sheet)
 * * the result goes back as a plain broadcast, deliberately **not** addressed to one package so
 *   Tasker, another app or an adb listener can all receive it.
 *
 * No token: the owner asked for it to be reachable from `adb shell` too, and it is a personal
 * app. Everything is local — there is no network permission in the manifest.
 */
object BridgeContract {

    const val ACTION_OCR = "com.aksonocr.scan.OCR_IMAGE"
    const val ACTION_RESULT = "com.aksonocr.scan.OCR_RESULT"

    // ---- input extras
    const val EXTRA_PATH = "path"
    const val EXTRA_URI = "uri"

    // ---- result extras
    const val EXTRA_OK = "ok"
    const val EXTRA_ERROR = "error"
    const val EXTRA_DECISION = "decision"
    const val EXTRA_AMOUNT_SATANG = "amount_satang"
    const val EXTRA_AMOUNT_TEXT = "amount_text"
    const val EXTRA_DATE = "date_iso"
    const val EXTRA_KIND = "kind"
    const val EXTRA_PAYEE = "payee"
    const val EXTRA_SENDER = "sender"
    const val EXTRA_REF = "ref"
    const val EXTRA_CHANNEL = "channel"
    const val EXTRA_DOC_TYPE = "doc_type"
    const val EXTRA_REASONS = "reasons"
    const val EXTRA_JSON = "json"
    const val EXTRA_IMAGE = "image"

    /** Everything a caller needs, flattened from the first [RunRecord] record. */
    data class Result(
        val ok: Boolean,
        val error: String? = null,
        val decision: String? = null,
        val amountSatang: Long? = null,
        val amountText: String? = null,
        val dateIso: String? = null,
        val kind: String? = null,
        val payee: String? = null,
        val sender: String? = null,
        val ref: String? = null,
        val channel: String? = null,
        val docType: String? = null,
        val reasons: List<String> = emptyList(),
        val json: String? = null,
        val image: String? = null,
    )

    /** Satang as the printed baht text (`6500` → `"65.00"`). Pure, so it is unit-tested. */
    fun formatAmount(satang: Long?): String? {
        if (satang == null) return null
        return String.format(Locale.US, "%.2f", satang / 100.0)
    }

    /** The broadcast payload for a finished run. */
    fun fromRun(run: RunRecord, json: String, image: String?): Result {
        val decided = run.records.firstOrNull()
        val record = decided?.record
        val satang = record?.amount?.takeIf { !it.isEmpty }?.satang
        return Result(
            ok = decided != null,
            error = if (decided == null) "pipeline produced no record" else null,
            decision = decided?.decision?.name,
            amountSatang = satang,
            amountText = formatAmount(satang),
            dateIso = record?.dateIso?.value,
            kind = record?.kind?.name,
            payee = record?.payee?.value,
            sender = record?.sender?.value,
            ref = record?.ref?.value,
            channel = record?.channel?.value,
            docType = run.docType.name,
            reasons = decided?.reasons?.map { it.name } ?: emptyList(),
            json = json,
            image = image,
        )
    }

    /** The broadcast payload for a failure (no image, unreadable file, pipeline error). */
    fun failure(message: String, image: String?): Result = Result(ok = false, error = message, image = image)

    fun toBundle(result: Result): Bundle = Bundle().apply {
        putBoolean(EXTRA_OK, result.ok)
        putString(EXTRA_ERROR, result.error)
        putString(EXTRA_DECISION, result.decision)
        result.amountSatang?.let { putLong(EXTRA_AMOUNT_SATANG, it) }
        putString(EXTRA_AMOUNT_TEXT, result.amountText)
        putString(EXTRA_DATE, result.dateIso)
        putString(EXTRA_KIND, result.kind)
        putString(EXTRA_PAYEE, result.payee)
        putString(EXTRA_SENDER, result.sender)
        putString(EXTRA_REF, result.ref)
        putString(EXTRA_CHANNEL, result.channel)
        putString(EXTRA_DOC_TYPE, result.docType)
        putStringArrayList(EXTRA_REASONS, ArrayList(result.reasons))
        putString(EXTRA_JSON, result.json)
        putString(EXTRA_IMAGE, result.image)
    }

    /** The broadcast intent to send. No package, so any registered receiver gets it. */
    fun resultIntent(result: Result): Intent =
        Intent(ACTION_RESULT).apply {
            putExtras(toBundle(result))
        }
}
