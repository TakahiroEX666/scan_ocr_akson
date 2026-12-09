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
        // Bill and top-up payments read as statements otherwise: 063937 printed `จ่ายบิลสำเร็จ`
        // plus `เลขที่รายการ` and was classified STATEMENT because the generic statement markers
        // (`รายการ`, `วันที่`) match almost every slip.
        "จ่ายบิลสำเร็จ", "ชำระบิลสำเร็จ", "จ่ายเงินสำเร็จ", "เติมเงินสำเร็จ", "บิลสำเร็จ",
    )

    val STATEMENT_MARKERS = listOf(
        "ประวัติรายการ", "รายการ", "transaction history", "history", "เงินเข้า", "เงินออก",
        "ยอดคงเหลือ", "balance", "วันที่", "date",
    )

    /**
     * Documents that are about money but are **not** a slip or a receipt: a broker or investment
     * app's trade confirmation (Dime!/KKP), an FX conversion, a statement summary.
     *
     * They matter because such a page prints `จำนวนเงิน` and several amounts, so without this gate
     * it would be read as a receipt and a **USD 2.96 share purchase would be imported as 2.96 baht
     * of spending**.
     */
    val NON_SLIP_MARKERS = listOf(
        "exchange rate", "อัตราแลกเปลี่ยน", "market price", "ราคาตลาด", "ค่าคอมมิชชั่น",
        "commission", "หุ้น", "stock", "พอร์ต", "portfolio", "ปันผล", "ดอกเบี้ย",
        "order type", "ประเภทคำสั่ง", "matched with", "equity", "nav",
    )

    /** Three or more hits make it an investment/FX document rather than a payment. */
    private const val NON_SLIP_MARKER_THRESHOLD = 3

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

        // An investment/FX/broker confirmation is rejected before anything else looks at its
        // amounts: its numbers are USD, shares or an exchange rate, not a baht payment.
        if (countMarkers(joined, NON_SLIP_MARKERS) >= NON_SLIP_MARKER_THRESHOLD) {
            reasons += ReasonCode.NON_SLIP_DOCUMENT
            return Result(DocType.UNKNOWN, reasons.distinct(), profile)
        }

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
            // A slip's own wording wins over the generic statement markers (`รายการ`, `วันที่`),
            // which every bill-payment slip also prints.
            hasSlipMarkers && amounts.isNotEmpty() -> DocType.SLIP
            hasStatementMarkers && amounts.size >= 3 -> DocType.STATEMENT
            amounts.isNotEmpty() -> DocType.SLIP
            else -> DocType.UNKNOWN
        }

        if (docType == DocType.UNKNOWN) reasons += ReasonCode.DOC_TYPE_UNKNOWN
        return Result(docType, reasons.distinct(), profile)
    }

    private fun countMarkers(text: String, markers: List<String>): Int =
        markers.count { ThaiText.containsFolded(text, it) }
}
