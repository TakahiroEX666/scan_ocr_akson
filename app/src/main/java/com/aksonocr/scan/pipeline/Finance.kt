package com.aksonocr.scan.pipeline

import kotlinx.serialization.Serializable

/** What kind of money document the image turned out to be. */
@Serializable
enum class DocType {
    SLIP,
    RECEIPT,
    STATEMENT,
    ID_CARD,
    UNKNOWN,
}

/**
 * What the money did.
 *
 * [SELF_TRANSFER] is a move between the person's own wallets: it changes no total, so it must
 * never be imported as an expense (ADR-style rule carried over from the reviewed app).
 */
@Serializable
enum class RecordKind {
    SPENDING,
    INCOME,
    TRANSFER,
    SELF_TRANSFER,
    UNKNOWN,
}

/** Where a field value came from. Provenance is the difference between "read" and "guessed". */
@Serializable
enum class FieldSource {
    QR,
    THAI_OCR,
    MASKED_ANCHOR,
    PROFILE_RULE,
    RECEIPT_TOTAL,
    /** The image file's own date, used only when the slip's date cannot be read at all. */
    FILE_DATE,
    USER,
}

/** Why a record was held back (or why it was safe to accept). */
@Serializable
enum class ReasonCode {
    QR_PRESENT,
    QR_MISSING,
    QR_CRC_INVALID,
    QR_PROMPTPAY_REJECTED,
    QR_UNRECOGNISED,
    QR_NOT_SLIP,
    /** Investments, FX conversions and broker confirmations: money documents, not slips. */
    NON_SLIP_DOCUMENT,
    /** The QR's bank code is not in [Banks]; the slip still parses, it just cannot be named. */
    UNKNOWN_BANK_CODE,
    DOC_TYPE_UNKNOWN,
    AMOUNT_FOUND,
    AMOUNT_FROM_QR,
    AMOUNT_LABELED,
    /** The amount has a second source: a label plus a currency or decimals, or it is printed twice. */
    AMOUNT_CONFIRMED,
    /**
     * No second reading, but the number sits in the slip's amount slot: a line with a currency
     * and decimals, placed directly under the receiving account or directly above the fee
     * label, read with high confidence and uncontested by any other amount.
     */
    AMOUNT_STRUCTURAL,
    AMOUNT_UNCONFIRMED,
    AMOUNT_MISSING,
    AMOUNT_LOW_CONFIDENCE,
    DATE_FROM_QR,
    DATE_FROM_TEXT,
    DATE_FROM_FILE,
    DATE_MISSING,
    DATE_IN_FUTURE,
    PAYEE_FROM_QR,
    PAYEE_MISSING,
    PAYEE_LOW_CONFIDENCE,
    /**
     * The payee came from the strip sweep, not from a detector box. The text is real, but the
     * choice of *which* line is the party was geometric, so it is never auto-imported.
     */
    PAYEE_FROM_RECOVERY,
    /**
     * Two independent strip readings agreed on the payee text (`ENGINE_STRIP_CONFIRMED`). A second
     * opinion, like `AMOUNT_CONFIRMED`, so the record may auto-import.
     */
    PAYEE_CONFIRMED,
    /**
     * The slip printed no sender (payer) name at all.
     *
     * The sender is what lets the app check that the slip belongs to the person holding the phone,
     * so a slip without it is never auto-imported (`docs/STATUS.md`).
     */
    SENDER_MISSING,
    /** The slip's sender is none of the owner's own names — probably someone else's slip. */
    SENDER_NOT_OWNER,
    REF_MISSING,
    DIRECTION_CONFIRMED,
    /** The slip printed no wording, but the payee is a business: money went out. */
    DIRECTION_INFERRED,
    DIRECTION_GUESSED,
    SELF_TRANSFER_SUSPECTED,
    MERCHANT_QR,
    RECEIPT_TOTALS_MATCH,
    RECEIPT_TOTALS_MISMATCH,
    MULTIPLE_RECORDS,
    LOW_PAGE_CONFIDENCE,
    NO_TEXT,
    DETECTION_FAILED,
    NEEDS_REVIEW,
}

/** Where a value came from and how much it can be trusted. */
@Serializable
data class Provenance(
    val source: FieldSource,
    val confidence: Float,
    /** Index into [PageArtifact.lines], or -1 when the value did not come from a line. */
    val lineIndex: Int = -1,
)

/** A text field with its provenance. `value` is null when nothing was found. */
@Serializable
data class TextField(
    val value: String? = null,
    val provenance: Provenance? = null,
) {
    val isEmpty: Boolean get() = value.isNullOrBlank()

    companion object {
        val EMPTY = TextField()
    }
}

/** A money field in satang (1 baht = 100 satang). Integers only: never a Float for money. */
@Serializable
data class MoneyField(
    val satang: Long? = null,
    val provenance: Provenance? = null,
) {
    val isEmpty: Boolean get() = satang == null

    /** `1,234.50` for display; null stays null. */
    fun format(): String? = satang?.let { Money.format(it) }

    companion object {
        val EMPTY = MoneyField()
    }
}

/** A printed receipt line item. */
@Serializable
data class LineItem(
    val label: String,
    val satang: Long,
)

/**
 * One money record read from the image. A slip produces exactly one; a receipt produces one
 * (with line items); a bank-app screenshot can produce several.
 */
@Serializable
data class RecordDraft(
    val index: Int = 0,
    val kind: RecordKind = RecordKind.UNKNOWN,
    val amount: MoneyField = MoneyField.EMPTY,
    val fee: MoneyField = MoneyField.EMPTY,
    /**
     * True when the amount has a second, independent confirmation: it is printed twice, or it
     * carries a label plus a currency/decimal marker, or the receipt totals agree with it.
     * [SafetyGate] never auto-imports without this.
     */
    val amountConfirmed: Boolean = false,
    /**
     * True when the amount sits in the slip's amount slot with a currency and decimals, read
     * confidently. It is weaker than [amountConfirmed] but strong enough to import without
     * asking — [SafetyGate] still refuses when the line is shaky or another number competes.
     */
    val amountStructurallyAnchored: Boolean = false,

    /** True when the direction was inferred from a business payee, not from the slip's wording. */
    val directionInferred: Boolean = false,

    /** The dataset entity this record was matched to, when there was one. */
    val resolution: Resolution? = null,

    /** The one-line explanation shown in the ledger (`โอนให้พ่อ`, `จ่ายที่ 7-Eleven`). */
    val description: RecordDescription? = null,

    /**
     * Why the extractor believes what it believes, one short line per decision. It is stored with
     * the record so a failing slip from a bank we have never seen can be diagnosed from the lab
     * JSON alone — no second round trip.
     */
    val diagnostics: List<String> = emptyList(),
    val dateIso: TextField = TextField.EMPTY,
    val timeText: TextField = TextField.EMPTY,
    val payee: TextField = TextField.EMPTY,
    val sender: TextField = TextField.EMPTY,
    /**
     * The payment rail printed as the receiver (`LINE Pay`, `TrueMoney`), when there was one.
     *
     * Kept next to the payee because the merchant behind the rail is the real destination: a bill
     * slip pays `บริษัท วงใน มีเดีย จำกัด` **through** LINE Pay, and the ledger needs both.
     */
    val channel: TextField = TextField.EMPTY,
    val ref: TextField = TextField.EMPTY,
    val memo: TextField = TextField.EMPTY,
    val accountLast4: TextField = TextField.EMPTY,
    val subtotal: MoneyField = MoneyField.EMPTY,
    val vat: MoneyField = MoneyField.EMPTY,
    val discount: MoneyField = MoneyField.EMPTY,
    val lineItems: List<LineItem> = emptyList(),
    /** Lines that argued for the chosen [kind], kept so the UI can explain itself. */
    val directionEvidence: List<String> = emptyList(),
)

/** What the pipeline decided to do with a record. */
@Serializable
enum class Decision {
    /** Safe to write to the ledger without asking. */
    AUTO_OK,

    /** Needs the person to look at it before it becomes money. */
    DRAFT,

    /** Not a money document (or nothing readable): do not create a record at all. */
    REJECT,
}

/** A record plus its decision and the reasons for it. */
@Serializable
data class DecidedRecord(
    val record: RecordDraft,
    val decision: Decision = Decision.DRAFT,
    val reasons: List<ReasonCode> = emptyList(),
)

/** The result of one run: the input, every stage artifact, the records and the decisions. */
@Serializable
data class RunRecord(
    val inputHash: String = "",
    val docType: DocType = DocType.UNKNOWN,
    val page: PageArtifact = PageArtifact(),
    val qr: SlipQrPayload? = null,
    val profileId: String? = null,
    val records: List<DecidedRecord> = emptyList(),
    val reasons: List<ReasonCode> = emptyList(),
    val createdAtEpochMs: Long = 0L,
    val versions: EngineVersions = EngineVersions(),
    val notes: List<String> = emptyList(),
) {
    /** True when at least one record would reach the ledger without asking. */
    val hasAutoOk: Boolean get() = records.any { it.decision == Decision.AUTO_OK }

    /**
     * The one number a lab run gates on: a record that is auto-imported but whose amount (or
     * direction) is wrong costs real money, so it must stay at zero (`docs/LAB.md`).
     */
    val unsafeAutoOk: Boolean
        get() = records.any {
            it.decision == Decision.AUTO_OK && it.reasons.contains(ReasonCode.AMOUNT_UNCONFIRMED)
        }
}

/** Money helpers. Integer satang only: no rounding surprises. */
object Money {
    fun format(satang: Long): String {
        val negative = satang < 0
        val absolute = if (negative) -satang else satang
        val baht = absolute / 100
        val fraction = absolute % 100
        val grouped = baht.toString().reversed().chunked(3).joinToString(",").reversed()
        val body = "$grouped.${fraction.toString().padStart(2, '0')}"
        return if (negative) "-$body" else body
    }

    fun toSatang(baht: Long, fraction: Long = 0): Long = baht * 100 + fraction
}
