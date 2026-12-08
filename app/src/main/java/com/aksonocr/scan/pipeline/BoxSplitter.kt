package com.aksonocr.scan.pipeline

import com.aksonocr.scan.domain.LineBox
import kotlin.math.roundToInt

/**
 * Splits a detection box that contains more than one printed line.
 *
 * ML Kit sometimes returns **one box for a name and the bank line under it** (both KBank slips in
 * the lab did). The recognizer then sees two lines squeezed into a 48 px-high tensor and reads only
 * the sharper one — `ธ.กสิกรไทย` — so the payer and payee names vanish from the invoice text even
 * though both were printed and detected.
 *
 * Splitting by the page's own median line height is deliberately simple: it needs no second model,
 * it is exact when the merge really is two lines, and it changes nothing when a box is a normal
 * single line.
 */
object BoxSplitter {

    /**
     * A box this much taller than the page's median line is treated as several lines.
     *
     * 2.2, not 1.5: a *single* Thai line often boxes taller than the median because of its tone
     * marks (the `อาหารตามสั่งแม่น้อง` box was 1.8× the median), and splitting it would cut a good
     * line in half. A real two-line merge is close to 2×.
     */
    const val TALL_FACTOR = 2.2f

    /** More than three lines in one box is not a merge, it is a block: leave it alone. */
    const val MAX_PARTS = 3

    /** Below this height a crop carries too little to recognize. */
    private const val MIN_PART_HEIGHT = 12

    /** The page's typical line height, or 0 when there is nothing to compare against. */
    fun medianHeight(boxes: List<LineBox>): Int {
        if (boxes.isEmpty()) return 0
        val heights = boxes.map { it.height }.filter { it > 0 }.sorted()
        if (heights.isEmpty()) return 0
        return heights[heights.size / 2]
    }

    /** The box, or the lines it contains when it is tall enough to hold more than one. */
    fun split(box: LineBox, medianHeight: Int): List<LineBox> {
        if (box.isEmpty || medianHeight <= 0) return listOf(box)
        val ratio = box.height.toFloat() / medianHeight.toFloat()
        if (ratio < TALL_FACTOR) return listOf(box)
        // Four or more lines is a paragraph, not a merged pair: leave it to the recognizer.
        if (ratio > MAX_PARTS + 0.5f) return listOf(box)

        val parts = ratio.roundToInt().coerceIn(2, MAX_PARTS)
        val partHeight = box.height / parts
        if (partHeight < MIN_PART_HEIGHT) return listOf(box)

        return (0 until parts).map { index ->
            val top = box.top + index * partHeight
            LineBox(
                left = box.left,
                top = top,
                right = box.right,
                // The last part takes the remainder so no pixel is lost.
                bottom = if (index == parts - 1) box.bottom else top + partHeight,
            )
        }
    }
}
