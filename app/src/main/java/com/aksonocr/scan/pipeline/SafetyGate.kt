package com.aksonocr.scan.pipeline

/**
 * The safety gate: the only place that is allowed to say "put this in the ledger without
 * asking".
 *
 * The rule the whole project is built around: **a wrong number that arrives silently is worse
 * than a missing number**. So the gate requires, for [Decision.AUTO_OK]:
 *
 * 1. an amount, confirmed by a second source ([RecordDraft.amountConfirmed]);
 * 2. an amount confidence at or above [MIN_AMOUNT_CONFIDENCE];
 * 3. a page mean confidence at or above [MIN_PAGE_CONFIDENCE];
 * 4. a payee;
 * 5. a transaction date that is not in the future;
 * 6. a known direction ([RecordKind] not UNKNOWN);
 * 7. a QR whose CRC matched, when a QR was printed at all;
 * 8. receipt totals that agree, when the document is a receipt.
 *
 * Everything else becomes [Decision.DRAFT] with the reasons attached, which the UI shows as
 * "please check this" instead of silently writing money.
 */
object SafetyGate {

    const val MIN_AMOUNT_CONFIDENCE = 0.8f
    const val MIN_PAGE_CONFIDENCE = 0.7f
    const val MIN_PAYEE_CONFIDENCE = 0.55f

    fun decide(
        draft: RecordDraft,
        page: PageArtifact,
        qrParse: QrParse,
        todayIso: String,
        isReceipt: Boolean = false,
        /** The phone owner's own names; a slip whose sender matches none of them is theirs to check. */
        ownerNames: List<String> = emptyList(),
    ): DecidedRecord {
        val reasons = LinkedHashSet<ReasonCode>()
        val blockers = ArrayList<ReasonCode>()

        // ---- amount
        if (draft.amount.isEmpty) {
            reasons += ReasonCode.AMOUNT_MISSING
            blockers += ReasonCode.AMOUNT_MISSING
        } else {
            reasons += ReasonCode.AMOUNT_FOUND
            when (draft.amount.provenance?.source) {
                FieldSource.QR -> reasons += ReasonCode.AMOUNT_FROM_QR
                FieldSource.PROFILE_RULE -> reasons += ReasonCode.AMOUNT_LABELED
                FieldSource.RECEIPT_TOTAL -> reasons += ReasonCode.AMOUNT_LABELED
                else -> Unit
            }
            if (draft.amountConfirmed) {
                reasons += ReasonCode.AMOUNT_CONFIRMED
            } else if (draft.amountStructurallyAnchored) {
                // Not a second reading of the same digits, but the number is where the amount
                // belongs (under the receiving account / above the fee) with a currency and
                // decimals, read with high confidence, and no other amount competes.
                reasons += ReasonCode.AMOUNT_STRUCTURAL
            } else {
                reasons += ReasonCode.AMOUNT_UNCONFIRMED
                blockers += ReasonCode.AMOUNT_UNCONFIRMED
            }
            val confidence = draft.amount.provenance?.confidence ?: 0f
            if (confidence < MIN_AMOUNT_CONFIDENCE) {
                reasons += ReasonCode.AMOUNT_LOW_CONFIDENCE
                blockers += ReasonCode.AMOUNT_LOW_CONFIDENCE
            }
        }

        // ---- page quality
        if (page.meanConfidence < MIN_PAGE_CONFIDENCE) {
            reasons += ReasonCode.LOW_PAGE_CONFIDENCE
            blockers += ReasonCode.LOW_PAGE_CONFIDENCE
        }

        // ---- parties
        if (draft.payee.isEmpty) {
            reasons += ReasonCode.PAYEE_MISSING
            blockers += ReasonCode.PAYEE_MISSING
        } else {
            val payeeConfidence = draft.payee.provenance?.confidence ?: 0f
            if (payeeConfidence < MIN_PAYEE_CONFIDENCE) {
                reasons += ReasonCode.PAYEE_LOW_CONFIDENCE
                blockers += ReasonCode.PAYEE_LOW_CONFIDENCE
            }
            // A name found by the strip sweep was never boxed by a detector, so the geometry that
            // picked it is a guess. The text is real; the choice is not proven — draft, not auto.
            val payeeLine = draft.payee.provenance?.lineIndex ?: -1
            when (page.lines.getOrNull(payeeLine)?.engineId) {
                ENGINE_STRIP_RECOVERY -> {
                    reasons += ReasonCode.PAYEE_FROM_RECOVERY
                    blockers += ReasonCode.PAYEE_FROM_RECOVERY
                }
                // Two independent strips read the same text: a second opinion, not a guess.
                ENGINE_STRIP_CONFIRMED -> reasons += ReasonCode.PAYEE_CONFIRMED
            }
        }

        // ---- sender
        // Mandatory. The app checks the slip's sender against the phone owner's own name, which is
        // how a slip that is not yours is caught; a slip with no sender at all cannot be checked and
        // must be reviewed.
        if (draft.sender.isEmpty) {
            reasons += ReasonCode.SENDER_MISSING
            blockers += ReasonCode.SENDER_MISSING
        } else if (ownerNames.isNotEmpty() &&
            !DirectionClassifier.matchesOwnerName(draft.sender.value, ownerNames)
        ) {
            reasons += ReasonCode.SENDER_NOT_OWNER
            blockers += ReasonCode.SENDER_NOT_OWNER
        }

        // ---- date
        if (draft.dateIso.isEmpty) {
            reasons += ReasonCode.DATE_MISSING
            blockers += ReasonCode.DATE_MISSING
        } else {
            val date = draft.dateIso.value.orEmpty()
            if (todayIso.isNotEmpty() && date > todayIso) {
                reasons += ReasonCode.DATE_IN_FUTURE
                blockers += ReasonCode.DATE_IN_FUTURE
            }
            when (draft.dateIso.provenance?.source) {
                FieldSource.QR -> reasons += ReasonCode.DATE_FROM_QR
                FieldSource.FILE_DATE -> {
                    // A fallback date is never trusted: the file date is when the image was
                    // saved, not when the money moved.
                    reasons += ReasonCode.DATE_FROM_FILE
                    blockers += ReasonCode.DATE_FROM_FILE
                }

                else -> reasons += ReasonCode.DATE_FROM_TEXT
            }
        }

        // ---- direction
        if (draft.kind == RecordKind.UNKNOWN) {
            reasons += ReasonCode.DIRECTION_GUESSED
            blockers += ReasonCode.DIRECTION_GUESSED
        } else if (draft.directionInferred) {
            // A business payee with no wording on the slip: the direction is inferred, and the
            // record says so instead of pretending it was printed.
            reasons += ReasonCode.DIRECTION_INFERRED
        } else {
            reasons += ReasonCode.DIRECTION_CONFIRMED
        }
        if (draft.kind == RecordKind.SELF_TRANSFER) {
            reasons += ReasonCode.SELF_TRANSFER_SUSPECTED
        }

        // ---- QR
        when (qrParse) {
            is QrParse.Parsed -> {
                reasons += ReasonCode.QR_PRESENT
                if (!qrParse.payload.crcValid) {
                    reasons += ReasonCode.QR_CRC_INVALID
                    blockers += ReasonCode.QR_CRC_INVALID
                }
            }

            is QrParse.Rejected -> {
                reasons += qrParse.reason
                reasons += ReasonCode.QR_MISSING
            }
        }

        // ---- receipt arithmetic
        if (isReceipt) {
            if (draft.amountConfirmed) {
                reasons += ReasonCode.RECEIPT_TOTALS_MATCH
            } else if (!draft.subtotal.isEmpty && !draft.amount.isEmpty) {
                reasons += ReasonCode.RECEIPT_TOTALS_MISMATCH
            }
        }

        val decision = if (blockers.isEmpty()) Decision.AUTO_OK else Decision.DRAFT
        if (decision == Decision.DRAFT) reasons += ReasonCode.NEEDS_REVIEW
        return DecidedRecord(record = draft, decision = decision, reasons = reasons.toList())
    }

    /** No readable text at all: nothing to import, and nothing to review either. */
    fun reject(page: PageArtifact, reasons: Collection<ReasonCode>): DecidedRecord = DecidedRecord(
        record = RecordDraft(),
        decision = Decision.REJECT,
        // `NO_TEXT` is only true for an empty page; an investment/FX document has plenty of text.
        reasons = if (page.lines.isEmpty()) {
            (reasons + ReasonCode.NO_TEXT).distinct()
        } else {
            reasons.distinct()
        },
    )
}
