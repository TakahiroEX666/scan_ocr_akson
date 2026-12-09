package com.aksonocr.scan.pipeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The gate is the only thing standing between OCR and someone's ledger, so every rule that can
 * block an auto-import is pinned here.
 */
class SafetyGateTest {

    private companion object {
        const val TODAY = "2026-01-20"
    }

    private fun page(confidence: Float = 0.9f) = PageArtifact(
        lines = listOf(
            LineArtifact(
                text = "โอนเงินสำเร็จ",
                box = BoxArtifact(0, 0, 200, 24),
                confidence = confidence,
                normalized = "โอนเงินสำเร็จ",
            ),
        ),
        imageWidth = 400,
        imageHeight = 800,
    )

    private fun draft(
        confirmed: Boolean = true,
        date: String? = "2026-01-14",
        kind: RecordKind = RecordKind.SPENDING,
        payee: String? = "Corner Coffee",
    ) = RecordDraft(
        kind = kind,
        amount = MoneyField(125000, Provenance(FieldSource.PROFILE_RULE, 0.85f, 1)),
        amountConfirmed = confirmed,
        dateIso = date?.let { TextField(it, Provenance(FieldSource.THAI_OCR, 0.9f, 2)) } ?: TextField.EMPTY,
        payee = payee?.let { TextField(it, Provenance(FieldSource.MASKED_ANCHOR, 0.75f, 3)) } ?: TextField.EMPTY,
        // The sender is mandatory in the gate, so every valid slip fixture carries one.
        sender = TextField("วีโรจน์ เฟื่องสินธ์", Provenance(FieldSource.MASKED_ANCHOR, 0.75f, 0)),
    )

    private fun validQr() = QrParse.Parsed(
        SlipQrPayload(
            kind = QrKind.BOT_SLIP_VERIFY,
            bankCode = "014",
            transRef = "A1B2C3D4",
            crcValid = true,
        ),
    )

    private fun stripPage(engineId: String) = PageArtifact(
        lines = listOf(
            LineArtifact(
                text = "วิโรจน์ เฟื่องสินธ์",
                box = BoxArtifact(0, 0, 200, 24),
                confidence = 0.9f,
                engineId = engineId,
                normalized = "วิโรจน์ เฟื่องสินธ์",
            ),
        ),
        imageWidth = 400,
        imageHeight = 800,
    )

    private fun recoveredDraft() = draft(payee = null).copy(
        payee = TextField(
            "วิโรจน์ เฟื่องสินธ์",
            Provenance(FieldSource.MASKED_ANCHOR, 0.75f, 0),
        ),
    )

    @Test
    fun `a slip with no sender cannot be auto imported`() {
        // The app checks the sender against the phone owner's own name, which is how a slip that is
        // not yours gets caught — so a slip that prints no sender has to be reviewed.
        val decided = SafetyGate.decide(
            draft(payee = "Corner Coffee").copy(sender = TextField.EMPTY),
            page(),
            validQr(),
            TODAY,
        )

        assertTrue(decided.reasons.contains(ReasonCode.SENDER_MISSING))
        assertEquals(Decision.DRAFT, decided.decision)
    }

    @Test
    fun `a slip sent by someone else is a draft, not an import`() {
        val decided = SafetyGate.decide(
            draft(payee = "Corner Coffee").copy(
                sender = TextField("สมชาย ใจดี", Provenance(FieldSource.MASKED_ANCHOR, 0.75f, 0)),
            ),
            page(),
            validQr(),
            TODAY,
            ownerNames = listOf("วีโรจน์ เฟื่องสินธ์"),
        )

        assertTrue(decided.reasons.contains(ReasonCode.SENDER_NOT_OWNER))
        assertEquals(Decision.DRAFT, decided.decision)
    }

    @Test
    fun `a slip sent by the owner may auto import`() {
        val decided = SafetyGate.decide(
            draft(payee = "Corner Coffee").copy(
                sender = TextField("วีโรจน์ เฟื่องสินธ์", Provenance(FieldSource.MASKED_ANCHOR, 0.75f, 0)),
            ),
            page(),
            validQr(),
            TODAY,
            ownerNames = listOf("วีโรจน์ เฟื่องสินธ์"),
        )

        assertFalse(decided.reasons.contains(ReasonCode.SENDER_NOT_OWNER))
        assertFalse(decided.reasons.contains(ReasonCode.SENDER_MISSING))
    }

    @Test
    fun `a payee read twice by the two strips may auto import`() {
        val decided = SafetyGate.decide(
            recoveredDraft(),
            stripPage(ENGINE_STRIP_CONFIRMED),
            validQr(),
            TODAY,
        )

        assertTrue(decided.reasons.contains(ReasonCode.PAYEE_CONFIRMED))
        assertFalse(decided.reasons.contains(ReasonCode.PAYEE_FROM_RECOVERY))
    }

    @Test
    fun `a payee read only once by the strip sweep stays a draft`() {
        val decided = SafetyGate.decide(
            recoveredDraft(),
            stripPage(ENGINE_STRIP_RECOVERY),
            validQr(),
            TODAY,
        )

        assertTrue(decided.reasons.contains(ReasonCode.PAYEE_FROM_RECOVERY))
        assertEquals(Decision.DRAFT, decided.decision)
    }

    @Test
    fun `a complete slip with a valid qr is auto ok`() {
        val decided = SafetyGate.decide(draft(), page(), validQr(), TODAY)
        assertEquals(Decision.AUTO_OK, decided.decision)
        assertFalse(decided.reasons.contains(ReasonCode.NEEDS_REVIEW))
        assertTrue(decided.reasons.contains(ReasonCode.AMOUNT_CONFIRMED))
    }

    @Test
    fun `a structurally anchored amount needs no second reading`() {
        val decided = SafetyGate.decide(
            draft(confirmed = false).copy(amountStructurallyAnchored = true),
            page(),
            validQr(),
            TODAY,
        )
        assertEquals(Decision.AUTO_OK, decided.decision)
        assertTrue(decided.reasons.contains(ReasonCode.AMOUNT_STRUCTURAL))
        assertFalse(decided.reasons.contains(ReasonCode.AMOUNT_UNCONFIRMED))
    }

    @Test
    fun `a fallback date always keeps the record as a draft`() {
        val decided = SafetyGate.decide(
            draft().copy(
                dateIso = TextField("2026-01-14", Provenance(FieldSource.FILE_DATE, 0.35f, -1)),
            ),
            page(),
            validQr(),
            TODAY,
        )
        assertEquals(Decision.DRAFT, decided.decision)
        assertTrue(decided.reasons.contains(ReasonCode.DATE_FROM_FILE))
    }

    @Test
    fun `an unconfirmed amount is never auto imported`() {
        val decided = SafetyGate.decide(draft(confirmed = false), page(), validQr(), TODAY)
        assertEquals(Decision.DRAFT, decided.decision)
        assertTrue(decided.reasons.contains(ReasonCode.AMOUNT_UNCONFIRMED))
    }

    @Test
    fun `a missing amount blocks auto import`() {
        val decided = SafetyGate.decide(draft().copy(amount = MoneyField.EMPTY), page(), validQr(), TODAY)
        assertEquals(Decision.DRAFT, decided.decision)
        assertTrue(decided.reasons.contains(ReasonCode.AMOUNT_MISSING))
    }

    @Test
    fun `a future date blocks auto import`() {
        val decided = SafetyGate.decide(draft(date = "2099-01-01"), page(), validQr(), TODAY)
        assertEquals(Decision.DRAFT, decided.decision)
        assertTrue(decided.reasons.contains(ReasonCode.DATE_IN_FUTURE))
    }

    @Test
    fun `a missing date blocks auto import`() {
        val decided = SafetyGate.decide(draft(date = null), page(), validQr(), TODAY)
        assertEquals(Decision.DRAFT, decided.decision)
        assertTrue(decided.reasons.contains(ReasonCode.DATE_MISSING))
    }

    @Test
    fun `a qr with a broken crc blocks auto import`() {
        val brokenQr = QrParse.Parsed(
            SlipQrPayload(QrKind.BOT_SLIP_VERIFY, "014", "A1B2C3D4", crcValid = false),
        )
        val decided = SafetyGate.decide(draft(), page(), brokenQr, TODAY)
        assertEquals(Decision.DRAFT, decided.decision)
        assertTrue(decided.reasons.contains(ReasonCode.QR_CRC_INVALID))
    }

    @Test
    fun `an unknown direction blocks auto import`() {
        val decided = SafetyGate.decide(draft(kind = RecordKind.UNKNOWN), page(), validQr(), TODAY)
        assertEquals(Decision.DRAFT, decided.decision)
        assertTrue(decided.reasons.contains(ReasonCode.DIRECTION_GUESSED))
    }

    @Test
    fun `a low confidence page blocks auto import`() {
        val decided = SafetyGate.decide(draft(), page(confidence = 0.4f), validQr(), TODAY)
        assertEquals(Decision.DRAFT, decided.decision)
        assertTrue(decided.reasons.contains(ReasonCode.LOW_PAGE_CONFIDENCE))
    }

    @Test
    fun `a missing payee blocks auto import`() {
        val decided = SafetyGate.decide(draft(payee = null), page(), validQr(), TODAY)
        assertEquals(Decision.DRAFT, decided.decision)
        assertTrue(decided.reasons.contains(ReasonCode.PAYEE_MISSING))
    }

    @Test
    fun `a receipt whose totals disagree is held back`() {
        val receipt = draft().copy(
            subtotal = MoneyField(100000, Provenance(FieldSource.RECEIPT_TOTAL, 0.85f, 4)),
            amountConfirmed = false,
        )
        val decided = SafetyGate.decide(receipt, page(), validQr(), TODAY, isReceipt = true)
        assertEquals(Decision.DRAFT, decided.decision)
        assertTrue(decided.reasons.contains(ReasonCode.RECEIPT_TOTALS_MISMATCH))
    }

    @Test
    fun `a record without readable text is rejected`() {
        val rejected = SafetyGate.reject(PageArtifact(), listOf(ReasonCode.DOC_TYPE_UNKNOWN))
        assertEquals(Decision.REJECT, rejected.decision)
        assertTrue(rejected.reasons.contains(ReasonCode.NO_TEXT))
    }

    @Test
    fun `unsafeAutoOk is true only for an auto ok without confirmation`() {
        val unsafe = RunRecord(
            records = listOf(
                DecidedRecord(
                    record = draft(confirmed = false),
                    decision = Decision.AUTO_OK,
                    reasons = listOf(ReasonCode.AMOUNT_UNCONFIRMED),
                ),
            ),
        )
        assertTrue(unsafe.unsafeAutoOk)
        assertFalse(RunRecord().unsafeAutoOk)
    }
}
