package com.aksonocr.scan.lab

import android.content.Context
import android.net.Uri
import android.os.Build
import com.aksonocr.scan.data.OcrRepository
import com.aksonocr.scan.data.OwnerStore
import com.aksonocr.scan.data.model.ModelRepository
import com.aksonocr.scan.domain.OcrResult
import com.aksonocr.scan.domain.ScanMode
import com.aksonocr.scan.pipeline.Decision
import com.aksonocr.scan.pipeline.FinancePipeline
import com.aksonocr.scan.pipeline.RunRecord
import com.aksonocr.scan.pipeline.TextMetrics
import com.aksonocr.scan.util.BitmapLoader
import com.aksonocr.scan.util.BitmapUtils
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One field compared against the case's expectation. */
@Serializable
data class FieldScore(
    val field: String,
    val expected: String? = null,
    val actual: String? = null,
    val match: Boolean = false,
)

/**
 * The result of one lab case.
 *
 * It carries the whole [RunRecord], so a failing case can be inspected (and re-parsed) without
 * re-running the model, and "accept as golden" can write the expectation straight from a result
 * file.
 */
@Serializable
data class CaseScore(
    val caseId: String,
    val message: String? = null,
    val durationMs: Long = 0L,
    val detectMs: Long = 0L,
    val recognizeMs: Long = 0L,
    val qrMs: Long = 0L,
    val profileId: String? = null,
    val docType: String? = null,
    val docTypeExpected: String? = null,
    val docTypeMatch: Boolean? = null,
    val fields: List<FieldScore> = emptyList(),
    val cer: Float? = null,
    /** Share of the case's ground-truth lines that the pipeline actually read (0..1). */
    val lineRecall: Float? = null,
    /** Which detector ran and which model it used, e.g. `hybrid/imported-4620000B`. */
    val detector: String? = null,
    val decision: String? = null,
    /** True when a wrong amount would have been written to the ledger without asking. */
    val unsafe: Boolean = false,
    val reasons: List<String> = emptyList(),
    val recordCount: Int = 0,
    val run: RunRecord? = null,
)

/** The whole run, plus the aggregates the lab gates on. */
@Serializable
data class LabSummary(
    val createdAtEpochMs: Long = 0L,
    val cases: List<CaseScore> = emptyList(),
    val fieldAccuracy: Map<String, Float> = emptyMap(),
    val averageCer: Float? = null,
    /** Mean line recall over the cases that carry ground-truth lines. */
    val averageLineRecall: Float? = null,
    val unsafeCount: Int = 0,
    val autoOkCount: Int = 0,
    val draftCount: Int = 0,
    val rejectCount: Int = 0,
    val modelVersion: String = "",
    val pipelineVersion: String = FinancePipeline.VERSION,
    val device: String = "",
)

/**
 * Runs the real pipeline (ML Kit + ONNX + finance stages) over the case folders and scores the
 * result field by field.
 *
 * This is the harness the project gates on (`docs/LAB.md`): a change is good only when
 * [LabSummary.fieldAccuracy] goes up and [LabSummary.unsafeCount] stays at zero.
 */
class LabRunner(
    private val context: Context,
    private val repository: OcrRepository,
    private val modelRepository: ModelRepository,
) {

    private val json = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    suspend fun runOne(labCase: LabCase): CaseScore {
        val startedAt = System.currentTimeMillis()
        val imageBytes = runCatching { labCase.image.readBytes() }.getOrNull()
            ?: return CaseScore(caseId = labCase.id, message = "อ่านไฟล์ภาพไม่ได้")
        val hash = sha256Hex(imageBytes)
        val bitmap = runCatching { BitmapLoader.load(context, Uri.fromFile(labCase.image)) }
            .getOrNull()
            ?: return CaseScore(caseId = labCase.id, message = "decode ภาพไม่ได้")

        // A case's own file date stands in for a slip date the pipeline could not read.
        val fileDate = if (labCase.image.lastModified() > 0L) {
            SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(labCase.image.lastModified()))
        } else {
            null
        }

        val result = try {
            repository.recognize(
                bitmap = bitmap,
                mode = ScanMode.DOCUMENT,
                upsideDownCheck = true,
                useRoi = false,
                viewAspect = 0f,
                readQr = true,
                fallbackDateIso = fileDate,
                ownerNames = OwnerStore(context).names(),
                entities = LabEntities.load(TrainingStore.labDirectory(context)),
            )
        } catch (error: Exception) {
            return CaseScore(
                caseId = labCase.id,
                message = "pipeline ล้มเหลว: ${error.message ?: error.javaClass.simpleName}",
                durationMs = System.currentTimeMillis() - startedAt,
            )
        } finally {
            BitmapUtils.safeRecycle(bitmap)
        }

        val run = result.run
        val decided = run?.records?.firstOrNull()
        val record = decided?.record
        val expected = labCase.expected
        val fields = ArrayList<FieldScore>()

        if (expected != null && expected.records.isNotEmpty()) {
            val exp = expected.records.first()
            // A field with no expectation is **not measured**, not a miss: otherwise a case whose
            // golden has no date would report date=0.00 and drag the accuracy down for no reason.
            compareText("amount", exp.amountSatang?.toString(), record?.amount?.satang?.toString())
                ?.let { fields += it }
            compareText("date", exp.dateIso, record?.dateIso?.value)?.let { fields += it }
            compareText("kind", exp.kind, record?.kind?.name)?.let { fields += it }
            comparePayee("payee", exp.payee, record?.payee?.value)?.let { fields += it }
            // The sender is mandatory now, so it is scored: a missing sender is a failing detail.
            compareText("sender", exp.sender, record?.sender?.value)?.let { fields += it }
            compareText("ref", exp.ref, record?.ref?.value)?.let { fields += it }
            compareText("decision", exp.decision, decided?.decision?.name)?.let { fields += it }
        }

        return CaseScore(
            caseId = labCase.id,
            durationMs = System.currentTimeMillis() - startedAt,
            detectMs = run?.page?.timingsMs?.get("detectMs") ?: 0L,
            recognizeMs = run?.page?.timingsMs?.get("recognizeMs") ?: 0L,
            qrMs = run?.page?.timingsMs?.get("qrMs") ?: 0L,
            profileId = run?.profileId,
            docType = run?.docType?.name,
            docTypeExpected = expected?.docType,
            docTypeMatch = expected?.docType?.let { it == run?.docType?.name },
            fields = fields,
            cer = TextMetrics.cer(expected?.ocrText, result.text),
            lineRecall = lineRecall(expected, result),
            decision = decided?.decision?.name,
            unsafe = run?.unsafeAutoOk == true,
            reasons = decided?.reasons?.map { it.name } ?: emptyList(),
            recordCount = run?.records?.size ?: 0,
            detector = run?.page?.versions?.detector,
            run = run?.copy(inputHash = hash),
            message = if (run == null) "ยังไม่มีผลจาก pipeline" else null,
        )
    }

    suspend fun runAll(
        cases: List<LabCase>,
        onCase: (CaseScore) -> Unit = {},
    ): LabSummary {
        val scores = ArrayList<CaseScore>(cases.size)
        for (case in cases) {
            val score = runOne(case)
            scores += score
            onCase(score)
        }
        val withExpectations = scores.filter { it.fields.isNotEmpty() }
        val accuracy = withExpectations
            .flatMap { it.fields }
            .groupBy { it.field }
            .mapValues { (_, fieldScores) ->
                fieldScores.count { it.match }.toFloat() / fieldScores.size.toFloat()
            }
        val cers = scores.mapNotNull { it.cer }
        val recalls = scores.mapNotNull { it.lineRecall }

        return LabSummary(
            createdAtEpochMs = System.currentTimeMillis(),
            cases = scores,
            fieldAccuracy = accuracy,
            averageCer = if (cers.isEmpty()) null else cers.average().toFloat(),
            averageLineRecall = if (recalls.isEmpty()) null else recalls.average().toFloat(),
            unsafeCount = scores.count { it.unsafe },
            autoOkCount = scores.count { it.decision == Decision.AUTO_OK.name },
            draftCount = scores.count { it.decision == Decision.DRAFT.name },
            rejectCount = scores.count { it.decision == Decision.REJECT.name },
            modelVersion = modelRepository.modelVersionText(),
            device = deviceLabel(),
        )
    }

    /** Writes the run to `ocrlab/results/lab-<timestamp>.json`; returns the file. */
    fun export(summary: LabSummary, resultsDirectory: File): File? = try {
        resultsDirectory.mkdirs()
        val name = "lab-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".json"
        val file = File(resultsDirectory, name)
        file.writeText(json.encodeToString(LabSummary.serializer(), summary))
        file
    } catch (error: Throwable) {
        null
    }

    /**
     * Builds an `expect.json` from a finished run ("accept as golden").
     *
     * `ocrText` is deliberately **not** copied: a snapshot of the text the model just produced
     * would make CER trivially 0 and hide every future regression. Write it by hand when you
     * want the text itself scored.
     */
    fun expectedFrom(run: RunRecord): ExpectedCase = ExpectedCase(
        docType = run.docType.name,
        records = run.records.map { decided ->
            ExpectedRecord(
                amountSatang = decided.record.amount.satang,
                dateIso = decided.record.dateIso.value,
                kind = decided.record.kind.name,
                payee = decided.record.payee.value,
            sender = decided.record.sender.value,
                ref = decided.record.ref.value,
                decision = decided.decision.name,
            )
        },
        ocrText = null,
        note = "accepted ${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())}",
    )

    private fun deviceLabel(): String =
        "${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})"

    /**
     * Share of the ground-truth lines (read from the image by hand) that the pipeline produced.
     *
     * A line counts as read when its folded text is at least 80 % similar to an OCR line, so a
     * one-character slip does not fail the whole line while a dropped name does.
     */
    private fun lineRecall(expected: ExpectedCase?, result: OcrResult): Float? {
        val truth = expected?.lines.orEmpty().filter { it.isNotBlank() }
        if (truth.isEmpty()) return null
        val produced = result.lines.map { it.text }
        if (produced.isEmpty()) return 0f
        val matched = truth.count { line ->
            produced.any { actual ->
                val similarity = TextMetrics.similarity(line, actual)
                similarity != null && similarity >= LINE_MATCH_THRESHOLD
            }
        }
        return matched.toFloat() / truth.size.toFloat()
    }

    private fun compareText(field: String, expected: String?, actual: String?): FieldScore? {
        // No expectation -> the field is not part of this case's score.
        if (expected.isNullOrBlank()) return null
        val expectedValue = expected.trim()
        val actualValue = actual?.trim()
        return FieldScore(
            field = field,
            expected = expectedValue,
            actual = actualValue,
            match = expectedValue.equals(actualValue, ignoreCase = true),
        )
    }

    private fun comparePayee(field: String, expected: String?, actual: String?): FieldScore? {
        if (expected.isNullOrBlank()) return null
        val similarity = TextMetrics.similarity(expected, actual) ?: return null
        return FieldScore(
            field = field,
            expected = expected,
            actual = actual,
            // A payee is a name, not an id: 80 % of the folded characters is the same shop.
            match = similarity >= PAYEE_MATCH_THRESHOLD,
        )
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private companion object {
        const val PAYEE_MATCH_THRESHOLD = 0.8f
        /** A line is "read" at 80 % folded similarity; a dropped name scores 0. */
        const val LINE_MATCH_THRESHOLD = 0.8f
    }
}
