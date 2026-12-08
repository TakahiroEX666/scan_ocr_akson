package com.aksonocr.scan.pipeline

import kotlinx.serialization.Serializable

/**
 * The one-line explanation a record carries into the ledger.
 *
 * It answers the question the person actually asks when scrolling: *"what was this?"* —
 * `โอนให้พ่อ`, `จ่ายที่ 7-Eleven`, `โอนเงินระหว่างบัญชีของตัวเอง` — using the dataset where it can
 * and the printed facts where it cannot. It never claims more than the record knows: with no payee
 * and no dataset hit, it says so instead of guessing.
 */
@Serializable
data class RecordDescription(
    val titleTh: String,
    val titleEn: String,
    val detail: String = "",
)

/** Builds [RecordDescription] from a record and, when available, its dataset [Resolution]. */
object Descriptions {

    fun describe(record: RecordDraft, resolution: Resolution?): RecordDescription {
        val titleTh: String
        val titleEn: String

        when (record.kind) {
            RecordKind.SELF_TRANSFER -> {
                titleTh = "โอนเงินระหว่างบัญชีของตัวเอง"
                titleEn = "Transfer between your own accounts"
            }

            RecordKind.INCOME -> {
                val who = resolution
                titleTh = when {
                    who == null -> "รับเงิน" + fromSuffix(record.sender.value)
                    who.kind == EntityKind.SELF -> "รับเงินเข้าบัญชีตัวเอง"
                    who.kind == EntityKind.MERCHANT || who.kind == EntityKind.BILLER ->
                        "รับเงินคืนจาก${who.label}"

                    else -> "รับเงินจาก${who.label}"
                }
                titleEn = when {
                    who == null -> "Money in"
                    who.kind == EntityKind.SELF -> "Money in to your own account"
                    else -> "Money in from ${who.label}"
                }
            }

            RecordKind.SPENDING -> {
                val who = resolution
                titleTh = when {
                    who != null && (who.kind == EntityKind.MERCHANT || who.kind == EntityKind.BILLER) ->
                        "จ่ายที่${who.label}"

                    who != null && who.kind == EntityKind.SELF -> "โอนออกจากบัญชีตัวเอง"
                    who != null -> "โอนให้${who.label}"
                    record.payee.value != null -> "โอนให้${record.payee.value}"
                    else -> "โอนออก" + accountSuffix(record.accountLast4.value)
                }
                titleEn = when {
                    who != null && (who.kind == EntityKind.MERCHANT || who.kind == EntityKind.BILLER) ->
                        "Payment to ${who.label}"

                    who != null && who.kind == EntityKind.SELF -> "Transfer out of your own account"
                    who != null -> "Transfer to ${who.label}"
                    record.payee.value != null -> "Transfer to ${record.payee.value}"
                    else -> "Transfer out" + accountSuffixEn(record.accountLast4.value)
                }
            }

            else -> {
                titleTh = "รายการที่ยังไม่ทราบทิศทาง"
                titleEn = "Direction unknown"
            }
        }

        return RecordDescription(titleTh = titleTh, titleEn = titleEn, detail = detailOf(record))
    }

    /** `1,640.00 บาท · 2026-11-30 · •••1663`. */
    private fun detailOf(record: RecordDraft): String = buildList {
        record.amount.format()?.let { add("$it บาท") }
        record.dateIso.value?.let { add(it) }
        record.payee.value?.let { add(it) }
        record.accountLast4.value?.let { add("•••$it") }
    }.joinToString(" · ")

    private fun fromSuffix(sender: String?): String =
        if (sender.isNullOrBlank()) "" else "จาก$sender"

    private fun accountSuffix(last4: String?): String =
        if (last4.isNullOrBlank()) "" else " (บัญชี •••$last4)"

    private fun accountSuffixEn(last4: String?): String =
        if (last4.isNullOrBlank()) "" else " (account •••$last4)"
}
