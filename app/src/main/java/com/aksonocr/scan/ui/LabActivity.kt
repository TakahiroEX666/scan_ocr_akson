package com.aksonocr.scan.ui

import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.aksonocr.scan.BuildConfig
import com.aksonocr.scan.data.OcrRepository
import com.aksonocr.scan.data.model.ModelRepository
import com.aksonocr.scan.lab.CaseScore
import com.aksonocr.scan.lab.LabCase
import com.aksonocr.scan.lab.LabCases
import com.aksonocr.scan.lab.LabRunner
import com.aksonocr.scan.lab.LabSummary
import com.aksonocr.scan.lab.TrainingStore
import com.aksonocr.scan.pipeline.RunRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The in-app test harness ("OCR Lab", debug builds only).
 *
 * Why a screen instead of a desktop tool: the whole pipeline (ML Kit + ONNX + preprocessing) only
 * exists on Android, and real slips arrive on the phone. So the lab runs here, scores each case
 * field by field, and exports a JSON run that can be pulled with `adb pull` and diffed.
 *
 * ```
 * ocrlab/cases/<id>/image.jpg + expect.json   -> "Run all"
 * ocrlab/results/lab-<timestamp>.json        -> "Export / export after a run"
 * ocrlab/corrections.jsonl                   -> written by the result screen
 * ```
 *
 * The UI is built in code on purpose: no layout ids to keep in sync, and nothing of this screen
 * ships in a release build (`BuildConfig.DEBUG` guard).
 */
class LabActivity : AppCompatActivity() {

    private lateinit var logView: TextView
    private lateinit var modelRepository: ModelRepository
    private lateinit var repository: OcrRepository
    private lateinit var runner: LabRunner

    private var cases: List<LabCase> = emptyList()
    private val lastRuns = LinkedHashMap<String, RunRecord>()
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
        title = "OCR Lab (debug)"
        modelRepository = ModelRepository(this)
        repository = OcrRepository(modelRepository)
        runner = LabRunner(this, repository, modelRepository)

        setContentView(buildUi())
        logLine("lab: ${TrainingStore.labDirectory(this).absolutePath}")
        logLine("model: ${modelRepository.status().description} / cases: ${TrainingStore.casesDirectory(this).absolutePath}")
        reloadCases()
    }

    override fun onDestroy() {
        super.onDestroy()
        // Closing the ONNX session can wait on an in-flight run, so never do it on the main thread.
        val repo = repository
        Thread { runCatching { repo.close() } }.start()
    }

    // ---------------------------------------------------------------- UI

    private fun buildUi(): ViewGroup {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 8)
        }
        buttons.addView(action("Reload cases") { reloadCases() })
        buttons.addView(action("Run all") { runAll() })
        buttons.addView(action("Import image as case") { pickImage.launch(arrayOf("image/*")) })
        buttons.addView(action("Accept last run as golden (expect.json)") { acceptAsGolden() })
        buttons.addView(action("Export last run") { exportLastRun() })
        root.addView(buttons)

        logView = TextView(this).apply {
            setPadding(24, 8, 24, 48)
            setTextIsSelectable(true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            text = ""
        }
        val scroll = ScrollView(this)
        scroll.addView(logView)
        root.addView(
            scroll,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f),
        )
        return root
    }

    private fun action(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            setOnClickListener { onClick() }
        }

    private fun logLine(line: String) {
        logView.append(line + "\n")
    }

    // ---------------------------------------------------------------- actions

    private fun reloadCases() {
        cases = LabCases.load(TrainingStore.casesDirectory(this))
        logLine("found ${cases.size} cases (${cases.count { it.hasExpected }} with expect.json)")
        lastRuns.clear()
        // `lastSummary` is kept on purpose: "Export last run" right after accepting a golden
        // should still find the run it belongs to.
    }

    private fun runAll() {
        if (cases.isEmpty()) {
            logLine("no cases: drop image(+expect.json) folders into ${TrainingStore.casesDirectory(this)}")
            return
        }
        logLine("running ${cases.size} cases…")
        lifecycleScope.launch {
            val summary = withContext(Dispatchers.Default) {
                runner.runAll(cases) { score ->
                    runOnUiThread { logCase(score) }
                }
            }
            lastSummary = summary
            summary.cases.forEach { score -> score.run?.let { lastRuns[score.caseId] = it } }
            logSummary(summary)
            val file = withContext(Dispatchers.IO) {
                runner.export(summary, TrainingStore.resultsDirectory(this@LabActivity))
            }
            logLine("exported: ${file?.absolutePath ?: "write failed"}")
        }
    }

    private fun importCase(uri: Uri) {
        lifecycleScope.launch {
            val bytes = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openInputStream(uri)?.use { it.readBytes() }
                }.getOrNull()
            }
            if (bytes == null) {
                logLine("import: อ่านไฟล์ไม่ได้")
                return@launch
            }
            val name = uri.lastPathSegment?.substringAfterLast('/') ?: "image.jpg"
            val extension = name.substringAfterLast('.', "jpg")
            val id = "case-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val folder = withContext(Dispatchers.IO) {
                LabCases.createCase(TrainingStore.casesDirectory(this@LabActivity), id, extension, bytes)
            }
            logLine(
                if (folder == null) {
                    "import: คัดลอกไม่ได้"
                } else {
                    "imported $id → ${folder.absolutePath} (ยังไม่มี expect.json: run all แล้วกด accept as golden)"
                },
            )
            reloadCases()
        }
    }

    private fun acceptAsGolden() {
        if (lastRuns.isEmpty()) {
            logLine("run all first: ยังไม่มีผลของรอบนี้")
            return
        }
        var saved = 0
        for ((caseId, run) in lastRuns) {
            val labCase = cases.firstOrNull { it.id == caseId } ?: continue
            val folder = labCase.image.parentFile ?: continue
            if (LabCases.saveExpected(folder, runner.expectedFrom(run))) saved++
        }
        logLine("wrote expect.json for $saved case(s)")
        reloadCases()
    }

    private fun exportLastRun() {
        val summary = lastSummary
        if (summary == null) {
            logLine("nothing to export: run all first")
            return
        }
        lifecycleScope.launch {
            val file = withContext(Dispatchers.IO) {
                runner.export(summary, TrainingStore.resultsDirectory(this@LabActivity))
            }
            logLine("exported: ${file?.absolutePath ?: "write failed"}")
        }
    }

    // ---------------------------------------------------------------- formatting

    private fun logCase(score: CaseScore) {
        val builder = StringBuilder("• ${score.caseId}")
        score.docType?.let { builder.append(" · ").append(it) }
        score.profileId?.let { builder.append("/").append(it) }
        if (score.fields.isNotEmpty()) {
            builder.append(" · ")
            builder.append(
                score.fields.joinToString(" ") { field ->
                    "${field.field}${if (field.match) "✓" else "✗"}"
                },
            )
        }
        score.cer?.let { builder.append(" · cer=").append(String.format(Locale.US, "%.3f", it)) }
        score.decision?.let { builder.append(" · ").append(it) }
        if (score.unsafe) builder.append(" · UNSAFE")
        builder.append(" · ").append(score.durationMs).append("ms")
        builder.append(" (det=").append(score.detectMs)
            .append(" rec=").append(score.recognizeMs)
            .append(" qr=").append(score.qrMs).append(")")
        logLine(builder.toString())
        score.message?.let { logLine("   ! $it") }
        if (score.reasons.isNotEmpty()) {
            logLine("   reasons: ${score.reasons.joinToString(",")}")
        }
        // Notes carry the pipeline's own diagnostics (profile, QR prefix, date-like lines).
        score.run?.notes?.take(4)?.forEach { logLine("   note: $it") }
    }

    private fun logSummary(summary: LabSummary) {
        logLine("— summary —")
        logLine(
            "cases=${summary.cases.size} autoOk=${summary.autoOkCount} draft=${summary.draftCount} " +
                "reject=${summary.rejectCount} unsafe=${summary.unsafeCount}",
        )
        summary.averageCer?.let {
            logLine("meanCER=" + String.format(Locale.US, "%.3f", it))
        }
        if (summary.fieldAccuracy.isNotEmpty()) {
            logLine(
                "accuracy: " + summary.fieldAccuracy.entries.joinToString(" ") { (field, value) ->
                    "$field=" + String.format(Locale.US, "%.2f", value)
                },
            )
        }
        logLine("model=${summary.modelVersion} pipeline=${summary.pipelineVersion}")
        logLine("device=${summary.device}")
        if (summary.unsafeCount > 0) {
            logLine("!! UNSAFE AUTO-IMPORTS: ${summary.unsafeCount} — ต้องแก้ก่อนถือว่าผ่าน")
        }
    }

    private companion object {
        /** Kept so the file compiles even if the log is trimmed in a future revision. */
        const val MAX_LOG_LINES = 2000
    }
}
