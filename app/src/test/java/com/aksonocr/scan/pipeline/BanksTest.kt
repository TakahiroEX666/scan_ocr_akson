package com.aksonocr.scan.pipeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BanksTest {

    @Test
    fun `the common banks are known`() {
        assertEquals("KBANK", Banks.byCode("004")?.abbr)
        assertEquals("KTB", Banks.byCode("006")?.abbr)
        assertEquals("SCB", Banks.byCode("014")?.abbr)
        assertEquals("GSB", Banks.byCode("030")?.abbr)
        assertEquals("BAY", Banks.byCode("025")?.abbr)
    }

    @Test
    fun `an unknown or absent code is not a bank`() {
        assertNull(Banks.byCode("999"))
        assertNull(Banks.byCode("4"))
        assertNull(Banks.byCode(""))
        assertNull(Banks.byCode(null))
    }

    @Test
    fun `a label names the bank, or says the code is unknown`() {
        assertEquals("004 KBANK", Banks.labelOf("004"))
        assertEquals("??? (999)", Banks.labelOf("999"))
        assertEquals("", Banks.labelOf(null))
    }

    @Test
    fun `a description carries the Thai and English names`() {
        val described = Banks.describe("004").orEmpty()
        assertTrue(described.contains("KBANK"))
        assertTrue(described.contains("กสิกรไทย"))
        assertTrue(described.contains("Kasikornbank"))
    }

    @Test
    fun `every entry has a three digit code and a unique abbreviation pair`() {
        val codes = Banks.ALL.map { it.code }
        assertEquals(codes.size, codes.distinct().size)
        assertTrue(codes.all { it.length == 3 && it.all { ch -> ch in '0'..'9' } })
        assertTrue(Banks.ALL.all { it.abbr.isNotBlank() && it.nameTh.isNotBlank() && it.nameEn.isNotBlank() })
    }
}
