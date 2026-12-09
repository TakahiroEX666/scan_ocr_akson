package com.aksonocr.scan.lab

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * What a lab case is expected to produce.
 *
 * The expectation is **field first**: the amount, the date, the direction, the payee. Text is
 * optional and only used for CER, because a recognizer upgrade changes the text constantly while
 * the money must stay identical. That distinction is what keeps the metric stable enough to gate
 * a change on.
 */
@Serializable
data class ExpectedRecord(
    val amountSatang: Long? = null,
    val dateIso: String? = null,
    val kind: String? = null,
    val payee: String? = null,
    /** The slip's sender (payer); mandatory in the gate, so it is scored like the payee. */
    val sender: String? = null,
    val ref: String? = null,
    /** `AUTO_OK` / `DRAFT` / `REJECT`, when the decision itself is under test. */
    val decision: String? = null,
)

@Serializable
data class ExpectedCase(
    val docType: String? = null,
    val records: List<ExpectedRecord> = emptyList(),
    /** Optional reference transcript, used for CER only. */
    val ocrText: String? = null,
    /**
     * Ground-truth lines read from the slip image itself (one per printed line).
     *
     * This is what makes "did the detector find the name?" a number instead of an opinion: the lab
     * reports line recall against these lines, so a detector or preprocessing change is judged by
     * data (`docs/DETECTION.md`).
     */
    val lines: List<String> = emptyList(),
    val note: String? = null,
)

/** One folder under `ocrlab/cases`: an image plus (optionally) its `expect.json`. */
data class LabCase(
    val id: String,
    val image: File,
    val expected: ExpectedCase?,
    val expectedFile: File?,
) {
    val hasExpected: Boolean get() = expected != null
}

object LabCases {

    private val json = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "bmp")

    /** Every case folder under [casesDirectory], sorted by name. */
    fun load(casesDirectory: File): List<LabCase> {
        val folders = casesDirectory.listFiles { file -> file.isDirectory } ?: return emptyList()
        return folders.sortedBy { it.name }.mapNotNull { folder ->
            val image = folder.listFiles { file ->
                file.isFile && file.extension.lowercase() in IMAGE_EXTENSIONS
            }?.minByOrNull { it.name } ?: return@mapNotNull null
            val expectedFile = File(folder, EXPECT_FILE)
            LabCase(
                id = folder.name,
                image = image,
                expected = if (expectedFile.isFile) readExpected(expectedFile) else null,
                expectedFile = expectedFile.takeIf { it.isFile },
            )
        }
    }

    fun readExpected(file: File): ExpectedCase? = try {
        json.decodeFromString(ExpectedCase.serializer(), file.readText())
    } catch (error: Throwable) {
        null
    }

    /** Writes `expect.json` for a case ("accept as golden"). */
    fun saveExpected(caseDirectory: File, expected: ExpectedCase): Boolean = try {
        caseDirectory.mkdirs()
        File(caseDirectory, EXPECT_FILE).writeText(json.encodeToString(ExpectedCase.serializer(), expected))
        true
    } catch (error: Throwable) {
        false
    }

    /** Creates `cases/<id>/` and copies [bytes] in as `image.<extension>`. */
    fun createCase(
        casesDirectory: File,
        id: String,
        extension: String,
        bytes: ByteArray,
    ): File? = try {
        val folder = File(casesDirectory, id).apply { mkdirs() }
        val safeExtension = extension.lowercase().takeIf { it in IMAGE_EXTENSIONS } ?: "jpg"
        val target = File(folder, "image.$safeExtension")
        target.writeBytes(bytes)
        folder
    } catch (error: Throwable) {
        null
    }

    const val EXPECT_FILE = "expect.json"
}
