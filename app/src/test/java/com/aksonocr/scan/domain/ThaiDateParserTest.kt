package com.aksonocr.scan.domain

import com.aksonocr.scan.domain.parser.ThaiDateParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ThaiDateParserTest {

    @Test
    fun `parses abbreviated thai month with buddhist year`() {
        val date = ThaiDateParser.parse("เกิดวันที่ 1 ม.ค. 2530")
        requireNotNull(date)
        assertEquals(1, date.day)
        assertEquals(1, date.month)
        assertEquals(1987, date.yearCe)
        assertEquals(2530, date.yearBe)
        assertEquals("1987-01-01", date.toIso())
        assertEquals("1 ม.ค. 2530", date.toThaiDisplay())
    }

    @Test
    fun `parses full thai month name`() {
        val date = ThaiDateParser.parse("วันเกิด 31 ธันวาคม 2529")
        requireNotNull(date)
        assertEquals(31, date.day)
        assertEquals(12, date.month)
        assertEquals(1986, date.yearCe)
    }

    @Test
    fun `parses abbreviation without dots (ocr often drops them)`() {
        val date = ThaiDateParser.parse("1 มค 2530")
        requireNotNull(date)
        assertEquals(1, date.month)
        assertEquals(1987, date.yearCe)
    }

    @Test
    fun `parses numeric slash and dash formats`() {
        assertEquals(1987, ThaiDateParser.parse("01/01/2530")?.yearCe)
        assertEquals(1987, ThaiDateParser.parse("1-1-2530")?.yearCe)
        assertEquals(12, ThaiDateParser.parse("1-12-2530")?.month)
    }

    @Test
    fun `rejects impossible dates and text without a date`() {
        assertNull(ThaiDateParser.parse("ไม่มีวันที่ในบรรทัดนี้"))
        assertNull(ThaiDateParser.parse("32 ม.ค. 2530"))
        assertNull(ThaiDateParser.parse("1 ม.ค. 1200"))
    }
}
