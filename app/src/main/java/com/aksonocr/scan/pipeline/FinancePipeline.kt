package com.aksonocr.scan.pipeline

/**
 * The finance pipeline: `PageArtifact` (+ its QR) in, [RunRecord] out.
 *
 * It is a pure function on purpose — no Android types, no I/O, no clock — so the lab can replay
 * a stored page without a device and the unit tests can drive it directly. Everything
 * environment specific (today's date, the person's own names) is passed in.
 *
 * Stages:
 * 1. [SlipQr.parse] — machine-readable identity, if the slip printed a QR.
 * 2. [DocClassifier] — slip / receipt / statement / ID card / unknown.
 * 3. [RecordExtractor] or [ReceiptExtractor] or [RowSegmenter] — the records.
 * 4. [SafetyGate] — auto-import, draft, or reject, with reasons.
 */
object FinancePipeline {

    const val VERSION: String = PIPELINE_VERSION

    /** Guard against a pathological screenshot turning into hundreds of records. */
    private const val MAX_RECORDS = 60

    fun analyze(
        page: PageArtifact,
        todayIso: String,
        ownerNames: List<String> = emptyList(),
        inputHash: String = "",
        createdAtEpochMs: Long = 0L,
    ): RunRecord {
        val normalized = page.withNormalizedLines()
        val qrParse = SlipQr.parse(normalized.qrRaw)
        val qr = (qrParse as? QrParse.Parsed)?.payload
        val classification = DocClassifier.classify(normalized, qrParse)
        val reasons = LinkedHashSet(classification.reasons)

        if (normalized.lines.isEmpty()) {
            return RunRecord(
                inputHash = inputHash,
                docType = classification.docType,
                page = normalized,
                qr = qr,
                profileId = classification.profile?.id,
                records = listOf(SafetyGate.reject(normalized, classification.reasons)),
                reasons = reasons.toList(),
                createdAtEpochMs = createdAtEpochMs,
                versions = normalized.versions,
            )
        }

        val decided = when (classification.docType) {
            DocType.SLIP -> {
                val draft = RecordExtractor.slipRecord(
                    page = normalized,
                    profile = classification.profile,
                    qr = qr,
                    todayIso = todayIso,
                    ownerNames = ownerNames,
                )
                listOf(SafetyGate.decide(draft, normalized, qrParse, todayIso))
            }

            DocType.RECEIPT -> {
                val draft = ReceiptExtractor.record(normalized, todayIso, ownerNames)
                listOf(SafetyGate.decide(draft, normalized, qrParse, todayIso, isReceipt = true))
            }

            DocType.STATEMENT -> statementRecords(normalized, qrParse, qr, todayIso, ownerNames)

            DocType.ID_CARD -> emptyList()

            DocType.UNKNOWN -> {
                // Something with an amount but no recognisable layout: still worth showing as a
                // draft, never as an auto-imported record.
                val amounts = AmountParser.candidates(normalized.normalizedLines)
                if (amounts.isEmpty()) {
                    listOf(SafetyGate.reject(normalized, classification.reasons))
                } else {
                    val draft = RecordExtractor.slipRecord(
                        page = normalized,
                        profile = classification.profile,
                        qr = qr,
                        todayIso = todayIso,
                        ownerNames = ownerNames,
                    )
                    val decidedRecord = SafetyGate.decide(draft, normalized, qrParse, todayIso)
                    listOf(
                        decidedRecord.copy(
                            decision = Decision.DRAFT,
                            reasons = (decidedRecord.reasons + ReasonCode.DOC_TYPE_UNKNOWN).distinct(),
                        ),
                    )
                }
            }
        }

        if (decided.size > 1) reasons += ReasonCode.MULTIPLE_RECORDS
        reasons += classification.reasons

        val notes = buildList {
            addAll(buildNotes(normalized, classification))
            // Why a date is missing matters more than that it is missing: show the lines that
            // look like one so the lab log (and the next parser fix) has something to go on.
            if (decided.none { !it.record.dateIso.isEmpty }) {
                addAll(dateHints(normalized))
            }
        }

        return RunRecord(
            inputHash = inputHash,
            docType = classification.docType,
            page = normalized,
            qr = qr,
            profileId = classification.profile?.id,
            records = decided,
            reasons = reasons.toList(),
            createdAtEpochMs = createdAtEpochMs,
            versions = normalized.versions,
            notes = notes,
        )
    }

    /**
     * A screenshot of a transaction list: one draft per visual row. When no row looks like a
     * transaction (a header-only screenshot, or a layout the segmenter does not know yet), the
     * page is treated as a single record so nothing is silently lost.
     */
    private fun statementRecords(
        page: PageArtifact,
        qrParse: QrParse,
        qr: SlipQrPayload?,
        todayIso: String,
        ownerNames: List<String>,
    ): List<DecidedRecord> {
        val rows = RowSegmenter.transactionRows(page).take(MAX_RECORDS)
        if (rows.isEmpty()) {
            val draft = RecordExtractor.slipRecord(
                page = page,
                profile = SlipProfiles.match(page.normalizedLines, qr),
                qr = qr,
                todayIso = todayIso,
                ownerNames = ownerNames,
            )
            return listOf(SafetyGate.decide(draft, page, qrParse, todayIso))
        }
        return rows.mapIndexed { index, row ->
            val draft = RecordExtractor.slipRecord(
                page = page,
                profile = SlipProfiles.match(page.normalizedLines, qr),
                qr = null,
                todayIso = todayIso,
                ownerNames = ownerNames,
                lines = row.texts,
                index = index,
            )
            SafetyGate.decide(draft, page, qrParse, todayIso)
        }
    }

    private fun buildNotes(page: PageArtifact, classification: DocClassifier.Result): List<String> =
        buildList {
            if (page.errors.isNotEmpty()) {
                addAll(page.errors.map { "${it.stage}: ${it.message}" })
            }
            classification.profile?.let { add("profile=${it.id} (${it.displayName})") }
            if (page.upsideDown) add("read upside down (180°)")
            page.qrRaw?.let { add("qr=${it.take(24)}…") }
        }

    /** Up to three lines that carry a digit and a separator, i.e. plausible date lines. */
    private fun dateHints(page: PageArtifact): List<String> = page.normalizedLines
        .filter { line ->
            line.any { it.isDigit() } &&
                (line.contains('/') || line.contains('-') || line.contains(':') || line.contains('.'))
        }
        .take(3)
        .map { "date-like: $it" }
}
