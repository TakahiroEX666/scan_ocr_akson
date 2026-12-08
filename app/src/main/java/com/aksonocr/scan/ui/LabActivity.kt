package com.aksonocr.scan.ui

import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.aksonocr.scan.BuildConfig
import com.aksonocr.scan.data.OcrRepository
import com.aksonocr.scan.data.OwnerStore
import com.aksonocr.scan.data.model.ModelRepository
import com.aksonocr.scan.lab.CaseScore
import com.aksonocr.scan.lab.LabCase
import com.aksonocr.scan.lab.LabEntities
import com.aksonocr.scan.lab.LabCases
import com.aksonocr.scan.lab.LabRunner
import com.aksonocr.scan.lab.LabSummary
import com.aksonocr.scan.lab.TrainingStore
import com.aksonocr.scan.pipeline.Banks
import com.aksonocr.scan.pipeline.Decision
import com.aksonocr.scan.pipeline.RunRecord
import com.aksonocr.scan.util.BitmapLoader
import com.aksonocr.scan.util.BitmapUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The in-app test harness ("OCR Lab", debug builds only).
 *
 * Layout, from top to bottom:
 * 1. actions (run all / reload / import / golden / export);
 * 2. owner names (used to tell a self-transfer from spending);
 * 3. one **card per case**: doc type, decision, every scored field as `expected/actual ✓✗`,
 *    reasons, timings, and a **Boxes** button that opens the slip with the OCR boxes drawn on it;
 * 4. a status line (progress, summary, last export path).
 *
 * The Boxes view is the important part: a wrong amount is almost always a box in an unexpected
 * place, which a text log cannot show.
 */
class LabActivity : AppCompatActivity() {

    private lateinit var casesContainer: LinearLayout
    private lateinit var statusView: TextView
    private lateinit var ownerInput: EditText

    private lateinit var modelRepository: ModelRepository
    private lateinit var repository: OcrRepository
    private lateinit var runner: LabRunner

    private var cases: List<LabCase> = emptyList()
    private val lastRuns = LinkedHashMap<String, RunRecord>()
    private val lastScores = LinkedHashMap<String, CaseScore>()
    private var lastSummary: LabSummary? = null

    private val pickImage = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importCase(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!BuildConfig.DEBUG) {
            finish()
            return
        }
        title = "OCR Lab"
        modelRepository = ModelRepository(this)
        repository = OcrRepository(modelRepository)
        runner = LabRunner(this, repository, modelRepository)

        setContentView(buildUi())
        status("model=${modelRepository.status().description} · lab=${TrainingStore.labDirectory(this).absolutePath}")
        reloadCases()
    }

    override fun onDestroy() {
        super.onDestroy()
        // Closing the ONNX session can wait on an in-flight run, so never do it on the main thread.
        val repo = repository
        Thread { runCatching { repo.close() } }.start()
    }

    // ---------------------------------------------------------------- UI skeleton

    private fun buildUi(): ViewGroup {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.VISIBLE
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        root.addView(buttonRow(
            "Run all" to { runAll() },
            "Reload" to { reloadCases() },
        ))
        root.addView(buttonRow(
            "Import case" to { pickImage.launch(arrayOf("image/*")) },
            "Accept golden" to { acceptAsGolden() },
            "Export" to { exportLastRun() },
            "Entities" to { seedEntities() },
        ))

        val ownerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(24, 0, 24, 8)
        }
        ownerInput = EditText(this).apply {
            hint = "ชื่อเจ้าของ (คั่นด้วย , )"
            setText(OwnerStore(this@LabActivity).names().joinToString(", "))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        ownerRow.addView(ownerInput)
        ownerRow.addView(smallButton("Save") { saveOwnerNames() })
        root.addView(ownerRow)

        casesContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroller = ScrollView(this).apply { addView(casesContainer) }
        root.addView(scroller, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        statusView = TextView(this).apply {
            setPadding(24, 8, 24, 16)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTextColor(0xFF9E9E9E.toInt())
            typeface = Typeface.MONOSPACE
        }
        root.addView(statusView)
        return root
    }

    private fun buttonRow(vararg actions: Pair<String, () -> Unit>): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(24, 8, 24, 0)
        }
        actions.forEach { (label, onClick) ->
            row.addView(
                Button(this).apply {
                    text = label
                    isAllCaps = false
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setOnClickListener { onClick() }
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                },
            )
        }
        return row
    }

    private fun smallButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setOnClickListener { onClick() }
        }

    private fun status(message: String) {
        statusView.text = message
    }

    // ---------------------------------------------------------------- cases

    private fun reloadCases() {
        cases = LabCases.load(TrainingStore.casesDirectory(this))
        lastRuns.clear()
        lastScores.clear()
        renderAll()
        status("found ${cases.size} cases (${cases.count { it.hasExpected }} with expect.json)")
    }

    private fun renderAll() {
        casesContainer.removeAllViews()
        if (cases.isEmpty()) {
            casesContainer.addView(
                TextView(this).apply {
                    setPadding(24, 24, 24, 24)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    text = "ยังไม่มีเคส\n\nวางโฟลเดอร์ที่:\n${TrainingStore.casesDirectory(this@LabActivity).absolutePath}\n" +
                        "ภายในมี image.jpg และ (ถ้าต้องการวัดผล) expect.json"
                },
            )
            return
        }
        cases.forEach { addCaseCard(it) }
    }

    private fun addCaseCard(labCase: LabCase) {
        val score = lastScores[labCase.id]
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 16, 24, 16)
        }

        card.addView(
            TextView(this).apply {
                text = buildString {
                    append(labCase.id)
                    append("   ")
                    append(score?.docType ?: "—")
                    score?.profileId?.let { append("/").append(it) }
                    score?.run?.qr?.bankCode?.let { append("  bank=").append(Banks.labelOf(it)) }
                    append("   ")
                    append(score?.decision ?: if (labCase.hasExpected) "expected" else "no expect")
                }
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(decisionColor(score?.decision))
            },
        )

        if (score != null) {
            card.addView(
                TextView(this).apply {
                    text = fieldsLine(score)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    typeface = Typeface.MONOSPACE
                },
            )
            if (score.reasons.isNotEmpty()) {
                card.addView(
                    TextView(this).apply {
                        text = score.reasons.joinToString(", ")
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                        setTextColor(0xFF9E9E9E.toInt())
                    },
                )
            }
            card.addView(
                TextView(this).apply {
                    text = timingsLine(score)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                    setTextColor(0xFF9E9E9E.toInt())
                },
            )
            score.message?.let { message ->
                card.addView(
                    TextView(this).apply {
                        text = "! $message"
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                        setTextColor(0xFFE53935.toInt())
                    },
                )
            }
            // The line the ledger shows: what this record *was*, from the dataset where possible.
            val record = score.run?.records?.firstOrNull()?.record
            record?.description?.let { description ->
                card.addView(
                    TextView(this).apply {
                        val match = record.resolution?.let { "  [${it.matchedBy.name.lowercase(Locale.US)}:${it.label}]" }.orEmpty()
                        text = description.titleTh + "  ·  " + description.detail + match
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        setTextColor(0xFF80CBC4.toInt())
                    },
                )
            }
        }

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        actions.addView(
            smallButton("Boxes") { showBoxes(labCase) }.apply {
                isEnabled = lastRuns.containsKey(labCase.id)
            },
        )
        actions.addView(smallButton("Run this") { runOne(labCase) })
        actions.addView(smallButton("Expected") { printExpected(labCase) })
        card.addView(actions)

        card.addView(
            View(this).apply {
                setBackgroundColor(0xFF2E2E2E.toInt())
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
            },
        )
        casesContainer.addView(card)
    }

    // ---------------------------------------------------------------- running

    private fun runAll() {
        if (cases.isEmpty()) {
            status("no cases: ${TrainingStore.casesDirectory(this).absolutePath}")
            return
        }
        status("running ${cases.size} cases…")
        lifecycleScope.launch {
            val total = cases.size
            var done = 0
            val summary = withContext(Dispatchers.Default) {
                runner.runAll(cases) { score ->
                    done++
                    runOnUiThread {
                        record(score)
                        status("running $done/$total · ${score.caseId}")
                    }
                }
            }
            lastSummary = summary
            renderAll()
            val file = withContext(Dispatchers.IO) {
                runner.export(summary, TrainingStore.resultsDirectory(this@LabActivity))
            }
            status(summaryLine(summary) + "\nexported: " + (file?.absolutePath ?: "write failed"))
        }
    }

    private fun runOne(labCase: LabCase) {
        status("running ${labCase.id}…")
        lifecycleScope.launch {
            val score = withContext(Dispatchers.Default) { runner.runOne(labCase) }
            record(score)
            renderAll()
            status(
                "${labCase.id} · " + (score.decision ?: score.message ?: "no result") +
                    " · " + timingsLine(score),
            )
        }
    }

    private fun record(score: CaseScore) {
        lastScores[score.caseId] = score
        score.run?.let { lastRuns[score.caseId] = it }
    }

    // ---------------------------------------------------------------- boxes view

    private fun showBoxes(labCase: LabCase) {
        val run = lastRuns[labCase.id]
        val dialog = Dialog(this)
        var loaded: Bitmap? = null

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 16, 16, 16)
        }
        container.addView(
            TextView(this).apply {
                text = labCase.id + (run?.let { "   ${it.docType.name}" } ?: "")
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTypeface(typeface, Typeface.BOLD)
            },
        )

        val boxView = BoxDebugView(this)
        container.addView(
            boxView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 3f),
        )
        container.addView(
            HorizontalScrollView(this).apply { addView(legendRow()) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        val details = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        container.addView(
            ScrollView(this).apply { addView(details) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 2f),
        )
        container.addView(
            Button(this).apply {
                text = "Close"
                isAllCaps = false
                setOnClickListener { dialog.dismiss() }
            },
        )

        details.text = describeRun(run)
        dialog.setContentView(container)
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        dialog.setOnDismissListener { BitmapUtils.safeRecycle(loaded) }
        dialog.show()

        lifecycleScope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                runCatching { BitmapLoader.load(this@LabActivity, Uri.fromFile(labCase.image)) }.getOrNull()
            }
            loaded = bitmap
            boxView.setData(bitmap, run?.page, run?.records?.firstOrNull()?.record)
        }
    }

    private fun legendRow(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 8, 0, 8)
        }
        BoxDebugView.LEGEND.forEach { (label, color) ->
            row.addView(
                TextView(this).apply {
                    text = "■ $label"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                    setTextColor(color)
                    setPadding(0, 0, 16, 0)
                },
            )
        }
        return row
    }

    /** Everything the pipeline concluded, plus the lines the boxes refer to. */
    private fun describeRun(run: RunRecord?): String {
        if (run == null) return "ยังไม่มีผลของเคสนี้ — กด Run this ก่อน"
        val builder = StringBuilder()
        builder.append("docType=").append(run.docType.name)
        builder.append("  profile=").append(run.profileId ?: "-").append('\n')
        run.qr?.let { qr ->
            builder.append("qr=").append(qr.kind.name)
            builder.append("  bank=").append(qr.bankCode ?: "-")
            builder.append("  crc=").append(if (qr.crcValid) "OK" else "MISMATCH").append('\n')
            builder.append("ref=").append(qr.transRef).append('\n')
            if (qr.warnings.isNotEmpty()) {
                builder.append("qr-warnings=").append(qr.warnings.joinToString(",")).append('\n')
            }
        }
        run.records.forEach { decided ->
            val record = decided.record
            builder.append("\n[record ").append(record.index).append("] ").append(decided.decision.name).append('\n')
            builder.append("  amount=").append(record.amount.format() ?: "-")
                .append("  source=").append(record.amount.provenance?.source?.name ?: "-")
                .append("  conf=").append(record.amount.provenance?.confidence ?: 0f).append('\n')
            builder.append("  evidence=")
                .append(if (record.amountConfirmed) "confirmed" else if (record.amountStructurallyAnchored) "structural" else "none")
                .append('\n')
            builder.append("  date=").append(record.dateIso.value ?: "-")
                .append("  time=").append(record.timeText.value ?: "-").append('\n')
            builder.append("  payee=").append(record.payee.value ?: "-").append('\n')
            builder.append("  sender=").append(record.sender.value ?: "-")
                .append("  last4=").append(record.accountLast4.value ?: "-").append('\n')
            builder.append("  kind=").append(record.kind.name).append('\n')
            builder.append("  reasons=").append(decided.reasons.joinToString(",")).append('\n')
            record.diagnostics.forEach { builder.append("  ").append(it).append('\n') }
        }
        builder.append("\n--- lines (index used by the boxes) ---\n")
        val visible = run.page.lines.filter { line ->
            val text = if (line.normalized.isEmpty()) line.text else line.normalized
            text.isNotBlank()
        }
        visible.forEachIndexed { index, line ->
            builder.append(index).append(" [")
                .append(String.format(Locale.US, "%.2f", line.confidence))
                .append("] ").append(line.text).append('\n')
        }
        if (run.notes.isNotEmpty()) {
            builder.append("\n--- notes ---\n").append(run.notes.joinToString("\n")).append('\n')
        }
        return builder.toString()
    }

    // ---------------------------------------------------------------- actions

    private fun saveOwnerNames() {
        val names = ownerInput.text?.toString().orEmpty()
            .split(',', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        OwnerStore(this).save(names)
        status(if (names.isEmpty()) "owner names: (cleared)" else "owner names: " + names.joinToString(", "))
    }

    /**
     * Writes a starter `entities.json` (if there is none) and reports how many entities the
     * pipeline will use. Editing the file on the phone is how the dataset is tested before the
     * ledger exists.
     */
    private fun seedEntities() {
        val directory = TrainingStore.labDirectory(this)
        val file = LabEntities.seedIfMissing(directory)
        val count = LabEntities.load(directory).size
        status(
            if (file == null) {
                "entities: เขียนไฟล์ไม่ได้"
            } else {
                "entities: $count รายการที่ ${file.absolutePath}\nแก้ไฟล์นี้แล้ว Run all อีกครั้ง"
            },
        )
    }

    private fun importCase(uri: Uri) {
        lifecycleScope.launch {
            val bytes = withContext(Dispatchers.IO) {
                runCatching { contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
            }
            if (bytes == null) {
                status("import: อ่านไฟล์ไม่ได้")
                return@launch
            }
            val name = uri.lastPathSegment?.substringAfterLast('/') ?: "image.jpg"
            val extension = name.substringAfterLast('.', "jpg")
            val id = "case-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val folder = withContext(Dispatchers.IO) {
                LabCases.createCase(TrainingStore.casesDirectory(this@LabActivity), id, extension, bytes)
            }
            status(
                if (folder == null) {
                    "import: คัดลอกไม่ได้"
                } else {
                    "imported $id → ${folder.absolutePath}\nยังไม่มี expect.json: run แล้วกด Accept golden"
                },
            )
            reloadCases()
        }
    }

    private fun acceptAsGolden() {
        if (lastRuns.isEmpty()) {
            status("run all first: ยังไม่มีผลของรอบนี้")
            return
        }
        var saved = 0
        for ((caseId, run) in lastRuns) {
            val labCase = cases.firstOrNull { it.id == caseId } ?: continue
            val folder = labCase.image.parentFile ?: continue
            if (LabCases.saveExpected(folder, runner.expectedFrom(run))) saved++
        }
        status("wrote expect.json for $saved case(s)")
        reloadCases()
    }

    private fun exportLastRun() {
        val summary = lastSummary
        if (summary == null) {
            status("nothing to export: run all first")
            return
        }
        lifecycleScope.launch {
            val file = withContext(Dispatchers.IO) {
                runner.export(summary, TrainingStore.resultsDirectory(this@LabActivity))
            }
            status("exported: ${file?.absolutePath ?: "write failed"}")
        }
    }

    private fun printExpected(labCase: LabCase) {
        val expected = labCase.expected
        if (expected == null) {
            status("${labCase.id}: ไม่มี expect.json (กด Accept golden เพื่อสร้าง)")
            return
        }
        val record = expected.records.firstOrNull()
        status(
            buildString {
                append(labCase.id).append(" expect: ")
                append(expected.docType ?: "?")
                record?.amountSatang?.let { append(" · ").append(it).append(" satang") }
                record?.dateIso?.let { append(" · ").append(it) }
                record?.kind?.let { append(" · ").append(it) }
                record?.payee?.let { append(" · ").append(it) }
                record?.decision?.let { append(" · ").append(it) }
            },
        )
    }

    // ---------------------------------------------------------------- formatting

    private fun fieldsLine(score: CaseScore): String {
        if (score.fields.isEmpty()) {
            return "ไม่มี expect.json → วัดผลไม่ได้ (ยังนับ unsafe)"
        }
        val recall = score.lineRecall?.let { "   recall=" + String.format(Locale.US, "%.2f", it) }.orEmpty()
        return score.fields.joinToString("   ") { field ->
            "${field.field}=${field.actual ?: "—"}${if (field.match) " ✓" else " ✗"}"
        } + recall
    }

    private fun timingsLine(score: CaseScore): String {
        val page = score.run?.page
        val boxes = if (page != null) {
            "  boxes=" + page.detectedBoxes + " (onnx=" + page.onnxBoxes + " mlkit=" + page.mlkitBoxes + ")" +
                " read=" + page.lines.size + " empty=" + page.emptyBoxes.size
        } else {
            ""
        }
        val detector = score.detector?.let { "  det=" + it }.orEmpty()
        return "total=${score.durationMs}ms  det=${score.detectMs}  rec=${score.recognizeMs}  qr=${score.qrMs}$boxes$detector"
    }

    private fun summaryLine(summary: LabSummary): String {
        val accuracy = summary.fieldAccuracy.entries.joinToString(" ") { (field, value) ->
            "$field=" + String.format(Locale.US, "%.2f", value)
        }
        val cer = summary.averageCer?.let { "  cer=" + String.format(Locale.US, "%.3f", it) } ?: ""
        return buildString {
            append("cases=").append(summary.cases.size)
            append("  autoOk=").append(summary.autoOkCount)
            append("  draft=").append(summary.draftCount)
            append("  reject=").append(summary.rejectCount)
            append("  unsafe=").append(summary.unsafeCount)
            append(cer)
            if (accuracy.isNotEmpty()) append('\n').append(accuracy)
            if (summary.unsafeCount > 0) append("\n!! UNSAFE: ต้องแก้ก่อนถือว่าผ่าน")
        }
    }

    private fun decisionColor(decision: String?): Int = when (decision) {
        Decision.AUTO_OK.name -> 0xFF2E7D32.toInt()
        Decision.DRAFT.name -> 0xFFF9A825.toInt()
        Decision.REJECT.name -> 0xFFC62828.toInt()
        else -> 0xFFEEEEEE.toInt()
    }
}
