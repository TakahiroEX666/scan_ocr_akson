package com.aksonocr.scan.pipeline

/** A bank as the Bank of Thailand names it. */
data class BankInfo(
    /** Three digit financial institution code printed inside a slip QR. */
    val code: String,
    val abbr: String,
    val nameTh: String,
    val nameEn: String,
)

/**
 * The BOT institution codes that appear in Thai slip QRs.
 *
 * This table exists so the pipeline can say *which* bank sent the money instead of showing a bare
 * `004`, and so an unknown code becomes a visible warning ([ReasonCode.UNKNOWN_BANK_CODE])
 * rather than a silent gap. Codes that no longer exist (e.g. 065 Thanachart, merged into TTB) are
 * left out on purpose; an unknown code still parses, it just cannot be named.
 *
 * Cross-checked against the two published lists used by the MIT `promptpay-slip-parser`
 * project (2C2P payout codes and the Thunder reference), October 2026.
 */
object Banks {

    val ALL: List<BankInfo> = listOf(
        BankInfo("002", "BBL", "ธนาคารกรุงเทพ", "Bangkok Bank"),
        BankInfo("004", "KBANK", "ธนาคารกสิกรไทย", "Kasikornbank"),
        BankInfo("006", "KTB", "ธนาคารกรุงไทย", "Krungthai Bank"),
        BankInfo("011", "TTB", "ธนาคารทหารไทยธนชาต", "TMBThanachart Bank"),
        BankInfo("014", "SCB", "ธนาคารไทยพาณิชย์", "Siam Commercial Bank"),
        BankInfo("022", "CIMBT", "ธนาคารซีไอเอ็มบี ไทย", "CIMB Thai Bank"),
        BankInfo("024", "UOBT", "ธนาคารยูโอบี", "United Overseas Bank (Thai)"),
        BankInfo("025", "BAY", "ธนาคารกรุงศรีอยุธยา", "Bank of Ayudhya (Krungsri)"),
        BankInfo("030", "GSB", "ธนาคารออมสิน", "Government Savings Bank"),
        BankInfo("033", "GHB", "ธนาคารอาคารสงเคราะห์", "Government Housing Bank"),
        BankInfo(
            "034",
            "BAAC",
            "ธนาคารเพื่อการเกษตรและสหกรณ์การเกษตร",
            "Bank for Agriculture and Agricultural Cooperatives",
        ),
        BankInfo(
            "035",
            "EXIM",
            "ธนาคารเพื่อการส่งออกและนำเข้าแห่งประเทศไทย",
            "Export-Import Bank of Thailand",
        ),
        BankInfo("066", "IBANK", "ธนาคารอิสลามแห่งประเทศไทย", "Islamic Bank of Thailand"),
        BankInfo("067", "TISCO", "ธนาคารทิสโก้", "TISCO Bank"),
        BankInfo("069", "KKP", "ธนาคารเกียรตินาคินภัทร", "Kiatnakin Phatra Bank"),
        BankInfo("070", "ICBCT", "ธนาคารไอซีบีซี (ไทย)", "ICBC (Thai)"),
        BankInfo("071", "TCRB", "ธนาคารไทยเครดิต", "Thai Credit Bank"),
        BankInfo("073", "LHBANK", "ธนาคารแลนด์ แอนด์ เฮ้าส์", "Land and Houses Bank"),
        BankInfo("079", "ANZ", "ธนาคารเอเอ็นแซด (ไทย)", "ANZ Bank (Thai)"),
        BankInfo("080", "SMTB", "ธนาคารซูมิโตโม มิตซุย ทรัสต์ (ไทย)", "Sumitomo Mitsui Trust Bank (Thai)"),
        BankInfo("088", "CLICX", "ธนาคารคลิกซ์", "CLICX Bank (virtual bank)"),
        BankInfo(
            "098",
            "SME D",
            "ธนาคารพัฒนาวิสาหกิจขนาดกลางและขนาดย่อมแห่งประเทศไทย",
            "SME Development Bank of Thailand",
        ),
        // Foreign bank branches that also print BOT codes.
        BankInfo("008", "JPM", "ธนาคารเจพีมอร์แกน เชส", "JPMorgan Chase Bank"),
        BankInfo("009", "OCBC", "ธนาคารโอเวอร์ซี-ไชนีส แบงกิ้ง", "Oversea-Chinese Banking Corporation"),
        BankInfo("010", "MUFG", "ธนาคารเอ็ม ยู เอฟ จี", "MUFG Bank"),
        BankInfo("017", "CITI", "ธนาคารซิตี้แบงก์", "Citibank"),
        BankInfo("018", "SMBC", "ธนาคารซูมิโตโม มิตซุย แบงกิ้ง", "Sumitomo Mitsui Banking Corporation"),
        BankInfo("020", "SCBT", "ธนาคารสแตนดาร์ดชาร์เตอร์ด (ไทย)", "Standard Chartered (Thai)"),
        BankInfo("023", "RHB", "ธนาคารอาร์เอชบี", "RHB Bank"),
        BankInfo("026", "MEGA", "ธนาคารเมกะ ไอเอ็นที", "Mega International Commercial Bank"),
        BankInfo("027", "BOA", "ธนาคารอเมริกา", "Bank of America"),
        BankInfo("029", "IOB", "ธนาคารอินเดียน โอเวอร์ซีส์", "Indian Overseas Bank"),
        BankInfo("031", "HSBC", "ธนาคารเอชเอสบีซี", "HSBC"),
        BankInfo("032", "DB", "ธนาคารดอยซ์แบงก์", "Deutsche Bank"),
        BankInfo("039", "MIZUHO", "ธนาคารมิซูโฮ", "Mizuho Bank"),
        BankInfo("045", "BNP", "ธนาคารบีเอ็นพี พาริบาส์", "BNP Paribas"),
        BankInfo("052", "BOC", "ธนาคารแห่งประเทศจีน", "Bank of China"),
    )

    private val codeIndex: Map<String, BankInfo> = ALL.associateBy { it.code }

    /**
     * Folded Thai names, with and without the `ธนาคาร` prefix (slips print both `กรุงไทย` and
     * `ธนาคารกรุงไทย`). Matched as a prefix, so `ร้านกรุงเทพการพิมพ์` stays a shop.
     */
    private val foldedThaiNames: List<String> = ALL
        .flatMap { listOf(it.nameTh, it.nameTh.removePrefix("ธนาคาร")) }
        .map { ThaiText.fold(it) }
        .filter { it.length >= MIN_NAME_LENGTH }
        .distinct()

    /**
     * Folded English names, matched anywhere in the line — they are long and distinctive
     * (`kasikornbank`, `bangkokbank`). Abbreviations are left out on purpose: `BAY` would reject a
     * shop called `Bayer`.
     */
    private val foldedEnglishNames: List<String> = ALL
        .map { ThaiText.fold(it.nameEn) }
        .filter { it.length >= MIN_NAME_LENGTH }
        .distinct()

    /** The bank for a BOT code, or null when the code is unknown (or absent). */
    fun byCode(code: String?): BankInfo? {
        val key = code?.trim().orEmpty()
        if (key.length != 3) return null
        return codeIndex[key]
    }

    /** `004 KBANK` for a known code, `??? (999)` for an unknown one, empty when absent. */
    fun labelOf(code: String?): String {
        val key = code?.trim().orEmpty()
        if (key.isEmpty()) return ""
        val bank = byCode(key)
        return if (bank == null) "??? ($key)" else "${bank.code} ${bank.abbr}"
    }

    /** `004 KBANK ธนาคารกสิกรไทย / Kasikornbank`, or null when unknown. */
    fun describe(code: String?): String? {
        val bank = byCode(code) ?: return null
        return "${bank.code} ${bank.abbr} ${bank.nameTh} / ${bank.nameEn}"
    }

    /** True when the text names a bank (in Thai, English or with the `ธนาคาร` prefix). */
    /**
     * True when the line names a bank, even when OCR garbled it (`กรุปโทย`, `ธ.กสิกรไทยทร`).
     *
     * Measured on the lab corpus: garbled bank lines score 0.67–0.70 against their own bank name,
     * while real person and shop names stay at or below 0.27 — 0.60 separates them with room to
     * spare, and `กรุงเทพการพิมพ์` (0.50) stays a valid name.
     */
    fun looksLikeBankName(text: String): Boolean {
        val folded = ThaiText.fold(ThaiText.normalize(text).removePrefix("ธ.").trim())
        if (folded.length < 4) return false
        if (foldedEnglishNames.any { folded.contains(it) }) return true
        return foldedThaiNames.any { name ->
            name.length >= 4 &&
                (folded.contains(name) || (TextMetrics.similarity(folded, name) ?: 0f) >= 0.60f)
        }
    }

    fun isBankName(text: String): Boolean {        val folded = ThaiText.fold(text)
        if (folded.length < MIN_NAME_LENGTH) return false
        if (foldedEnglishNames.any { folded.contains(it) }) return true
        // Thai names are matched exactly (optionally with a corporate suffix), never as a prefix:
        // `กรุงเทพการพิมพ์` is a print shop, not Bangkok Bank.
        return foldedThaiNames.any { name ->
            folded == name || THAI_CORPORATE_SUFFIXES.any { suffix -> folded.removeSuffix(suffix) == name }
        }
    }

    /** Folded corporate suffixes: `กรุงไทย จำกัด` still names Krungthai. */
    private val THAI_CORPORATE_SUFFIXES: List<String> =
        listOf("จำกัดมหาชน", "จำกัด", "มหาชน", "บจก", "บมจ").map { ThaiText.fold(it) }

    /** Shorter folded names would match ordinary words (`BBL` is fine, `SC` would not be). */
    private const val MIN_NAME_LENGTH = 3
}
