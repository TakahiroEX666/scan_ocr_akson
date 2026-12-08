package com.aksonocr.scan.pipeline

import com.aksonocr.scan.domain.LineBox

/**
 * Rejects boxes that cannot be a text line.
 *
 * One case only, but it is the one that hurt: when the DB probability map is wrong (constant, or
 * high everywhere) *every* pixel passes the threshold, the whole page becomes a single connected
 * component, and the detector returns **one box covering the entire image**. That box then wins the
 * reading order, the recognizer squeezes a whole page into a 48 px strip and reads a single
 * character, and its huge padding swallows the genuine ML Kit boxes in the hybrid merge — eleven
 * readable lines turned into `NO_TEXT` and every slip was rejected.
 *
 * A real text line never covers most of the page, so this is a safe filter, not a heuristic: it only
 * removes boxes no reasonable layout would print.
 */
object BoxSanity {

    /** Share of the page above which a single box means "detection failed", not "one long line". */
    const val WHOLE_PAGE_AREA_RATIO = 0.8f

    /** How a filter pass went: the boxes worth keeping, and how many were thrown away. */
    data class Sanitized(val boxes: List<LineBox>, val dropped: Int)

    /** True when [box] covers most of the page, which no printed line does. */
    fun isWholePage(box: LineBox, pageWidth: Int, pageHeight: Int): Boolean {
        if (pageWidth <= 0 || pageHeight <= 0) return false
        if (box.isEmpty) return false
        val pageArea = pageWidth.toDouble() * pageHeight.toDouble()
        val boxArea = box.width.toDouble() * box.height.toDouble()
        return boxArea >= pageArea * WHOLE_PAGE_AREA_RATIO
    }

    /** Drops whole-page boxes, keeping the rest in order. */
    fun filter(boxes: List<LineBox>, pageWidth: Int, pageHeight: Int): Sanitized {
        val kept = ArrayList<LineBox>(boxes.size)
        var dropped = 0
        for (box in boxes) {
            if (isWholePage(box, pageWidth, pageHeight)) dropped++ else kept += box
        }
        return Sanitized(kept, dropped)
    }
}
