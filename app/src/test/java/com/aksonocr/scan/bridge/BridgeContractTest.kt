package com.aksonocr.scan.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The shape of the broadcast that Tasker / adb listen for. Only the pure parts are tested here —
 * `toBundle` needs android.os.Bundle and is exercised on a device.
 */
class BridgeContractTest {

    @Test
    fun `satang formats as the printed baht amount`() {
        assertEquals("65.00", BridgeContract.formatAmount(6500))
        assertEquals("15640.00", BridgeContract.formatAmount(1564000))
        assertEquals("0.05", BridgeContract.formatAmount(5))
        assertNull(BridgeContract.formatAmount(null))
    }

    @Test
    fun `a failure carries the reason and the image label`() {
        val result = BridgeContract.failure("no image in intent", "/sdcard/DCIM/slip.jpg")

        assertFalse(result.ok)
        assertEquals("no image in intent", result.error)
        assertEquals("/sdcard/DCIM/slip.jpg", result.image)
    }

    @Test
    fun `every extra is a string and has an ocr_ alias`() {
        // Tasker's getString() returns null for a Long extra, so all values are strings and each key
        // also exists with the `ocr_` prefix the owner's mapping already uses.
        val result = BridgeContract.Result(
            ok = true,
            decision = "AUTO_OK",
            amountSatang = 6500,
            amountText = "65.00",
            payee = "เกี๋ยงโภชนา",
            reasons = listOf("AMOUNT_FOUND", "QR_PRESENT"),
            json = "{}",
        )

        val extras = BridgeContract.extras(result)

        assertEquals("true", extras["ok"])
        assertEquals("6500", extras["amount_satang"])
        assertEquals("AUTO_OK", extras["decision"])
        assertEquals("AUTO_OK", extras["ocr_decision"])
        assertEquals("เกี๋ยงโภชนา", extras["ocr_payee"])
        assertEquals("6500", extras["ocr_amount_satang"])
        assertEquals("AMOUNT_FOUND,QR_PRESENT", extras["ocr_reasons"])
        assertEquals("{}", extras["ocr_json"])
        // Missing values are empty strings, never absent keys.
        assertEquals("", extras["ocr_sender"])
        // 15 base keys, each also prefixed.
        assertEquals(30, extras.size)
    }

    @Test
    fun `the action names are stable`() {
        // Tasker tasks and adb scripts are written against these strings.
        assertEquals("com.aksonocr.scan.OCR_IMAGE", BridgeContract.ACTION_OCR)
        assertEquals("com.aksonocr.scan.OCR_RESULT", BridgeContract.ACTION_RESULT)
    }
}
