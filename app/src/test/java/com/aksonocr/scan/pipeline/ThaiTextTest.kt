package com.aksonocr.scan.pipeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThaiTextTest {

    @Test
    fun `thai digits are folded to ascii`() {
        assertEquals("1250.00", ThaiText.normalize("๑๒๕๐.๐๐"))
        assertEquals("0812345678", ThaiText.normalize("๐๘๑๒๓๔๕๖๗๘"))
    }

    @Test
    fun `full width digits are folded to ascii`() {
        assertEquals("1234", ThaiText.normalize("１２３４"))
    }

    @Test
    fun `zero width characters are removed`() {
        assertEquals("จำนวนเงิน", ThaiText.normalize("จำ\u200Bนวน\uFEFFเงิน"))
    }

    @Test
    fun `decomposed sara am becomes a single cluster`() {
        // U+0E4D (nikhahit) + U+0E32 (sara aa) is how OCR sometimes prints "ำ".
        // Escapes are used on purpose: the literal in this file may already be composed.
        assertEquals("\u0E17\u0E33", ThaiText.normalize("\u0E17\u0E4D\u0E32"))
        assertEquals("\u0E17\u0E33", ThaiText.normalize("\u0E17\u0E33"))
    }

    @Test
    fun `spaces and nbsp collapse to one space`() {
        assertEquals("จำนวน เงิน", ThaiText.normalize("จำนวน\u00A0\u00A0  เงิน"))
    }

    @Test
    fun `fold ignores spaces so a spaced thai label still matches`() {
        assertEquals(ThaiText.fold("จำนวนเงิน"), ThaiText.fold("จำนวน เงิน"))
        assertTrue(ThaiText.containsFolded("จำนวนเงิน 1,250.00 บาท", "จำนวน เงิน"))
    }

    @Test
    fun `fold drops punctuation but keeps letters and digits`() {
        assertEquals("kbank125000", ThaiText.fold("K BANK : 1,250.00"))
    }

    @Test
    fun `digitsOnly returns ascii digits only`() {
        assertEquals("1250", ThaiText.digitsOnly("๑,๒๕๐ บาท"))
    }

    @Test
    fun `hasThai detects thai script`() {
        assertTrue(ThaiText.hasThai("โอนเงินสำเร็จ"))
        assertFalse(ThaiText.hasThai("TRANSFER COMPLETED 1,250.00"))
        assertTrue(ThaiText.hasNoLetters("1234.56"))
    }
}
