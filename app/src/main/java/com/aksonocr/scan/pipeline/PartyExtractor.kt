package com.aksonocr.scan.pipeline

/**
 * Party extraction from the *geometry* of a slip.
 *
 * Labels alone are not enough: K PLUS, Dime! and Krungthai NEXT all print the sender above a
 * masked account number and the receiver under the next one, with no label in sight. So the
 * masked account number is the anchor:
 *
 * ```
 * นางสาวสมหญิง ใจดี              <- sender (above the first mask)
 * XXX-XXX-1234-X                 <- sender account
 * บริษัท ปุ๊ เรือสำเภา จำกัด        <- receiver (between the two masks)
 * XXX-XXX-5678-X                 <- receiver account
 * ```
 *
 * A merchant QR prints its product and the shop in parentheses (`SCB มณี SHOP (ปุ๊ เรือสำเภา)`),
 * which is unwrapped here so the ledger records the shop, not the product.
 */
object PartyExtractor {

    /** `XXX-XXX-1234-X`, `xxx-x-x5678-x`, `•••• 1234`. */
    val MASKED_ACCOUNT = Regex("""(?i)(?:[x*•]{2,}[-\sx*•]*|[x*•]-)(\d{3,4})(?:-[\dx*•])?""")

    /** A Thai mobile number printed under a top-up biller. */
    val PHONE = Regex("""0\d{2}-\d{3}-\d{4}""")

    /** Labels a slip may print instead of (or in addition to) the positional layout. */
    val SENDER_LABELS = listOf("จาก", "ผู้โอน", "ชื่อบัญชีผู้โอน", "ต้นทาง", "from", "sender")
    val RECEIVER_LABELS = listOf("ไปยัง", "ถึง", "ผู้รับ", "ปลายทาง", "to", "receiver", "payee")
    val MEMO_LABELS = listOf("บันทึกช่วยจำ", "หมายเหตุ", "memo", "note", "remark")

    /** Words that can never be a person or a shop. */
    val NAME_REJECT = listOf(
        "ธนาคาร", "bank", "kbank", "k plus", "kplus", "scb", "ktb",
        "ttb", "bbl", "krungthai", "krungsri", "gsb", "baac", "dime", "oime", "make",
        // Labels the wallet apps print above an account; `ผู้ให้บริการ` was taken as a sender.
        "ผู้ให้บริการ", "ผู้รับบริการ", "service provider",
        "scan for", "scan to verify", "verify slip", "ตรวจสอบสลิป", "สแกนเพื่อตรวจสอบ",
        // QR captions printed under the code on SCB/KBank slips: they are never the payee.
        "สแกนคิวอาร์โค้ด", "ตรวจสอบสถานะ", "เพื่อตรวจสอบ", "ผู้รับเงินสามารถสแกน",
        "transfer completed", "payment completed", "โอนเงินสำเร็จ", "ชำระเงินสำเร็จ",
        "top up completed", "เติมเงินสำเร็จ", "slip id", "transaction id", "เลขที่รายการ",
        "amount", "จำนวนเงิน", "fee", "ค่าธรรมเนียม", "thb", "บาท",
        // Polite footers and contact lines sit at the bottom of almost every slip. They pass the
        // "is this a name" rules on their own, and the positional receiver scan after a single
        // mask happily took `ขอบคุณที่ใช้บริการ` as the payee — which also hid the fact that the
        // real name was never boxed. Never the party.
        "ขอบคุณที่ใช้บริการ", "ขอบคุณที่ทำรายการ", "ขอบคุณสำหรับ", "ขอบคุณที่ใช้",
        "thank you for", "thank you",
        "ติดต่อสอบถาม", "สอบถามข้อมูล", "ฝ่ายบริการลูกค้า", "บริการลูกค้า",
        "call center", "customer service", "www.", "facebook", "line id",
        "อัตราแลกเปลี่ยน", "อัตราค่าบริการ", "โปรดเก็บ", "เก็บสลิป", "ตรวจสอบที่",
    )

    /** Merchant QR products. The shop's own name is printed inside the parentheses after one. */
    val MERCHANT_PRODUCTS = listOf(
        "SCB มณี SHOP", "SCB แม่มณี", "แม่มณี", "K SHOP", "KShop", "ถุงเงิน",
        "Krungthai ถุงเงิน", "TrueMoney Shop", "BBL Merchant",
    )

    data class Result(
        val sender: TextField = TextField.EMPTY,
        val receiver: TextField = TextField.EMPTY,
        val accountLast4: TextField = TextField.EMPTY,
        val merchantName: TextField = TextField.EMPTY,
        /** The payment rail, when the receiver was one (`LINE Pay`); the receiver is the merchant. */
        val channel: TextField = TextField.EMPTY,
    )

    fun extract(lines: List<String>): Result {
        if (lines.isEmpty()) return Result()
        val masked = lines.mapIndexedNotNull { index, line ->
            val strict = MASKED_ACCOUNT.find(line)
            when {
                strict != null -> index to strict.groupValues[1].takeIf { it.length == 4 }
                // A garbled mask (`X-7L6ZX-X-XXX`, `S-ZZ9XXX-XXX`) still marks where an account
                // sits: its position is what keeps the sender and receiver apart, even though the
                // digits themselves are unreadable.
                looksLikeMask(line) -> index to null
                else -> null
            }
        }
        val merchant = merchantPayee(lines)
        val labelledSender = labelledName(lines, SENDER_LABELS)
        val labelledReceiver = labelledName(lines, RECEIVER_LABELS)
        // Bill slips name the receiver account instead of the shop (`ชื่อบัญชี : ชิงชัย เมฆทิพย์พาชัย`).
        // Without it a bill payment has an amount and no payee at all.
        // Exactly one `ชื่อบัญชี` line. With two (payer above receiver, tails dropped by OCR) the
        // first match could be the payer, which would label the payment with your own name.
        val accountNameLines = lines.count { ThaiText.containsAnyFolded(it, ACCOUNT_NAME_LABELS) }
        val accountName = if (accountNameLines == 1) {
            labelledName(lines, ACCOUNT_NAME_LABELS)
        } else {
            TextField.EMPTY
        }

        if (masked.isEmpty()) {
            val candidate = labelledReceiver.takeUnless { it.isEmpty }
                ?: accountName.takeUnless { it.isEmpty }
                ?: merchant
            val (receiverField, channelField) = withChannel(candidate, lines)
            return Result(
                sender = labelledSender,
                receiver = receiverField,
                channel = channelField,
                merchantName = merchant,
            )
        }

        val (firstIndex, firstLast4) = masked.first()
        // Two lines only: the name sits directly above the account. Walking further up starts
        // picking up the app's logo (`QKe`, `by KBank`), which then becomes a payee in the ledger.
        // The window is four lines because KTB prints `name / bank / mask`; among those candidates
        // the one with the most letters wins, because OCR fragments (`ธตรตน`) are always shorter
        // than a real name (`ฐิติรัตน์ ไ`).
        val senderCandidates = (firstIndex - 1 downTo maxOf(0, firstIndex - 4))
            .mapNotNull { index ->
                val line = lines[index]
                // Every KTB slip prints its own bank name above the account, and OCR garbles it
                // (`กรุปโทย`, `ธ.กสิกรไทยทร`). A bank is never the sender.
                if (Banks.looksLikeBankName(line)) return@mapNotNull null
                val candidate = cleanedName(line, index) ?: return@mapNotNull null
                val value = candidate.value.orEmpty()
                if (value.count { it.isLetter() } < 3) return@mapNotNull null
                // `ข่ายบิลสำเร็จ` (a garbled status line) is not a name either.
                if (looksLikeStatusLine(value)) return@mapNotNull null
                // A Thai fragment with no vowel or tone mark at all (`ธตรตน`) is OCR debris: real
                // Thai names carry them, and this is what beat `ฐิติรัตน์ ไ` on 064113.
                val thaiLetters = value.filter { ThaiText.isThai(it) }
                val marks = value.count { it in '\u0E31'..'\u0E4E' }
                if (thaiLetters.length == value.count { it.isLetter() } &&
                    marks == 0 && value.length <= 6
                ) {
                    return@mapNotNull null
                }
                candidate
            }
        // The nearest acceptable line wins. A "longest wins" rule was tried and it was worse: on
        // 170741 it picked the shop `OLAY BANPHEN (K PlUS W)` over the real sender.
        val positionalSender = senderCandidates.firstOrNull()

        val positionalReceiver = if (masked.size >= 2) {
            val secondIndex = masked[1].first
            preferBusiness((firstIndex + 1 until secondIndex).map { it to lines[it] })
        } else {
            // Single mask (payment / top-up): the merchant lines follow the account.
            val candidates = (firstIndex + 1 until minOf(lines.size, firstIndex + 5))
                .map { it to lines[it] }
                .filterNot { (_, line) ->
                    ThaiText.containsAnyFolded(line, AmountParser.AMOUNT_LABELS) ||
                        ThaiText.containsAnyFolded(line, MEMO_LABELS)
                }
            preferBusiness(candidates)
        }

        val receiverCandidate = completeWrappedName(
            labelledReceiver.takeUnless { it.isEmpty }
                ?: positionalReceiver
                ?: accountName.takeUnless { it.isEmpty }
                ?: merchant,
            lines,
        )
        val (receiverField, channelField) = withChannel(receiverCandidate, lines)
        val senderField = enrichWithMarks(
            labelledSender.takeUnless { it.isEmpty } ?: positionalSender ?: TextField.EMPTY,
            lines,
        )

        return Result(
            sender = senderField,
            receiver = receiverField,
            channel = channelField,
            // The first mask whose digits were read: a garbled mask still marks the position but
            // cannot name an account (SCB prints the sender mask as `S-ZZ9XXX-XXX`).
            accountLast4 = masked.firstOrNull { it.second != null }?.let { entry ->
                TextField(
                    value = entry.second!!,
                    provenance = Provenance(FieldSource.MASKED_ANCHOR, 0.9f, entry.first),
                )
            } ?: TextField.EMPTY,
            merchantName = merchant,
        )
    }

    /**
     * A masked account line, even when OCR garbles it: `X-7L6ZX-X-XXX` has no usable digits for
     * [MASKED_ACCOUNT] but is still an account, never a name.
     */
    fun looksLikeMask(line: String): Boolean {
        if (MASKED_ACCOUNT.containsMatchIn(line)) return true
        val masks = line.count { it == 'x' || it == 'X' || it == '*' || it == '•' }
        return masks >= MASK_CHARS_FOR_ACCOUNT && line.contains('-')
    }

    /** Three mask characters plus a dash is already an account, not a name. */
    private const val MASK_CHARS_FOR_ACCOUNT = 3

    /**
     * A fragment of the `PromptPay` logo printed beside a name: `Prompt`, `Pay`, `ay`, `ompt`.
     *
     * The test is deliberately narrow — the word must be a piece of "promptpay" and contain `mpt`,
     * so a real `SHOPEE PAY` keeps its `PAY` and a shop called `Promptly` is not swallowed.
     */
    fun isPromptPayLogoWord(word: String): Boolean {
        val plain = word.trim().filter { it.isLetter() }.lowercase()
        if (plain.isEmpty() || plain.length > 9) return false
        if (plain == "pay" || plain == "ay") return true
        return plain.length >= 3 && plain.contains("mpt") && "promptpay".contains(plain)
    }

    /**
     * Joins a name whose opening parenthesis was split onto the next line by the detector
     * (`WONGNAI MERCHANT (QR` + `BY TTB)`), keeping the first line's provenance.
     */
    fun completeWrappedName(field: TextField, lines: List<String>): TextField {
        val value = field.value ?: return field
        if (value.count { it == '(' } <= value.count { it == ')' }) return field
        val index = field.provenance?.lineIndex ?: return field
        val next = lines.getOrNull(index + 1)?.trim().orEmpty()
        if (next.isEmpty()) return field
        // A second *reading* of the same line is not a continuation: joining produced
        // `… ร้านน้องหอมจัง(ร้านกิ๊ฟก๊อฟ์ ร้านน้องหอมจัง(ร้านกิ๊ฟก๊อฟ์`. Keep the richer reading.
        val score = TextMetrics.similarity(value, next) ?: 0f
        if (score >= DUPLICATE_LINE_SIMILARITY) return field.copy(value = richerReading(value, next))
        return field.copy(value = (value.trimEnd() + " " + next).trim())
    }

    /** Thai vowel/tone marks are the first thing OCR drops: the reading that kept them is better. */
    private fun richerReading(left: String, right: String): String {
        val marks = { text: String -> text.count { it in '\u0E31'..'\u0E4E' } }
        return when {
            marks(right) != marks(left) -> if (marks(right) > marks(left)) right else left
            right.length != left.length -> if (right.length > left.length) right else left
            else -> left
        }
    }

    /** Two lines this similar are the same printed line read twice, not a wrapped name. */
    private const val DUPLICATE_LINE_SIMILARITY = 0.70f

    /** How similar a second reading must be before it may replace the receiver text. */
    private const val ENRICH_SIMILARITY = 0.75f

    /**
     * Swaps in a richer reading of the same name when the page printed it more than once.
     *
     * 063944 filed the payee as `วโรจน เฟองสนธ์` while the same slip printed `วิโรจน์ เฟื่องสินธ์`
     * on another line. Thai vowel/tone marks carry the word, so the reading that kept them wins.
     */
    private fun enrichWithMarks(field: TextField, lines: List<String>): TextField {
        val value = field.value ?: return field
        if (value.count { it in '\u0E31'..'\u0E4E' } >= 3) return field
        var best = value
        for (line in lines) {
            val candidate = ThaiText.normalize(line).trim()
            if (candidate.isEmpty() || candidate == best) continue
            val score = TextMetrics.similarity(value, candidate) ?: continue
            if (score < ENRICH_SIMILARITY) continue
            // Only a reading with more Thai marks wins; a cleaner-but-plainer line does not.
            if (candidate.count { it in '\u0E31'..'\u0E4E' } > best.count { it in '\u0E31'..'\u0E4E' }) {
                best = candidate
            }
        }
        return if (best == value) field else field.copy(value = best)
    }

    /** Labels of reference/id lines, which are never a party (`รหัสอ้างอิง: 20`). */
    private val ID_LABELS = listOf(
        "รหัส", "รหส", "sหัส", "รห์ส", "เลขที่", "biller id", "siller id",
        "transaction id", "reference",
    )

    /** Short Latin logo tokens (`QKe`) are never names. */
    private const val LOGO_MAX_LENGTH = 4

    /**
     * Punctuation that shows up in OCR junk and never in a printed Thai name.
     *
     * Real example from the strip sweep: `เอคจลากร9+.an` — a crop that caught the end of one line
     * and the start of the next.
     */
    /** Punctuation that shows up in OCR junk and never in a printed Thai name. */
    private const val JUNK_CHARS = "+<>=|[]{}%^~"

    /** Longer lines are sentences, so the loose status match is not applied to them. */
    private const val MAX_STATUS_LINE_LENGTH = 32

    /** How close a line must be to the bank's wording before it counts as one. */
    private const val STATUS_SIMILARITY = 0.75f

    /** The bank's own phrases (money in / money out); one wrong character is normal for OCR. */
    private val STATUS_PHRASES: List<String> =
        DirectionClassifier.MONEY_IN + DirectionClassifier.MONEY_OUT

    /**
     * True when the line is the bank's own wording instead of a party.
     *
     * Public because the strip sweep uses it too: a garbled status line is worthless as a payee but
     * valuable as direction evidence, so it is added to the page while never being picked as a name.
     */
    fun looksLikeStatusLine(text: String): Boolean {
        if (text.length > MAX_STATUS_LINE_LENGTH) return false
        return STATUS_PHRASES.any { phrase ->
            val score = TextMetrics.similarity(phrase, text) ?: return@any false
            score >= STATUS_SIMILARITY
        }
    }

    /** Leading honorifics, longest first (`นางสาว` before `นาง`). All lowercase. */
    private val HONORIFICS = listOf(
        "นางสาว", "นาง", "น.ส.", "น.ส", "นาย", "ด.ช.", "ด.ญ.", "ด.ช", "ด.ญ",
        "mr.", "mrs.", "ms.", "miss", "mx.",
    )

    /**
     * A short Latin token with no space is the app's logo, not a person: `QKe` (make), `oy`, `K+`.
     * Real names in this pipeline are Thai, or longer / multi-word Latin ones.
     */
    private fun isLogoNoise(text: String): Boolean {
        if (ThaiText.hasThai(text)) return false
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.contains(' ')) return false
        if (trimmed.length > LOGO_MAX_LENGTH) return false
        return trimmed.any { it.isUpperCase() } && trimmed.any { it.isLowerCase() }
    }

    /** `ชื่อบัญชี : …` — the receiver account's own name, printed on bill-payment slips. */
    val ACCOUNT_NAME_LABELS = listOf(
        "ชื่อบัญชีผู้รับ", "ชื่อบัญชี", "account name",
    )

    /**
     * Payment rails: printed as the receiver, but the money goes to the merchant behind them.
     *
     * Real case 063917: `ไปยัง LINE Pay` with `บริษัท วงใน มีเดีย จำกัด` printed lower down. The
     * payee must be the merchant — LINE Pay is how the money travelled, not where it landed.
     */
    val PAYMENT_CHANNELS = listOf(
        "line pay", "linepay", "rabbit line pay", "truemoney", "true money", "shopee pay",
        "shopeepay", "airpay", "2c2p", "pay solutions", "omise", "omisego",
    )

    /** True when [name] is a payment rail rather than a merchant. */
    fun isPaymentChannel(name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        return PAYMENT_CHANNELS.any { ThaiText.containsFolded(name, it) }
    }

    /**
     * The merchant company printed behind a payment rail (`บริษัท วงใน มีเดีย จำกัด`).
     *
     * Only lines that name a company are accepted, so a logo (`M`) or a product code
     * (`FOOD_ORDER`) cannot become the payee.
     */
    fun merchantBehindChannel(lines: List<String>): TextField {
        for ((index, rawLine) in lines.withIndex()) {
            val line = ThaiText.normalize(rawLine)
            if (line.isEmpty()) continue
            val company = COMPANY_MARKERS.any { ThaiText.containsFolded(line, it) }
            if (!company) continue
            if (Banks.isBankName(line)) continue
            val cleaned = cleanedName(line, index) ?: continue
            if (cleaned.value != null) return cleaned
        }
        return TextField.EMPTY
    }

    /** Words that mark a printed company name (the merchant behind a payment rail). */
    private val COMPANY_MARKERS = listOf(
        "บริษัท", "จำกัด", "บมจ", "บจก", "ห้างหุ้นส่วน", "co.,ltd", "co., ltd", "co ltd", "company",
    )

    /** The shop inside `PRODUCT (shop name)`, if the page prints one. */    fun merchantPayee(lines: List<String>): TextField {
        for ((index, rawLine) in lines.withIndex()) {
            val line = ThaiText.normalize(rawLine)
            val folded = ThaiText.fold(line)
            val printsProduct = MERCHANT_PRODUCTS.any { product ->
                ThaiText.fold(product).let { foldedProduct ->
                    foldedProduct.isNotEmpty() && folded.contains(foldedProduct)
                }
            }
            if (!printsProduct) continue
            val open = line.indexOf('(')
            if (open < 0) continue
            val close = line.lastIndexOf(')')
            if (close <= open + 1) continue
            val inner = line.substring(open + 1, close).trim()
            if (inner.length < 2) continue
            return TextField(
                value = inner,
                provenance = Provenance(FieldSource.PROFILE_RULE, confidence = 0.85f, lineIndex = index),
            )
        }
        return TextField.EMPTY
    }

    /** `จาก นางสาวสมหญิง` / `From: SOMYING` -> the name after the label. */
    fun labelledName(lines: List<String>, labels: List<String>): TextField {
        for ((index, rawLine) in lines.withIndex()) {
            val line = ThaiText.normalize(rawLine)
            for (label in labels) {
                val lowerLine = line.lowercase()
                val lowerLabel = label.lowercase()
                val at = lowerLine.indexOf(lowerLabel)
                if (at < 0) continue
                val remainder = line.substring(at + label.length)
                    .trimStart(' ', ':', '-', '\t')
                val inline = cleanedName(remainder, index)
                // `จาก Eส` — two letters of noise must not beat the name printed on the next line.
                if (inline != null && (inline.value?.count { it.isLetter() } ?: 0) >= 3) return inline
                // The name is on the next line.
                val next = lines.getOrNull(index + 1) ?: continue
                cleanedName(next, index + 1)?.let { if (it.value != null) return it }
            }
        }
        return TextField.EMPTY
    }

    /**
     * Picks the receiver from the lines between the two accounts.
     *
     * A business-like candidate beats the smashed duplicate OCR sometimes prints right above it
     * (`V NONGNATMERCHANT(OD` above `WONGNAI MERCHANT (QR`): real merchant names carry word spaces,
     * so among business candidates the one with more spaces wins.
     */
    private fun preferBusiness(candidates: List<Pair<Int, String>>): TextField? {
        val cleaned = candidates.mapNotNull { (index, line) -> cleanedName(line, index) }
        if (cleaned.isEmpty()) return null
        val businesses = cleaned.filter { DirectionClassifier.looksLikeBusiness(it.value) }
        // Only among businesses does "more words" mean a better name; with none, the first kept line
        // is the receiver (picking the longest instead produced an account mask, 063924).
        return if (businesses.isNotEmpty()) {
            businesses.maxByOrNull { it.value.orEmpty().count { c -> c == ' ' } }
        } else {
            // With no business on the page, the longest kept line is the receiver: OCR fragments of
            // the label (`ไบที่` for `ไปยัง`, 4 letters) sit right above the real name
            // (`ฐิติรัตน์ ไชยทิศ`) and used to win simply by coming first.
            cleaned.maxByOrNull { it.value.orEmpty().count { c -> c.isLetter() } }
        }
    }

    /**
     * Splits a receiver that is really a payment rail into merchant + channel.
     *
     * `ไปยัง LINE Pay` is the rail; the merchant behind it (`บริษัท วงใน มีเดีย จำกัด`) is the actual
     * destination and belongs in the payee slot. When the slip prints no merchant, the rail stays as
     * both, so nothing is invented.
     */
    private fun withChannel(receiver: TextField, lines: List<String>): Pair<TextField, TextField> {
        if (!isPaymentChannel(receiver.value)) return receiver to TextField.EMPTY
        val company = merchantBehindChannel(lines)
        return if (company.isEmpty) receiver to receiver else company to receiver
    }

    /**
     * True when the page yielded **no party line at all** — the condition for the strip-sweep
     * recovery.
     *
     * Deliberately expressed through [extract] instead of "does any line look like a name": a slip
     * prints its footer (`ขอบคุณที่ใช้บริการ`) and its bank line too, and those pass the name rules
     * even when the real payer name was never boxed. Asking the extractor is the only question whose
     * answer matches [ReasonCode.PAYEE_MISSING].
     */
    fun needsRecovery(lines: List<String>): Boolean {
        val result = extract(lines)
        // The sender is mandatory (the app checks the slip belongs to the phone's owner), and the
        // lab proved the name is almost always *printed* but not boxed: on 063921 the payer block
        // read as `D`/`C5`, on 063924 the `จาก` label was read while the name under it was not. So
        // a missing sender is itself the trigger — waiting for a label missed both.
        if (result.sender.isEmpty) return true
        // The payee can be missing for the same reason the sender was: the line is printed but never
        // boxed (063919/063950/064046 print the merchant under `ไปยัง` and OCR read only its codes).
        if (result.receiver.isEmpty && result.merchantName.isEmpty) return true
        // A payment rail with no merchant behind it yet: the sweep may still find the company or the
        // account holder printed under it (064046 read the holder as `e`).
        if (isPaymentChannel(result.receiver.value)) return true
        // A sender with a receiver (or a merchant) is enough: the sweep only adds lines, so running
        // it here would cost ~1.5 s for nothing.
        return false
    }

    /**
     * Cleans one candidate line into a name, or null when the line cannot be a name.
     *
     * @param lineIndex used for provenance only.
     */
    fun cleanedName(line: String, lineIndex: Int): TextField? {
        val normalized = ThaiText.normalize(line)
        if (normalized.isEmpty()) return null
        if (isOnlyHonorifics(normalized)) return null
        if (isLogoNoise(normalized)) return null
        // A line made only of the PromptPay logo's pieces (`Prompt`, `Prompt Pay`, `Pay-`) is an
        // icon, not a payee. ML Kit reads the logo beside the name and splits it in two.
        val logoWords = normalized.split(' ').filter { it.isNotBlank() }
        if (logoWords.isNotEmpty() && logoWords.all { isPromptPayLogoWord(it) }) return null
        // `ธ.กสิกรไทย` is how KBank prints its own bank line: check the name after the prefix.
        if (Banks.isBankName(normalized.removePrefix("ธ.").trim())) return null
        if (Banks.isBankName(normalized)) return null
        // A date or a time line is not a name (`1 ธ.ค. 69 19:48 น.`).
        if (DateExtractor.timeOn(normalized) != null) return null
        if (DateExtractor.extract(listOf(normalized), todayIso = "").isNotEmpty()) return null
        // A masked account line, even when OCR garbled the digits (`X-7L6ZX-X-XXX`).
        if (looksLikeMask(normalized)) return null
        if (MASKED_ACCOUNT.containsMatchIn(normalized)) return null
        if (PHONE.containsMatchIn(normalized)) return null
        // A reference/id line is never a name: 063953 took `รหัสอ้างอิง: 20` as its sender because
        // only two digits followed the label.
        if (ThaiText.containsAnyWord(normalized, ID_LABELS)) return null
        // `(EWO1)` is a product code in brackets, printed under the real receiver line; it is not a
        // name on its own. Brackets that belong to a printed name (`TUNGNGERN (SAKYAI)`) stay.
        val outsideParens = normalized.replace(Regex("""\([^)]*\)"""), " ")
        if (outsideParens.count { it.isLetter() } < 2) return null
        // Characters a printed name never carries, but OCR junk does: a strip sweep that straddles
        // two printed lines produced `เอคจลากร9+.an`.
        if (normalized.any { it in JUNK_CHARS }) return null
        // A garbled status line (`โดนเงินสำเร็จ` = `โอนเงินสำเร็จ`) is the bank's wording, not a
        // party. Matched loosely because the exact list misses it by exactly one character.
        if (looksLikeStatusLine(normalized)) return null
        if (ThaiText.hasNoLetters(normalized)) return null
        if (ThaiText.containsAnyWord(normalized, AmountParser.AMOUNT_LABELS)) return null
        if (ThaiText.containsAnyWord(normalized, AmountParser.EXCLUDED_LABELS)) return null
        // `ชื่อบัญชี : ชิงชัย เมฆทิพย์พาชัย` is a label line, not a name. Rejecting it here is what
        // lets the labelled-account fallback supply the clean `ชิงชัย เมฆทิพย์พาชัย` instead.
        if (ThaiText.containsAnyFolded(normalized, ACCOUNT_NAME_LABELS)) return null
        // A Latin label glued to its number (`AMOUNT10.00`, `FEE5.00`) has no word boundary, so the
        // checks above miss it. A line that starts with a label and carries digits is an amount
        // line — while `Promptly Coffee` (a real shop) has neither.
        val foldedLine = ThaiText.fold(normalized)
        // A bare `จาก` / `ไปยัง` line is a label, not a name (the positional sender scan used to
        // return `จาก` itself whenever the name sat on the next line).
        if ((SENDER_LABELS + RECEIVER_LABELS).any { ThaiText.fold(it) == foldedLine }) return null
        val startsWithLabel = (AmountParser.AMOUNT_LABELS + AmountParser.EXCLUDED_LABELS).any { label ->
            val foldedLabel = ThaiText.fold(label)
            foldedLabel.isNotEmpty() && foldedLine.startsWith(foldedLabel)
        }
        if (startsWithLabel && ThaiText.digitsOnly(normalized).isNotEmpty()) return null
        // A bank word inside a parenthetical is a product note, not the party:
        // `WONGNAI MERCHANT (QR BY TTB)` is a shop, not TTB. The reject list is therefore tested
        // on the text outside any parentheses.
        val withoutParenthetical = normalized.replace(Regex("""\([^)]*\)"""), " ").trim()
        val rejectTarget = withoutParenthetical.ifEmpty { normalized }
        if (ThaiText.containsAnyWord(rejectTarget, NAME_REJECT)) return null
        // A line that is nothing but punctuation / bullets carries no name.
        val letters = normalized.count { it.isLetter() }
        if (letters < 2) return null
        // Long digit runs are account or reference lines. A shop name may carry a terminal number
        // (`LAWSON1O8 P3576 -MRT KLON`), so digits alone only reject a line that has few letters.
        // An account mask read as letters (`X XXXX XXXX8 17 7`) is never a name.
        val letterRun = normalized.filter { it.isLetter() }
        if (letterRun.isNotEmpty() &&
            letterRun.count { it == 'X' || it == 'x' } * 2 > letterRun.length
        ) {
            return null
        }
        if (ThaiText.digitsOnly(normalized).length >= 5 &&
            normalized.count { it.isLetter() } < 8
        ) {
            return null
        }
        // A Latin token with digits and no spaces is a code (`nLVK9krqo8`), not a printed name.
        if (normalized.none { it == ' ' } && normalized.any { it.isDigit() } &&
            normalized.none { ThaiText.isThai(it) }
        ) {
            return null
        }

        val confidence = if (ThaiText.hasThai(normalized)) 0.75f else 0.55f
        // Corrections run *before* the honorific strip: `ายชาโลม` is `นายชาโลม` with the first
        // consonant lost, and only after restoring it does the honorific rule apply.
        val display = stripHonorific(ThaiCorrections.apply(normalized))
        if (display.count { it.isLetter() } < 2) return null
        return TextField(
            value = display,
            provenance = Provenance(FieldSource.MASKED_ANCHOR, confidence = confidence, lineIndex = lineIndex),
        )
    }

    /**
     * Drops a leading honorific, so a ledger payee reads `พรทิพย์ งามอารมย์` instead of
     * `นางสาว พรทิพย์ งามอารมย์`. Longest first: `นางสาว` must win over `นาง`.
     */
    fun stripHonorific(text: String): String {
        // Bank apps print decoration before the name (`จาก @ นางสาว …`); `@`/`•`/quotes are not
        // part of it and used to defeat the honorific strip entirely. A trailing single digit is the
        // mask artefact of `วิโรจน์ 1`.
        var trimmed = text.trim()
            .trimStart('@', '•', '*', '»', ':', '-', '"', '\'', ' ')
            .trimEnd(' ', '*', '•')
            .replace(Regex("""\s+\d{1}$"""), "")
        for (honorific in HONORIFICS) {
            val lower = trimmed.lowercase()
            val exact = lower.startsWith(honorific)
            // One wrong character is normal for OCR: `จาก มาย ชาโลม` is `นาย ชาโลม`. The tolerance is
            // limited to a *whole first token* of the same length, so `ทางด่วน…` cannot lose `ทาง`.
            val firstToken = lower.substringBefore(' ')
            val near = !exact && firstToken.length == honorific.length &&
                TextMetrics.levenshtein(firstToken, honorific) <= 1
            if (!exact && !near) continue
            val rest = trimmed.substring(honorific.length)
                .trimStart(' ', '.', '\t')
                .trimEnd(' ', '*', '•')
                // A trailing single digit is the mask artefact of `วิโรจน์ 1`, not part of the name.
                .replace(Regex("""\s+\d{1}$"""), "")
            if (rest.count { it.isLetter() } >= 2) {
                trimmed = rest
                break
            }
        }
        return trimmed
    }

    /** True when the line is made of honorifics only (`นางสาว`), which is not a name. */
    private fun isOnlyHonorifics(text: String): Boolean {
        var rest = text.trim().lowercase()
        var changed = true
        while (changed) {
            changed = false
            for (honorific in HONORIFICS) {
                if (rest.startsWith(honorific)) {
                    rest = rest.substring(honorific.length).trimStart(' ', '.', '\t')
                    changed = true
                }
            }
        }
        return rest.isEmpty()
    }
}
