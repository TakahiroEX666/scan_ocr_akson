package com.aksonocr.scan.domain

/**
 * What the user is currently scanning.
 *
 * The OCR pipeline itself is identical for both modes; the mode only changes
 * the guide frame ratio, how many lines we read per frame and whether the
 * [com.aksonocr.scan.domain.parser.ThaiIdCardParser] runs on the result.
 */
enum class ScanMode {
    DOCUMENT,
    ID_CARD,
}
