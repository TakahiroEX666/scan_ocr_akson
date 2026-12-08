package com.aksonocr.scan.pipeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SlipProfilesTest {

    private fun bankQr(code: String) = SlipQrPayload(
        kind = QrKind.BOT_SLIP_VERIFY,
        bankCode = code,
        transRef = "REF0000001",
        crcValid = true,
    )

    @Test
    fun `one bank code shared by two apps is resolved by the printed anchors`() {
        // 004 is both K PLUS and make by KBank, so the slip's own wording decides.
        assertEquals(
            "kbank_make",
            SlipProfiles.match(listOf("make by KBank", "ชำระเงินสำเร็จ"), bankQr("004"))?.id,
        )
        assertEquals(
            "kbank_kplus",
            SlipProfiles.match(listOf("K PLUS", "โอนเงินสำเร็จ"), bankQr("004"))?.id,
        )
    }

    @Test
    fun `a bank code alone picks the family default`() {
        // No anchors at all: the first profile of that code wins, which is better than nothing.
        assertEquals("scb_easy", SlipProfiles.match(emptyList(), bankQr("014"))?.id)
    }

    @Test
    fun `a scheme without a bank code is found by its wording`() {
        assertEquals("paotang", SlipProfiles.match(listOf("เป๊าตัง", "สิทธิไทยช่วยไทย"), null)?.id)
        assertEquals("gsb_mymo", SlipProfiles.match(listOf("by GSB", "รายการชำระบิลสำเร็จ"), null)?.id)
    }

    @Test
    fun `an empty page with no qr has no profile`() {
        assertNull(SlipProfiles.match(emptyList(), null))
    }
}
