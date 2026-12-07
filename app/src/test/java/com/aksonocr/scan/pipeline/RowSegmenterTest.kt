package com.aksonocr.scan.pipeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RowSegmenterTest {

    private fun line(text: String, top: Int, bottom: Int, left: Int, right: Int) = LineArtifact(
        text = text,
        box = BoxArtifact(left, top, right, bottom),
        confidence = 0.9f,
        normalized = text,
    )

    private fun statementPage() = PageArtifact(
        lines = listOf(
            line("ยอดคงเหลือ 5,000.00", 0, 20, 0, 400),
            line("14/01/26 19:27", 40, 60, 0, 200),
            line("1,250.00", 42, 62, 240, 360),
            line("15/01/26 08:10", 80, 100, 0, 200),
            line("99.00", 81, 101, 240, 360),
        ),
        imageWidth = 400,
        imageHeight = 800,
    )

    @Test
    fun `cells on one visual line become one row`() {
        val rows = RowSegmenter.segment(statementPage())
        assertEquals(3, rows.size)
        assertEquals(listOf(1, 2), rows[1].lineIndices)
        assertEquals(listOf(3, 4), rows[2].lineIndices)
    }

    @Test
    fun `a balance header is not a transaction`() {
        val rows = RowSegmenter.transactionRows(statementPage())
        assertEquals(2, rows.size)
        assertTrue(rows.none { it.text.contains("คงเหลือ") })
    }

    @Test
    fun `a row without an amount is not a transaction`() {
        val page = PageArtifact(
            lines = listOf(
                line("ประวัติรายการ", 0, 20, 0, 300),
                line("14/01/26 19:27", 40, 60, 0, 200),
                line("1,250.00", 42, 62, 240, 360),
            ),
            imageWidth = 400,
            imageHeight = 800,
        )
        val rows = RowSegmenter.transactionRows(page)
        assertEquals(1, rows.size)
        assertEquals("14/01/26 19:27 1,250.00", rows.first().text)
    }

    @Test
    fun `an empty page has no rows`() {
        assertTrue(RowSegmenter.segment(PageArtifact()).isEmpty())
        assertTrue(RowSegmenter.transactionRows(PageArtifact()).isEmpty())
    }

    @Test
    fun `lines that do not overlap vertically stay separate rows`() {
        val page = PageArtifact(
            lines = listOf(
                line("A", 0, 20, 0, 100),
                line("B", 40, 60, 0, 100),
            ),
        )
        val rows = RowSegmenter.segment(page)
        assertEquals(2, rows.size)
        assertFalse(rows[0].text == rows[1].text)
    }
}
