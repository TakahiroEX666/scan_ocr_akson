package com.aksonocr.scan.domain

/**
 * Fields parsed out of a Thai ID card.
 *
 * Any `null` field, or a failed Mod-11 checksum, makes [needsReview] true so the
 * UI can warn the user and let them fix the values by hand.
 */
data class IdCardInfo(
    /** 13 digits, formatted as `1-1017-00202-65-8`, or null when not found. */
    val citizenId: String?,
    val checksumValid: Boolean,
    /** นาย / นาง / นางสาว / ด.ช. / ด.ญ. */
    val prefix: String?,
    /** Name without the prefix. */
    val fullName: String?,
    /** Human readable Thai date, e.g. `1 ม.ค. 2530` (Buddhist era). */
    val birthDate: String?,
    /** ISO-8601 Gregorian date (yyyy-MM-dd) or null. */
    val birthDateIso: String?,
    val address: String?,
    /** Thai messages describing what is missing or invalid. */
    val issues: List<String>,
) {
    val needsReview: Boolean get() = issues.isNotEmpty()

    companion object {
        val EMPTY = IdCardInfo(
            citizenId = null,
            checksumValid = false,
            prefix = null,
            fullName = null,
            birthDate = null,
            birthDateIso = null,
            address = null,
            issues = listOf("ยังไม่ได้อ่านข้อมูลจากบัตร"),
        )
    }
}
