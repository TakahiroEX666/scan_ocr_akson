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
        /** A date to fall back on when the slip's own date cannot be read at all. */
        fallbackDateIso: String? = null,
        /** The person's known entities, used to label the record (`พ่อ`, `7-Eleven`). */
        entities: List<KnownEntity> = emptyList(),
    ): RunRecord {
        val normalized = page.withNormalizedLines()
        val qrParse = SlipQr.parse(normalized.qrRaw)
        val qr = (qrParse as? QrParse.Parsed)?.payload
        val classification = DocClassifier.classify(normalized, qrParse)
        val reasons = LinkedHashSet(classification.reasons)
        // A bank code the table does not know is reported, not silently swallowed.
        qr?.bankCode?.let { code ->
            if (Banks.byCode(code) == null) reasons += ReasonCode.UNKNOWN_BANK_CODE
        }

        if (normalized.lines.isEmpty() || classification.reasons.contains(ReasonCode.NON_SLIP_DOCUMENT)) {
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
                val entries = normalized.normalizedEntries
                val draft = RecordExtractor.slipRecord(
                    page = normalized,
                    profile = classification.profile,
                    qr = qr,
                    todayIso = todayIso,
                    ownerNames = ownerNames,
                    lines = entries.map { it.first },
                    lineConfidences = entries.map { it.second },
                    fallbackDateIso = fallbackDateIso,
                )
                listOf(SafetyGate.decide(draft, normalized, qrParse, todayIso, ownerNames = ownerNames))
            }

            DocType.RECEIPT -> {
                val draft = ReceiptExtractor.record(
                    page = normalized,
                    todayIso = todayIso,
                    ownerNames = ownerNames,
                    fallbackDateIso = fallbackDateIso,
                )
                listOf(
                    SafetyGate.decide(
                        draft,
                        normalized,
                        qrParse,
                        todayIso,
                        isReceipt = true,
                        ownerNames = ownerNames,
                    ),
                )
            }

            DocType.STATEMENT -> statementRecords(
                normalized,
                qrParse,
                qr,
                todayIso,
                ownerNames,
                fallbackDateIso,
            )

            DocType.ID_CARD -> emptyList()

            DocType.UNKNOWN -> {
                // Something with an amount but no recognisable layout: still worth showing as a
                // draft, never as an auto-imported record.
                val amounts = AmountParser.candidates(normalized.normalizedLines)
                if (amounts.isEmpty()) {
                    listOf(SafetyGate.reject(normalized, classification.reasons))
                } else {
                    val entries = normalized.normalizedEntries
                    val draft = RecordExtractor.slipRecord(
                        page = normalized,
                        profile = classification.profile,
                        qr = qr,
                        todayIso = todayIso,
                        ownerNames = ownerNames,
                        lines = entries.map { it.first },
                        lineConfidences = entries.map { it.second },
                        fallbackDateIso = fallbackDateIso,
                    )
                    val decidedRecord = SafetyGate.decide(draft, normalized, qrParse, todayIso, ownerNames = ownerNames)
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
        val records = enrich(decided, entities)

        val notes = buildList {
            addAll(buildNotes(normalized, classification))
            addAll(bankNotes(qr))
            // The extractor's own reasoning (amount evidence, candidates, provenance lines).
            records.firstOrNull()?.record?.diagnostics?.let { addAll(it) }
            // Why a date is missing (or guessed) matters more than the fact itself: show the lines
            // that look like one so the lab log has something to go on.
            val needsDateHelp = records.none { !it.record.dateIso.isEmpty } ||
                records.any { it.record.dateIso.provenance?.source == FieldSource.FILE_DATE }
            if (needsDateHelp) addAll(dateHints(normalized))
        }

        return RunRecord(
            inputHash = inputHash,
            docType = classification.docType,
            page = normalized,
            qr = qr,
            profileId = classification.profile?.id,
            records = records,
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
        fallbackDateIso: String?,
    ): List<DecidedRecord> {
        val rows = RowSegmenter.transactionRows(page).take(MAX_RECORDS)
        if (rows.isEmpty()) {
            val entries = page.normalizedEntries
            val draft = RecordExtractor.slipRecord(
                page = page,
                profile = SlipProfiles.match(page.normalizedLines, qr),
                qr = qr,
                todayIso = todayIso,
                ownerNames = ownerNames,
                lines = entries.map { it.first },
                lineConfidences = entries.map { it.second },
                fallbackDateIso = fallbackDateIso,
            )
            return listOf(SafetyGate.decide(draft, page, qrParse, todayIso, ownerNames = ownerNames))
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
                fallbackDateIso = fallbackDateIso,
            )
            SafetyGate.decide(draft, page, qrParse, todayIso, ownerNames = ownerNames)
        }
    }

    /**
     * Attaches the dataset label and the one-line explanation to every record.
     *
     * A resolution never changes a decision: it is an annotation built from the person's own known
     * entities, so a record that is a draft stays a draft.
     */
    private fun enrich(records: List<DecidedRecord>, entities: List<KnownEntity>): List<DecidedRecord> =
        records.map { decided ->
            val resolution = EntityResolver.resolve(decided.record, entities)
            decided.copy(
                record = decided.record.copy(
                    resolution = resolution,
                    description = Descriptions.describe(decided.record, resolution),
                ),
            )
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

    /** `bank=004 KBANK ธนาคารกสิกรไทย` when the QR named a bank we know. */
    private fun bankNotes(qr: SlipQrPayload?): List<String> {
        val code = qr?.bankCode ?: return emptyList()
        val described = Banks.describe(code) ?: return listOf("bank=??? ($code) — unknown BOT code")
        val notes = ArrayList<String>()
        notes += "bank=$described"
        qr.warnings.forEach { notes += "qr-warning: $it" }
        return notes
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
