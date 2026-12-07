package com.aksonocr.scan.domain

import com.aksonocr.scan.data.LineAggregator
import org.junit.Assert.assertEquals
import org.junit.Test

class LineAggregatorTest {

    @Test
    fun `sorts top to bottom and left to right within a row`() {
        val boxes = listOf(
            LineBox(120, 2, 200, 22), // right cell of the first row
            LineBox(0, 40, 100, 60), // second row
            LineBox(0, 0, 100, 20), // left cell of the first row
        )

        val ordered = LineAggregator.sortReadingOrder(boxes)

        assertEquals(
            listOf(
                LineBox(0, 0, 100, 20),
                LineBox(120, 2, 200, 22),
                LineBox(0, 40, 100, 60),
            ),
            ordered,
        )
    }

    @Test
    fun `keeps a single box untouched`() {
        val box = LineBox(10, 10, 20, 20)
        assertEquals(listOf(box), LineAggregator.sortReadingOrder(listOf(box)))
        assertEquals(emptyList<LineBox>(), LineAggregator.sortReadingOrder(emptyList()))
    }

    @Test
    fun `joins only non empty lines`() {
        val lines = listOf(
            RecognizedLine("บรรทัดแรก", 0.9f, LineBox(0, 0, 10, 10)),
            RecognizedLine("   ", 0.1f, LineBox(0, 20, 10, 30)),
            RecognizedLine("บรรทัดที่สอง", 0.8f, LineBox(0, 40, 10, 50)),
        )

        assertEquals("บรรทัดแรก\nบรรทัดที่สอง", LineAggregator.join(lines))
        assertEquals(0.85f, LineAggregator.averageConfidence(lines), 1e-4f)
        assertEquals(0f, LineAggregator.averageConfidence(emptyList()), 1e-4f)
    }

    @Test
    fun `padding grows the box and clamps to the image bounds`() {
        val box = LineBox(10, 10, 110, 60)
        val padded = box.padded(0.1f, imageWidth = 200, imageHeight = 100)

        assertEquals(0, padded.left)
        assertEquals(5, padded.top)
        assertEquals(120, padded.right)
        assertEquals(65, padded.bottom)

        val clamped = LineBox(0, 0, 20, 20).padded(0.5f, imageWidth = 20, imageHeight = 20)
        assertEquals(0, clamped.left)
        assertEquals(0, clamped.top)
        assertEquals(20, clamped.right)
        assertEquals(20, clamped.bottom)
    }

    @Test
    fun `ocr padding follows the reference app (more room above for thai marks)`() {
        // 30 px tall box: 25 % above (7), 20 % below (6), 15 % sideways (4 -> min 6)
        val box = LineBox(100, 100, 300, 130)
        assertEquals(
            LineBox(94, 93, 306, 136),
            box.paddedForRecognition(imageWidth = 400, imageHeight = 400),
        )
    }

    @Test
    fun `ocr padding grows boxes that are thinner than the minimum height`() {
        // 6 px tall box -> grown to 12 px, then padded; never clipped to a 1 px sliver.
        val box = LineBox(10, 10, 60, 16)
        assertEquals(
            LineBox(4, 3, 66, 23),
            box.paddedForRecognition(imageWidth = 200, imageHeight = 200),
        )
    }
}
