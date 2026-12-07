package com.aksonocr.scan.data

import com.aksonocr.scan.domain.LineBox
import com.aksonocr.scan.domain.RecognizedLine

/**
 * Turns the detected line boxes into readable, ordered text.
 *
 * Pure Kotlin on purpose (no Android types) so the ordering rules are unit tested.
 */
object LineAggregator {

    /**
     * Reading order: top -> bottom, and left -> right inside a visual row.
     *
     * Boxes whose vertical extent overlaps by at least half of the smaller height are
     * considered to be on the same row (important for ID cards, where the label and the
     * value are two boxes on one line).
     */
    fun sortReadingOrder(boxes: List<LineBox>): List<LineBox> {
        if (boxes.size <= 1) return boxes

        val sortedByTop = boxes.sortedWith(compareBy({ it.top }, { it.left }))
        val rows = ArrayList<MutableList<LineBox>>()

        for (box in sortedByTop) {
            val currentRow = rows.lastOrNull()
            if (currentRow != null && currentRow.any { sameRow(it, box) }) {
                currentRow.add(box)
            } else {
                rows.add(mutableListOf(box))
            }
        }

        return rows.flatMap { row -> row.sortedBy { it.left } }
    }

    private fun sameRow(a: LineBox, b: LineBox): Boolean {
        val overlap = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
        if (overlap <= 0) return false
        val minHeight = minOf(a.height, b.height).coerceAtLeast(1)
        return overlap * 2 >= minHeight
    }

    /** Joins the recognized lines top-to-bottom, dropping empty reads. */
    fun join(lines: List<RecognizedLine>): String = lines
        .asSequence()
        .map { it.text.trim() }
        .filter { it.isNotEmpty() }
        .joinToString("\n")

    /** Mean confidence of the non-empty lines (0 when nothing was read). */
    fun averageConfidence(lines: List<RecognizedLine>): Float {
        val confidences = lines
            .asSequence()
            .filter { it.text.isNotBlank() }
            .map { it.confidence }
            .toList()
        if (confidences.isEmpty()) return 0f
        return confidences.average().toFloat()
    }
}
