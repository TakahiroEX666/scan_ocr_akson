package com.aksonocr.scan.domain.parser

/**
 * Mod-11 checksum used by Thai citizen ID cards (เลขประจำตัวประชาชน 13 หลัก).
 *
 * ```
 * sum = Σ digit[i] * (13 - i)   for i = 0..11
 * check = (11 - sum % 11) % 10
 * valid  ⇔  check == digit[12]
 * ```
 *
 * Kept as a pure object (no Android imports) so it is trivially unit testable.
 */
object ThaiIdChecksum {

    /** Strips every non-digit character; OCR often inserts spaces or dashes. */
    fun normalize(raw: String): String = raw.filter { it.isDigit() }

    /** True when [raw] contains exactly 13 digits with a valid check digit. */
    fun isValid(raw: String): Boolean {
        val digits = normalize(raw)
        if (digits.length != 13) return false
        return computeCheckDigit(digits.substring(0, 12)) == digits[12].digitToInt()
    }

    /**
     * Computes the 13th digit from the first 12 digits.
     * Returns -1 when the input is not exactly 12 digits.
     */
    fun computeCheckDigit(first12: String): Int {
        val digits = normalize(first12)
        if (digits.length != 12) return -1
        var sum = 0
        for (i in 0 until 12) {
            val value = digits[i] - '0'
            sum += value * (13 - i)
        }
        return (11 - sum % 11) % 10
    }

    /** Formats 13 digits as `1-1017-00202-65-8`; returns the input unchanged when not 13 digits. */
    fun format(raw: String): String {
        val digits = normalize(raw)
        if (digits.length != 13) return raw
        return buildString {
            append(digits[0]).append('-')
            append(digits, 1, 5).append('-')
            append(digits, 5, 10).append('-')
            append(digits, 10, 12).append('-')
            append(digits[12])
        }
    }
}
