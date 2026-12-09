package com.aksonocr.scan.pipeline

/**
 * Receipt extraction: the amount that matters is the total the customer paid, and a receipt
 * carries its own second source of truth — the arithmetic.
 *
 * `subtotal + vat - discount` must equal `total`; when it does, [SafetyGate] may auto-accept the
 * amount. When it does not, the record is held back with
 * [ReasonCode.RECEIPT_TOTALS_MISMATCH] instead of quietly importing a wrong number.
 */
object ReceiptExtractor {

    val TOTAL_LABELS = listOf(
        "รวมทั้งสิ้น", "ยอดสุทธิ", "ยอดชำระ", "ยอดรวมทั้งสิ้น", "grand total", "net total",
        "total due", "amount due", "total",
    )

    val SUBTOTAL_LABELS = listOf("ยอดรวม", "รวมเป็นเงิน", "subtotal", "sub total", "sub-total")

    val VAT_LABELS = listOf("vat", "ภาษีมูลค่าเพิ่ม", "ภาษี")

    val DISCOUNT_LABELS = listOf("ส่วนลด", "discount")

    /** One baht of tolerance, so rounding on a printed receipt is not a mismatch. */
    private const val TOLERANCE_SATANG = 100L

    fun record(
        page: PageArtifact,
        todayIso: String,
        ownerNames: List<String>,
        index: Int = 0,
        fallbackDateIso: String? = null,
    ): RecordDraft {
        val lines = page.normalizedLines
        val candidates = AmountParser.candidates(lines)
        val total = amountForLabels(lines, candidates, TOTAL_LABELS)
        val subtotal = amountForLabels(lines, candidates, SUBTOTAL_LABELS, exclude = TOTAL_LABELS)
        val vat = amountForLabels(lines, candidates, VAT_LABELS)
        val discount = amountForLabels(lines, candidates, DISCOUNT_LABELS)

        val amount = total ?: subtotal ?: AmountParser.pickMain(candidates)?.let {
            MoneyField(
                satang = it.satang,
                provenance = Provenance(FieldSource.THAI_OCR, confidence = 0.6f, lineIndex = it.lineIndex),
            )
        } ?: MoneyField.EMPTY

        val totalsAgree = when {
            total == null || subtotal == null -> false
            else -> {
                val expected = total.satang!! - (vat?.satang ?: 0L) + (discount?.satang ?: 0L)
                kotlin.math.abs(expected - subtotal.satang!!) <= TOLERANCE_SATANG
            }
        }

        val date = DateExtractor.firstTransactional(lines, todayIso)
        val dateField = when {
            date != null -> TextField(date.iso, Provenance(FieldSource.THAI_OCR, 0.9f, date.lineIndex))
            !fallbackDateIso.isNullOrBlank() ->
                TextField(fallbackDateIso, Provenance(FieldSource.FILE_DATE, 0.35f, -1))

            else -> TextField.EMPTY
        }
        val parties = PartyExtractor.extract(lines)
        val merchant = parties.merchantName.takeUnless { it.isEmpty }
            ?: parties.receiver.takeUnless { it.isEmpty }
            ?: firstLineWithName(lines)
        val kind = DirectionClassifier.classify(
            text = lines.joinToString("\n"),
            sender = parties.sender.value,
            receiver = parties.receiver.value,
            ownerNames = ownerNames,
            isMerchantQr = false,
            lines = lines,
        )

        return RecordDraft(
            index = index,
            kind = if (kind.kind == RecordKind.UNKNOWN) RecordKind.SPENDING else kind.kind,
            amount = amount,
            amountConfirmed = totalsAgree,
            dateIso = dateField,
            timeText = date?.timeText?.let {
                TextField(it, Provenance(FieldSource.THAI_OCR, 0.8f, date.lineIndex))
            } ?: TextField.EMPTY,
            payee = merchant,
            subtotal = subtotal ?: MoneyField.EMPTY,
            vat = vat ?: MoneyField.EMPTY,
            discount = discount ?: MoneyField.EMPTY,
            lineItems = lineItems(lines, candidates, total, subtotal, vat, discount),
            directionEvidence = kind.evidence,
        )
    }

    /** The first amount on a line that carries one of [labels] (and none of [exclude]). */
    private fun amountForLabels(
        lines: List<String>,
        candidates: List<AmountParser.Candidate>,
        labels: List<String>,
        exclude: List<String> = emptyList(),
    ): MoneyField? {
        for ((index, line) in lines.withIndex()) {
            if (exclude.any { ThaiText.containsFolded(line, it) }) continue
            val matchesLabel = labels.any { ThaiText.containsFolded(line, it) }
            if (!matchesLabel) continue
            val candidate = candidates.firstOrNull { it.lineIndex == index } ?: continue
            return MoneyField(
                satang = candidate.satang,
                provenance = Provenance(FieldSource.RECEIPT_TOTAL, confidence = 0.85f, lineIndex = index),
            )
        }
        return null
    }

    /** Lines that are `name <amount>` and are not one of the totals. */
    private fun lineItems(
        lines: List<String>,
        candidates: List<AmountParser.Candidate>,
        total: MoneyField?,
        subtotal: MoneyField?,
        vat: MoneyField?,
        discount: MoneyField?,
    ): List<LineItem> {
        val excludedSatang = listOfNotNull(total?.satang, subtotal?.satang, vat?.satang, discount?.satang).toSet()
        val excludedLines = HashSet<Int>()
        listOf(TOTAL_LABELS, SUBTOTAL_LABELS, VAT_LABELS, DISCOUNT_LABELS).forEach { labels ->
            lines.forEachIndexed { index, line ->
                if (labels.any { ThaiText.containsFolded(line, it) }) excludedLines += index
            }
        }
        val items = ArrayList<LineItem>()
        for (candidate in candidates) {
            if (candidate.lineIndex in excludedLines) continue
            if (candidate.satang in excludedSatang) continue
            val label = lines.getOrNull(candidate.lineIndex).orEmpty()
            if (label.count { it.isLetter() } < 2) continue
            items += LineItem(label = label, satang = candidate.satang)
            if (items.size >= 20) break
        }
        return items
    }

    private fun firstLineWithName(lines: List<String>): TextField {
        for ((index, line) in lines.withIndex()) {
            val cleaned = PartyExtractor.cleanedName(line, index) ?: continue
            return cleaned
        }
        return TextField.EMPTY
    }
}
