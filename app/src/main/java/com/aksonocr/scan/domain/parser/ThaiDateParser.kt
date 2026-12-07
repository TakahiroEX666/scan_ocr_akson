package com.aksonocr.scan.domain.parser

import java.util.Locale

/**
 * A date read from a Thai document. Internal year is Gregorian (ค.ศ.); Thai cards
 * print the Buddhist-era (พ.ศ.) year, so [yearBe] is what the UI normally shows.
 */
data class ThaiDate(
    val day: Int,
    val month: Int,
    val yearCe: Int,
) {
    val yearBe: Int get() = yearCe + 543

    fun toIso(): String = String.format(Locale.US, "%04d-%02d-%02d", yearCe, month, day)

    /** `1 ม.ค. 2530` */
    fun toThaiDisplay(): String = "$day ${ThaiDateParser.thaiMonthAbbreviation(month)} $yearBe"
}

/**
 * Parses the date formats that appear on Thai ID cards and documents:
 *
 * * `1 ม.ค. 2530`, `01 มกราคม 2530`, `1 ม.ค.2530`
 * * `1/1/2530`, `01-01-2530`, `1.1.2530`
 *
 * Buddhist-era years (>= 2400) are converted to Gregorian by subtracting 543.
 */
object ThaiDateParser {

    private val thaiMonthAbbreviations = listOf(
        "ม.ค.", "ก.พ.", "มี.ค.", "เม.ย.", "พ.ค.", "มิ.ย.",
        "ก.ค.", "ส.ค.", "ก.ย.", "ต.ค.", "พ.ย.", "ธ.ค.",
    )

    /**
     * Token (dots removed, so OCR noise such as `ม.ค.` vs `มค` both work) -> month number.
     * Built from the abbreviations quoted in agent.md plus the full Thai month names.
     */
    private val monthByToken: Map<String, Int> = buildMap {
        val fullNames = listOf(
            "มกราคม", "กุมภาพันธ์", "มีนาคม", "เมษายน", "พฤษภาคม", "มิถุนายน",
            "กรกฎาคม", "สิงหาคม", "กันยายน", "ตุลาคม", "พฤศจิกายน", "ธันวาคม",
        )
        thaiMonthAbbreviations.forEachIndexed { index, abbreviation ->
            put(abbreviation.replace(".", ""), index + 1)
        }
        fullNames.forEachIndexed { index, name -> put(name, index + 1) }
    }

    /** Longest tokens first so `มีนาคม` wins over `มีค`. */
    private val monthAlternation: String = monthByToken.keys
        .sortedByDescending { it.length }
        .joinToString("|")

    private val thaiDateRegex = Regex("(\\d{1,2})\\s*($monthAlternation)\\s*(\\d{2,4})")

    private val numericDateRegex = Regex("(\\d{1,2})\\s*[/\\-.]\\s*(\\d{1,2})\\s*[/\\-.]\\s*(\\d{2,4})")

    fun thaiMonthAbbreviation(month: Int): String =
        thaiMonthAbbreviations.getOrElse(month - 1) { "" }

    /** Returns the first plausible date found in [rawText], or null. */
    fun parse(rawText: String): ThaiDate? {
        if (rawText.isBlank()) return null

        // Normalize before matching Thai month names: OCR loves to drop/duplicate dots.
        val withoutDots = rawText.replace(".", "").replace('\u00A0', ' ')
        thaiDateRegex.find(withoutDots)?.let { match ->
            val day = match.groupValues[1].toIntOrNull()
            val month = monthByToken[match.groupValues[2]]
            val year = match.groupValues[3].toIntOrNull()
            if (day != null && month != null && year != null) {
                return build(day, month, year)
            }
        }

        numericDateRegex.find(rawText)?.let { match ->
            val day = match.groupValues[1].toIntOrNull()
            val month = match.groupValues[2].toIntOrNull()
            val year = match.groupValues[3].toIntOrNull()
            if (day != null && month != null && year != null) {
                return build(day, month, year)
            }
        }

        return null
    }

    private fun build(day: Int, month: Int, year: Int): ThaiDate? {
        if (month !in 1..12 || day !in 1..31) return null
        var value = year
        if (value < 100) value += 2500 // two digit year on old documents
        val yearCe = if (value >= 2400) value - 543 else value
        if (yearCe !in 1900..2100) return null
        return ThaiDate(day = day, month = month, yearCe = yearCe)
    }
}
