package com.aksonocr.scan.pipeline

/**
 * Did the money come in, go out, or move between the person's own wallets?
 *
 * Getting this wrong is worse than not classifying at all: an incoming transfer recorded as an
 * expense doubles the apparent spending for the month. So the classifier only answers when the
 * slip itself says so (the bank's own wording), and otherwise returns [RecordKind.UNKNOWN]
 * with [ReasonCode.DIRECTION_GUESSED] so the UI asks.
 */
object DirectionClassifier {

    /** The bank's own wording for money arriving. */
    val MONEY_IN = listOf(
        "เงินเข้า", "ได้รับเงิน", "เงินโอนเข้า", "โอนเข้า", "รับเงินเข้า", "รับเงินสำเร็จ",
        "received", "you received", "money in", "deposit", "credited",
    )

    /** The bank's own wording for money leaving. */
    val MONEY_OUT = listOf(
        "โอนเงินสำเร็จ", "โอนสำเร็จ", "transfer completed", "payment completed",
        "ชำระเงินสำเร็จ", "ชำระบิล", "จ่ายบิล", "จ่ายเงินผ่าน", "จ่ายเงินสำเร็จ",
        "เติมเงินสำเร็จ", "top up completed", "withdraw", "ถอนเงิน", "paid",
    )

    /** A payment to a shop, a card or a bill: never a move between the person's accounts. */
    val BILL_MARKERS = listOf(
        "payment completed", "bill payment", "ชำระบิล", "จ่ายบิล", "ชำระค่าบัตร", "payment",
    )

    data class Result(
        val kind: RecordKind,
        val reasons: List<ReasonCode>,
        val evidence: List<String> = emptyList(),
    )

    /**
     * @param text every line joined (normalized), used for the bank's wording.
     * @param ownerNames the person's own names (from settings); used for self-transfer.
     */
    /** Words that mark a company/biller rather than a person. */
    val BUSINESS_MARKERS = listOf(
        "จำกัด", "บริษัท", "coltd", "co ltd", "company", "ltd", "corporation", "inc",
        "ช็อป", "ชอป", "shop", "มาร์ท", "mart", "7-11", "7eleven", "เซเว่น",
    )

    /** True when the name looks like a company, a shop or a counter service. */
    fun looksLikeBusiness(name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        return BUSINESS_MARKERS.any { ThaiText.containsFolded(name, it) }
    }

    fun classify(
        text: String,
        sender: String?,
        receiver: String?,
        ownerNames: List<String>,
        isMerchantQr: Boolean,
    ): Result {
        val evidence = ArrayList<String>()
        val moneyIn = MONEY_IN.filter { ThaiText.containsFolded(text, it) }
        val moneyOut = MONEY_OUT.filter { ThaiText.containsFolded(text, it) }
        val isBill = BILL_MARKERS.any { ThaiText.containsFolded(text, it) }
        val receiverIsOwner = ownerNames.isNotEmpty() && matchesOwner(receiver, ownerNames)
        val senderIsBusiness = looksLikeBusiness(sender)
        val receiverIsBusiness = looksLikeBusiness(receiver)

        evidence += moneyIn.map { "in:$it" }
        evidence += moneyOut.map { "out:$it" }

        if (receiverIsOwner) {
            // Money landing in one of the person's own accounts. A company sender makes it income
            // (salary, refund) rather than a move between the person's wallets.
            return if (senderIsBusiness) {
                Result(
                    kind = RecordKind.INCOME,
                    reasons = listOf(ReasonCode.DIRECTION_INFERRED),
                    evidence = evidence + "receiver:owner,sender:business",
                )
            } else {
                Result(
                    kind = RecordKind.SELF_TRANSFER,
                    reasons = listOf(ReasonCode.SELF_TRANSFER_SUSPECTED, ReasonCode.DIRECTION_CONFIRMED),
                    evidence = evidence + "receiver:owner",
                )
            }
        }
        if (sameParty(sender, receiver)) {
            return Result(
                kind = RecordKind.SELF_TRANSFER,
                reasons = listOf(ReasonCode.SELF_TRANSFER_SUSPECTED, ReasonCode.DIRECTION_CONFIRMED),
                evidence = evidence + "sender==receiver",
            )
        }
        if (isMerchantQr || isBill) {
            return Result(
                kind = RecordKind.SPENDING,
                reasons = listOf(ReasonCode.DIRECTION_CONFIRMED),
                evidence = evidence + "bill-or-merchant",
            )
        }
        // Both wordings can appear on one slip (a fee line, a QR caption), so the counts decide.
        if (moneyIn.size > moneyOut.size) {
            return Result(RecordKind.INCOME, listOf(ReasonCode.DIRECTION_CONFIRMED), evidence)
        }
        if (moneyOut.isNotEmpty()) {
            return Result(RecordKind.SPENDING, listOf(ReasonCode.DIRECTION_CONFIRMED), evidence)
        }
        // No wording at all (the title was a logo): a slip that pays a company is money going out.
        // Money arriving always carries the bank's own wording, so this stays one-directional.
        if (receiverIsBusiness) {
            return Result(
                kind = RecordKind.SPENDING,
                reasons = listOf(ReasonCode.DIRECTION_INFERRED),
                evidence = evidence + "receiver:business",
            )
        }
        return Result(RecordKind.UNKNOWN, listOf(ReasonCode.DIRECTION_GUESSED), evidence)
    }

    /** True when [name] names one of the person's own names (folded, marks ignored). */
    fun matchesOwner(name: String?, ownerNames: List<String>): Boolean {
        val foldedName = ThaiText.fold(name.orEmpty())
        if (foldedName.length < 4) return false
        return ownerNames.any { owner ->
            val foldedOwner = ThaiText.fold(owner)
            foldedOwner.length >= 4 &&
                (foldedName.contains(foldedOwner) || (foldedName.length >= 4 && foldedOwner.contains(foldedName)))
        }
    }

    /**
     * True when sender and receiver name the same party: at least one full word (3+ chars)
     * shared, and more than half of the shorter name's words shared. Initials alone never pair.
     */
    fun sameParty(sender: String?, receiver: String?): Boolean {
        val senderWords = words(sender.orEmpty())
        val receiverWords = words(receiver.orEmpty())
        if (senderWords.isEmpty() || receiverWords.isEmpty()) return false
        val shared = senderWords.count { word -> receiverWords.any { it == word } }
        val hasFullWord = senderWords.any { it.length >= 3 && receiverWords.any { other -> other == it } }
        if (!hasFullWord) return false
        val smaller = minOf(senderWords.size, receiverWords.size)
        return shared * 2 > smaller
    }

    private fun words(name: String): List<String> =
        ThaiText.normalize(name)
            .split(' ')
            .map { ThaiText.fold(it) }
            .filter { it.length >= 2 }
}
