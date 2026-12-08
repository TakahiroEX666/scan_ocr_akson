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

    fun slipRecord(
        page: PageArtifact,
        profile: SlipProfile?,
        qr: SlipQrPayload?,
        todayIso: String,
        ownerNames: List<String>,
        lines: List<String> = page.normalizedLines,
        index: Int = 0,
    ): RecordDraft {
        val amounts = AmountParser.candidates(lines)
        val main = AmountParser.pickMain(amounts)
        val amount = when {
            main == null -> MoneyField.EMPTY
            else -> MoneyField(
                satang = main.satang,
                provenance = Provenance(
                    source = if (main.hasLabel) FieldSource.PROFILE_RULE else FieldSource.THAI_OCR,
                    confidence = amountConfidence(main),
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

        val isMerchantQr = !parties.merchantName.isEmpty
        val direction = DirectionClassifier.classify(
            text = lines.joinToString("\n"),
            sender = parties.sender.value,
            receiver = parties.receiver.value,
            ownerNames = ownerNames,
            isMerchantQr = isMerchantQr,
        )

        return RecordDraft(
            index = index,
            kind = direction.kind,
            amount = amount,
            amountConfirmed = confirmed,
            fee = findFee(lines),
            dateIso = dateIso,
            timeText = timeText,
            payee = parties.receiver.takeUnless { it.isEmpty }
                ?: parties.merchantName.takeUnless { it.isEmpty }
                ?: TextField.EMPTY,
            sender = parties.sender,
            ref = ref,
            memo = findMemo(lines),
            accountLast4 = parties.accountLast4,
            directionEvidence = direction.evidence + profile?.let { listOf("profile:${it.id}") }.orEmpty(),
        )
    }

    /**
     * How much to trust an amount, from the evidence around it.
     *
     * A labelled amount with a currency and decimals (`จำนวน` / `587.27 บาท`) is as good as this
     * pipeline gets; a bare decimal somewhere on the page is not (it may be a fee, a subtotal or
     * a time). [SafetyGate] refuses to auto-import anything under 0.8.
     */
    private fun amountConfidence(candidate: AmountParser.Candidate): Float = when {
        candidate.hasLabel && candidate.hasCurrency && candidate.hasDecimals -> 0.92f
        candidate.hasLabel && (candidate.hasCurrency || candidate.hasDecimals) -> 0.85f
        candidate.hasLabel -> 0.8f
        candidate.hasCurrency && candidate.hasDecimals -> 0.72f
        else -> 0.6f
    }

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
