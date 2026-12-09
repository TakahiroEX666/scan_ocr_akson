package com.aksonocr.scan.pipeline

/**
 * Observed OCR confusions in Thai *names*, applied after the name rules have accepted a line.
 *
 * The recognizer is right about the shape of a name and wrong about one vowel or one consonant
 * (`วิโรจุน์` for `วิโรจน์`, `จิติรัตน์` for `ฐิติรัตน์`, `อิบช้อย` for `อินช้อย`). These are the pairs
 * the real slips produced; each one is a whole word substitution so a name can never be mangled by
 * an over-eager partial match.
 *
 * The table is deliberately small and evidence-driven. Grow it from
 * `ocrlab/corrections.jsonl` (the pairs the user actually corrected in the lab), not from guesses —
 * a wrong "fix" is worse than the OCR error it replaces.
 */
object ThaiCorrections {

    /** Whole-word pairs: wrong reading to the printed spelling. */
    private val PAIRS: List<Pair<String, String>> = listOf(
        "วิโรจุน์" to "วิโรจน์",
        "จิติรัตน์" to "ฐิติรัตน์",
        "อิบช้อย" to "อินช้อย",
    )

    /**
     * The corrected text.
     *
     * Matching is on words, not substrings: `วิโรจุน์` inside a longer name is fixed, but `โรจุน์`
     * on its own is left alone (it may be a different person's name).
     */
    fun apply(text: String): String {
        if (text.isEmpty()) return text
        var result = text
        // A leading `นาย` often loses its first consonant: `ายชาโลม` is `นายชาโลม`.
        if (result.startsWith("าย")) result = "น$result"
        for ((wrong, right) in PAIRS) {
            if (!result.contains(wrong)) continue
            result = replaceWord(result, wrong, right)
        }
        return result
    }

    private fun replaceWord(text: String, wrong: String, right: String): String {
        val builder = StringBuilder(text.length)
        var index = 0
        while (index < text.length) {
            val at = text.indexOf(wrong, index)
            if (at < 0) {
                builder.append(text, index, text.length)
                break
            }
            builder.append(text, index, at)
            builder.append(if (isWordStart(text, at)) right else wrong)
            index = at + wrong.length
        }
        return builder.toString()
    }

    /** True when the match sits at the start of a word (Whitespace or beginning of the string). */
    private fun isWordStart(text: String, index: Int): Boolean =
        index == 0 || text[index - 1].isWhitespace()
}
