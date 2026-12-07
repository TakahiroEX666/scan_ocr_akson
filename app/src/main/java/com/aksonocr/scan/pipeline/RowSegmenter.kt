package com.aksonocr.scan.pipeline

/**
 * Splits a page into visual rows, for screenshots of a bank app's transaction list.
 *
 * A screenshot is not a slip: one image holds N transactions, and the geometry is the only
 * thing that keeps them apart (a slip's lines are far apart and full width; a list's rows are
 * evenly spaced and short). Rows are grouped by vertical overlap, exactly like
 * `LineAggregator` groups a single visual row, so a label and its value stay together.
 */
object RowSegmenter {

    data class Row(
        val lineIndices: List<Int>,
        val texts: List<String>,
        val top: Int,
        val bottom: Int,
    ) {
        val text: String get() = texts.joinToString(" ")
        val height: Int get() = bottom - top
    }

    /** Groups the page's lines into rows, top to bottom. */
    fun segment(page: PageArtifact): List<Row> {
        if (page.lines.isEmpty()) return emptyList()
        val sorted = page.lines.withIndex().sortedBy { it.value.box.top }
        val groups = ArrayList<MutableList<IndexedValue<LineArtifact>>>()

        for (entry in sorted) {
            val current = groups.lastOrNull()
            // The null check has to sit inside the `if`: a boolean derived from it does not
            // smart cast `current` for the statement after it.
            if (current != null && current.any { sameRow(it.value.box, entry.value.box) }) {
                current.add(entry)
            } else {
                groups.add(mutableListOf(entry))
            }
        }

        return groups.map { group ->
            val ordered = group.sortedBy { it.value.box.left }
            Row(
                lineIndices = ordered.map { it.index },
                texts = ordered.map { it.value.normalized.ifEmpty { it.value.text } },
                top = ordered.minOf { it.value.box.top },
                bottom = ordered.maxOf { it.value.box.bottom },
            )
        }
    }

    /**
     * A row that looks like one transaction: it carries an amount, and it carries either a
     * date/time or a name. Summary and header rows ("ยอดคงเหลือ", "รวม") never qualify.
     */
    fun looksLikeTransaction(row: Row): Boolean {
        val text = row.text
        if (text.isBlank()) return false
        if (ThaiText.containsAnyFolded(text, HEADER_WORDS)) return false
        val amounts = AmountParser.candidates(row.texts)
        if (amounts.isEmpty()) return false
        if (DateExtractor.timeOn(text) != null) return true
        if (DateExtractor.extract(row.texts, todayIso = "").isNotEmpty()) return true
        // No date at all: still a transaction when the row carries a name plus an amount.
        return text.count { it.isLetter() } >= 3
    }

    /** The transaction rows of a page, in reading order. */
    fun transactionRows(page: PageArtifact): List<Row> =
        segment(page).filter { looksLikeTransaction(it) }

    private fun sameRow(a: BoxArtifact, b: BoxArtifact): Boolean {
        val overlap = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
        if (overlap <= 0) return false
        val smaller = minOf(a.height, b.height).coerceAtLeast(1)
        return overlap * 2 >= smaller
    }

    /**
     * Rows that are a summary, not a transaction. A date word is deliberately **not** here:
     * every statement row prints one, and filtering on it would drop the whole list.
     */
    private val HEADER_WORDS = listOf(
        "ยอดคงเหลือ", "balance", "available", "รวมทั้งสิ้น", "grand total",
    )
}
