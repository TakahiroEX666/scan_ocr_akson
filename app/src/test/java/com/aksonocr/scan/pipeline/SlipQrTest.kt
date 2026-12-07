package com.aksonocr.scan.pipeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Fixtures are synthetic slips, generated with an independent CRC implementation, so the test
 * data carries no real account or person.
 */
class SlipQrTest {

    private companion object {
        const val BOT_QR = "0041000600000101030140220A1B2C3D4E5F6G7H8I9J05102TH91042298"

        /** Same payload with a three-character CRC (`47D` for `047D`), as SCB prints it. */
        const val SCB_SHORT_CRC_QR = "0041000600000101030140220SCB000000000000000855102TH910347D"

        const val TRUEMONEY_QR = "00470002010102010205EVT010310TXN12345670408211120269104c69f"

        /** The same TrueMoney slip with a Buddhist-era date (`21112569`). */
        const val TRUEMONEY_BE_QR = "00470002010102010205EVT010310TXN12345670408211125699104dc60"

        const val PROMPTPAY_PAYMENT_QR = "00020101021153037645802TH6304CE37"
    }

    @Test
    fun `crc16 matches the standard check value`() {
        assertEquals(0x29B1, SlipQr.crc16CcittFalse("123456789".toByteArray(Charsets.US_ASCII)))
    }

    @Test
    fun `bot slip qr parses and its crc matches`() {
        val parsed = SlipQr.parse(BOT_QR) as? QrParse.Parsed
        assertNotNull(parsed)
        assertEquals(QrKind.BOT_SLIP_VERIFY, parsed!!.payload.kind)
        assertEquals("014", parsed.payload.bankCode)
        assertEquals("A1B2C3D4E5F6G7H8I9J0", parsed.payload.transRef)
        assertTrue(parsed.payload.crcValid)
    }

    @Test
    fun `a shortened crc header still verifies`() {
        val parsed = SlipQr.parse(SCB_SHORT_CRC_QR) as? QrParse.Parsed
        assertNotNull(parsed)
        assertTrue(parsed!!.payload.crcValid)
    }

    @Test
    fun `truemoney qr carries the date and the transaction id`() {
        val parsed = SlipQr.parse(TRUEMONEY_QR) as? QrParse.Parsed
        assertNotNull(parsed)
        assertEquals(QrKind.TRUEMONEY_SLIP, parsed!!.payload.kind)
        assertEquals("TXN1234567", parsed.payload.transRef)
        assertEquals("2026-11-21", parsed.payload.dateIso)
        assertTrue(parsed.payload.crcValid)
    }

    @Test
    fun `a buddhist era date inside a truemoney qr is converted`() {
        val parsed = SlipQr.parse(TRUEMONEY_BE_QR) as? QrParse.Parsed
        assertNotNull(parsed)
        assertEquals("2026-11-21", parsed!!.payload.dateIso)
    }

    @Test
    fun `a promptpay payment qr is rejected`() {
        val rejected = SlipQr.parse(PROMPTPAY_PAYMENT_QR) as? QrParse.Rejected
        assertNotNull(rejected)
        assertEquals(ReasonCode.QR_PROMPTPAY_REJECTED, rejected!!.reason)
    }

    @Test
    fun `empty and garbage payloads are rejected without throwing`() {
        assertEquals(ReasonCode.QR_MISSING, (SlipQr.parse(null) as QrParse.Rejected).reason)
        assertEquals(ReasonCode.QR_MISSING, (SlipQr.parse("   ") as QrParse.Rejected).reason)
        assertEquals(ReasonCode.QR_UNRECOGNISED, (SlipQr.parse("https://example.com") as QrParse.Rejected).reason)
    }

    @Test
    fun `looksLikeSlipQr only accepts real slip payloads`() {
        assertTrue(SlipQr.looksLikeSlipQr(BOT_QR))
        assertTrue(!SlipQr.looksLikeSlipQr(PROMPTPAY_PAYMENT_QR))
    }
}
