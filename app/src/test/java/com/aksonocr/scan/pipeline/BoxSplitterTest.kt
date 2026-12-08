package com.aksonocr.scan.pipeline

import com.aksonocr.scan.domain.LineBox
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Both KBank slips in the lab printed the payer and the payee, yet neither name reached the OCR
 * text: ML Kit returned one box for "name + bank line" and the recognizer read only the bank. This
 * splitter puts the lines back.
 */
class BoxSplitterTest {

    @Test
    fun `a normal single line box is left alone`() {
        val box = LineBox(0, 100, 400, 130)
        assertEquals(listOf(box), BoxSplitter.split(box, medianHeight = 30))
    }

    @Test
    fun `a box holding two lines becomes two boxes`() {
        val parts = BoxSplitter.split(LineBox(0, 100, 400, 170), medianHeight = 30)

        assertEquals(2, parts.size)
        assertEquals(100, parts[0].top)
        assertEquals(135, parts[0].bottom)
        assertEquals(135, parts[1].top)
        assertEquals(170, parts[1].bottom)
        assertEquals(400, parts[1].right)
    }

    @Test
    fun `a normal thai line with tall marks is not split`() {
        // The `อาหารตามสั่งแม่น้อง` box was 75 px against a 41 px median: one line, not two.
        val box = LineBox(0, 0, 400, 75)
        assertEquals(listOf(box), BoxSplitter.split(box, medianHeight = 41))
    }

    @Test
    fun `a box holding three lines becomes three boxes and keeps the bottom`() {
        val parts = BoxSplitter.split(LineBox(0, 0, 100, 100), medianHeight = 30)

        assertEquals(3, parts.size)
        assertEquals(0, parts.first().top)
        assertEquals(100, parts.last().bottom)
    }

    @Test
    fun `a paragraph is not split`() {
        // Six lines in one box is a block of text, not a merged pair.
        val box = LineBox(0, 0, 100, 200)
        assertEquals(listOf(box), BoxSplitter.split(box, medianHeight = 30))
    }

    @Test
    fun `a box too thin to split is left alone`() {
        // 21 px against a 10 px median: ratio 2.1 is still below the 2.2 threshold.
        val box = LineBox(0, 0, 100, 21)
        assertEquals(listOf(box), BoxSplitter.split(box, medianHeight = 10))
    }

    @Test
    fun `the median height comes from the page itself`() {
        val boxes = listOf(
            LineBox(0, 0, 10, 30),
            LineBox(0, 40, 10, 80),
            LineBox(0, 90, 10, 140),
        )
        assertEquals(40, BoxSplitter.medianHeight(boxes))
        assertEquals(0, BoxSplitter.medianHeight(emptyList()))
    }
}
