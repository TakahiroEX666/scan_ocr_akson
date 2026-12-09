package com.aksonocr.scan.pipeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end tests on the **layout of a real make by KBank slip** (the person, the shop and the
 * reference here are synthetic):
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
 * จำนวน            ← ML Kit often drops this small grey label completely
 * 587.27 บาท
 * ค่าธรรมเนียม
 * 0.00 บาท
 *
 * เลขที่รายการ: 0463425o9dpr0oclPqgR
 * ```
 *
 * Three things from the real device run are pinned here:
 * 1. the amount label sits on the line **above** its value;
 * 2. the label line may be missing entirely, so the amount slot (under the account / above the
 *    fee) has to carry the decision;
 * 3. a misread date digit must never become a trusted date.
 */
class SlipPipelineTest {

    private companion object {
        /** A BOT Slip-Verify Mini-QR for bank 004 with a valid CRC (synthetic reference). */
        const val BOT_QR = "0041000600000101030040220MAKE00000000000000015102TH9104EA79"

        const val TODAY = "2026-12-08"

        /** The amount line is read confidently on a real slip (0.95–0.99 in the lab runs). */
        const val AMOUNT_CONFIDENCE = 0.98f
    }

    private fun line(
        text: String,
        top: Int,
        confidence: Float = 0.92f,
        bottom: Int = top + 36,
    ): LineArtifact = LineArtifact(
        text = text,
        box = BoxArtifact(40, top, 900, bottom),
        confidence = confidence,
        geometricConfidence = confidence,
        normalized = ThaiText.normalize(text),
    )

    /** The full slip, exactly as the device read it (including the missing `จำนวน`). */
    private fun makeSlip(withAmountLabel: Boolean = false, withFee: Boolean = true): PageArtifact {
        val lines = ArrayList<LineArtifact>()
        lines += line("ชำระเงินสำเร็จ", 40)
        lines += line("08 ธ.ค. 2569 00:49", 100)
        lines += line("วีโรจน์ เ", 220)
        lines += line("XXX-X-X2914-X", 270)
        lines += line("2C2P (THAILAND) CO.LTD.", 430)
        lines += line("XXX-X-XXXXXX3561-X", 480)
        if (withAmountLabel) lines += line("จำนวน", 590)
        lines += line("587.27 บาท", 640, confidence = AMOUNT_CONFIDENCE)
        if (withFee) {
            lines += line("ค่าธรรมเนียม", 700)
            lines += line("0.00 บาท", 750)
        }
        lines += line("เลขที่รายการ: 0463425o9dpr0oclPqgR", 820)
        return PageArtifact(
            lines = lines,
            imageWidth = 1000,
            imageHeight = 1000,
            qrRaw = BOT_QR,
            versions = EngineVersions(recognizer = "test/1", detector = "test"),
        )
    }

    @Test
    fun `the labelled slip becomes one auto ok spending record`() {
        val run = FinancePipeline.analyze(makeSlip(withAmountLabel = true), todayIso = TODAY)

        assertEquals(DocType.SLIP, run.docType)
        assertEquals(1, run.records.size)

        val decided = run.records.first()
        assertEquals(Decision.AUTO_OK, decided.decision)
        assertTrue(decided.reasons.contains(ReasonCode.AMOUNT_CONFIRMED))
        assertFalse(decided.reasons.contains(ReasonCode.NEEDS_REVIEW))

        val record = decided.record
        assertEquals(RecordKind.SPENDING, record.kind)
        assertEquals(58727L, record.amount.satang)
        assertEquals(FieldSource.PROFILE_RULE, record.amount.provenance?.source)
        assertTrue((record.amount.provenance?.confidence ?: 0f) >= 0.9f)
        assertEquals("2026-12-08", record.dateIso.value)
        assertEquals("00:49", record.timeText.value)
        assertEquals("2C2P (THAILAND) CO.LTD.", record.payee.value)
        assertEquals("วีโรจน์ เ", record.sender.value)
        assertEquals("2914", record.accountLast4.value)
        assertEquals("MAKE0000000000000001", record.ref.value)
        assertFalse(run.unsafeAutoOk)
        // The QR named the bank, so the run says which bank it was.
        assertTrue(run.notes.any { it.startsWith("bank=004 KBANK") })
    }

    @Test
    fun `the amount slot is enough when ML Kit drops the label`() {
        // What the device actually produced: no `จำนวน` line at all.
        val run = FinancePipeline.analyze(makeSlip(withAmountLabel = false), todayIso = TODAY)

        val decided = run.records.first()
        assertEquals(Decision.AUTO_OK, decided.decision)
        // The evidence is positional, and it says so instead of pretending to be a label.
        assertTrue(decided.reasons.contains(ReasonCode.AMOUNT_STRUCTURAL))
        assertFalse(decided.reasons.contains(ReasonCode.AMOUNT_UNCONFIRMED))
        assertEquals(58727L, decided.record.amount.satang)
        assertFalse(run.unsafeAutoOk)
    }

    @Test
    fun `without a label and without the amount slot the slip is a draft`() {
        // Nothing positional and nothing labelled: only a number with decimals.
        val page = PageArtifact(
            lines = listOf(
                line("ชำระเงินสำเร็จ", 40),
                line("587.27 บาท", 100, confidence = AMOUNT_CONFIDENCE),
            ),
            imageWidth = 1000,
            imageHeight = 1000,
        )
        val run = FinancePipeline.analyze(page, todayIso = TODAY)

        val decided = run.records.first()
        assertEquals(Decision.DRAFT, decided.decision)
        assertTrue(decided.reasons.contains(ReasonCode.AMOUNT_UNCONFIRMED))
        // The number is still read; it is simply not trusted enough to import on its own.
        assertEquals(58727L, decided.record.amount.satang)
        assertFalse(run.unsafeAutoOk)
    }

    @Test
    fun `a slip to the person's own name is a self transfer`() {
        // The third real slip paid into a name that is the person's own: without owner names it
        // would be filed as spending and double that month's expenses.
        val page = makeSlip(withAmountLabel = true).copy(
            lines = makeSlip(withAmountLabel = true).lines.map { line ->
                if (line.text.startsWith("2C2P")) {
                    line.copy(
                        text = "วิโรจน์ เฟื่องสินธ์",
                        normalized = ThaiText.normalize("วิโรจน์ เฟื่องสินธ์"),
                    )
                } else {
                    line
                }
            },
        )
        val run = FinancePipeline.analyze(
            page,
            todayIso = TODAY,
            ownerNames = listOf("นายวิโรจน์ เฟื่องสินธ์"),
        )

        val decided = run.records.first()
        assertEquals(RecordKind.SELF_TRANSFER, decided.record.kind)
        assertTrue(decided.reasons.contains(ReasonCode.SELF_TRANSFER_SUSPECTED))
    }

    @Test
    fun `the run explains itself for a bank we have never seen`() {
        val run = FinancePipeline.analyze(makeSlip(withAmountLabel = false), todayIso = TODAY)
        val diagnostics = run.records.first().record.diagnostics

        assertTrue(diagnostics.any { it.startsWith("amount=") })
        assertTrue(diagnostics.any { it.startsWith("amountEvidence=") })
        assertTrue(diagnostics.any { it.startsWith("cand=") })
        assertTrue(diagnostics.any { it.startsWith("date=") })
        assertTrue(diagnostics.any { it.startsWith("senderLine=") })
        // The lab export shows the notes, so the same reasoning travels with the result.
        assertTrue(run.notes.any { it.startsWith("cand=") })
    }

    @Test
    fun `a krungthai style slip keeps the bank out of the party fields`() {
        // The first real KTB slip had no masked account at all, printed `กรุงไทย` where other apps
        // print the sender, and prefixed the payee with an honorific.
        val page = PageArtifact(
            lines = listOf(
                line("โอนเงินสำเร็จ", 40),
                line("20 พ.ย. 2569 12:00", 100),
                line("กรุงไทย", 160),
                line("ไปยัง", 220),
                line("นางสาว พรทิพย์ งามอารมย์", 270),
                line("34.00 บาท", 340, confidence = AMOUNT_CONFIDENCE),
                line("ค่าธรรมเนียม", 400),
                line("0.00 บาท", 450),
            ),
            imageWidth = 1000,
            imageHeight = 1000,
        )
        val run = FinancePipeline.analyze(page, todayIso = TODAY)

        assertEquals(DocType.SLIP, run.docType)
        val decided = run.records.first()
        assertEquals("พรทิพย์ งามอารมย์", decided.record.payee.value)
        assertNull(decided.record.sender.value)
        assertEquals(3400L, decided.record.amount.satang)
        assertEquals("2026-11-20", decided.record.dateIso.value)
        // No masked account: the amount is anchored by the fee label instead.
        assertTrue(decided.reasons.contains(ReasonCode.AMOUNT_STRUCTURAL))
        // The sender is mandatory now (`SENDER_MISSING`): this page prints no payer name at all,
        // which is exactly the case the user must confirm, so the record stays a draft.
        assertTrue(decided.reasons.contains(ReasonCode.SENDER_MISSING))
        assertEquals(Decision.DRAFT, decided.decision)
    }

    @Test
    fun `a bangkok bank slip reads a glued amount and stays a self transfer`() {
        // Real BBL layout: the amount is glued to `THB`, the two accounts are masked, and the
        // same person is printed on both sides (BBL -> KBank).
        val page = PageArtifact(
            lines = listOf(
                line("Bangkok Bank", 40),
                line("รายการสำเร็จ", 80),
                line("30 พ.ย. 69, 04:04", 120),
                line("จำนวนเงิน", 200),
                line("15,640.00THB", 240, confidence = AMOUNT_CONFIDENCE),
                line("น.ส. ฐิติรัตน์", 300),
                line("909-0-xxx444", 340),
                line("ธนาคารกรุงเทพ", 380),
                line("น.ส. ฐิติรัตน์ ไซยทิศ", 440),
                line("163-2-xxx077", 480),
                line("ธนาคารกสิกรไทย", 520),
                line("ค่าธรรมเนียม 0.00 THB", 600),
                line("สแกนเพื่อตรวจสอบ", 700),
            ),
            imageWidth = 1000,
            imageHeight = 1200,
        )
        val run = FinancePipeline.analyze(page, todayIso = TODAY)
        val decided = run.records.first()

        assertEquals(DocType.SLIP, run.docType)
        assertEquals(1564000L, decided.record.amount.satang)
        assertTrue(decided.reasons.contains(ReasonCode.AMOUNT_CONFIRMED))
        assertEquals(RecordKind.SELF_TRANSFER, decided.record.kind)
        assertEquals("2026-11-30", decided.record.dateIso.value)
        assertEquals("ฐิติรัตน์ ไซยทิศ", decided.record.payee.value)
        assertEquals(Decision.AUTO_OK, decided.decision)
    }

    @Test
    fun `a kbank payment with no wording is spending by its company payee`() {
        // The title of this KBank slip was a logo, so no wording says which way the money went;
        // the payee is an MPAY biller, which is enough to know.
        val page = PageArtifact(
            lines = listOf(
                line("K4", 40),
                line("1 ธ.ค. 69 19:48 น.", 80),
                line("ธ.กสิกรไทย", 120),
                line("XXX-X-X4166-x", 160),
                line("F ADVANCE MPAY CO.,LTD.", 220),
                line("0+", 260),
                line("T2633519485029726801", 300),
                line("061XXX6827", 340),
                line("500.00 บาท", 400, confidence = AMOUNT_CONFIDENCE),
                line("ค่าธรรมเนียม:", 440),
                line("0.00 บาท", 480),
                line("เลขที่รายการ:", 520),
                line("016335194859271964", 560),
            ),
            imageWidth = 1000,
            imageHeight = 1200,
        )
        val run = FinancePipeline.analyze(page, todayIso = TODAY)
        val decided = run.records.first()

        assertEquals(RecordKind.SPENDING, decided.record.kind)
        assertTrue(decided.reasons.contains(ReasonCode.DIRECTION_INFERRED))
        assertEquals(50000L, decided.record.amount.satang)
        assertEquals("F ADVANCE MPAY CO.,LTD.", decided.record.payee.value)
        // No payer name is printed on this layout; the sender is mandatory, so it is a draft.
        assertTrue(decided.reasons.contains(ReasonCode.SENDER_MISSING))
        assertEquals(Decision.DRAFT, decided.decision)
    }

    @Test
    fun `the receiver printed above a garbled mask is the payee`() {
        // The real SCB slip prints `ไปยัง / น.ส. ฐิติรัตน์ ไชยทิศ / x-1663`. OCR dropped the label
        // and garbled the sender's mask to `S-ZZ9XXX-XXX`, so the receiver used to be lost.
        val page = PageArtifact(
            lines = listOf(
                line("CB.", 40),
                line("โอนเงินสำเร็จ", 80),
                line("08 ธ.ค. 2569 - 15:08", 120),
                line("รหัสอ้างอิง: 2026120893ZvaXOZbIDcb5u6z", 160),
                line("S-ZZ9XXX-XXX", 220),
                line("น.ส. ฐิติรัตน์ ไชยทิศ", 260),
                line("x-1663", 300),
                line("จำนวนเงิน", 380),
                line("120.00", 420, confidence = AMOUNT_CONFIDENCE),
                line("ผู้รับเงินสามารถสแกนคิวอาร์โค้ดนี้เพื่อ", 500),
                line("ตรวจสอบสถานะการโอนเงิน", 540),
            ),
            imageWidth = 1000,
            imageHeight = 1200,
        )

        val run = FinancePipeline.analyze(page, todayIso = TODAY)
        val decided = run.records.first()

        assertEquals("ฐิติรัตน์ ไชยทิศ", decided.record.payee.value)
        assertEquals(12000L, decided.record.amount.satang)
        assertEquals("1663", decided.record.accountLast4.value)
        // The page prints no sender name, so the record is a draft (sender is mandatory).
        assertTrue(decided.reasons.contains(ReasonCode.SENDER_MISSING))
        assertEquals(Decision.DRAFT, decided.decision)
    }

    @Test
    fun `the dataset labels a record the slip could not name`() {
        // The SCB slip printed no receiver name: only the person's own account (x-1663) and a QR
        // caption. The payee stays empty, but the person's dataset still explains the record.
        val page = PageArtifact(
            lines = listOf(
                line("CB.", 40),
                line("โอนเงินสำเร็จ", 80),
                line("08 ธ.ค. 2569 - 15:02", 120),
                line("รหัสอ้างอิง: 20261208752ZbAk5DDXIlyRZa", 160),
                line("S-ZZ9XXX-XXX", 260),
                line("x-1663", 300),
                line("จำนวนเงิน", 380),
                line("100.00", 420, confidence = AMOUNT_CONFIDENCE),
                line("ผู้รับเงินสามารถสแกนคิวอาร์โค้ดนี้เพื่อ", 500),
                line("ตรวจสอบสถานะการโอนเงิน", 540),
            ),
            imageWidth = 1000,
            imageHeight = 1200,
        )
        val entities = listOf(
            KnownEntity(id = "self", label = "ตัวเอง", kind = EntityKind.SELF, accountLast4 = listOf("1663")),
        )

        val run = FinancePipeline.analyze(page, todayIso = TODAY, entities = entities)
        val decided = run.records.first()

        // The payee is genuinely not on the slip, so the record stays a draft…
        assertEquals(Decision.DRAFT, decided.decision)
        assertNull(decided.record.payee.value)
        assertTrue(decided.reasons.contains(ReasonCode.PAYEE_MISSING))
        // …but the dataset explains it anyway.
        assertEquals("self", decided.record.resolution?.entityId)
        assertEquals(MatchKind.ACCOUNT, decided.record.resolution?.matchedBy)
        assertEquals("โอนออกจากบัญชีตัวเอง", decided.record.description?.titleTh)
    }

    @Test
    fun `a name split by the detector is joined in the payee`() {
        // The real make slip printed `WONGNAI MERCHANT (QR BY TTB)`; the detector split it in two.
        val page = PageArtifact(
            lines = listOf(
                line("ชำระเงินสำเร็จ", 40),
                line("07 ธ.ค. 2569 22:29", 80),
                line("XXX-X-x2914-x", 160),
                line("WONGNAI MERCHANT (QR", 200),
                line("BY TTB)", 240),
                line("XXX-X-X2203-x", 280),
                line("110.00 บาท", 400, confidence = AMOUNT_CONFIDENCE),
                line("ค่าธรรมเนียม", 440),
                line("0.00 บาท", 480),
            ),
            imageWidth = 1000,
            imageHeight = 1085,
        )
        val run = FinancePipeline.analyze(page, todayIso = TODAY)

        assertEquals("WONGNAI MERCHANT (QR BY TTB)", run.records.first().record.payee.value)
    }

    @Test
    fun `an amount line read at ninety three percent still anchors`() {
        // A real KBank slip read `500.00 บาท` at 0.930; the old 0.95 threshold drafted it for no
        // reason even though the box sat right under the masked account.
        val page = PageArtifact(
            lines = listOf(
                line("โอนเงินสำเร็จ", 40),
                line("1 ธ.ค. 69 13:47 น.", 80),
                line("ธ.กสิกรไทย", 120),
                line("XXX-X-X7547-x", 160),
                line("นาย วีโรจน์ เฟื่องสินธ์", 200),
                line("XXX-X-x2914-x", 240),
                line("500.00 บาท", 320, confidence = 0.93f),
                line("ค่าธรรมเนียม", 360),
                line("0.00 บาท", 400),
            ),
            imageWidth = 996,
            imageHeight = 1326,
        )
        val run = FinancePipeline.analyze(page, todayIso = TODAY)
        val decided = run.records.first()

        assertTrue(decided.reasons.contains(ReasonCode.AMOUNT_STRUCTURAL))
        // 0.93 is enough for the slot, but this page prints no sender name: sender is mandatory.
        assertTrue(decided.reasons.contains(ReasonCode.SENDER_MISSING))
        assertEquals(Decision.DRAFT, decided.decision)
    }

    @Test
    fun `a broker trade confirmation is rejected, never imported as baht`() {
        // A Dime!/KKP US-stock confirmation prints `จำนวนเงิน` and several amounts, so without a
        // non-slip gate a USD 2.96 share purchase would be imported as 2.96 baht of spending.
        val page = PageArtifact(
            lines = listOf(
                line("ซื้อ ANT", 40),
                line("100.73 THB", 80),
                line("ราคาตลาด (Market)", 120),
                line("อัตราแลกเปลี่ยน 1 USD = 34.03 THB", 160),
                line("จำนวนเงิน (USD)", 200),
                line("2.96 USD", 240),
                line("ค่าคอมมิชชั่น 0.32 THB", 280),
                line("ภาษีมูลค่าเพิ่ม 7% (VAT) 0.00 THB", 320),
                line("พอร์ตโฟลิโอ Dime!", 360),
            ),
            imageWidth = 1000,
            imageHeight = 2000,
        )
        val run = FinancePipeline.analyze(page, todayIso = TODAY)

        assertEquals(Decision.REJECT, run.records.first().decision)
        assertTrue(run.reasons.contains(ReasonCode.NON_SLIP_DOCUMENT))
        // The page has plenty of text: `NO_TEXT` would be a lie.
        assertFalse(run.records.first().reasons.contains(ReasonCode.NO_TEXT))
    }

    @Test
    fun `a date after today still blocks the auto import`() {
        val run = FinancePipeline.analyze(makeSlip(withAmountLabel = true), todayIso = "2026-12-01")

        val decided = run.records.first()
        assertEquals(Decision.DRAFT, decided.decision)
        assertTrue(decided.reasons.contains(ReasonCode.DATE_IN_FUTURE))
    }

    @Test
    fun `an unreadable date falls back to the file date as a draft`() {
        // The device read `98 ธ.ค. 2569`: the day is a misread, so no date can be trusted.
        val page = makeSlip(withAmountLabel = true).copy(
            lines = makeSlip(withAmountLabel = true).lines.map { line ->
                if (line.text.startsWith("08 ")) {
                    line.copy(
                        text = "98 ธ.ค. 2569 00:49",
                        normalized = ThaiText.normalize("98 ธ.ค. 2569 00:49"),
                    )
                } else {
                    line
                }
            },
        )
        val run = FinancePipeline.analyze(
            page,
            todayIso = TODAY,
            fallbackDateIso = "2026-12-08",
        )

        val decided = run.records.first()
        assertEquals(Decision.DRAFT, decided.decision)
        assertTrue(decided.reasons.contains(ReasonCode.DATE_FROM_FILE))
        assertEquals(FieldSource.FILE_DATE, decided.record.dateIso.provenance?.source)
        assertEquals("2026-12-08", decided.record.dateIso.value)
    }
}
