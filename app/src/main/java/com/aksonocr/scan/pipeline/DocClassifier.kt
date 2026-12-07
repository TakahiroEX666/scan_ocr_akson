package com.aksonocr.scan.pipeline

/**
 * What kind of money document is this?
 *
 * The classifier is deliberately deterministic. A learned classifier needs a few hundred
 * labelled examples per class to beat these rules, and rules can be explained to the person
 * looking at the screen ("we think this is a receipt because it prints VAT and a total").
 * Swap in a model later behind the same [Result] type.
 */
object DocClassifier {

    val ID_CARD_MARKERS = listOf(
        "เลขประจำตัวประชาชน", "id card", "บัตรประชาชน", "วันเกิด", "ที่อยู่", "วันออกบัตร",
        "วันหมดอายุ", "ชื่อตัวและชื่อสกุล",
    )

    val RECEIPT_MARKERS = listOf(
        "ใบเสร็จ", "ใบกำกับภาษี", "receipt", "tax invoice", "vat", "ภาษีมูลค่าเพิ่ม",
        "subtotal", "รวมทั้งสิ้น", "เงินทอน", "change", "qty", "จำนวนรายการ", "แต้ม",
    )

    val SLIP_MARKERS = listOf(
        "โอนเงินสำเร็จ", "transfer completed", "โอนสำเร็จ", "payment completed", "ชำระเงินสำเร็จ",
        "สลิป", "slip", "เลขที่รายการ", "transaction id", "e-slip",
    )

    val STATEMENT_MARKERS = listOf(
        "ประวัติรายการ", "รายการ", "transaction history", "history", "เงินเข้า", "เงินออก",
        "ยอดคงเหลือ", "balance", "วันที่", "date",
    )

    data class Result(
        val docType: DocType,
        val reasons: List<ReasonCode> = emptyList(),
        val profile: SlipProfile? = null,
    )

    fun classify(page: PageArtifact, qr: QrParse): Result {
        val lines = page.normalizedLines
        val profile = SlipProfiles.match(lines, (qr as? QrParse.Parsed)?.payload)
        if (lines.isEmpty()) {
            return Result(DocType.UNKNOWN, listOf(ReasonCode.NO_TEXT), profile)
        }

        val reasons = ArrayList<ReasonCode>()
        val joined = lines.joinToString("\n")

        val hasIdMarkers = countMarkers(joined, ID_CARD_MARKERS) >= 2
        val hasReceiptMarkers = countMarkers(joined, RECEIPT_MARKERS) >= 2
        val hasSlipMarkers = countMarkers(joined, SLIP_MARKERS) >= 1
        val hasStatementMarkers = countMarkers(joined, STATEMENT_MARKERS) >= 2
        val amounts = AmountParser.candidates(lines)

        when (qr) {
            is QrParse.Parsed -> {
                reasons += ReasonCode.QR_PRESENT
                if (!qr.payload.crcValid) reasons += ReasonCode.QR_CRC_INVALID
            }

            is QrParse.Rejected -> {
                reasons += qr.reason
            }
        }

        val docType = when {
            // An ID card is never a money record, whatever else it prints.
            hasIdMarkers -> DocType.ID_CARD
            qr is QrParse.Parsed -> DocType.SLIP
            hasReceiptMarkers && amounts.isNotEmpty() -> DocType.RECEIPT
            hasStatementMarkers && amounts.size >= 3 -> DocType.STATEMENT
            hasSlipMarkers && amounts.isNotEmpty() -> DocType.SLIP
            amounts.isNotEmpty() -> DocType.SLIP
            else -> DocType.UNKNOWN
        }

        if (docType == DocType.UNKNOWN) reasons += ReasonCode.DOC_TYPE_UNKNOWN
        return Result(docType, reasons.distinct(), profile)
    }

    private fun countMarkers(text: String, markers: List<String>): Int =
        markers.count { ThaiText.containsFolded(text, it) }
}
