package com.aksonocr.scan.pipeline

/**
 * Amount extraction from OCR lines.
 *
 * Design rules (each one exists because a slip broke without it):
 * * money is integer satang, never a float;
 * * a bare integer is only accepted when it stands alone, so digits inside dates, times,
 *   account masks and references are not mistaken for money;
 * * a number is trusted more when its line carries a label (`จำนวนเงิน`), a currency marker
 *   (`บาท`, `THB`) or decimals — that weighting is what [pickMain] scores;
 * * lines that are a balance, a fee or a VAT line are excluded before scoring;
 * * the same amount printed twice is recorded by [candidates], because
 *   [SafetyGate] treats "confirmed twice" as a second source.
 */
object AmountParser {

    /** Labels that mean "this is the transfer/payment amount". */
    val AMOUNT_LABELS: List<String> = listOf(
        "จำนวนเงิน", "จำนวน", "ยอดโอน", "ยอดเงิน", "ยอดชำระ", "ยอดใช้จ่าย", "จำนวนเงินที่ชำระ",
        "ยอดรวม", "รวมทั้งสิ้น", "ยอดสุทธิ", "สุทธิ", "amount", "transfer amount",
        "total", "grand total", "net total",
    )

    /** Labels of lines that must never be the main amount. */
    val EXCLUDED_LABELS: List<String> = listOf(
        "คงเหลือ", "balance", "available", "ค่าธรรมเนียม", "ค่าบริการ", "fee", "service charge",
        "vat", "ภาษีมูลค่าเพิ่ม", "ส่วนลด", "discount", "แต้ม", "point", "points",
        "เลขที่", "หมายเลข", "reference", "transaction id",
    )

    /** Currency markers, including the ways ML Kit Latin misreads `บาท` (`un`, `unn`, `und`, `ung`). */
    val CURRENCY_MARKERS: List<String> = listOf("บาท", "thb", "baht", "฿", "un", "unn", "und", "ung")

    /** Thai words and symbols that always mean baht. */
    private val CURRENCY_WORDS: List<String> = listOf("บาท", "thb", "baht")

    /**
     * The Latin misreads are matched as whole words: `un` inside `Sunday` or `University` is a name,
     * not a currency, and treating it as one would inflate the amount's confidence.
     */
    private val CURRENCY_MISREAD = Regex("""(?i)\b(un|unn|und|ung)\b""")

    /**
     * `1,234.50` / `3.981.11` (OCR comma/period confusion) / `1250` / `1,250`.
     *
     * The alternation order matters: the grouped forms are tried before the plain form so
     * `1,250.00` is not read as `1,250` followed by `00`.
     */
    private val AMOUNT_REGEX = Regex(
        """(?<![\d.,])(\d{1,3}(?:[.,]\d{3})+(?:[.,]\d{1,2})?|\d{1,3}(?:,\d{3})+|\d+[.]\d{1,2}|\d+)(?![\d])""",
    )

    private val TIME_LIKE = Regex("""\d{1,2}:\d{2}""")

    /** How many lines above a value its label may sit. */
    private const val LABEL_LOOKBACK = 2

    /** One number found on a line, with the evidence that came with it. */
    data class Candidate(
        val satang: Long,
        val lineIndex: Int,
        val raw: String,
        val hasLabel: Boolean,
        val hasCurrency: Boolean,
        val hasDecimals: Boolean,
        /** True when the label is on the line above (the K PLUS / make layout). */
        val labelFromPreviousLine: Boolean = false,
    ) {
        /** Score used by [pickMain]; label beats currency beats decimals. */
        val score: Int
            get() = (if (hasLabel) 4 else 0) + (if (hasCurrency) 2 else 0) + (if (hasDecimals) 1 else 0)
    }

    /** All plausible amounts on the page, in reading order. */
    fun candidates(
        lines: List<String>,
        /** Extra amount labels from a bank profile (empty for the generic rules). */
        extraLabels: List<String> = emptyList(),
    ): List<Candidate> {
        val labels = if (extraLabels.isEmpty()) AMOUNT_LABELS else AMOUNT_LABELS + extraLabels
        val out = ArrayList<Candidate>()
        val normalized = lines.map { ThaiText.normalize(it) }
        for (index in normalized.indices) {
            val line = normalized[index]
            if (line.isEmpty()) continue
            if (EXCLUDED_LABELS.any { ThaiText.containsFolded(line, it) }) continue

            val folded = ThaiText.fold(line)
            val labelOnLine = labels.any { label ->
                val foldedLabel = ThaiText.fold(label)
                foldedLabel.isNotEmpty() && folded.contains(foldedLabel)
            }
            // A slip may print the label on its own line with the value underneath
            // (`จำนวน` / `587.27 บาท`, which is how make by KBank and K PLUS print it).
            // Two lines are checked because a slip can put an empty or decorative line between.
            val labelAbove = !labelOnLine && hasLabelAbove(normalized, index, labels)
            val hasLabel = labelOnLine || labelAbove

            val hasCurrency = hasCurrencyMarker(line)
            // A time such as `19.51 น.` is not an amount: mask it before scanning.
            val masked = TIME_LIKE.replace(line, "  ")
                .replace(Regex("""\d{1,2}[.]\d{2}\s*น\.?"""), "  ")

            for (match in AMOUNT_REGEX.findAll(masked)) {
                val raw = match.value
                val satang = toSatang(raw) ?: continue
                if (satang <= 0L) continue

                val before = masked.getOrNull(match.range.first - 1)
                val after = masked.getOrNull(match.range.last + 1)
                if (before != null && (before.isLetterOrDigit() || before == '/' || before == ':')) continue
                if (after != null) {
                    if (after.isDigit() || after == ':') continue
                    if (after == '.') {
                        // KBank prints the amount as `44.00.` — a trailing period is punctuation,
                        // not part of the number. Only a period followed by another digit means the
                        // number continues (`44.00.5`). Without this the whole slip had no amount
                        // (AMOUNT_MISSING, lab case 20261225-192408).
                        val next = masked.getOrNull(match.range.last + 2)
                        if (next != null && next.isDigit()) continue
                    } else if (after.isLetter()) {
                        // `15,640.00THB`: a currency code glued to the number is not part of a
                        // longer token, so the match is still the amount.
                        if (!startsCurrency(masked.substring(match.range.last + 1))) continue
                    }
                }

                val hasDecimals = raw.contains('.') || raw.contains(',')
                // A long run of digits with no separators is a reference id, not money.
                if (!hasDecimals && !hasLabel && !hasCurrency && raw.length >= 7) continue
                // A bare four digit number in the 2400–2600 range is a year (`ธ.ค. 2569`), never
                // the amount — unless a label or a currency marker says otherwise.
                if (!hasLabel && !hasCurrency && isLikelyYear(raw)) continue

                out += Candidate(
                    satang = satang,
                    lineIndex = index,
                    raw = raw,
                    hasLabel = hasLabel,
                    hasCurrency = hasCurrency,
                    hasDecimals = hasDecimals,
                    labelFromPreviousLine = labelAbove,
                )
            }
        }
        return out
    }

    /** True when the line carries a baht word, symbol, or a whole-word Latin misread of it. */
    fun hasCurrencyMarker(line: String): Boolean {
        if (line.contains('฿')) return true
        if (CURRENCY_WORDS.any { ThaiText.containsFolded(line, it) }) return true
        return CURRENCY_MISREAD.containsMatchIn(line)
    }

    /** A bare `2569` / `2026` is a year: Buddhist era or Gregorian, not a price. */
    private fun isLikelyYear(raw: String): Boolean {
        if (raw.length != 4 || raw.any { !it.isDigit() }) return false
        val value = raw.toIntOrNull() ?: return false
        return value in 2400..2600
    }

    /** True when the text begins with a currency word (`THB`, `บาท`, `unn`, …). */
    fun startsCurrency(text: String): Boolean {
        val trimmed = text.trimStart()
        if (trimmed.isEmpty()) return false
        if (trimmed.startsWith('฿')) return true
        if (CURRENCY_WORDS.any { trimmed.startsWith(it, ignoreCase = true) }) return true
        return CURRENCY_MISREAD.find(trimmed)?.range?.first == 0
    }

    /**
     * True when one of the two lines above is a label with no number of its own:
     * `จำนวน`, `จำนวนเงิน`, or a label a bank profile adds. A balance or a fee line is not an
     * amount label.
     */
    private fun hasLabelAbove(lines: List<String>, index: Int, labels: List<String>): Boolean {
        for (step in 1..LABEL_LOOKBACK) {
            val previous = lines.getOrNull(index - step) ?: return false
            if (previous.isEmpty()) continue
            if (labelLineAbove(previous, labels)) return true
            // A line that carries a number of its own ends the search: the label above it belongs
            // to that number, not to the one below.
            if (ThaiText.digitsOnly(previous).isNotEmpty()) return false
        }
        return false
    }

    private fun labelLineAbove(previousLine: String, labels: List<String>): Boolean {
        if (previousLine.isEmpty()) return false
        if (ThaiText.digitsOnly(previousLine).isNotEmpty()) return false
        if (EXCLUDED_LABELS.any { ThaiText.containsFolded(previousLine, it) }) return false
        return labels.any { ThaiText.containsFolded(previousLine, it) }
    }

    /**
     * The main amount: highest score wins; an earlier line wins a tie, because a transfer
     * slip prints the amount before the balance and the fee.
     *
     * Only candidates carrying *some* evidence (label, currency or decimals) are eligible,
     * which is what keeps a reference number or a year out.
     */
    fun pickMain(candidates: List<Candidate>): Candidate? = candidates
        .filter { it.score > 0 }
        .maxWithOrNull(compareBy({ it.score }, { -it.lineIndex }))

    /** True when the same amount appears on two different lines. */
    fun isConfirmedTwice(candidates: List<Candidate>, satang: Long): Boolean =
        candidates.filter { it.satang == satang }.map { it.lineIndex }.distinct().size >= 2

    /**
     * `2,922.50` -> 292250; `3.981.11` -> 398111 (OCR read a thousands comma as a period);
     * `1,250` -> 125000; `99.9` -> 9990.
     */
    fun toSatang(number: String): Long? {
        if (number.isEmpty()) return null
        var cleaned = number.replace(",", "")
        val dots = cleaned.count { it == '.' }
        if (dots > 1) {
            // Everything before the last dot is the integer part (thousands separators).
            val lastDot = cleaned.lastIndexOf('.')
            val integerPart = cleaned.substring(0, lastDot).replace(".", "")
            val fractionPart = cleaned.substring(lastDot + 1)
            cleaned = "$integerPart.$fractionPart"
        }
        val integerText = cleaned.substringBefore('.')
        val fractionText = if (cleaned.contains('.')) cleaned.substringAfter('.') else ""
        if (fractionText.length > 2) return null
        val baht = if (integerText.isEmpty()) 0L else integerText.toLongOrNull() ?: return null
        val fraction = when (fractionText.length) {
            0 -> 0L
            1 -> (fractionText.toLongOrNull() ?: return null) * 10
            else -> fractionText.toLongOrNull() ?: return null
        }
        if (baht == 0L && fraction == 0L) return null
        return baht * 100L + fraction
    }
}
