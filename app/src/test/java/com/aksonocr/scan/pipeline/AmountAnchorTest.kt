package com.aksonocr.scan.pipeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What makes a label-less amount trustworthy enough to import.
 *
 * During the 36-slip round nine slips were read perfectly and still blocked: the amount sat in its
 * slot (`90.00` above `ค่าธรรมเนียม 0.00`) but the rules demanded a currency marker that e-wallet and
 * top-up slips never print, and an integer terminal id (`5700`) beside the real `61.00` counted as a
 * competing amount. These tests pin the evidence that is accepted — and the evidence that is not.
 */
class AmountAnchorTest {

    private companion object {
        const val TODAY = "2026-04-08"
    }

    private fun line(
        text: String,
        top: Int,
        confidence: Float = 0.95f,
        left: Int = 40,
        right: Int = 900,
        bottom: Int = top + 36,
    ): LineArtifact = LineArtifact(
        text = text,
        box = BoxArtifact(left, top, right, bottom),
        confidence = confidence,
        geometricConfidence = confidence,
        normalized = ThaiText.normalize(text),
    )

    private fun page(vararg lines: LineArtifact) = PageArtifact(
        lines = lines.toList(),
        imageWidth = 1000,
        imageHeight = 1400,
    )

    private fun decided(page: PageArtifact) = FinancePipeline.analyze(page, todayIso = TODAY).records.first()

    /** Everything a slip needs except the amount evidence under test. */
    private fun header(): List<LineArtifact> = listOf(
        line("ชำระเงินสำเร็จ", 40),
        line("08 เม.ย. 2569 12:52", 100),
        line("นาย ชาโลม อินช้อย", 200),
        line("XXX-X-XX783-2", 240),
        // A reference line between the account and the amount: without it the mask sits directly
        // above the amount and `underMask` anchors everything, which is not what these tests probe.
        line("รหัสอ้างอิง: 260422082917585029", 300),
    )

    @Test
    fun `a decimals-only amount above the fee label is structural`() {
        // A top-up slip prints `90.00` and `ค่าธรรมเนียม 0.00` — no ฿, no label.
        val page = page(*header().toTypedArray(), line("90.00", 400, 0.98f), line("ค่าธรรมเนียม 0.00", 450))

        val decided = decided(page)

        assertTrue(decided.reasons.contains(ReasonCode.AMOUNT_STRUCTURAL))
        assertFalse(decided.reasons.contains(ReasonCode.AMOUNT_UNCONFIRMED))
        assertEquals(9000L, decided.record.amount.satang)
    }

    @Test
    fun `a decimals-only amount above the qr caption is structural`() {
        // The SCB bill slip whose label was distorted into `ncnu`.
        val page = page(
            *header().toTypedArray(),
            line("ncnu", 380),
            line("60.00", 400, 0.99f),
            line("ผู้รับเงินสามารถสแกนคิวอาร์โค้ดนี้เพื่อ", 450),
        )

        val decided = decided(page)

        assertTrue(decided.reasons.contains(ReasonCode.AMOUNT_STRUCTURAL))
        assertEquals(6000L, decided.record.amount.satang)
    }

    @Test
    fun `an integer terminal id does not compete with the amount`() {
        // EDC slip: `5700` is a terminal id, `61.00` is the amount.
        val page = page(
            *header().toTypedArray(),
            line("5700", 380),
            line("61.00", 420, 0.98f),
            line("ค่าธรรมเนียม 0.00", 460),
        )

        val decided = decided(page)

        assertTrue(decided.reasons.contains(ReasonCode.AMOUNT_STRUCTURAL))
        assertEquals(6100L, decided.record.amount.satang)
    }

    @Test
    fun `a second decimal amount keeps the slot contested`() {
        // Two numbers that could both be money: the slot is contested, so it stays a draft.
        val page = page(
            *header().toTypedArray(),
            line("1,000.00", 380, 0.98f),
            line("61.00", 420, 0.98f),
            line("ค่าธรรมเนียม 0.00", 460),
        )

        val decided = decided(page)

        assertTrue(decided.reasons.contains(ReasonCode.AMOUNT_UNCONFIRMED))
    }

    @Test
    fun `a label boxed on its own row labels the amount`() {
        // ML Kit boxes `จำนวนเงิน` and `60.00` separately even though they are one printed row, so
        // the pairing rule is tested on its own instead of through the whole pipeline.
        val page = page(
            line("จำนวนเงิน", 400, left = 40, right = 300),
            line("60.00", 402, 0.98f, left = 700, right = 900),
        )

        assertTrue(RecordExtractor.hasLabelOnSameRow(page, 1))
        assertFalse(RecordExtractor.hasLabelOnSameRow(page, 0))
    }

    @Test
    fun `a balance label on the same row does not label the amount`() {
        // `ยอดเงินคงเหลือ` shares the row with its own number; it must never vouch for it.
        val page = page(
            line("ยอดเงินคงเหลือ", 400, left = 40, right = 300),
            line("60.00", 402, 0.98f, left = 700, right = 900),
        )

        assertFalse(RecordExtractor.hasLabelOnSameRow(page, 1))
    }

    @Test
    fun `a bare amount with no slot evidence stays unconfirmed`() {
        // Currency and decimals, but nothing positional: the old behaviour, kept on purpose.
        val page = page(*header().toTypedArray(), line("587.27 บาท", 400, 0.98f))

        val decided = decided(page)

        assertTrue(decided.reasons.contains(ReasonCode.AMOUNT_UNCONFIRMED))
        assertEquals(58727L, decided.record.amount.satang)
        assertFalse(decided.reasons.contains(ReasonCode.AMOUNT_STRUCTURAL))
    }
}
