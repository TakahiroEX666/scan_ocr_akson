package com.aksonocr.scan.pipeline

/**
 * Text comparison metrics for the lab.
 *
 * CER (character error rate) is what tells you whether a recognizer or preprocessing change
 * actually helped: `edits / expectedLength`, 0 is perfect. It is computed on folded text so a
 * space inserted by OCR does not count as an error, while a wrong Thai letter does.
 */
object TextMetrics {

    /** Character error rate of [actual] against [expected]; null when there is no expectation. */
    fun cer(expected: String?, actual: String?): Float? {
        if (expected.isNullOrBlank()) return null
        val a = ThaiText.fold(expected)
        val b = ThaiText.fold(actual.orEmpty())
        if (a.isEmpty()) return null
        return levenshtein(a, b).toFloat() / a.length.toFloat()
    }

    /** 1.0 when the folded strings are identical, 0.0 when nothing overlaps. */
    fun similarity(expected: String?, actual: String?): Float? {
        if (expected.isNullOrBlank()) return null
        val a = ThaiText.fold(expected)
        val b = ThaiText.fold(actual.orEmpty())
        if (a.isEmpty() && b.isEmpty()) return 1f
        val distance = levenshtein(a, b)
        val longest = maxOf(a.length, b.length)
        if (longest == 0) return 1f
        return 1f - distance.toFloat() / longest.toFloat()
    }

    /** Plain Levenshtein distance (two rows, O(min(n,m)) memory). */
    fun levenshtein(left: String, right: String): Int {
        if (left == right) return 0
        if (left.isEmpty()) return right.length
        if (right.isEmpty()) return left.length
        // Keep the shorter string as the row so the allocation stays small.
        val a = if (left.length <= right.length) left else right
        val b = if (left.length <= right.length) right else left

        var previous = IntArray(a.length + 1) { it }
        var current = IntArray(a.length + 1)
        for (j in 1..b.length) {
            current[0] = j
            for (i in 1..a.length) {
                val substitution = previous[i - 1] + if (a[i - 1] == b[j - 1]) 0 else 1
                val deletion = previous[i] + 1
                val insertion = current[i - 1] + 1
                current[i] = minOf(substitution, deletion, insertion)
            }
            val swap = previous
            previous = current
            current = swap
        }
        return previous[a.length]
    }
}
