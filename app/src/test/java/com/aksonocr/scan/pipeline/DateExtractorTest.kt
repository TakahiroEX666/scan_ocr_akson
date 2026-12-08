package com.aksonocr.scan.pipeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DateExtractorTest {

    @Test
    fun `two digit year is buddhist era only from fifty`() {
        assertEquals(2026, DateExtractor.ceYear("69"))
        assertEquals(2026, DateExtractor.ceYear("26"))
        assertEquals(2012, DateExtractor.ceYear("12"))
        assertEquals(2026, DateExtractor.ceYear("2569"))
        assertEquals(1987, DateExtractor.ceYear("2530"))
    }

    @Test
    fun `a slip date with a two digit year lands in this century`() {
        val hit = DateExtractor.extract(listOf("14/01/26 19:27"), todayIso = "2026-01-20").firstOrNull()
        assertEquals("2026-01-14", hit?.iso)
        assertEquals("19:27", hit?.timeText)
        assertTrue(hit?.inFuture == false)
    }

    @Test
    fun `iso date wins over the numeric pattern`() {
        val hit = DateExtractor.extract(listOf("2026-01-14"), todayIso = "").firstOrNull()
        assertEquals("2026-01-14", hit?.iso)
    }

    @Test
    fun `a thai month name is parsed with the buddhist era year`() {
        val hit = DateExtractor.extract(listOf("1 ม.ค. 2569"), todayIso = "").firstOrNull()
        assertEquals("2026-01-01", hit?.iso)
    }

    @Test
    fun `a future date is flagged rather than dropped`() {
        val hit = DateExtractor.extract(listOf("01/01/99"), todayIso = "2026-01-20").firstOrNull()
        // 99 -> 2599 BE -> 2056 CE, still in the future.
        assertTrue(hit?.inFuture == true)
    }

    @Test
    fun `an expiry line is not used as the transaction date`() {
        val lines = listOf(
            "วันหมดอายุ 01/01/30",
            "โอนเงินสำเร็จ 14/01/26",
        )
        val hit = DateExtractor.firstTransactional(lines, todayIso = "2026-01-20")
        assertEquals("2026-01-14", hit?.iso)
    }

    @Test
    fun `a time printed with a period and thai marker is read`() {
        assertEquals("19:51", DateExtractor.timeOn("โอนเงินสำเร็จ 19.51 น."))
        assertEquals("08:05", DateExtractor.timeOn("08:05"))
        assertNull(DateExtractor.timeOn("99:99"))
    }

    @Test
    fun `a thai month with a broken dot is still parsed`() {
        assertEquals("2026-12-08", DateExtractor.extract(listOf("08 ธ.ค, 2569 00:49"), "").firstOrNull()?.iso)
        assertEquals("2026-12-08", DateExtractor.extract(listOf("08 ธ ค 2569"), "").firstOrNull()?.iso)
        assertEquals("2026-12-08", DateExtractor.extract(listOf("08ธค2569"), "").firstOrNull()?.iso)
    }

    @Test
    fun `a month token OCR mangled is repaired`() {
        // Real confusions: `เม.ย.` comes back as `เน.ย.` / `เม.ข.`.
        assertEquals("2026-04-08", DateExtractor.extract(listOf("08 เน.ย. 2569"), "").firstOrNull()?.iso)
        assertEquals("2026-04-08", DateExtractor.extract(listOf("08 เม.ข 2569"), "").firstOrNull()?.iso)
    }

    @Test
    fun `an unknown month token is not guessed`() {
        assertNull(DateExtractor.extract(listOf("08 กข 2569"), "").firstOrNull()?.iso)
    }

    @Test
    fun `a date split over two lines is joined`() {
        val hit = DateExtractor.extract(listOf("08", "ธ.ค. 2569 00:49"), "").firstOrNull()
        assertEquals("2026-12-08", hit?.iso)
        assertEquals("00:49", hit?.timeText)
    }

    @Test
    fun `an impossible day is rejected`() {
        assertEquals(0, DateExtractor.extract(listOf("31/02/26"), todayIso = "").size)
    }
}
