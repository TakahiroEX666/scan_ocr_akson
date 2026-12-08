package com.aksonocr.scan.pipeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The advisor hook (the future AI Agent API module) must be able to *hold records back* and
 * nothing else. These tests pin that: no promotion, no invented values, no change when there is
 * no advisor at all.
 */
class AdviceTest {

    private fun autoOkRun() = RunRecord(
        records = listOf(
            DecidedRecord(
                record = RecordDraft(),
                decision = Decision.AUTO_OK,
                reasons = listOf(ReasonCode.AMOUNT_FOUND),
            ),
        ),
    )

    @Test
    fun `a review verdict holds an auto ok record back`() {
        val advised = autoOkRun().withAdvice(Advice(AdviceVerdict.REVIEW, 0.4f, "amount looks off"))

        assertEquals(Decision.DRAFT, advised.records.first().decision)
        assertTrue(advised.records.first().reasons.contains(ReasonCode.NEEDS_REVIEW))
        assertTrue(advised.notes.any { it.startsWith("advisor:") })
        // The reading itself is untouched.
        assertEquals(Decision.AUTO_OK, autoOkRun().records.first().decision)
    }

    @Test
    fun `a confirm verdict changes nothing`() {
        val run = autoOkRun()
        assertEquals(run, run.withAdvice(Advice(AdviceVerdict.CONFIRM, 0.95f)))
    }

    @Test
    fun `no advisor changes nothing`() {
        val run = autoOkRun()
        assertEquals(run, run.withAdvice(null))
    }

    @Test
    fun `a draft stays a draft and records the advice`() {
        val run = RunRecord(
            records = listOf(DecidedRecord(record = RecordDraft(), decision = Decision.DRAFT)),
        )
        val advised = run.withAdvice(Advice(AdviceVerdict.REVIEW, 0.1f, "unreadable"))

        assertEquals(Decision.DRAFT, advised.records.first().decision)
        assertTrue(advised.notes.single().startsWith("advisor: review"))
    }
}
