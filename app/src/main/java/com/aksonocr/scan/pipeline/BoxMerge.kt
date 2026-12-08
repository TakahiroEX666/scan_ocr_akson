package com.aksonocr.scan.pipeline

import com.aksonocr.scan.domain.LineBox

/**
 * Merges two detector passes into one line list.
 *
 * Used by the hybrid detector: the DB detector's boxes are kept as they are, and ML Kit's boxes are
 * added only when they do not overlap one of them. Reading the same line twice would duplicate it in
 * the transcript (and confuse the amount parser, which would then see the amount on two lines and
 * call it "confirmed twice").
 */
object BoxMerge {

    /** Above this IoU the two boxes are the same printed line. */
    const val OVERLAP_THRESHOLD = 0.5f

    fun union(primary: List<LineBox>, secondary: List<LineBox>, maxLines: Int): List<LineBox> {
        if (primary.isEmpty()) return secondary.take(maxLines)
        if (secondary.isEmpty()) return primary.take(maxLines)

        val primaryAsDet = primary.map { DbDetPostProcessor.DetBox(it.left, it.top, it.right, it.bottom, 1f) }
        val merged = ArrayList<LineBox>(primary.size + secondary.size)
        merged += primary
        for (box in secondary) {
            val candidate = DbDetPostProcessor.DetBox(box.left, box.top, box.right, box.bottom, 1f)
            val overlaps = primaryAsDet.any { DbDetPostProcessor.iou(it, candidate) >= OVERLAP_THRESHOLD }
            if (!overlaps) merged += box
        }
        return merged.sortedWith(compareBy({ it.top }, { it.left })).take(maxLines)
    }
}
