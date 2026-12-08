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
