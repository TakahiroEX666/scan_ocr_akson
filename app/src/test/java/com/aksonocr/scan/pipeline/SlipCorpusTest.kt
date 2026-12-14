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
 *
 * Amount, date and ref are compared exactly. Payee and sender are compared for **presence**, and
 * `kind` is not compared at all: the direction depends on the owner names configured on the phone
 * (self-transfer vs spending), which a JVM test cannot know. The rules around names are still being
 * improved on purpose, so the corpus locks the deterministic fields plus the "a name we used to find
 * must not disappear" guarantee, while exact name quality is measured in the lab against corrections.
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
                val expected = field.expected
                when (field.field) {
                    // Deterministic fields: a change here is always a regression.
                    // `kind` is not compared: the direction depends on the owner names configured on
                    // the phone (self-transfer vs spending), so it is measured in the lab, not here.
                    "amount", "date", "ref" -> {
                        val actual = when (field.field) {
                            "amount" -> decided.record.amount.satang.toString()
                            "date" -> decided.record.dateIso.value
                            else -> decided.record.ref.value
                        }
                        if (!expected.equals(actual, ignoreCase = true)) {
                            failures += "${case.caseId} ${field.field}: got \"$actual\", want \"$expected\""
                        }
                    }
                    // Names are still improving case by case (bank vs shop, OCR marks swapped by
                    // the rules on purpose). What must never regress is that a name the pipeline
                    // used to find still appears at all — unless the golden value itself is no
                    // longer a name: several goldens recorded junk before the rules rejected it
                    // (`รหัสอ้างอิง: 20` as a sender, `ผู้ให้บริการ`, `(EWO1)` as a payee), and
                    // dropping those is an improvement, not a regression.
                    "payee", "sender" -> {
                        val actual = if (field.field == "payee") {
                            decided.record.payee.value
                        } else {
                            decided.record.sender.value
                        }
                        val goldenIsName = !expected.isNullOrBlank() &&
                            PartyExtractor.cleanedName(expected, 0)?.value != null
                        if (goldenIsName && actual.isNullOrBlank()) {
                            failures += "${case.caseId} ${field.field}: missing (used to be \"$expected\")"
                        }
                    }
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
