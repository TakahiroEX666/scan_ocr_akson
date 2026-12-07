package com.aksonocr.scan.lab

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * One hand correction: what the pipeline produced and what the person changed it to.
 *
 * This is the training data the project needs and cannot recreate later (the original photo may
 * be deleted), so it is appended as the person confirms a result — not when they "teach the app".
 */
@Serializable
data class Correction(
    val caseId: String,
    val field: String,
    val parsed: String? = null,
    val corrected: String,
    val engineVersion: String = "",
    val createdAtEpochMs: Long = 0L,
)

/**
 * The lab's own storage: cases in, results and corrections out.
 *
 * Everything lives under `getExternalFilesDir("ocrlab")` so it can be pulled off the phone with
 * `adb pull` or a file manager without any extra permission. It falls back to internal storage
 * when external storage is unavailable.
 *
 * ```
 * ocrlab/
 *   cases/<caseId>/image.jpg + expect.json
 *   results/lab-<timestamp>.json
 *   corrections.jsonl
 * ```
 */
object TrainingStore {

    private val json = Json {
        prettyPrint = false
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    fun labDirectory(context: Context): File =
        (context.getExternalFilesDir(LAB_DIR) ?: File(context.filesDir, LAB_DIR)).apply { mkdirs() }

    fun casesDirectory(context: Context): File =
        File(labDirectory(context), "cases").apply { mkdirs() }

    fun resultsDirectory(context: Context): File =
        File(labDirectory(context), "results").apply { mkdirs() }

    fun correctionsFile(directory: File): File = File(directory, "corrections.jsonl")

    /**
     * Appends one correction as a JSON line. Never throws: losing a label must not break a
     * confirm action.
     *
     * @param directory the lab root from [labDirectory].
     */
    fun appendCorrection(
        directory: File,
        caseId: String,
        field: String,
        parsed: String?,
        corrected: String,
        engineVersion: String = "",
        now: Long = System.currentTimeMillis(),
    ): File? = try {
        directory.mkdirs()
        val file = correctionsFile(directory)
        val line = json.encodeToString(
            Correction.serializer(),
            Correction(
                caseId = caseId,
                field = field,
                parsed = parsed,
                corrected = corrected,
                engineVersion = engineVersion,
                createdAtEpochMs = now,
            ),
        )
        file.appendText(line + "\n")
        file
    } catch (error: Throwable) {
        null
    }

    /** Every correction line parsed back, skipped when a line is unreadable. */
    fun readCorrections(directory: File): List<Correction> {
        val file = correctionsFile(directory)
        if (!file.isFile) return emptyList()
        return file.readLines().mapNotNull { line ->
            if (line.isBlank()) null else runCatching {
                json.decodeFromString(Correction.serializer(), line)
            }.getOrNull()
        }
    }

    private const val LAB_DIR = "ocrlab"
}
