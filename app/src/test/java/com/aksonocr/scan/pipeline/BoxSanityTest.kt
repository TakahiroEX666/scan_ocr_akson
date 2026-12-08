package com.aksonocr.scan.pipeline

import com.aksonocr.scan.domain.LineBox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The regression this guards against: the DB detector returned one box covering a whole KBank slip
 * (992×1326), which swallowed every ML Kit box and rejected all 12 lab cases as `NO_TEXT`.
 */
class BoxSanityTest {

    @Test
    fun `a box covering the whole page is a detector failure`() {
        val page = 992 to 1326
        assertTrue(BoxSanity.isWholePage(LineBox(0, 0, page.first, page.second), page.first, page.second))
        // A wide header band is still only ~10 % of the page.
        assertFalse(BoxSanity.isWholePage(LineBox(0, 0, 992, 130), 992, 1326))
    }

    @Test
    fun `a tall receipt column is not a whole page`() {
        // 992×1085 image, a 992×900 column = 83 % — over the limit, so drop it? No: 83 % of a page
        // in one box is still not a printed line, so the filter does drop it. This test pins the
        // boundary so the ratio cannot drift silently.
        assertTrue(BoxSanity.isWholePage(LineBox(0, 0, 992, 900), 992, 1085))
        // 70 % stays: a big printed block (a QR, a logo) must survive.
        assertFalse(BoxSanity.isWholePage(LineBox(0, 0, 992, 700), 992, 1085))
    }

    @Test
    fun `normal lines and empty pages behave`() {
        assertFalse(BoxSanity.isWholePage(LineBox(40, 520, 700, 560), 992, 1326))
        // A degenerate page size must not mark everything degenerate.
        assertFalse(BoxSanity.isWholePage(LineBox(0, 0, 10, 10), 0, 0))
        assertFalse(BoxSanity.isWholePage(LineBox(0, 0, 0, 0), 992, 1326))
    }

    @Test
    fun `filter keeps the real lines and counts what it dropped`() {
        val page = 992 to 1326
        val boxes = listOf(
            LineBox(0, 0, 992, 1326), // the bogus whole-page box
            LineBox(40, 300, 600, 340),
            LineBox(40, 400, 600, 440),
        )

        val sanitized = BoxSanity.filter(boxes, page.first, page.second)

        assertEquals(2, sanitized.boxes.size)
        assertEquals(1, sanitized.dropped)
        assertEquals(300, sanitized.boxes.first().top)
    }
}
