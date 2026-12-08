package com.aksonocr.scan.pipeline

import com.aksonocr.scan.domain.LineBox
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The hybrid detector reads a still with two detectors. A line found by both must appear once —
 * twice would duplicate the amount in the transcript and make the gate think it was "confirmed
 * twice".
 */
class BoxMergeTest {

    @Test
    fun `a box found by both detectors is kept once`() {
        val primary = listOf(LineBox(0, 0, 100, 30))
        val secondary = listOf(LineBox(2, 2, 98, 28))

        val merged = BoxMerge.union(primary, secondary, maxLines = 50)

        assertEquals(1, merged.size)
        assertEquals(primary.first(), merged.first())
    }

    @Test
    fun `a box only the second detector found is added`() {
        val primary = listOf(LineBox(0, 0, 100, 30))
        val secondary = listOf(LineBox(2, 2, 98, 28), LineBox(0, 60, 100, 90))

        val merged = BoxMerge.union(primary, secondary, maxLines = 50)

        assertEquals(2, merged.size)
        assertEquals(LineBox(0, 60, 100, 90), merged[1])
    }

    @Test
    fun `the merged list is in reading order`() {
        val primary = listOf(LineBox(0, 60, 100, 90))
        val secondary = listOf(LineBox(0, 0, 100, 30))

        val merged = BoxMerge.union(primary, secondary, maxLines = 50)

        assertEquals(listOf(0, 60), merged.map { it.top })
    }

    @Test
    fun `the line cap still applies after merging`() {
        val primary = listOf(LineBox(0, 0, 100, 30), LineBox(0, 40, 100, 70))
        val secondary = listOf(LineBox(0, 80, 100, 110))

        assertEquals(2, BoxMerge.union(primary, secondary, maxLines = 2).size)
    }

    @Test
    fun `one empty side is returned as is`() {
        val boxes = listOf(LineBox(0, 0, 100, 30))
        assertEquals(boxes, BoxMerge.union(boxes, emptyList(), maxLines = 10))
        assertEquals(boxes, BoxMerge.union(emptyList(), boxes, maxLines = 10))
    }
}
