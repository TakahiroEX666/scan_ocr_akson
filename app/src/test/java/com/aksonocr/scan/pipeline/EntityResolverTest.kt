package com.aksonocr.scan.pipeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The dataset step of the production flow: `OCR → resolve against what the person already knows`.
 * A resolution is an annotation; it must never invent a payee or change a decision.
 */
class EntityResolverTest {

    private val entities = listOf(
        KnownEntity(
            id = "self",
            label = "ตัวเอง",
            kind = EntityKind.SELF,
            names = listOf("ฐิติรัตน์"),
            accountLast4 = listOf("2914", "1663"),
        ),
        KnownEntity(
            id = "seven",
            label = "7-Eleven",
            kind = EntityKind.MERCHANT,
            keywords = listOf("7-11", "เซเว่น", "counter service"),
        ),
        KnownEntity(
            id = "dad",
            label = "พ่อ",
            kind = EntityKind.PERSON,
            names = listOf("สมชาย ใจดี"),
        ),
    )

    private fun record(
        payee: String? = null,
        sender: String? = null,
        memo: String? = null,
        last4: String? = null,
    ) = RecordDraft(
        payee = payee?.let { TextField(it) } ?: TextField.EMPTY,
        sender = sender?.let { TextField(it) } ?: TextField.EMPTY,
        memo = memo?.let { TextField(it) } ?: TextField.EMPTY,
        accountLast4 = last4?.let { TextField(it) } ?: TextField.EMPTY,
    )

    @Test
    fun `a printed name matches an entity name`() {
        val resolution = EntityResolver.resolve(record(payee = "นายสมชาย ใจดี"), entities)

        assertEquals("dad", resolution?.entityId)
        assertEquals("พ่อ", resolution?.label)
        assertEquals(MatchKind.NAME, resolution?.matchedBy)
    }

    @Test
    fun `a merchant keyword matches even when the name does not`() {
        val resolution = EntityResolver.resolve(record(payee = "COUNTER SERVICE CO., LTD/"), entities)

        assertEquals("seven", resolution?.entityId)
        assertEquals(MatchKind.KEYWORD, resolution?.matchedBy)
    }

    @Test
    fun `the account last four resolves a payee the OCR lost`() {
        val resolution = EntityResolver.resolve(record(payee = null, last4 = "1663"), entities)

        assertEquals("self", resolution?.entityId)
        assertEquals(MatchKind.ACCOUNT, resolution?.matchedBy)
    }

    @Test
    fun `a printed payee is never overridden by an account match`() {
        // `accountLast4` is the sender's account on most layouts; matching it while the slip names
        // a shop would relabel a payment as a move between the person's own accounts.
        assertNull(EntityResolver.resolve(record(payee = "บีเอสอาร์ซี-พรภาวินี 2024", last4 = "2914"), entities))
    }

    @Test
    fun `the sender names an incoming transfer`() {
        val income = RecordDraft(
            kind = RecordKind.INCOME,
            sender = TextField("นายสมชาย ใจดี"),
        )
        val resolution = EntityResolver.resolve(income, entities)

        assertEquals("dad", resolution?.entityId)
        assertEquals(MatchKind.NAME, resolution?.matchedBy)
    }

    @Test
    fun `an unknown payee resolves to nothing`() {
        assertNull(EntityResolver.resolve(record(payee = "บีเอสอาร์ซี-พรภาวินี 2024", last4 = "9999"), entities))
    }

    @Test
    fun `no entities means no resolution`() {
        assertNull(EntityResolver.resolve(record(payee = "สมชาย ใจดี"), emptyList()))
    }

    @Test
    fun `a short name never matches by accident`() {
        val tiny = listOf(KnownEntity(id = "x", label = "X", names = listOf("ก")))
        assertNull(EntityResolver.resolve(record(payee = "กรณ์"), tiny))
        assertTrue(EntityResolver.resolve(record(payee = "กรณ์"), listOf(KnownEntity(id = "y", label = "กรณ์", names = listOf("กรณ์")))) != null)
    }

    @Test
    fun `a resolution carries a confidence that ranks with its evidence`() {
        val byName = EntityResolver.resolve(record(payee = "สมชาย ใจดี"), entities)
        val byAccount = EntityResolver.resolve(record(last4 = "1663"), entities)

        assertTrue((byName?.confidence ?: 0f) > (byAccount?.confidence ?: 0f))
    }
}
