package com.aksonocr.scan.pipeline

/**
 * A bank/app profile: the anchors that identify who printed the slip, plus the labels that
 * app uses.
 *
 * The point of a profile table is that adding a new bank is a **data** change (one entry and
 * one lab case), not a change to the extraction code. This is the alternative to burying a
 * growing pile of `if (line.contains(...))` checks in the pipeline.
 */
data class SlipProfile(
    val id: String,
    val displayName: String,
    /** Folded anchors found near the top of a slip. */
    val anchors: List<String> = emptyList(),
    /** Extra amount labels this app prints. */
    val amountLabels: List<String> = emptyList(),
    /** BOT three-digit bank codes this app sends with. */
    val botCodes: List<String> = emptyList(),
    /** True when the app always prints a slip QR (so a missing QR is suspicious). */
    val alwaysPrintsQr: Boolean = false,
)

/** The built-in profiles. Unmatched documents fall back to the generic rules. */
object SlipProfiles {

    val GENERIC = SlipProfile(id = "generic", displayName = "Generic slip")

    val ALL: List<SlipProfile> = listOf(
        SlipProfile(
            id = "kbank_kplus",
            displayName = "K PLUS",
            anchors = listOf("k plus", "kplus", "kbank", "เคแบงก์", "กสิกรไทย", "เคพลัส", "kasikorn"),
            botCodes = listOf("004"),
            alwaysPrintsQr = true,
        ),
        SlipProfile(
            id = "kbank_make",
            displayName = "make by KBank",
            anchors = listOf("make by kbank", "make"),
            botCodes = listOf("004"),
            alwaysPrintsQr = true,
        ),
        SlipProfile(
            id = "scb_easy",
            displayName = "SCB EASY",
            anchors = listOf("scb", "scb easy", "ไทยพาณิชย์", "siam commercial"),
            botCodes = listOf("014"),
            alwaysPrintsQr = true,
        ),
        SlipProfile(
            id = "ktb_next",
            displayName = "Krungthai NEXT",
            anchors = listOf("krungthai", "ktb", "กรุงไทย", "next", "จ่ายบิล", "เติมเงิน"),
            botCodes = listOf("006"),
            alwaysPrintsQr = true,
        ),
        SlipProfile(
            id = "ttb",
            displayName = "ttb touch",
            anchors = listOf("ttb", "ทีทีบี", "ทหารไทยธนชาต", "ไทยธนชาต"),
            botCodes = listOf("011"),
            alwaysPrintsQr = true,
        ),
        SlipProfile(
            id = "bbl",
            displayName = "Bangkok Bank",
            anchors = listOf("bangkok bank", "bbl", "กรุงเทพ"),
            botCodes = listOf("002"),
            alwaysPrintsQr = true,
        ),
        SlipProfile(
            id = "krungsri",
            displayName = "Krungsri",
            anchors = listOf("krungsri", "กรุงศรี", "bay"),
            botCodes = listOf("025"),
            alwaysPrintsQr = true,
        ),
        SlipProfile(
            id = "gsb_mymo",
            displayName = "MyMo (GSB)",
            anchors = listOf("mymo", "ออมสิน", "gsb", "by gsb", "government savings", "รายการชำระบิลสำเร็จ"),
            botCodes = listOf("030"),
            alwaysPrintsQr = true,
        ),
        SlipProfile(
            id = "baac",
            displayName = "BAAC",
            anchors = listOf("baac", "ธ.ก.ส", "ธกส", "เพื่อการเกษตร"),
            botCodes = listOf("034"),
            alwaysPrintsQr = true,
        ),
        SlipProfile(
            id = "paotang",
            displayName = "เป๋าตัง",
            // The app name comes back misspelled often, so the scheme's own wording is used too.
            anchors = listOf("เป๋าตัง", "เป้าตัง", "เป๊าตัง", "จำนวนเงินที่ชำระ", "สิทธิไทยช่วยไทย"),
            amountLabels = listOf("จำนวนเงินที่ชำระ", "ค่าสินค้า"),
        ),
        SlipProfile(
            id = "truemoney",
            displayName = "TrueMoney Wallet",
            anchors = listOf("truemoney", "ทรูมันนี่", "true money"),
            alwaysPrintsQr = true,
        ),
    )

    /**
     * The best profile for a page.
     *
     * The QR's bank code is trusted first (it is machine read). Several apps can share one code
     * (004 is both K PLUS and make by KBank), so when more than one matches, the anchors printed on
     * the slip decide. Without a usable code, the anchors in the first six lines decide — the
     * header, because a footer can name a different bank than the app that printed the slip.
     */
    fun match(lines: List<String>, qr: SlipQrPayload?): SlipProfile? {
        val header = lines.take(6).map { ThaiText.fold(it) }.filter { it.isNotEmpty() }

        qr?.bankCode?.let { code ->
            val byCode = ALL.filter { it.botCodes.contains(code) }
            if (byCode.size == 1) return byCode.first()
            if (byCode.size > 1) {
                return bestByAnchors(byCode, header) ?: byCode.first()
            }
        }
        if (header.isEmpty()) return null
        return bestByAnchors(ALL, header)
    }

    private fun bestByAnchors(
        profiles: List<SlipProfile>,
        foldedHeader: List<String>,
    ): SlipProfile? {
        var best: SlipProfile? = null
        var bestScore = 0
        for (profile in profiles) {
            var score = 0
            for (anchor in profile.anchors) {
                val foldedAnchor = ThaiText.fold(anchor)
                // Very short anchors (`K+` folds to `k`) match almost any header, so they are
                // ignored; longer anchors are worth more, which makes a distinctive phrase
                // (`make by kbank`) always beat a stray bank word.
                if (foldedAnchor.length < MIN_ANCHOR_LENGTH) continue
                if (foldedHeader.any { it.contains(foldedAnchor) }) score += foldedAnchor.length
            }
            if (score > bestScore) {
                bestScore = score
                best = profile
            }
        }
        return best
    }

    private const val MIN_ANCHOR_LENGTH = 3
}
