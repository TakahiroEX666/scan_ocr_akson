package com.aksonocr.scan.pipeline

import java.text.Normalizer

/**
 * Thai text normalization for OCR output.
 *
 * This is the one layer where "100 % correct" is actually reachable, so it is deliberately
 * strict and unit tested. Two distinct operations live here and they must not be confused:
 *
 * * [normalize] is lossless enough to keep for display and for extraction: it fixes
 *   `ํ` + `า` to `ำ`, drops zero-width characters, folds Thai digits (๐–๙) and full-width
 *   digits to ASCII, collapses runs of spaces and applies Unicode NFC.
 * * [fold] is a comparison-only form: letters and digits, lowercased, no spaces, no marks.
 *   Thai has no spaces between words, but OCR happily inserts them (`จำนวน เงิน`), so every
 *   label/name comparison runs through [fold] instead of `String.contains`.
 *
 * Nothing here reorders Thai combining marks: the recognizer's vocabulary is made of whole
 * grapheme clusters (2455 of them), and re-normalizing them after decoding would corrupt
 * perfectly good output.
 */
object ThaiText {

    private val spaceRuns = Regex("[ \\t\\u000B\\f\\r]+")

    /** Full lossless-ish normalization: safe to store and to show. */
    fun normalize(raw: String): String {
        if (raw.isEmpty()) return raw
        val builder = StringBuilder(raw.length)
        var index = 0
        while (index < raw.length) {
            val char = raw[index]
            when {
                // Decomposed sara am (nikhahit + sara aa) -> single sara am.
                char == '\u0E4D' && index + 1 < raw.length && raw[index + 1] == '\u0E32' -> {
                    builder.append('\u0E33')
                    index += 2
                    continue
                }

                char == '\u200B' || char == '\u200C' || char == '\u200D' || char == '\uFEFF' -> Unit
                char == '\u00A0' -> builder.append(' ')
                char in '\u0E50'..'\u0E59' -> builder.append('0' + (char - '\u0E50'))
                char in '\uFF10'..'\uFF19' -> builder.append('0' + (char - '\uFF10'))
                else -> builder.append(char)
            }
            index++
        }
        val collapsed = spaceRuns.replace(builder.toString(), " ")
        return Normalizer.normalize(collapsed, Normalizer.Form.NFC).trim()
    }

    /** Comparison form: letters and digits only, lowercased. Idempotent. */
    fun fold(text: String): String {
        val normalized = normalize(text)
        val builder = StringBuilder(normalized.length)
        for (char in normalized) {
            if (char.isLetterOrDigit()) builder.append(char.lowercaseChar())
        }
        return builder.toString()
    }

    /** True when [haystack] contains [needle] once both are folded. */
    fun containsFolded(haystack: String, needle: String): Boolean {
        val foldedNeedle = fold(needle)
        if (foldedNeedle.isEmpty()) return false
        return fold(haystack).contains(foldedNeedle)
    }

    /** True when any of [needles] is contained (folded) in [haystack]. */
    fun containsAnyFolded(haystack: String, needles: List<String>): Boolean =
        needles.any { containsFolded(haystack, it) }

    /**
     * True when [needle] appears in [haystack] as a **whole word** (Latin) or as a substring (Thai).
     *
     * [containsFolded] is a plain substring test, which is right for Thai (no word spaces) but wrong
     * for short Latin labels: `fee` hides inside `Coffee`, `make` inside `Makeup`, `vat` inside
     * `Vatana`. A real miss: the payee `Promptly Coffee` was dropped because the line "contained"
     * the fee label. Latin needles therefore need a non-letter boundary on both sides.
     */
    fun containsWord(haystack: String, needle: String): Boolean {
        val normalizedNeedle = normalize(needle).lowercase().trim()
        if (normalizedNeedle.isEmpty()) return false
        val hay = normalize(haystack).lowercase()
        // Thai has no spaces between words, so a substring test is the correct one there.
        if (normalizedNeedle.any { isThai(it) }) {
            return hay.filter { !it.isWhitespace() }
                .contains(normalizedNeedle.filter { !it.isWhitespace() })
        }
        // Latin: collapse everything that is not a letter or digit into single spaces, then look for
        // ` fee ` — so `Coffee` (no boundary) misses while `Fee 5.00` and `TRANSFER-COMPLETED` hit.
        val spaced = separated(hay)
        val needleSpaced = separated(normalizedNeedle)
        if (needleSpaced.isEmpty()) return false
        return " $spaced ".contains(" $needleSpaced ")
    }

    /** Letters and digits, with every other character collapsed into single spaces. */
    private fun separated(lowercaseText: String): String {
        val builder = StringBuilder(lowercaseText.length)
        var pendingSpace = false
        for (char in lowercaseText) {
            if (char.isLetterOrDigit()) {
                if (pendingSpace && builder.isNotEmpty()) builder.append(' ')
                pendingSpace = false
                builder.append(char)
            } else {
                pendingSpace = true
            }
        }
        return builder.toString()
    }

    /** True when any of [needles] appears as a word (see [containsWord]). */
    fun containsAnyWord(haystack: String, needles: List<String>): Boolean =
        needles.any { containsWord(haystack, it) }

    /** ASCII digits of [text] (Thai and full-width digits are folded first). */
    fun digitsOnly(text: String): String = normalize(text).filter { it.isDigit() }

    /** True when [char] is in the Thai block (including marks). */
    fun isThai(char: Char): Boolean = char in '\u0E00'..'\u0E7F'

    /** True when the string contains at least one Thai character. */
    fun hasThai(text: String): Boolean = text.any { isThai(it) }

    /**
     * A line is "digit noise" when it carries no letter at all once folded, e.g. `1234.56`
     * or `XXX-XXX`. Such a line can never be a payee.
     */
    fun hasNoLetters(text: String): Boolean =
        text.none { it.isLetter() }
}
