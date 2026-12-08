package com.aksonocr.scan.pipeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The sentence the ledger shows. It must be useful with a dataset hit and honest without one.
 */
class DescriptionsTest {

    private fun record(
        kind: RecordKind,
        payee: String? = null,
        last4: String? = null,
        amount: Long? = null,
    ) = RecordDraft(
        kind = kind,
        payee = payee?.let { TextField(it) } ?: TextField.EMPTY,
        accountLast4 = last4?.let { TextField(it) } ?: TextField.EMPTY,
        amount = amount?.let { MoneyField(it) } ?: MoneyField.EMPTY,
        dateIso = TextField("2026-11-30"),
    )

    @Test
    fun `a self transfer says so`() {
        val description = Descriptions.describe(
            record(RecordKind.SELF_TRANSFER, amount = 1564000, last4 = "444"),
            resolution = null,
        )

        assertEquals("โอนเงินระหว่างบัญชีของตัวเอง", description.titleTh)
        assertEquals("Transfer between your own accounts", description.titleEn)
        assertTrue(description.detail.contains("15,640.00"))
    }

    @Test
    fun `a merchant resolution becomes a shop payment`() {
        val resolution = Resolution("seven", "7-Eleven", EntityKind.MERCHANT, MatchKind.KEYWORD, 0.8f)
        val description = Descriptions.describe(
            record(RecordKind.SPENDING, payee = "COUNTER SERVICE CO., LTD/"),
            resolution,
        )

        assertEquals("จ่ายที่7-Eleven", description.titleTh)
        assertEquals("Payment to 7-Eleven", description.titleEn)
    }

    @Test
    fun `a person resolution uses the word the person chose`() {
        val resolution = Resolution("dad", "พ่อ", EntityKind.PERSON, MatchKind.NAME, 0.9f)
        val description = Descriptions.describe(record(RecordKind.SPENDING, payee = "สมชาย ใจดี"), resolution)

        assertEquals("โอนให้พ่อ", description.titleTh)
        assertEquals("Transfer to พ่อ", description.titleEn)
    }

    @Test
    fun `no payee and no resolution still explains the account`() {
        val description = Descriptions.describe(record(RecordKind.SPENDING, last4 = "1663"), resolution = null)

        assertEquals("โอนออก (บัญชี •••1663)", description.titleTh)
        assertTrue(description.detail.contains("•••1663"))
    }

    @Test
    fun `an unknown direction says so instead of guessing`() {
        val description = Descriptions.describe(record(RecordKind.UNKNOWN), resolution = null)
        assertEquals("รายการที่ยังไม่ทราบทิศทาง", description.titleTh)
    }

    @Test
    fun `money in without a name falls back to the bank wording`() {
        val description = Descriptions.describe(record(RecordKind.INCOME), resolution = null)
        assertEquals("รับเงิน", description.titleTh)
    }
}
