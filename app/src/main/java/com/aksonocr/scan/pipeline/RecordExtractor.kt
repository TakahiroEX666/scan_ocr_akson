package com.aksonocr.scan.pipeline

/**
 * Turns one page (or one row of a statement screenshot) into a [RecordDraft].
 *
 * The order of the work matters: the QR is applied first because it is machine read, then the
 * amount, then the parties, then the direction. Every value keeps its [Provenance] so the UI can
 * say *why* it believes something, and so [SafetyGate] can refuse a value that was guessed.
 */
object RecordExtractor {

    val REF_LABELS = listOf(
        "เลขที่รายการ", "หมายเลขอ้างอิง", "รหัสอ้างอิง", "เลขที่ใบเสร็จ", "transaction id",
        "transaction no", "reference no", "reference", "ref no", "ref",
    )

    val FEE_LABELS = listOf("ค่าธรรมเนียม", "ค่าบริการ", "fee", "service charge")

    private val REF_TOKEN = Regex("[A-Za-z0-9]{8,}")

    /**
     * A misread digit is the risk we cannot remove, so a shaky amount line never anchors.
     *
     * 0.90, not 0.95: a real KBank slip read its amount line at 0.930 (a clean line, one decimal
     * point) and 0.95 turned that into an unconfirmed amount and a draft for no reason.
     */
    private const val MIN_ANCHOR_LINE_CONFIDENCE = 0.90f

    /**
     * Markers of the QR caption block that follows the amount on a bank-app slip
     * (`ผู้รับเงินสามารถสแกน…`, `ตรวจสอบสถานะการโอนเงิน`).
     *
     * The amount is printed directly above that block and nothing numeric follows it, which is the
     * only structural evidence left on a bill slip whose `จำนวนเงิน` label was distorted into `ncnu`.
     */
    private val FOOTER_MARKERS = listOf("สแกน", "ตรวจสอบสถานะ", "scan to verify", "scan for")

    /** Vertical overlap, as a percentage of the smaller box, that counts as the same printed row. */
    private const val ROW_OVERLAP_PERCENT = 60

    /** A printed balance makes any label-less number ambiguous (`คงเหลือ`, `balance`). */
    private val BALANCE_LABELS = listOf("คงเหลือ", "balance", "available")

    fun slipRecord(
        page: PageArtifact,
        profile: SlipProfile?,
        qr: SlipQrPayload?,
        todayIso: String,
        ownerNames: List<String>,
        lines: List<String> = page.normalizedLines,
        /** Confidence per entry of [lines]; empty when the caller has no alignment to offer. */
        lineConfidences: List<Float> = emptyList(),
        index: Int = 0,
        /** Used only when the slip's own date cannot be read (`FieldSource.FILE_DATE`). */
        fallbackDateIso: String? = null,
    ): RecordDraft {
        val amounts = AmountParser.candidates(lines, profile?.amountLabels.orEmpty())
        val main = AmountParser.pickMain(amounts)
        val anchored = main != null &&
            isStructurallyAnchored(page, lines, lineConfidences, main, amounts)
        val amount = when {
            main == null -> MoneyField.EMPTY
            else -> MoneyField(
                satang = main.satang,
                provenance = Provenance(
                    source = if (main.hasLabel) FieldSource.PROFILE_RULE else FieldSource.THAI_OCR,
                    confidence = amountConfidence(main, anchored),
                    lineIndex = main.lineIndex,
                ),
            )
        }

        val confirmed = main != null && (
            AmountParser.isConfirmedTwice(amounts, main.satang) ||
                (main.hasLabel && (main.hasCurrency || main.hasDecimals))
            )

        val dateHit = DateExtractor.firstTransactional(lines, todayIso)
        val dateIso = when {
            dateHit != null -> TextField(
                value = dateHit.iso,
                provenance = Provenance(FieldSource.THAI_OCR, 0.9f, dateHit.lineIndex),
            )

            // The null check of `qr` sits inside the condition on purpose: a safe-call chain
            // such as `qr?.dateIso != null` does not smart cast `qr` for the branch body.
            qr != null && !qr.dateIso.isNullOrBlank() -> TextField(
                value = qr.dateIso,
                provenance = Provenance(FieldSource.QR, 0.99f, -1),
            )

            !fallbackDateIso.isNullOrBlank() -> TextField(
                value = fallbackDateIso,
                // Low on purpose: the file date says when the image was saved, not when the money
                // moved. The gate keeps such a record as a draft.
                provenance = Provenance(FieldSource.FILE_DATE, 0.35f, -1),
            )

            else -> TextField.EMPTY
        }
        val timeText = dateHit?.timeText?.let {
            TextField(it, Provenance(FieldSource.THAI_OCR, 0.8f, dateHit.lineIndex))
        } ?: TextField.EMPTY

        val parties = PartyExtractor.extract(lines)
        val ref = when {
            qr != null && qr.transRef.isNotBlank() -> TextField(
                value = qr.transRef,
                provenance = Provenance(FieldSource.QR, 0.99f, -1),
            )

            else -> findRef(lines)
        }

        // One line per decision, stored with the record: a failing slip from a bank we have never
        // seen can then be diagnosed from the lab JSON without a second round trip.
        val diagnostics = buildList {
            add(
                "amount=" + (amount.format() ?: "none") +
                    " conf=" + (amount.provenance?.confidence ?: 0f) +
                    " score=" + (main?.score ?: 0) +
                    " label=" + (main?.hasLabel ?: false) +
                    " currency=" + (main?.hasCurrency ?: false) +
                    " decimals=" + (main?.hasDecimals ?: false) +
                    " line=" + (main?.lineIndex ?: -1),
            )
            add(
                "amountEvidence=" + when {
                    confirmed -> "confirmed"
                    anchored -> "structural"
                    else -> "none"
                },
            )
            amounts.sortedByDescending { it.score }.take(3).forEach { candidate ->
                add(
                    "cand=" + Money.format(candidate.satang) +
                        " score=" + candidate.score +
                        " line=" + candidate.lineIndex,
                )
            }
            add(
                "date=" + (dateIso.value ?: "none") +
                    " from=" + (dateIso.provenance?.source?.name ?: "none"),
            )
            add(
                "senderLine=" + (parties.sender.provenance?.lineIndex ?: -1) +
                    " receiverLine=" + (parties.receiver.provenance?.lineIndex ?: -1) +
                    " maskLine=" + (parties.accountLast4.provenance?.lineIndex ?: -1),
            )
        }

        val isMerchantQr = !parties.merchantName.isEmpty
        val direction = DirectionClassifier.classify(
            text = lines.joinToString("\n"),
            sender = parties.sender.value,
            receiver = parties.receiver.value,
            ownerNames = ownerNames,
            isMerchantQr = isMerchantQr,
            lines = lines,
        )

        return RecordDraft(
            index = index,
            kind = direction.kind,
            amount = amount,
            amountConfirmed = confirmed,
            amountStructurallyAnchored = anchored,
            directionInferred = direction.reasons.contains(ReasonCode.DIRECTION_INFERRED),
            fee = findFee(lines),
            dateIso = dateIso,
            timeText = timeText,
            payee = parties.receiver.takeUnless { it.isEmpty }
                ?: parties.merchantName.takeUnless { it.isEmpty }
                ?: TextField.EMPTY,
            sender = parties.sender,
            channel = parties.channel,
            ref = ref,
            memo = findMemo(lines),
            accountLast4 = parties.accountLast4,
            directionEvidence = direction.evidence + profile?.let { listOf("profile:${it.id}") }.orEmpty(),
            diagnostics = diagnostics,
        )
    }

    /**
     * How much to trust an amount, from the evidence around it.
     *
     * A labelled amount with a currency and decimals (`จำนวน` / `587.27 บาท`) is as good as this
     * pipeline gets; a structurally anchored one (see [isStructurallyAnchored]) is next; a bare
     * decimal somewhere on the page is not (it may be a fee, a subtotal or a time).
     * [SafetyGate] refuses to auto-import anything under 0.8.
     */
    private fun amountConfidence(candidate: AmountParser.Candidate, anchored: Boolean): Float = when {
        candidate.hasLabel && candidate.hasCurrency && candidate.hasDecimals -> 0.92f
        candidate.hasLabel && (candidate.hasCurrency || candidate.hasDecimals) -> 0.85f
        candidate.hasLabel -> 0.8f
        anchored -> 0.85f
        candidate.hasCurrency && candidate.hasDecimals -> 0.72f
        else -> 0.6f
    }

    /**
     * True when the number sits where the slip's amount belongs, even with no label at all.
     *
     * Bank apps print the amount in a slot: under the receiving account, above the fee label.
     * ML Kit drops the small grey `จำนวน`, so that position is often the only evidence left.
     * It counts only when every other signal agrees: currency + decimals, a confidently read
     * line, and no competing amount.
     */
    private fun isStructurallyAnchored(
        page: PageArtifact,
        lines: List<String>,
        lineConfidences: List<Float>,
        candidate: AmountParser.Candidate,
        amounts: List<AmountParser.Candidate>,
    ): Boolean {
        // Decimals **or** a currency marker: e-wallet and top-up slips print the amount as a bare
        // `90.00`, and `90 บาท` without decimals is just as real an amount.
        if (!candidate.hasDecimals && !candidate.hasCurrency) return false

        val lineConfidence = lineConfidences.getOrNull(candidate.lineIndex) ?: page.meanConfidence
        if (lineConfidence < MIN_ANCHOR_LINE_CONFIDENCE) return false

        // A page that prints a balance makes a label-less number ambiguous: the amount and the
        // balance look identical, so the slot is not evidence and the record stays a draft.
        if (lines.any { ThaiText.containsAnyFolded(it, BALANCE_LABELS) }) return false

        // Another number with evidence earlier in the page means the slot is contested
        // (a balance, a subtotal, a second amount): do not guess. Only a competitor that could be an
        // amount counts: a terminal id (`5700`) or terminal number (`1000`) printed beside `61.00`
        // is not a second amount, and treating it as one blocked four EDC slips.
        val scored = amounts.filter { it.score > 0 && (it.hasDecimals || it.hasCurrency) }
        if (scored.size > 1 && scored.minOf { it.lineIndex } != candidate.lineIndex) return false

        val above = previousNonEmpty(lines, candidate.lineIndex)
        val below = nextNonEmpty(lines, candidate.lineIndex)
        val underMask = above != null && looksLikeMask(above)
        val aboveFee = below != null && ThaiText.containsAnyWord(below, FEE_LABELS)
        // The amount sits right above the QR caption block on bill/top-up slips.
        val aboveFooter = below != null && ThaiText.containsAnyWord(below, FOOTER_MARKERS)
        // ML Kit sometimes boxes the printed label apart from its value, so the label is on the same
        // visual row instead of the same text line.
        val labelledRow = hasLabelOnSameRow(page, candidate.lineIndex)
        return underMask || aboveFee || aboveFooter || labelledRow
    }

    /**
     * True when an amount label is printed on the same visual row, to the left of [index].
     *
     * Matched on the label's own text, never on "any short word to the left", so a reference id or
     * a shop name cannot label a number as the amount.
     */
    internal fun hasLabelOnSameRow(page: PageArtifact, index: Int): Boolean {
        val target = page.lines.getOrNull(index)?.box ?: return false
        for ((otherIndex, line) in page.lines.withIndex()) {
            if (otherIndex == index) continue
            val box = line.box
            val overlap = minOf(target.bottom, box.bottom) - maxOf(target.top, box.top)
            if (overlap <= 0) continue
            val smaller = minOf(target.height, box.height).coerceAtLeast(1)
            if (overlap * 100 / smaller < ROW_OVERLAP_PERCENT) continue
            if (box.left >= target.left) continue
            if (ThaiText.containsAnyWord(line.text, AmountParser.EXCLUDED_LABELS)) continue
            if (ThaiText.containsAnyWord(line.text, AmountParser.AMOUNT_LABELS)) return true
        }
        return false
    }

    private fun previousNonEmpty(lines: List<String>, index: Int): String? =
        (index - 1 downTo 0).firstNotNullOfOrNull { at ->
            lines.getOrNull(at)?.takeIf { line -> line.isNotBlank() }
        }

    private fun nextNonEmpty(lines: List<String>, index: Int): String? =
        (index + 1 until lines.size).firstNotNullOfOrNull { at ->
            lines.getOrNull(at)?.takeIf { line -> line.isNotBlank() }
        }

    /** A masked account line, even when OCR garbles the masks (`X-6ZS[X-X-XXX`). */
    private fun looksLikeMask(line: String): Boolean = PartyExtractor.looksLikeMask(line)

    /** A reference/id token: the first 8+ character run with a digit, on or under its label. */
    fun findRef(lines: List<String>): TextField {
        for ((index, line) in lines.withIndex()) {
            if (!ThaiText.containsAnyFolded(line, REF_LABELS)) continue
            val candidates = listOfNotNull(
                line,
                lines.getOrNull(index + 1),
            )
            for (candidate in candidates) {
                val token = REF_TOKEN.findAll(candidate)
                    .map { it.value }
                    .firstOrNull { value -> value.any { it.isDigit() } }
                if (token != null) {
                    return TextField(token, Provenance(FieldSource.THAI_OCR, 0.75f, index))
                }
            }
        }
        return TextField.EMPTY
    }

    /** The note under a memo label; a phone number under a top-up is not a note. */
    fun findMemo(lines: List<String>): TextField {
        for ((index, line) in lines.withIndex()) {
            val label = PartyExtractor.MEMO_LABELS.firstOrNull { ThaiText.containsFolded(line, it) }
                ?: continue
            val at = line.lowercase().indexOf(label.lowercase())
            val inline = if (at >= 0) line.substring(at + label.length).trim(' ', ':', '\t') else ""
            val value = inline.ifBlank { lines.getOrNull(index + 1).orEmpty() }
            if (value.isBlank()) continue
            if (PartyExtractor.PHONE.containsMatchIn(value)) continue
            if (value.none { it.isLetter() }) continue
            return TextField(value, Provenance(FieldSource.THAI_OCR, 0.7f, index))
        }
        return TextField.EMPTY
    }

    private fun findFee(lines: List<String>): MoneyField {
        for ((index, line) in lines.withIndex()) {
            if (!ThaiText.containsAnyFolded(line, FEE_LABELS)) continue
            // The value sits on the same line or on the one below (`ค่าธรรมเนียม` / `0.00 บาท`).
            val onSameLine = AmountParser.candidates(listOf(line)).firstOrNull()
            val onNextLine = if (onSameLine == null) {
                lines.getOrNull(index + 1)?.let { AmountParser.candidates(listOf(it)).firstOrNull() }
            } else {
                null
            }
            val candidate = onSameLine ?: onNextLine ?: continue
            return MoneyField(
                satang = candidate.satang,
                provenance = Provenance(
                    FieldSource.THAI_OCR,
                    0.8f,
                    if (onSameLine != null) index else index + 1,
                ),
            )
        }
        return MoneyField.EMPTY
    }
}
