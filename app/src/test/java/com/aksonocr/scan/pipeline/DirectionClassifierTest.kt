package com.aksonocr.scan.pipeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Direction decisions, including the two cases the real slips produced:
 * a KBank payment slip whose title was a logo (no wording at all), and a slip landing in the
 * person's own account.
 */
class DirectionClassifierTest {

    private fun classify(
        text: String,
        sender: String? = null,
        receiver: String? = null,
        owners: List<String> = emptyList(),
        merchant: Boolean = false,
    ) = DirectionClassifier.classify(text, sender, receiver, owners, merchant)

    @Test
    fun `an incoming slip is not turned into spending by a looser match`() {
        // The trap: `ชำระเงินสำเร็จ` (out) scores exactly 0.750 against `รับเงินสำเร็จ` (in), which is
        // the fussy threshold — so a money-in slip got a bogus "out" hit, tied with its real "in"
        // hit, and fell through to SPENDING with DIRECTION_CONFIRMED (auto-imported as an expense).
        val result = DirectionClassifier.classify(
            text = "K+\n24 พ.ย. 69 18:07 น.\nรับเงินสำเร็จ\n1,000.00 บาท",
            sender = "สมชาย ใจดี",
            receiver = "วีโรจน์ เฟื่องสินธ์",
            ownerNames = emptyList(),
            isMerchantQr = false,
            lines = listOf("K+", "24 พ.ย. 69 18:07 น.", "รับเงินสำเร็จ", "1,000.00 บาท"),
        )

        assertEquals(RecordKind.INCOME, result.kind)
        assertEquals(listOf("รับเงินสำเร็จ"), result.evidence.filter { it.startsWith("in") }.map { it.removePrefix("in:") })
        assertTrue(result.evidence.none { it.startsWith("out~") })
    }

    @Test
    fun `a payment slip does not gain a phantom income phrase`() {
        val result = DirectionClassifier.classify(
            text = "ชำระเงินสำเร็จ\n500.00 บาท",
            sender = null,
            receiver = "ร้านค้า",
            ownerNames = emptyList(),
            isMerchantQr = false,
            lines = listOf("ชำระเงินสำเร็จ", "500.00 บาท"),
        )

        assertEquals(RecordKind.SPENDING, result.kind)
        assertTrue(result.evidence.none { it.startsWith("in~") })
    }

    @Test
    fun `a garbled title still counts as the bank wording`() {
        // Real KBank slip: ML Kit read the title `โอนเงินสำเร็จ` as `โดนเงินสำเร็จ` — one character
        // off — so the exact list did not match and the slip stayed UNKNOWN.
        val result = DirectionClassifier.classify(
            text = "K+\n24 พ.ย. 69 18:07 น.",
            sender = "จักรินทร์",
            receiver = "วิโรจน์ เฟื่องสินธ์",
            ownerNames = emptyList(),
            isMerchantQr = false,
            lines = listOf("โดนเงินสำเร็จ", "K+", "24 พ.ย. 69 18:07 น."),
        )

        assertEquals(RecordKind.SPENDING, result.kind)
        assertTrue(result.reasons.contains(ReasonCode.DIRECTION_CONFIRMED))
        assertTrue(result.evidence.any { it.startsWith("out~") })
    }

    @Test
    fun `a merchant qr payee is money going out`() {
        // make slip: `WONGNAI MERCHANT (QR BY TTB)` is a shop, so the money left the account even
        // though the slip prints no wording at all.
        val result = DirectionClassifier.classify(
            text = "XXX-X-X2914-x\nWONGNAI MERCHANT (QR\nBY TTB)\nXXX-X-XXXXXX2203-X",
            sender = null,
            receiver = "WONGNAI MERCHANT (QR BY TTB)",
            ownerNames = emptyList(),
            isMerchantQr = false,
        )

        assertEquals(RecordKind.SPENDING, result.kind)
        assertTrue(result.reasons.contains(ReasonCode.DIRECTION_INFERRED))
    }

    @Test
    fun `garbled names do not count as bank wording`() {
        // Same slip as above, but this one runs the loose wording match with every line available:
        // `จักรินทร์` / `วิโรจน์ เฟื่องสินธ์` must not be mistaken for the title, or a person-to-person
        // transfer would be labelled with a direction nobody printed.
        val result = DirectionClassifier.classify(
            text = "XXX-X-X7547-X\n1,164.00 บาท",
            sender = "จักรินทร์",
            receiver = "วิโรจน์ เฟื่องสินธ์",
            ownerNames = emptyList(),
            isMerchantQr = false,
            lines = listOf("K+", "จักรินทร์", "วิโรจน์ เฟื่องสินธ์"),
        )

        assertEquals(RecordKind.UNKNOWN, result.kind)
        assertTrue(result.reasons.contains(ReasonCode.DIRECTION_GUESSED))
    }

    @Test
    fun `the bank wording decides when it is printed`() {
        assertEquals(RecordKind.SPENDING, classify("โอนเงินสำเร็จ 500.00 บาท").kind)
        assertEquals(RecordKind.INCOME, classify("เงินเข้า 1,000.00").kind)
        // Krungthai NEXT prints this title for a QR payment.
        assertEquals(RecordKind.SPENDING, classify("จ่ายเงินผ่าน QR สำเร็จ").kind)
    }

    @Test
    fun `a company payee with no wording is money going out`() {
        val result = classify("", sender = "ฐิติรัตน์", receiver = "COUNTER SERVICE CO., LTD/")

        assertEquals(RecordKind.SPENDING, result.kind)
        assertTrue(result.reasons.contains(ReasonCode.DIRECTION_INFERRED))
    }

    @Test
    fun `a person payee with no wording stays unknown`() {
        val result = classify("", sender = "วีโรจน์", receiver = "สมหญิง ใจดี")

        assertEquals(RecordKind.UNKNOWN, result.kind)
        assertTrue(result.reasons.contains(ReasonCode.DIRECTION_GUESSED))
    }

    @Test
    fun `money into the person's own account from a person is a self transfer`() {
        val result = classify(
            "",
            sender = "วีโรจน์ เฟื่องสินธ์",
            receiver = "นายวีโรจน์ เฟื่องสินธ์",
            owners = listOf("วีโรจน์ เฟื่องสินธ์"),
        )

        assertEquals(RecordKind.SELF_TRANSFER, result.kind)
    }

    @Test
    fun `money into the person's own account from a company is income`() {
        val result = classify(
            "",
            sender = "บริษัท เอบีซี จำกัด",
            receiver = "วีโรจน์ เฟื่องสินธ์",
            owners = listOf("วีโรจน์ เฟื่องสินธ์"),
        )

        assertEquals(RecordKind.INCOME, result.kind)
        assertTrue(result.reasons.contains(ReasonCode.DIRECTION_INFERRED))
    }

    @Test
    fun `a qr caption does not read as money in`() {
        val result = classify(
            "ผู้รับเงินสามารถสแกนคิวอาร์โค้ดนี้เพื่อ ตรวจสอบสถานะการโอนเงิน",
            sender = "วีโรจน์",
            receiver = "บริษัท ก จำกัด",
        )

        assertEquals(RecordKind.SPENDING, result.kind)
        assertFalse(result.reasons.contains(ReasonCode.DIRECTION_CONFIRMED))
    }

    @Test
    fun `a merchant or bill slip is spending`() {
        val result = classify("", sender = "วีโรจน์", receiver = null, merchant = true)
        assertEquals(RecordKind.SPENDING, result.kind)
    }
}
