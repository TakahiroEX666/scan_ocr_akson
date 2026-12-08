package com.aksonocr.scan.pipeline

import kotlinx.serialization.Serializable

/** The two slip QR formats Thai banks print. */
@Serializable
enum class QrKind {
    BOT_SLIP_VERIFY,
    TRUEMONEY_SLIP,
}

/**
 * A decoded slip QR.
 *
 * The QR is the only part of a slip that is *machine readable*, so it is treated as the
 * primary source of identity: bank, transaction reference and (for TrueMoney) the date. The
 * amount is not in the BOT mini-QR, so it still comes from OCR — which is exactly why
 * [SafetyGate] refuses to auto-import an amount that has no second source.
 */
@Serializable
data class SlipQrPayload(
    val kind: QrKind,
    /** Three digit BOT code of the sending bank (BOT QR only). */
    val bankCode: String? = null,
    val transRef: String = "",
    /** `yyyy-MM-dd` from the QR (TrueMoney only). */
    val dateIso: String? = null,
    /** TrueMoney event type (tag 02), e.g. `P2P`. */
    val eventType: String? = null,
    /** Whether the tag-91 CRC matched the payload. */
    val crcValid: Boolean = false,
    /**
     * Everything odd that was noticed while parsing, kept instead of thrown away:
     * `crc-short:ABC`, `crc-missing`, `unknown-bank:999`, `country:XX`.
     */
    val warnings: List<String> = emptyList(),
)

/** Result of [SlipQr.parse]. Rejections carry the reason so the UI can explain itself. */
sealed interface QrParse {
    data class Parsed(val payload: SlipQrPayload) : QrParse

    data class Rejected(val reason: ReasonCode, val detail: String = "") : QrParse
}

/**
 * Pure Kotlin decoder for the Bank of Thailand Slip-Verify Mini-QR and the TrueMoney slip QR.
 *
 * Everything here is a TLV walk plus CRC-16/CCITT-FALSE, so it is fully unit tested on the JVM
 * (`SlipQrTest`). A PromptPay *payment* QR is rejected explicitly: it identifies a payee, not a
 * completed transfer, and treating it as a slip is how a wallet ends up with money it never
 * received.
 */
object SlipQr {

    private class Tlv(
        val tag: String,
        val value: String,
        val tagStart: Int,
        val valueStart: Int,
    )

    /** Parses [raw]; never throws. */
    fun parse(raw: String?): QrParse {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return QrParse.Rejected(ReasonCode.QR_MISSING, "empty payload")

        val top = parseTlv(trimmed)
            ?: return QrParse.Rejected(ReasonCode.QR_UNRECOGNISED, "not a TLV payload")

        val root = top.firstOrNull { it.tag == "00" }
            ?: return QrParse.Rejected(ReasonCode.QR_UNRECOGNISED, "no root tag 00")

        // A PromptPay *payment* QR is `00 = 01` with merchant account information (tag 29 or 30)
        // and a tag 63 CRC. It identifies a payee, not a completed transfer.
        val hasMerchantAccountInfo = top.any { it.tag == "29" || it.tag == "30" }
        if (root.value == "01" && (hasMerchantAccountInfo || top.any { it.tag == "63" })) {
            return QrParse.Rejected(ReasonCode.QR_PROMPTPAY_REJECTED, "PromptPay payment QR")
        }

        val warnings = ArrayList<String>()
        val crcTlv = top.firstOrNull { it.tag == "91" }
        if (crcTlv == null) {
            warnings += "crc-missing"
        } else if (crcTlv.value.length in 1..3) {
            // Some bank apps print the CRC without its leading zeros.
            warnings += "crc-short:${crcTlv.value}"
        }
        val crcValid = crcTlv?.let { crcMatches(trimmed, it) } ?: false

        val inner = parseTlv(root.value)
            ?: return QrParse.Rejected(ReasonCode.QR_UNRECOGNISED, "inner payload is not TLV")

        fun field(tag: String): String? = inner.firstOrNull { it.tag == tag }
            ?.value
            ?.takeIf { it.isNotEmpty() }

        if (field("00") == "000001") {
            val bank = field("01")
                ?: return QrParse.Rejected(ReasonCode.QR_UNRECOGNISED, "BOT QR without bank code")
            val reference = field("02")
                ?: return QrParse.Rejected(ReasonCode.QR_UNRECOGNISED, "BOT QR without reference")
            if (Banks.byCode(bank) == null) warnings += "unknown-bank:$bank"
            // Tag 51 (country) is a top-level tag, not part of the root template.
            top.firstOrNull { it.tag == "51" }?.value?.let { country ->
                if (country.uppercase() != "TH") warnings += "country:$country"
            }
            return QrParse.Parsed(
                SlipQrPayload(
                    kind = QrKind.BOT_SLIP_VERIFY,
                    bankCode = bank,
                    transRef = reference,
                    dateIso = null,
                    crcValid = crcValid,
                    warnings = warnings,
                ),
            )
        }

        if (field("00") == "01" && field("01") == "01") {
            val transactionId = field("03")
                ?: return QrParse.Rejected(ReasonCode.QR_UNRECOGNISED, "TrueMoney QR without id")
            return QrParse.Parsed(
                SlipQrPayload(
                    kind = QrKind.TRUEMONEY_SLIP,
                    bankCode = null,
                    transRef = transactionId,
                    dateIso = field("04")?.let(::ddmmyyyyToIso),
                    eventType = field("02"),
                    crcValid = crcValid,
                    warnings = warnings,
                ),
            )
        }

        return QrParse.Rejected(ReasonCode.QR_UNRECOGNISED, "unrecognised slip payload")
    }

    /** Cheap pre-check for a scanner gate: does this look like a slip QR at all? */
    fun looksLikeSlipQr(raw: String?): Boolean = parse(raw) is QrParse.Parsed

    // ------------------------------------------------------------------ TLV

    private fun parseTlv(input: String): List<Tlv>? {
        val out = ArrayList<Tlv>()
        var position = 0
        while (position < input.length) {
            if (position + 4 > input.length) return null
            val tag = input.substring(position, position + 2)
            val lengthText = input.substring(position + 2, position + 4)
            if (!tag.all { it.isAsciiDigit() } || !lengthText.all { it.isAsciiDigit() }) return null
            val length = lengthText.toIntOrNull() ?: return null
            val valueStart = position + 4
            val valueEnd = valueStart + length
            if (valueEnd > input.length) return null
            out += Tlv(tag, input.substring(valueStart, valueEnd), position, valueStart)
            position = valueEnd
        }
        return out
    }

    // ------------------------------------------------------------------ CRC

    /** CRC-16/CCITT-FALSE: polynomial 0x1021, initial value 0xFFFF, no reflection. */
    fun crc16CcittFalse(data: ByteArray): Int {
        var crc = 0xFFFF
        for (byte in data) {
            crc = crc xor ((byte.toInt() and 0xFF) shl 8)
            repeat(8) {
                crc = if (crc and 0x8000 != 0) (crc shl 1) xor 0x1021 else crc shl 1
                crc = crc and 0xFFFF
            }
        }
        return crc
    }

    /**
     * A CRC value may arrive with leading zeros stripped (`47D` for `047D`) and the tag header
     * may be shortened to `9103` by the issuer, so both canonical forms are tried.
     */
    private fun crcMatches(raw: String, crc: Tlv): Boolean {
        val expected = parseCrcValue(crc.value) ?: return false
        val canonical = raw.substring(0, crc.tagStart) + "9104"
        if (crc16CcittFalse(canonical.toByteArray(Charsets.US_ASCII)) == expected) return true
        val upToValue = raw.substring(0, crc.valueStart)
        return crc16CcittFalse(upToValue.toByteArray(Charsets.US_ASCII)) == expected
    }

    private fun parseCrcValue(value: String): Int? {
        if (value.isEmpty() || value.length > 4) return null
        if (!value.all { it.isAsciiHexDigit() }) return null
        return value.toIntOrNull(16)
    }

    // ------------------------------------------------------------------ date

    /** `DDMMYYYY`, where a year of 2400+ is Buddhist era. */
    fun ddmmyyyyToIso(value: String): String? {
        if (value.length != 8 || !value.all { it.isAsciiDigit() }) return null
        val day = value.substring(0, 2).toIntOrNull() ?: return null
        val month = value.substring(2, 4).toIntOrNull() ?: return null
        val rawYear = value.substring(4, 8).toIntOrNull() ?: return null
        val year = if (rawYear >= 2400) rawYear - 543 else rawYear
        if (month !in 1..12 || day !in 1..31 || year !in 1990..2100) return null
        if (day > daysInMonth(year, month)) return null
        return buildIsoDate(year, month, day)
    }

    fun daysInMonth(year: Int, month: Int): Int = when (month) {
        1, 3, 5, 7, 8, 10, 12 -> 31
        4, 6, 9, 11 -> 30
        2 -> if (isLeapYear(year)) 29 else 28
        else -> 0
    }

    fun isLeapYear(year: Int): Boolean =
        (year % 4 == 0 && year % 100 != 0) || year % 400 == 0

    fun buildIsoDate(year: Int, month: Int, day: Int): String =
        "${year.toString().padStart(4, '0')}-" +
            "${month.toString().padStart(2, '0')}-" +
            day.toString().padStart(2, '0')

    private fun Char.isAsciiDigit(): Boolean = this in '0'..'9'

    private fun Char.isAsciiHexDigit(): Boolean =
        this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
}
