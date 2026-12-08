package com.aksonocr.scan.pipeline

import com.aksonocr.scan.domain.parser.ThaiDateParser

/**
 * Date and time extraction.
 *
 * The order of the attempts matters, and each step exists because of a real misread:
 *
 * 1. **ISO** (`2026-01-14`) first: otherwise a `dd/mm/yy` pattern reads `2026-01-14` as
 *    `26-01-14`, i.e. the year 1926.
 * 2. **Numeric** `dd/mm/yyyy` handled *here*, not by [ThaiDateParser], because a two-digit year
 *    on a slip is Buddhist era only from 50 upwards (`26` is 2026, `69` is 2026, `12` is 2012).
 *    Delegating it made every `14/01/26` slip land in 1983.
 * 3. **Thai month names** (`1 ม.ค. 2569`) go to [ThaiDateParser], which already handles the
 *    dotted abbreviations and the Buddhist-era conversion.
 *
 * A date in the future is reported through [Hit.inFuture] instead of being silently used: it is
 * almost always a misread digit, and it is a strong hint that the amount is wrong too.
 */
object DateExtractor {

    private val ISO_DATE = Regex("""\b(\d{4})-(\d{1,2})-(\d{1,2})\b""")
    private val NUMERIC_DATE = Regex("""(?<!\d)(\d{1,2})\s*[/.\-]\s*(\d{1,2})\s*[/.\-]\s*(\d{2,4})(?!\d)""")
    private val TIME = Regex("""(?<!\d)(\d{1,2}):(\d{2})(?::\d{2})?(?!\d)""")
    private val TIME_WITH_MARKER = Regex("""(?<!\d)(\d{1,2})[.](\d{2})\s*(?:น\.?|u\.?)""")

    /** `day` + Thai month token + `year`, with no assumption about dots or spaces. */
    // The class must cover Thai vowels (เ แ โ ใ ไ are U+0E40–U+0E44) which sit **outside** ก–ฮ,
    // otherwise a token like `เนย` (how `เม.ย.` comes back) can never match.
    private val MONTH_TOKEN_DATE = Regex("""(\d{1,2})([\u0E01-\u0E4E]{2,6})(\d{2,4})""")

    /** Dotless Thai month abbreviations. */
    private val MONTH_TOKENS = mapOf(
        "มค" to 1, "กพ" to 2, "มีค" to 3, "เมย" to 4, "พค" to 5, "มิย" to 6,
        "กค" to 7, "สค" to 8, "กย" to 9, "ตค" to 10, "พย" to 11, "ธค" to 12,
    )

    /**
     * OCR confusions seen on real slips, applied to the dotless token only.
     * (`เน.ย.` and `เมน.ย.` are how `เม.ย.` comes back from the recognizer.)
     */
    private val MONTH_FIXES = mapOf(
        "เนย" to "เมย",
        "เมนย" to "เมย",
        "เมข" to "เมย",
        "นย" to "มค",
    )

    /** Two-digit years from this value up are Buddhist era: `25yy` is 2007–2056 CE, while a
     * `20yy` slip would be 2050+ and does not exist yet. */
    private const val TWO_DIGIT_BE_FROM = 50

    private val EXPIRY_MARKERS = listOf(
        "หมดอายุ", "ใช้ได้ถึง", "ใช้ได้จนถึง", "วันหมดอายุ", "expiry", "expires", "valid thru",
        "valid until", "valid through",
    )

    data class Hit(
        val iso: String,
        val timeText: String?,
        val lineIndex: Int,
        val inFuture: Boolean,
    )

    /** Every date found on the page, in reading order. */
    fun extract(lines: List<String>, todayIso: String): List<Hit> {
        val hits = ArrayList<Hit>()
        for (index in lines.indices) {
            val line = ThaiText.normalize(lines[index])
            if (line.isEmpty()) continue

            var iso = isoDate(line) ?: numericDate(line) ?: thaiMonthDate(line)
            var timeText = timeOn(line)

            // OCR sometimes splits a date across two lines (`08` / `ธ.ค. 2569 00:49`).
            // Only a line with nothing but digits is joined with the next one, so an amount
            // is never mistaken for a day.
            if (iso == null && line.all { it.isDigit() || it.isWhitespace() }) {
                val next = lines.getOrNull(index + 1)?.let { ThaiText.normalize(it) }
                if (next != null && next.isNotEmpty()) {
                    val merged = "$line $next"
                    iso = numericDate(merged) ?: thaiMonthDate(merged)
                    if (iso != null) timeText = timeOn(next)
                }
            }

            if (iso == null) continue
            hits += Hit(
                iso = iso,
                timeText = timeText,
                lineIndex = index,
                inFuture = todayIso.isNotEmpty() && iso > todayIso,
            )
        }
        return hits
    }

    /**
     * The first date whose line looks like a transaction date. Lines carrying an expiry marker
     * are skipped: reading a card's expiry date as the transfer date is a classic mistake.
     */
    fun firstTransactional(lines: List<String>, todayIso: String): Hit? =
        extract(lines, todayIso).firstOrNull { hit ->
            val line = ThaiText.normalize(lines.getOrElse(hit.lineIndex) { "" })
            !ThaiText.containsAnyFolded(line, EXPIRY_MARKERS)
        }

    /** `HH:mm` on the line, or null when the line carries no plausible time. */
    fun timeOn(line: String): String? {
        TIME.find(line)?.let { match -> return formatTime(match.groupValues[1], match.groupValues[2]) }
        // OCR sometimes prints the colon as a period, followed by the Thai marker `น.`.
        TIME_WITH_MARKER.find(line)?.let { match ->
            return formatTime(match.groupValues[1], match.groupValues[2])
        }
        return null
    }

    /** Converts a printed year to Gregorian. `26` -> 2026, `69` -> 2026, `2569` -> 2026. */
    fun ceYear(raw: String): Int? {
        val value = raw.toIntOrNull() ?: return null
        return when {
            raw.length <= 2 -> if (value >= TWO_DIGIT_BE_FROM) {
                // 25yy BE -> CE
                2500 + value - 543
            } else {
                2000 + value
            }

            value >= 2400 -> value - 543
            else -> value
        }
    }

    private fun formatTime(hourText: String, minuteText: String): String? {
        val hour = hourText.toIntOrNull() ?: return null
        val minute = minuteText.toIntOrNull() ?: return null
        if (hour !in 0..23 || minute !in 0..59) return null
        return "${hour.toString().padStart(2, '0')}:${minute.toString().padStart(2, '0')}"
    }

    private fun isoDate(line: String): String? {
        val match = ISO_DATE.find(line) ?: return null
        val year = match.groupValues[1].toIntOrNull() ?: return null
        val month = match.groupValues[2].toIntOrNull() ?: return null
        val day = match.groupValues[3].toIntOrNull() ?: return null
        return validDate(year, month, day)
    }

    private fun numericDate(line: String): String? {
        val match = NUMERIC_DATE.find(line) ?: return null
        val day = match.groupValues[1].toIntOrNull() ?: return null
        val month = match.groupValues[2].toIntOrNull() ?: return null
        val year = ceYear(match.groupValues[3]) ?: return null
        return validDate(year, month, day)
    }

    private fun thaiMonthDate(line: String): String? {
        // Only a line with Thai script can carry a Thai month name. Without this guard,
        // ThaiDateParser's own numeric pattern would accept an impossible date such as
        // `31/02/26` and hand back `1983-02-31`.
        if (!ThaiText.hasThai(line)) return null
        ThaiDateParser.parse(line)?.let { return it.toIso() }

        // OCR loses or moves the dot of a Thai month abbreviation (`ธ.ค.` -> `ธ.ค,` / `ธ ค`).
        // Retry on a copy that keeps only letters and digits, so the month token can match.
        val compact = line.filter { it.isLetterOrDigit() }
        if (compact.isEmpty()) return null
        if (compact != line) ThaiDateParser.parse(compact)?.let { return it.toIso() }
        return monthTokenDate(compact)
    }

    /**
     * Last resort: find `day + month token + year` in a compacted line and map the token by hand.
     *
     * This bypasses the dot/space assumptions of a regex and lets [MONTH_FIXES] repair the token
     * shapes that OCR actually produces (e.g. `เน.ย.` for `เม.ย.`).
     */
    private fun monthTokenDate(compact: String): String? {
        for (match in MONTH_TOKEN_DATE.findAll(compact)) {
            val day = match.groupValues[1].toIntOrNull() ?: continue
            val rawToken = match.groupValues[2]
            val token = MONTH_FIXES[rawToken] ?: rawToken
            val month = MONTH_TOKENS[token] ?: continue
            val year = ceYear(match.groupValues[3]) ?: continue
            validDate(year, month, day)?.let { return it }
        }
        return null
    }

    private fun validDate(year: Int, month: Int, day: Int): String? {
        if (month !in 1..12 || day !in 1..31 || year !in 1990..2100) return null
        if (day > SlipQr.daysInMonth(year, month)) return null
        return SlipQr.buildIsoDate(year, month, day)
    }
}
