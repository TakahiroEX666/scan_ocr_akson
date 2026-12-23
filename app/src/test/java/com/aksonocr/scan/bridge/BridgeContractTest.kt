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
    fun `the action names are stable`() {
        // Tasker tasks and adb scripts are written against these strings.
        assertEquals("com.aksonocr.scan.OCR_IMAGE", BridgeContract.ACTION_OCR)
        assertEquals("com.aksonocr.scan.OCR_RESULT", BridgeContract.ACTION_RESULT)
    }
}
