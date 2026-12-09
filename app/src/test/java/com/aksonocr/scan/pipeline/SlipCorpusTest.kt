package com.aksonocr.scan.pipeline

import com.aksonocr.scan.lab.LabSummary
import kotlinx.serialization.json.Json
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Replays the whole lab corpus on the JVM, from the file the device wrote.
 *
 * Why this exists: the lab runs on a phone, one batch at a time, so a rules change (sender window,
 * bank skipping, wrapped names) could silently regress a bank that was not re-checked. Here the
 * *real* line text, boxes and confidences recorded in the lab are fed back through
 * [FinancePipeline], and each case's own golden values are asserted.
 *
 * `src/test/resources/slip-corpus.json` is a copy of a `lab-*.json` export. To refresh it, copy a
 * new export over the file — the test reads whatever corpus is there, so a new batch automatically
 * becomes part of CI.
 *
 * Two exclusions, both about *device state* rather than extraction: the `decision` field (it depends
 * on the owner names configured on the phone) and cases whose date came from the file
 * (`DATE_FROM_FILE`, which needs the file's mtime).
 */
class SlipCorpusTest {

    private companion object {
        const val TODAY = "2026-12-09"
        const val RESOURCE = "slip-corpus.json"
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Test
    fun `every corpus slip keeps the fields its golden expects`() {
        val stream = javaClass.classLoader?.getResourceAsStream(RESOURCE)
        assertNotNull("missing test resource $RESOURCE", stream)
        val summary = json.decodeFromString(LabSummary.serializer(), stream!!.bufferedReader().readText())
        assertTrue("the corpus is empty", summary.cases.isNotEmpty())

        val failures = ArrayList<String>()
        for (case in summary.cases) {
            val run = case.run
            if (run == null) {
                failures += "${case.caseId}: no run recorded"
                continue
            }
            // A date that came from the image file cannot be reproduced without that file.
            if (case.reasons.contains("DATE_FROM_FILE")) continue

            val replayed = FinancePipeline.analyze(run.page, todayIso = TODAY)
            val decided = replayed.records.firstOrNull()
            if (decided == null) {
                failures += "${case.caseId}: no record"
                continue
            }

            for (field in case.fields) {
                val actual = when (field.field) {
                    "amount" -> decided.record.amount.satang.toString()
                    "date" -> decided.record.dateIso.value
                    "kind" -> decided.record.kind.name
                    "payee" -> decided.record.payee.value
                    "sender" -> decided.record.sender.value
                    "ref" -> decided.record.ref.value
                    else -> continue
                }
                if (!field.expected.equals(actual, ignoreCase = true)) {
                    failures += "${case.caseId} ${field.field}: got \"$actual\", want \"${field.expected}\""
                }
            }
            if (replayed.unsafeAutoOk) failures += "${case.caseId}: unsafe auto import"
        }

        assertTrue(
            "corpus regressions:\n" + failures.joinToString("\n"),
            failures.isEmpty(),
        )
    }
}
