package com.aksonocr.scan.pipeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * QR shapes that real bank apps print, built as synthetic payloads (no customer data):
 * a normal BOT mini-QR, an unknown bank code, a non-Thai country, a CRC printed without its
 * leading zero, a payment QR that carries merchant account information instead of a tag 63, a
 * tampered reference, and a TrueMoney slip with an event type.
 */
class SlipQrVariantsTest {

    private fun crcOf(head: String): String = SlipQr
        .crc16CcittFalse(head.toByteArray(Charsets.US_ASCII))
        .toString(16)
        .uppercase()
        .padStart(4, '0')

    /** A BOT slip QR whose CRC is computed over the canonical `9104` header. */
    private fun botQr(bank: String, reference: String, country: String = "TH"): String {
        val inner = "0006" + "000001" + "0103" + bank + "02" +
            reference.length.toString().padStart(2, '0') + reference
        val head = "00" + inner.length.toString().padStart(2, '0') + inner +
            "51" + country.length.toString().padStart(2, '0') + country +
            "9104"
        return head + crcOf(head)
    }

    @Test
    fun `a normal bot qr parses with no warnings`() {
        val parsed = SlipQr.parse(botQr("004", "REF0000001")) as QrParse.Parsed

        assertEquals(QrKind.BOT_SLIP_VERIFY, parsed.payload.kind)
        assertEquals("004", parsed.payload.bankCode)
        assertEquals("REF0000001", parsed.payload.transRef)
        assertTrue(parsed.payload.crcValid)
        assertTrue(parsed.payload.warnings.isEmpty())
    }

    @Test
    fun `an unknown bank code parses but is reported`() {
        val parsed = SlipQr.parse(botQr("999", "REF0000002")) as QrParse.Parsed

        assertTrue(parsed.payload.warnings.contains("unknown-bank:999"))
        // A valid QR with an unknown bank is still usable; the gate must not block it.
        assertTrue(parsed.payload.crcValid)
    }

    @Test
    fun `a non thai country is reported`() {
        val parsed = SlipQr.parse(botQr("014", "REF0000003", country = "US")) as QrParse.Parsed
        assertTrue(parsed.payload.warnings.contains("country:US"))
    }

    @Test
    fun `a crc printed without its leading zero still verifies`() {
        // Some apps print `9103` + three hex digits. Find a reference whose CRC starts with 0 so
        // dropping the zero is a real test; the CRC itself was computed over the canonical form.
        var payload = ""
        var reference = ""
        for (index in 0..9999) {
            val candidate = "SHORT" + index.toString().padStart(5, '0')
            val full = botQr("030", candidate)
            if (full.takeLast(4).startsWith("0")) {
                payload = full.dropLast(8) + "9103" + full.takeLast(4).trimStart('0')
                reference = candidate
                break
            }
        }
        assertTrue("no short-CRC fixture found", reference.isNotEmpty())

        val parsed = SlipQr.parse(payload) as QrParse.Parsed
        assertEquals(reference, parsed.payload.transRef)
        assertTrue(parsed.payload.crcValid)
        assertTrue(parsed.payload.warnings.any { it.startsWith("crc-short:") })
    }

    @Test
    fun `a payment qr carrying merchant account information is rejected`() {
        // Root `00 = 01` with merchant account tag 29 is a PromptPay payment QR. The old rule only
        // looked for tag 63, so this shape slipped through.
        val paymentQr = encode(
            listOf(
                "00" to "01",
                "01" to "11",
                "29" to "00112233",
            ),
        )

        val rejected = SlipQr.parse(paymentQr) as QrParse.Rejected
        assertEquals(ReasonCode.QR_PROMPTPAY_REJECTED, rejected.reason)
    }

    @Test
    fun `a payment qr with a tag 63 is still rejected`() {
        val paymentQr = encode(
            listOf(
                "00" to "01",
                "01" to "11",
                "63" to "CE37",
            ),
        )
        assertEquals(
            ReasonCode.QR_PROMPTPAY_REJECTED,
            (SlipQr.parse(paymentQr) as QrParse.Rejected).reason,
        )
    }

    @Test
    fun `a tampered reference keeps the payload readable but reports a bad crc`() {
        val tampered = botQr("004", "REF0000004").replace("REF0000004", "REF0000005")

        val parsed = SlipQr.parse(tampered) as QrParse.Parsed
        assertEquals("REF0000005", parsed.payload.transRef)
        assertFalse(parsed.payload.crcValid)
    }

    @Test
    fun `a truemoney qr exposes its event type`() {
        val inner = "000201" +
            "010201" +
            "0203P2P" +
            "0314" + "50001234567890" +
            "0408" + "21112026"
        val head = "00" + inner.length.toString().padStart(2, '0') + inner + "9104"
        val payload = head + crcOf(head).lowercase()

        val parsed = SlipQr.parse(payload) as QrParse.Parsed
        assertEquals(QrKind.TRUEMONEY_SLIP, parsed.payload.kind)
        assertEquals("50001234567890", parsed.payload.transRef)
        assertEquals("P2P", parsed.payload.eventType)
        assertEquals("2026-11-21", parsed.payload.dateIso)
        assertTrue(parsed.payload.crcValid)
    }

    /** Minimal TLV encoder for the fixtures above (`tag` + 2-digit length + value). */
    private fun encode(tags: List<Pair<String, String>>): String =
        tags.joinToString("") { (tag, value) -> tag + value.length.toString().padStart(2, '0') + value }
}
