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
            anchors = listOf("k plus", "kplus", "kbank", "เคแบงก์", "kasikorn"),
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
            anchors = listOf("krungthai", "ktb", "กรุงไทย", "next"),
            botCodes = listOf("006"),
            alwaysPrintsQr = true,
        ),
        SlipProfile(
            id = "ttb",
            displayName = "ttb touch",
            anchors = listOf("ttb", "ทีทีบี", "ทหารไทยธนชาต"),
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
            anchors = listOf("mymo", "ออมสิน", "gsb", "government savings"),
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
            id = "truemoney",
            displayName = "TrueMoney Wallet",
            anchors = listOf("truemoney", "ทรูมันนี่", "true money"),
            alwaysPrintsQr = true,
        ),
    )

    /**
     * The best profile for a page.
     *
     * The QR's bank code is trusted first (it is machine read); otherwise the anchors in the
     * first six lines are scored, because a footer can name a different bank than the app that
     * printed the slip.
     */
    fun match(lines: List<String>, qr: SlipQrPayload?): SlipProfile? {
        qr?.bankCode?.let { code ->
            ALL.firstOrNull { it.botCodes.contains(code) }?.let { return it }
        }
        val header = lines.take(6).map { ThaiText.fold(it) }.filter { it.isNotEmpty() }
        if (header.isEmpty()) return null
        var best: SlipProfile? = null
        var bestScore = 0
        for (profile in ALL) {
            var score = 0
            for (anchor in profile.anchors) {
                val foldedAnchor = ThaiText.fold(anchor)
                if (foldedAnchor.isEmpty()) continue
                if (header.any { it.contains(foldedAnchor) }) score++
            }
            if (score > bestScore) {
                bestScore = score
                best = profile
            }
        }
        return best
    }
}
