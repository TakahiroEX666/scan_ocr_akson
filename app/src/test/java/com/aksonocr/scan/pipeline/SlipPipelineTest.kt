package com.aksonocr.scan.pipeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end test of the finance pipeline on the **layout of a real make by KBank slip**
 * (the person, the shop and the reference here are synthetic):
 *
 * ```text
 * ชำระเงินสำเร็จ                        make by KBank
 * 08 ธ.ค. 2569 00:49
 *
 * วีโรจน์ เ
 * XXX-X-X2914-X
 * 2C2P (THAILAND) CO.LTD.
 * XXX-X-XXXXXX3561-X
 *
 * จำนวน
 * 587.27 บาท
 * ค่าธรรมเนียม
 * 0.00 บาท
 *
 * เลขที่รายการ: 0463425o9dpr0oclPqgR
 * ```
 *
 * Two things in that layout used to break the parser and are pinned here:
 * * the amount label (`จำนวน`) sits on the line **above** its value;
 * * the date is a Thai month abbreviation with a Buddhist-era year (`ธ.ค. 2569`).
 */
class SlipPipelineTest {

    private companion object {
        /** A BOT Slip-Verify Mini-QR for bank 004 with a valid CRC (synthetic reference). */
        const val BOT_QR = "0041000600000101030040220MAKE00000000000000015102TH9104EA79"

        const val TODAY = "2026-12-08"

        const val AMOUNT_LABEL_LINE = "จำนวน"
    }

    private fun line(text: String, top: Int, bottom: Int = top + 36): LineArtifact = LineArtifact(
        text = text,
        box = BoxArtifact(40, top, 900, bottom),
        confidence = 0.92f,
        geometricConfidence = 0.9f,
        normalized = ThaiText.normalize(text),
    )

    private fun makeSlip(): PageArtifact = PageArtifact(
        lines = listOf(
            line("ชำระเงินสำเร็จ", 40),
            line("08 ธ.ค. 2569 00:49", 100),
            line("วีโรจน์ เ", 220),
            line("XXX-X-X2914-X", 270),
            line("2C2P (THAILAND) CO.LTD.", 430),
            line("XXX-X-XXXXXX3561-X", 480),
            line(AMOUNT_LABEL_LINE, 590),
            line("587.27 บาท", 640),
            line("ค่าธรรมเนียม", 700),
            line("0.00 บาท", 750),
            line("เลขที่รายการ: 0463425o9dpr0oclPqgR", 820),
        ),
        imageWidth = 1000,
        imageHeight = 1000,
        qrRaw = BOT_QR,
        versions = EngineVersions(recognizer = "test/1", detector = "test"),
    )

    @Test
    fun `the make slip becomes one auto ok spending record`() {
        val run = FinancePipeline.analyze(makeSlip(), todayIso = TODAY)

        assertEquals(DocType.SLIP, run.docType)
        assertEquals(1, run.records.size)

        val decided = run.records.first()
        assertEquals(Decision.AUTO_OK, decided.decision)
        assertFalse(decided.reasons.contains(ReasonCode.NEEDS_REVIEW))
        assertFalse(decided.reasons.contains(ReasonCode.AMOUNT_UNCONFIRMED))
        assertTrue(decided.reasons.contains(ReasonCode.AMOUNT_CONFIRMED))

        val record = decided.record
        assertEquals(RecordKind.SPENDING, record.kind)
        assertEquals(58727L, record.amount.satang)
        // The label is on the line above, so it still counts as a labelled amount.
        assertEquals(FieldSource.PROFILE_RULE, record.amount.provenance?.source)
        assertTrue((record.amount.provenance?.confidence ?: 0f) >= 0.9f)

        assertEquals("2026-12-08", record.dateIso.value)
        assertEquals("00:49", record.timeText.value)
        assertEquals("2C2P (THAILAND) CO.LTD.", record.payee.value)
        assertEquals("วีโรจน์ เ", record.sender.value)
        assertEquals("2914", record.accountLast4.value)
        assertEquals("MAKE0000000000000001", record.ref.value)
        assertFalse(run.unsafeAutoOk)
    }

    @Test
    fun `without the amount label the same slip is a draft, never unsafe`() {
        // The amount is still read (587.27) but nothing confirms it any more.
        val page = makeSlip().copy(
            qrRaw = null,
            lines = makeSlip().lines.filter { it.text != AMOUNT_LABEL_LINE },
        )
        val run = FinancePipeline.analyze(page, todayIso = TODAY)

        val decided = run.records.first()
        assertEquals(Decision.DRAFT, decided.decision)
        assertTrue(decided.reasons.contains(ReasonCode.AMOUNT_UNCONFIRMED))
        assertTrue(decided.reasons.contains(ReasonCode.NEEDS_REVIEW))
        assertEquals(58727L, decided.record.amount.satang)
        assertFalse(run.unsafeAutoOk)
    }

    @Test
    fun `a date after today still blocks the auto import`() {
        val page = makeSlip()
        // Read the same slip on a day before its own date: a misread digit looks exactly like this.
        val run = FinancePipeline.analyze(page, todayIso = "2026-12-01")

        val decided = run.records.first()
        assertEquals(Decision.DRAFT, decided.decision)
        assertTrue(decided.reasons.contains(ReasonCode.DATE_IN_FUTURE))
    }
}
