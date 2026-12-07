package com.aksonocr.scan.domain.parser

import com.aksonocr.scan.domain.IdCardInfo

/**
 * Extracts Thai ID-card fields from the **AksonOCR** transcript.
 *
 * The parser is intentionally regex/heuristic based and framework free:
 * * citizen id: `\d[\s-]?\d{4}[\s-]?\d{5}[\s-]?\d{2}[\s-]?\d` (+ a fallback that removes
 *   the spaces OCR likes to insert between every digit), then Mod-11 validation
 * * name: searches for นาย / นาง / นางสาว / ด.ช. / ด.ญ. and keeps the remainder of that line
 * * birth date: delegated to [ThaiDateParser]
 * * address: everything after `ที่อยู่` until a stop keyword or a blank line
 *
 * Every field that cannot be found is reported in [IdCardInfo.issues] so the UI can
 * flag the record as `needsReview`.
 */
object ThaiIdCardParser {

    private const val ADDRESS_LABEL = "ที่อยู่"

    /** agent.md mandated pattern (13 digits with optional separators). */
    private val idNumberRegex = Regex("""\d[\s-]?\d{4}[\s-]?\d{5}[\s-]?\d{2}[\s-]?\d""")

    /** Fallback: OCR that space-separates every digit, after collapsing digit gaps. */
    private val compactIdRegex = Regex("""\d{13}""")
    private val digitGapRegex = Regex("""(?<=\d)[\s\u00A0-]+(?=\d)""")

    private val prefixRegex = Regex("""(ด\.ช\.|ด\.ญ\.|เด็กชาย|เด็กหญิง|นางสาว|นาง|นาย)""")

    private val nameNoise = listOf(
        "ชื่อตัวและชื่อสกุล", "ชื่อตัวและชื่อสกุลเดิม", "ชื่อตัว", "ชื่อสกุลเดิม",
        "ชื่อสกุล", "ชื่อ-สกุล", "ชื่อ", "NAME", "Name",
    )

    private val addressStopKeywords = listOf(
        "ศาสนา", "วันออกบัตร", "วันหมดอายุ", "วันที่ออกบัตร", "วันที่หมดอายุ",
        "เกิดวันที่", "เลขประจำตัว", "ชื่อตัว", "ชื่อ-สกุล", "ที่อยู่",
    )

    /**
     * @param rawText the full OCR transcript (lines joined with `\n`).
     */
    fun parse(rawText: String): IdCardInfo {
        val lines = rawText
            .split('\n', '\r')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val id = extractCitizenId(rawText)
        val (prefix, fullName) = extractName(lines)
        val birthDate = extractBirthDate(lines, rawText)
        val address = extractAddress(lines)

        val issues = mutableListOf<String>()
        if (id.first == null) {
            issues += "ไม่พบเลขประจำตัวประชาชน"
        } else if (!id.second) {
            issues += "checksum ของเลขบัตรไม่ถูกต้อง"
        }
        if (fullName == null) issues += "ไม่พบชื่อ – นามสกุล"
        if (birthDate == null) issues += "ไม่พบวันเกิด"
        if (address == null) issues += "ไม่พบที่อยู่"

        return IdCardInfo(
            citizenId = id.first?.let { ThaiIdChecksum.format(it) },
            checksumValid = id.second,
            prefix = prefix,
            fullName = fullName,
            birthDate = birthDate?.toThaiDisplay(),
            birthDateIso = birthDate?.toIso(),
            address = address,
            issues = issues,
        )
    }

    /** @return digits-only citizen id (or null) and whether the checksum passed. */
    private fun extractCitizenId(rawText: String): Pair<String?, Boolean> {
        val candidates = LinkedHashSet<String>()

        idNumberRegex.findAll(rawText).forEach { match ->
            val digits = ThaiIdChecksum.normalize(match.value)
            if (digits.length == 13) candidates += digits
        }

        if (candidates.none { ThaiIdChecksum.isValid(it) }) {
            // Collapse only inside each line: digits from different lines must never merge
            // into a bogus 13 digit number.
            for (line in rawText.split('\n', '\r')) {
                val collapsed = line.replace(digitGapRegex, "")
                compactIdRegex.findAll(collapsed).forEach { candidates += it.value }
            }
        }

        if (candidates.isEmpty()) return null to false

        val valid = candidates.firstOrNull { ThaiIdChecksum.isValid(it) }
        return (valid ?: candidates.first()) to (valid != null)
    }

    /**
     * @return (prefix, name-without-prefix). Both null when no name line is found.
     *
     * Lines carrying the name label (`ชื่อตัวและชื่อสกุล`, `ชื่อ-สกุล`) win over any other
     * line that happens to contain a prefix, and the former-name line (`ชื่อสกุลเดิม`) is
     * skipped — otherwise an old surname can be returned instead of the current one.
     */
    private fun extractName(lines: List<String>): Pair<String?, String?> {
        val indicesByPriority = lines.indices.sortedBy { index ->
            val line = lines[index]
            when {
                line.contains("ชื่อตัว") || line.contains("ชื่อ-สกุล") -> 0
                line.contains("ชื่อสกุลเดิม") -> 3
                else -> 1
            }
        }

        for (index in indicesByPriority) {
            val line = lines[index]
            if (line.contains(ADDRESS_LABEL) || line.contains("ชื่อสกุลเดิม")) continue

            val match = prefixRegex.find(line)
            if (match != null) {
                val remainder = cleanName(line.substring(match.range.last + 1))
                if (remainder.length >= 2) return match.value to remainder
            } else if (!line.contains("ชื่อ")) {
                continue
            }

            // `ชื่อตัวและชื่อสกุล` on its own line, or a label line ending with the prefix.
            val nextLine = lines.getOrNull(index + 1) ?: continue
            if (nextLine.contains(ADDRESS_LABEL)) continue
            val nextClean = cleanName(nextLine)
            if (nextClean.length < 2 || nextClean.any { it.isDigit() }) continue

            val nextMatch = prefixRegex.find(nextClean)
            val nextPrefix = nextMatch?.value ?: match?.value
            val nextName = if (nextMatch != null) {
                cleanName(nextClean.substring(nextMatch.range.last + 1))
            } else {
                nextClean
            }
            if (nextName.length >= 2) return nextPrefix to nextName
        }
        return null to null
    }

    /**
     * Thai ID cards print `วันออกบัตร` / `วันหมดอายุ` on the same row as `เกิดวันที่`, so a
     * whole-text date search can return the issue date. Prefer the `เกิด…` line and cut it
     * before the neighbouring date labels.
     */
    private fun extractBirthDate(lines: List<String>, rawText: String): ThaiDate? {
        var sawBirthLabel = false
        for (line in lines) {
            if (!line.contains("เกิด")) continue
            sawBirthLabel = true
            val segment = line
                .substringBefore("ออกบัตร")
                .substringBefore("หมดอายุ")
            ThaiDateParser.parse(segment)?.let { return it }
        }
        for (line in lines) {
            if (line.contains("เกิด") || line.contains("ออกบัตร") || line.contains("หมดอายุ")) continue
            ThaiDateParser.parse(line)?.let { return it }
        }
        // Fall back to a whole-text search only when the card has no "เกิด" label at all;
        // otherwise the issue/expiry date would be returned instead.
        return if (sawBirthLabel) null else ThaiDateParser.parse(rawText)
    }

    private fun cleanName(raw: String): String {
        var value = raw
        for (noise in nameNoise) {
            value = value.replace(noise, " ")
        }
        value = value
            .replace(Regex("""[\s:：]+"""), " ")
            .replace(Regex("""^[-.,]+|[-.,]+$"""), "")
            .trim()
        // Drop column labels / stray digits that follow the name on the same line.
        val firstDigit = value.indexOfFirst { it.isDigit() }
        if (firstDigit > 0) value = value.substring(0, firstDigit).trim()
        return value.replace(Regex("""\s{2,}"""), " ")
    }

    private fun extractAddress(lines: List<String>): String? {
        val labelIndex = lines.indexOfFirst { it.contains(ADDRESS_LABEL) }
        if (labelIndex < 0) return null

        val builder = StringBuilder()
        val firstLine = lines[labelIndex].substringAfter(ADDRESS_LABEL)
            .trim()
            .trim(':', '：', '-')
            .trim()
        if (firstLine.isNotEmpty()) builder.append(firstLine)

        for (index in labelIndex + 1 until lines.size) {
            val line = lines[index].trim()
            if (line.isEmpty()) break
            if (addressStopKeywords.any { line.contains(it) }) break
            if (builder.isNotEmpty()) builder.append(' ')
            builder.append(line)
        }

        val address = builder.toString().trim()
        return address.ifEmpty { null }
    }
}
