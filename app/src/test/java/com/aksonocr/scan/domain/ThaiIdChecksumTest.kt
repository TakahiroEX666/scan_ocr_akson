package com.aksonocr.scan.domain

import com.aksonocr.scan.domain.parser.ThaiIdChecksum
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThaiIdChecksumTest {

    /**
     * Check digits were produced with the documented formula
     * `sum = Σ digit[i] * (13 - i)`, `check = (11 - sum % 11) % 10`.
     */
    private val validNumbers = listOf(
        "1101700202658",
        "3101200952221",
        "1234567890121",
        "1111111111119",
        "5000000000001",
        "3100600123450",
        "1103700456783",
    )

    @Test
    fun `valid citizen ids pass the mod 11 checksum`() {
        validNumbers.forEach { number ->
            assertTrue("expected $number to be valid", ThaiIdChecksum.isValid(number))
        }
    }

    @Test
    fun `checksum accepts dashes and spaces`() {
        assertTrue(ThaiIdChecksum.isValid("1-1017-00202-65-8"))
        assertTrue(ThaiIdChecksum.isValid("1 1017 00202 65 8"))
        assertTrue(ThaiIdChecksum.isValid("  1101700202658  "))
    }

    @Test
    fun `wrong check digit is rejected`() {
        assertFalse(ThaiIdChecksum.isValid("1101700202659"))
        assertFalse(ThaiIdChecksum.isValid("1101700202650"))
    }

    @Test
    fun `wrong length is rejected`() {
        assertFalse(ThaiIdChecksum.isValid(""))
        assertFalse(ThaiIdChecksum.isValid("110170020265"))
        assertFalse(ThaiIdChecksum.isValid("11017002026588"))
    }

    @Test
    fun `computeCheckDigit returns the 13th digit`() {
        assertEquals(8, ThaiIdChecksum.computeCheckDigit("110170020265"))
        assertEquals(1, ThaiIdChecksum.computeCheckDigit("310120095222"))
        assertEquals(-1, ThaiIdChecksum.computeCheckDigit("1234"))
    }

    @Test
    fun `normalize strips every non digit`() {
        assertEquals("1101700202658", ThaiIdChecksum.normalize("1-1017-00202-65-8"))
        assertEquals("1101700202658", ThaiIdChecksum.normalize("1 1017\n00202 65 8"))
    }

    @Test
    fun `format produces the printed id card layout`() {
        assertEquals("1-1017-00202-65-8", ThaiIdChecksum.format("1101700202658"))
        assertEquals("1-1017-00202-65-8", ThaiIdChecksum.format("1-1017-00202-65-8"))
        // Not 13 digits -> returned unchanged.
        assertEquals("1234", ThaiIdChecksum.format("1234"))
    }
}
